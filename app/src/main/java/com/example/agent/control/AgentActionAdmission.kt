package com.example.agent.control

import com.example.domain.model.ToolRiskLevel

data class AdmissionContext(
    val taskId: String,
    val taskState: ControlPlaneTaskState,
    val activeGeneration: Int,
    val observation: AndroidAgentObservation?,
    val capabilities: RuntimeCapabilitySnapshot?,
    val ledger: TaskLedger,
    val iterationsUsed: Int,
    val maxIterations: Int,
    val elapsedMs: Long,
    val maxDurationMs: Long,
    val nowMs: Long,
    val isCancelled: Boolean = false,
    val isHumanTakeoverActive: Boolean = false,
    val expectedTopologyHash: String? = null,
    val approvalPolicy: TaskApprovalPolicy? = null
)

/**
 * Deterministic pre-dispatch Admission / PolicyGate inspired by DeskDive's admission.rs & authority.rs.
 * Neither LLM outputs nor untrusted screen text can override decisions returned here.
 */
class AgentActionAdmission(
    private val maxIdenticalAttempts: Int = 2,
    private val maxAppReopensWithoutProgress: Int = 2,
    private val observationMaxAgeMs: Long = AndroidAgentObservation.DEFAULT_MAX_AGE_MS,
    private val maxConsecutiveFailures: Int = 3,
    private val maxConsecutiveIdenticalCalls: Int = 2
) {

    fun evaluate(
        proposal: ControlPlaneProposal,
        ctx: AdmissionContext
    ): AdmissionDecision {
        // 1. Task lifecycle, cancellation & human takeover
        if (ctx.isCancelled || ctx.taskState == ControlPlaneTaskState.CANCELLING || ctx.taskState == ControlPlaneTaskState.CANCELLED) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Task is cancelling or cancelled; further actions rejected.",
                ruleId = "task_cancelled"
            )
        }
        if (ctx.isHumanTakeoverActive || ctx.taskState == ControlPlaneTaskState.PAUSED) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Human takeover or pause is active; re-observe and resume before acting.",
                ruleId = "human_takeover_active",
                shouldPauseForUser = true,
                requireFreshObservation = true
            )
        }
        if (ctx.taskState.isTerminal) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Task already reached terminal state ${ctx.taskState.name}.",
                ruleId = "task_terminal"
            )
        }

        // 2. Task & planner generation authority
        if (proposal.taskId != ctx.taskId) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Proposal taskId (${proposal.taskId}) does not match active task (${ctx.taskId}).",
                ruleId = "task_id_mismatch"
            )
        }
        if (proposal.generation != ctx.activeGeneration) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Stale proposal generation ${proposal.generation} (active=${ctx.activeGeneration}).",
                ruleId = "stale_generation"
            )
        }

        // 3. Budget & deadline enforcement
        if (ctx.elapsedMs >= ctx.maxDurationMs) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Task deadline exceeded (${ctx.elapsedMs}ms >= ${ctx.maxDurationMs}ms).",
                ruleId = "deadline_exceeded"
            )
        }
        if (ctx.iterationsUsed >= ctx.maxIterations) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REJECT,
                reason = "Task action budget exhausted (${ctx.iterationsUsed}/${ctx.maxIterations}).",
                ruleId = "iteration_budget_exhausted"
            )
        }

        // 4. Forbidden tool / policy check
        val toolLower = proposal.toolId.trim().lowercase()
        if (toolLower in FORBIDDEN_TOOL_IDS) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.BLOCKED_BY_POLICY,
                reason = "Tool \"${proposal.toolId}\" is permanently blocked by policy.",
                ruleId = "forbidden_tool"
            )
        }

        // 5. Device capability negotiation
        val capAssessment = ctx.capabilities?.assessmentForTool(proposal.toolId, proposal.arguments)
        if (capAssessment != null && capAssessment.backendExecutable) {
            ctx.ledger.clearPermissionBlocker(capAssessment.capabilityId)
        } else if (capAssessment != null && !capAssessment.backendExecutable) {
            // Allow read-only status/test probes when registered
            val isReadOnlyStatusProbe = proposal.toolId == "ui_automation" &&
                proposal.arguments["action"]?.lowercase() == "status"
            val isShizukuStatusProbe = proposal.toolId in setOf("shizuku_status", "shizuku_environment") &&
                proposal.arguments["action"]?.lowercase() in setOf("", "status", "capabilities")
            if (!isReadOnlyStatusProbe && !isShizukuStatusProbe) {
                val newlyBlocked = ctx.ledger.recordPermissionBlocker(capAssessment.capabilityId)
                return AdmissionDecision(
                    verdict = AdmissionVerdict.BLOCKED_BY_CAPABILITY,
                    reason = capAssessment.summary,
                    ruleId = "capability_${capAssessment.state.name.lowercase()}",
                    shouldPauseForUser = capAssessment.state == RuntimeCapabilityState.NEEDS_USER_PERMISSION ||
                        capAssessment.state == RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION,
                    metadata = buildMap {
                        put("capability_id", capAssessment.capabilityId)
                        put("capability_state", capAssessment.state.name)
                        put("is_service_connection", (capAssessment.state == RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION).toString())
                        put("repeated_permission_request", (!newlyBlocked).toString())
                        capAssessment.missingRequirement?.let { put("missing_requirement", it) }
                        capAssessment.setupAction?.let { put("setup_action", it) }
                    }
                )
            }
        }

        // 5b. Never repeat an irreversible/final commit action whose outcome is uncertain or already dispatched
        // (checked before observation freshness so we never waste cycles re-observing for a blocked duplicate commit).
        val signature = proposal.actionSignature()
        val priorForSig = ctx.ledger.attemptsForSignature(signature)
        if (proposal.actionKind.isFinalCommit || proposal.actionKind.isPotentiallyIrreversible) {
            val uncertainPrior = priorForSig.lastOrNull {
                it.dispatchState == ActionDispatchState.UNCERTAIN ||
                    it.verificationState == ActionVerificationState.UNCERTAIN ||
                    (it.mightHaveAlreadySucceeded && it.verificationState != ActionVerificationState.FAILED)
            }
            if (uncertainPrior != null) {
                return AdmissionDecision(
                    verdict = AdmissionVerdict.BLOCKED_BY_POLICY,
                    reason = "Refusing to repeat ${proposal.actionKind.name} because a prior attempt may already have succeeded (${uncertainPrior.dispatchState.label}/${uncertainPrior.verificationState.label}).",
                    ruleId = "no_retry_uncertain_commit",
                    loopDetected = true
                )
            }
        }

        // 6. Observation freshness & foreground package grounding
        val requiresGroundObs = proposal.requiresObservation ||
            proposal.coordinateTarget != null ||
            proposal.observationId != null
        if (requiresGroundObs) {
            val obs = ctx.observation
            if (obs == null || !obs.isAvailable) {
                return AdmissionDecision(
                    verdict = AdmissionVerdict.REOBSERVE,
                    reason = "Fresh screen observation is required before executing ${proposal.toolId}.",
                    ruleId = "observation_missing",
                    requireFreshObservation = true
                )
            }
            if (proposal.observationId != null && proposal.observationId != obs.observationId) {
                return AdmissionDecision(
                    verdict = AdmissionVerdict.REOBSERVE,
                    reason = "Proposal bound to old observation ${proposal.observationId}; current is ${obs.observationId}.",
                    ruleId = "observation_id_mismatch",
                    requireFreshObservation = true
                )
            }
            when (val freshness = obs.validateFreshness(
                nowMs = ctx.nowMs,
                expectedPackage = proposal.targetPackage,
                expectedTopologyHash = ctx.expectedTopologyHash,
                overrideMaxAgeMs = observationMaxAgeMs
            )) {
                is ObservationFreshnessResult.Fresh -> Unit
                is ObservationFreshnessResult.Stale -> return AdmissionDecision(
                    verdict = AdmissionVerdict.REOBSERVE,
                    reason = freshness.reason,
                    ruleId = "observation_stale",
                    requireFreshObservation = true
                )
                is ObservationFreshnessResult.Unavailable -> return AdmissionDecision(
                    verdict = AdmissionVerdict.REOBSERVE,
                    reason = freshness.reason,
                    ruleId = "observation_unavailable",
                    requireFreshObservation = true
                )
                is ObservationFreshnessResult.WrongForegroundPackage -> return AdmissionDecision(
                    verdict = AdmissionVerdict.REPLAN,
                    reason = "Expected foreground package \"${freshness.expected}\" but observed \"${freshness.actual}\".",
                    ruleId = "wrong_foreground_package",
                    requireFreshObservation = true,
                    metadata = mapOf(
                        "expected_package" to freshness.expected,
                        "actual_package" to freshness.actual
                    )
                )
                is ObservationFreshnessResult.TopologyChanged -> return AdmissionDecision(
                    verdict = AdmissionVerdict.REOBSERVE,
                    reason = "Screen hierarchy changed materially since proposal was generated; re-observe required.",
                    ruleId = "topology_changed",
                    requireFreshObservation = true
                )
            }
        }

        // 7. Ambiguity rejection
        if (proposal.targetIsAmbiguous) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REQUIRE_CONFIRMATION,
                reason = "Target \"${proposal.targetDescription ?: proposal.description}\" is ambiguous; user clarification required.",
                ruleId = "ambiguous_target",
                shouldPauseForUser = true
            )
        }

        // 8. Progress & repeated-action loop guards

        // Repeated identical action guard (disabled button, repeated failed call, re-searching already found contact)
        val failedOrNoProgress = priorForSig.count {
            it.admissionVerdict == AdmissionVerdict.ALLOW &&
                (it.verificationState == ActionVerificationState.FAILED ||
                    it.verificationState == ActionVerificationState.UNVERIFIED)
        }
        if (failedOrNoProgress >= maxIdenticalAttempts) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REPLAN,
                reason = "Loop guard triggered: identical action attempted $failedOrNoProgress times without verified progress.",
                ruleId = "repeated_action_loop",
                loopDetected = true
            )
        }

        val consecutiveSame = ctx.ledger.consecutiveIdenticalSignatures(signature)
        if (consecutiveSame >= maxConsecutiveIdenticalCalls) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REPLAN,
                reason = "Loop guard triggered: $consecutiveSame consecutive identical tool calls without verified progress.",
                ruleId = "consecutive_identical_calls",
                loopDetected = true
            )
        }

        val consecutiveFailures = ctx.ledger.consecutiveFailedAttempts()
        if (consecutiveFailures >= maxConsecutiveFailures) {
            return AdmissionDecision(
                verdict = AdmissionVerdict.REPLAN,
                reason = "Loop guard triggered: $consecutiveFailures consecutive failed attempts without progress.",
                ruleId = "consecutive_failure_limit",
                loopDetected = true
            )
        }

        // Reopening the same app repeatedly without progress
        if (proposal.actionKind == ActionKind.OPEN_APP) {
            val reopenCount = priorForSig.count { it.admissionVerdict == AdmissionVerdict.ALLOW }
            if (reopenCount >= maxAppReopensWithoutProgress) {
                return AdmissionDecision(
                    verdict = AdmissionVerdict.REPLAN,
                    reason = "Loop guard triggered: app already opened $reopenCount times without advancing task state.",
                    ruleId = "repeated_app_open_loop",
                    loopDetected = true
                )
            }
        }

        // 9. Explicit user confirmation gate backed by durable TaskApprovalPolicy
        val policy = ctx.approvalPolicy
        if (policy != null) {
            when (val policyDecision = policy.evaluate(proposal, ctx.ledger.userObjective, ctx.nowMs)) {
                is ApprovalPolicyDecision.ApprovedByPolicy -> {
                    return AdmissionDecision(
                        verdict = AdmissionVerdict.ALLOW,
                        reason = policyDecision.reason,
                        ruleId = "admitted_by_task_policy",
                        metadata = mapOf("approval_source" to "task_policy")
                    )
                }
                is ApprovalPolicyDecision.ApprovedByStepFingerprint -> {
                    return AdmissionDecision(
                        verdict = AdmissionVerdict.ALLOW,
                        reason = "Action admitted with matching explicit step confirmation fingerprint.",
                        ruleId = "admitted_with_fingerprint",
                        metadata = mapOf("approval_source" to "step_fingerprint")
                    )
                }
                is ApprovalPolicyDecision.RequiresFreshConfirmation -> {
                    // Fall through to check if proposal requires confirmation (only allow if non-sensitive & explicitly opted out)
                    val fingerprintMatches = proposal.approvedFingerprint != null &&
                        proposal.currentFingerprint != null &&
                        proposal.approvedFingerprint == proposal.currentFingerprint
                    val mustConfirm = proposal.requiresUserConfirmation ||
                        proposal.riskLevel == ToolRiskLevel.HIGH ||
                        proposal.riskLevel == ToolRiskLevel.CRITICAL ||
                        (proposal.actionKind.isFinalCommit && proposal.actionKind.isPotentiallyIrreversible) ||
                        policyDecision.ruleId in setOf("objective_changed", "policy_cancelled", "policy_expired", "sensitive_requires_fresh_consent", "outside_policy_scope")
                    if (mustConfirm && !fingerprintMatches) {
                        val approvalKey = proposal.currentFingerprint ?: "${proposal.stepId}:${proposal.actionSignature()}"
                        val newlyRequested = ctx.ledger.recordApprovalRequest(approvalKey)
                        return AdmissionDecision(
                            verdict = AdmissionVerdict.REQUIRE_CONFIRMATION,
                            reason = policyDecision.reason,
                            ruleId = policyDecision.ruleId,
                            shouldPauseForUser = true,
                            metadata = mapOf("repeated_approval_request" to (!newlyRequested).toString())
                        )
                    }
                }
            }
        } else {
            val fingerprintMatches = proposal.approvedFingerprint != null &&
                proposal.currentFingerprint != null &&
                proposal.approvedFingerprint == proposal.currentFingerprint
            val needsConfirmation = proposal.requiresUserConfirmation ||
                proposal.riskLevel == ToolRiskLevel.HIGH ||
                proposal.riskLevel == ToolRiskLevel.CRITICAL ||
                (proposal.actionKind.isFinalCommit && proposal.actionKind.isPotentiallyIrreversible)

            if (needsConfirmation && !fingerprintMatches) {
                val approvalKey = proposal.currentFingerprint ?: "${proposal.stepId}:${proposal.actionSignature()}"
                val newlyRequested = ctx.ledger.recordApprovalRequest(approvalKey)
                return AdmissionDecision(
                    verdict = AdmissionVerdict.REQUIRE_CONFIRMATION,
                    reason = "Action \"${proposal.description}\" (${proposal.actionKind.name}) requires explicit user approval matching current parameters.",
                    ruleId = "confirmation_required",
                    shouldPauseForUser = true,
                    metadata = mapOf("repeated_approval_request" to (!newlyRequested).toString())
                )
            }
        }

        return AdmissionDecision(
            verdict = AdmissionVerdict.ALLOW,
            reason = "Admitted by deterministic policy gate.",
            ruleId = "admitted"
        )
    }

    companion object {
        private val FORBIDDEN_TOOL_IDS = setOf(
            "shell", "exec", "exec_shell", "exec_shell_cmd", "sh", "bash", "adb", "eval", "kotlin_eval", "js_eval"
        )
    }
}
