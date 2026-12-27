package com.example.agent

import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.repository.AgentRepository
import com.example.security.SecretRedactor
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.UUID

/**
 * Controlled bounded execution loop:
 * Validate -> Approval Check -> Execute -> Observe -> Evaluate -> Continue / Retry / Replan -> Verify -> Report
 */
class AgentExecutionLoop(
    private val agentRepository: AgentRepository,
    private val toolExecutionEngine: ToolExecutionEngine,
    private val replanner: AgentReplanner,
    private val onAuditLog: suspend (action: String, description: String, taskId: String, isError: Boolean, errorDetail: String?) -> Unit,
    private val backoffDelayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val onRunVerifiedForMemory: (suspend (AgentRun, List<AgentPlanStep>, com.example.domain.model.AgentVerificationReport) -> Unit)? = null,
    private val decisionEngine: com.example.reasoning.DecisionEngine? = null,
    private val notificationCoordinator: com.example.scheduler.NotificationCoordinator? = null,
    private val controlPlaneController: com.example.agent.control.AgentExecutionController? = null
) {

    suspend fun runLoop(
        runId: String,
        config: AiProviderConfig,
        apiKey: String?,
        workingContextProvider: suspend (List<AgentPlanStep>) -> String,
        isPauseRequested: () -> Boolean,
        isCancelRequested: () -> Boolean,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        var run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run

        val startTime = clockFn()
        val baseElapsedMs = run.budgetUsage.elapsedMs
        var usage = run.budgetUsage

        while (true) {
            if (isCancelRequested()) {
                return finishAsCancelled(run, agentRepository.getSteps(runId))
            }
            if (isPauseRequested()) {
                return transitionRun(run, AgentTaskState.PAUSED, stopReason = "Paused by user.")
            }

            usage = usage.copy(elapsedMs = baseElapsedMs + (clockFn() - startTime).coerceAtLeast(0L))
            run = run.copy(budgetUsage = usage)

            val steps = agentRepository.getSteps(runId).sortedBy { it.orderIndex }

            // Pick the next step whose dependencies are all COMPLETED.
            val completedIds = steps.filter { it.status == AgentStepStatus.COMPLETED }.map { it.stepId }.toSet()
            val pendingSteps = steps.filter { !it.status.isTerminal }

            // Always finalize completed runs before enforcing next-iteration budget limits.
            if (pendingSteps.isEmpty()) {
                return finalizeAndVerify(run.copy(budgetUsage = usage), steps)
            }

            val budgetCheck = AgentBudgetManager.checkBeforeIteration(run.budgetLimits, usage, steps.size)
            if (budgetCheck is BudgetCheckResult.Exhausted) {
                recordEvent(runId, "BUDGET_EXHAUSTED", budgetCheck.reason, budgetCheck.limitName)
                onAuditLog("Agent Budget Limit", budgetCheck.reason, runId, true, budgetCheck.reason)
                return transitionRun(
                    run.copy(budgetUsage = usage),
                    AgentTaskState.PAUSED,
                    stopReason = budgetCheck.reason
                )
            }

            // Do not auto-rerun steps flagged UNCERTAIN_AFTER_RESTART without explicit user review.
            val uncertainStep = pendingSteps.firstOrNull { it.status == AgentStepStatus.UNCERTAIN_AFTER_RESTART }
            if (uncertainStep != null) {
                val reason = "Step \"${uncertainStep.description}\" was interrupted by restart. Review and approve or cancel."
                recordEvent(runId, "RESTART_REVIEW_REQUIRED", reason)
                return transitionRun(
                    run.copy(budgetUsage = usage),
                    AgentTaskState.WAITING_FOR_APPROVAL,
                    stopReason = reason
                )
            }

            val readyStep = pendingSteps.firstOrNull { step ->
                step.dependsOn.all { it in completedIds }
            }

            if (readyStep == null) {
                // Remaining steps are blocked by failed/cancelled dependencies.
                return finalizeAndVerify(run.copy(budgetUsage = usage), steps)
            }

            // Gate any step requiring approval (never self-approves).
            if (readyStep.requiresApproval) {
                val awaitingStep = readyStep.copy(
                    status = AgentStepStatus.WAITING_FOR_APPROVAL,
                    approvalStatus = AgentApprovalStatus.PENDING
                )
                agentRepository.upsertStep(awaitingStep)
                val reason = "Approval required before running \"${readyStep.description}\" (${readyStep.riskLevel.label})."
                recordEvent(runId, "APPROVAL_REQUIRED", reason, readyStep.toolId)
                onAuditLog("Agent Approval Required", reason, runId, false, null)
                runCatching {
                    notificationCoordinator?.notifyApprovalNeeded(
                        taskTitle = run.goal.take(60),
                        reason = reason,
                        agentRunId = runId
                    )
                }
                return transitionRun(
                    run.copy(budgetUsage = usage, currentStepIndex = readyStep.orderIndex),
                    AgentTaskState.WAITING_FOR_APPROVAL,
                    stopReason = reason
                )
            }

            // Move to RUNNING and execute via Phase 3 ToolExecutionEngine.
            run = transitionRun(
                run.copy(
                    budgetUsage = usage.copy(iterationsUsed = usage.iterationsUsed + 1),
                    currentStepIndex = readyStep.orderIndex
                ),
                AgentTaskState.RUNNING,
                stopReason = null
            ) ?: return agentRepository.getRun(runId)
            usage = run.budgetUsage

            val startedStep = readyStep.copy(
                status = if (readyStep.retryCount > 0) AgentStepStatus.RETRYING else AgentStepStatus.RUNNING,
                startedAt = clockFn(),
                errorDetail = null
            )
            agentRepository.upsertStep(startedStep)

            val completedSteps = steps.filter { it.status == AgentStepStatus.COMPLETED }
            val resolvedArgs = resolveArgumentTemplates(readyStep.arguments, completedSteps)
            val approvedFingerprint = readyStep.resultEvidence[APPROVED_FINGERPRINT_KEY]
            val resolvedFingerprint = toolExecutionEngine.canonicalApprovalFingerprint(readyStep.toolId, resolvedArgs)
            val hasValidFingerprintApproval = readyStep.approvalStatus == AgentApprovalStatus.APPROVED &&
                approvedFingerprint != null &&
                approvedFingerprint == resolvedFingerprint

            val controller = controlPlaneController
            val proposal = if (controller != null) {
                val actionKind = com.example.agent.control.ControlPlaneProposal.inferActionKind(readyStep.toolId, resolvedArgs)
                com.example.agent.control.ControlPlaneProposal(
                    proposalId = "${readyStep.stepId}_v${run.planVersion}_a${readyStep.retryCount}",
                    taskId = runId,
                    stepId = readyStep.stepId,
                    generation = run.planVersion,
                    observationId = null,
                    toolId = readyStep.toolId,
                    description = readyStep.description,
                    arguments = resolvedArgs,
                    actionKind = actionKind,
                    targetPackage = resolvedArgs["target_package"],
                    targetDescription = resolvedArgs["target_app"] ?: resolvedArgs["contact"] ?: resolvedArgs["target"],
                    isFinalCommit = actionKind.isFinalCommit,
                    requiresObservation = readyStep.toolId == "ui_automation",
                    riskLevel = readyStep.riskLevel,
                    expectedOutcomeSummary = readyStep.expectedResult,
                    expectedPackageAfter = resolvedArgs["expected_package_after"],
                    expectedTextAfter = resolvedArgs["expected_text_after"],
                    requiresUserConfirmation = readyStep.requiresApproval,
                    approvedFingerprint = if (hasValidFingerprintApproval) approvedFingerprint else null,
                    currentFingerprint = resolvedFingerprint
                )
            } else null

            val admittedTicket = if (controller != null && proposal != null) {
                val ticket = controller.admitAndObserve(
                    taskId = runId,
                    objective = run.goal,
                    proposal = proposal,
                    maxIterations = run.budgetLimits.maxIterations,
                    maxDurationMs = run.budgetLimits.maxDurationMs
                )
                if (!ticket.decision.isAllowed) {
                    recordEvent(
                        runId,
                        "ADMISSION_${ticket.decision.verdict.name}",
                        "${readyStep.toolId}: ${ticket.decision.reason}",
                        ticket.decision.ruleId
                    )
                    when (ticket.decision.verdict) {
                        com.example.agent.control.AdmissionVerdict.REQUIRE_CONFIRMATION -> {
                            agentRepository.upsertStep(
                                startedStep.copy(
                                    status = AgentStepStatus.WAITING_FOR_APPROVAL,
                                    approvalStatus = AgentApprovalStatus.PENDING,
                                    errorDetail = ticket.decision.reason
                                )
                            )
                            return transitionRun(run, AgentTaskState.WAITING_FOR_APPROVAL, stopReason = ticket.decision.reason)
                        }
                        com.example.agent.control.AdmissionVerdict.BLOCKED_BY_CAPABILITY -> {
                            val capState = ticket.decision.metadata["capability_state"].orEmpty()
                            val verStatus = if (capState == "UNSUPPORTED") {
                                AgentVerificationStatus.UNSUPPORTED
                            } else {
                                AgentVerificationStatus.WAITING_FOR_PERMISSION
                            }
                            agentRepository.upsertStep(
                                startedStep.copy(
                                    status = AgentStepStatus.FAILED,
                                    errorCategory = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                                    errorDetail = SecretRedactor.redact(ticket.decision.reason),
                                    verificationStatus = verStatus,
                                    finishedAt = clockFn()
                                )
                            )
                            return finalizeAndVerify(run.copy(budgetUsage = usage), agentRepository.getSteps(runId))
                        }
                        com.example.agent.control.AdmissionVerdict.REOBSERVE -> {
                            // Fresh observation required; do not dispatch against stale screen state.
                            agentRepository.upsertStep(
                                startedStep.copy(
                                    status = AgentStepStatus.FAILED,
                                    errorCategory = AgentErrorCategory.UNEXPECTED_RESULT,
                                    errorDetail = SecretRedactor.redact(ticket.decision.reason),
                                    verificationStatus = AgentVerificationStatus.UNVERIFIED,
                                    finishedAt = clockFn()
                                )
                            )
                            return finalizeAndVerify(run.copy(budgetUsage = usage), agentRepository.getSteps(runId))
                        }
                        else -> {
                            agentRepository.upsertStep(
                                startedStep.copy(
                                    status = AgentStepStatus.FAILED,
                                    errorCategory = AgentErrorCategory.UNEXPECTED_RESULT,
                                    errorDetail = SecretRedactor.redact(ticket.decision.reason),
                                    verificationStatus = AgentVerificationStatus.FAILED,
                                    finishedAt = clockFn()
                                )
                            )
                            return finalizeAndVerify(run.copy(budgetUsage = usage), agentRepository.getSteps(runId))
                        }
                    }
                }
                ticket
            } else null

            val result = try {
                toolExecutionEngine.execute(
                    ToolExecutionRequest(
                        toolId = readyStep.toolId,
                        parameters = resolvedArgs,
                        requestedByConversationId = run.sourceConversationId,
                        userConfirmed = hasValidFingerprintApproval,
                        context = ToolExecutionContext(
                            conversationId = run.sourceConversationId,
                            taskId = runId,
                            stepIndex = readyStep.orderIndex,
                            source = "AGENT_ORCHESTRATOR",
                            userConfirmed = hasValidFingerprintApproval,
                            privacyRedactLogs = privacyRedactLogs,
                            approvedActionFingerprint = approvedFingerprint
                        )
                    )
                )
            } catch (ce: CancellationException) {
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.CANCELLED,
                        errorCategory = AgentErrorCategory.USER_CANCELLED,
                        errorDetail = "Cancelled during execution.",
                        finishedAt = clockFn()
                    )
                )
                finishAsCancelled(run, agentRepository.getSteps(runId))
                throw ce
            }

            val cpVerification = if (controller != null && admittedTicket != null) {
                val dispatch = com.example.agent.control.NovaToolEngineMotor.resultToDispatch(
                    proposal = admittedTicket.proposal,
                    observation = admittedTicket.preObservation,
                    result = result,
                    nowMs = clockFn()
                )
                controller.settleAndVerify(
                    ticket = admittedTicket,
                    dispatch = dispatch,
                    settleDelayMs = if (admittedTicket.proposal.requiresObservation) 150L else 0L
                ) to dispatch
            } else null

            val outcomeEval = decisionEngine?.evaluateStepOutcome(
                run = run,
                executedStep = startedStep,
                result = result,
                allSteps = steps,
                limits = run.budgetLimits,
                usage = usage
            )
            if (outcomeEval != null) {
                recordEvent(
                    runId,
                    "STEP_EVALUATION",
                    "${readyStep.toolId}: ${outcomeEval.decision.label}",
                    outcomeEval.rationale
                )
            }

            when (result) {
                is ToolExecutionResult.Succeeded -> {
                    val safeSummary = SecretRedactor.redact(result.summary)
                    val safeEvidence = result.output
                        .filterKeys { !it.startsWith("_") }
                        .mapValues { SecretRedactor.redact(it.value) }
                        .toMutableMap()
                    if (cpVerification != null) {
                        val (ver, disp) = cpVerification
                        ver.preObservationId?.let { safeEvidence["cp_observation_pre"] = it }
                        ver.postObservationId?.let { safeEvidence["cp_observation_post"] = it }
                        safeEvidence["cp_dispatch_state"] = disp.dispatchState.name
                        safeEvidence["cp_verification_state"] = ver.state.name
                        safeEvidence["cp_backend"] = disp.backend.name
                        safeEvidence["cp_action_kind"] = admittedTicket!!.proposal.actionKind.name
                    }
                    val stepVerification = classifyStepVerificationStatus(readyStep.toolId, result)
                    agentRepository.upsertStep(
                        startedStep.copy(
                            status = AgentStepStatus.COMPLETED,
                            resultSummary = safeSummary,
                            resultEvidence = safeEvidence,
                            errorCategory = null,
                            errorDetail = null,
                            verificationStatus = stepVerification,
                            finishedAt = clockFn()
                        )
                    )
                    recordEvent(runId, "STEP_COMPLETED", "${readyStep.toolId} (${stepVerification.label})", safeSummary)
                }

                is ToolExecutionResult.NeedsConfirmation -> {
                    agentRepository.upsertStep(
                        startedStep.copy(
                            status = AgentStepStatus.WAITING_FOR_APPROVAL,
                            approvalStatus = AgentApprovalStatus.PENDING,
                            errorDetail = result.reason
                        )
                    )
                    recordEvent(runId, "APPROVAL_REQUIRED", result.reason, readyStep.toolId)
                    runCatching {
                        notificationCoordinator?.notifyApprovalNeeded(
                            taskTitle = run.goal.take(60),
                            reason = result.reason,
                            agentRunId = runId
                        )
                    }
                    return transitionRun(run, AgentTaskState.WAITING_FOR_APPROVAL, stopReason = result.reason)
                }

                else -> {
                    val classified = AgentErrorClassifier.classifyToolResult(result, attempt = readyStep.retryCount)
                    val loopBlocked = outcomeEval?.loopRiskDetected == true ||
                        outcomeEval?.decision == com.example.domain.model.StepEvaluationDecision.STOP_UNSUPPORTED
                    val canRetry = !loopBlocked &&
                        classified.retryable &&
                        AgentBudgetManager.canRetryStep(readyStep.retryCount, readyStep.maxRetries, run.budgetLimits)

                    if (canRetry) {
                        val nextRetry = readyStep.retryCount + 1
                        agentRepository.upsertStep(
                            startedStep.copy(
                                status = AgentStepStatus.RETRYING,
                                retryCount = nextRetry,
                                errorCategory = classified.category,
                                errorDetail = SecretRedactor.redact(classified.message)
                            )
                        )
                        recordEvent(
                            runId,
                            "STEP_RETRY",
                            "Retrying ${readyStep.toolId} ($nextRetry/${readyStep.maxRetries}) after ${classified.category.label}",
                            classified.message
                        )
                        onAuditLog(
                            "Agent Retry",
                            "Retrying ${readyStep.toolId} ($nextRetry/${readyStep.maxRetries})",
                            runId,
                            false,
                            classified.message
                        )
                        run = transitionRun(run, AgentTaskState.RETRYING) ?: return agentRepository.getRun(runId)
                        if (classified.recommendedBackoffMs > 0L) {
                            backoffDelayFn(classified.recommendedBackoffMs)
                        }
                        continue
                    }

                    // Mark step FAILED honestly with truthful verification status before attempting replan.
                    val failVerification = when (result) {
                        is ToolExecutionResult.MissingPermission -> AgentVerificationStatus.WAITING_FOR_PERMISSION
                        is ToolExecutionResult.NotImplemented -> AgentVerificationStatus.UNSUPPORTED
                        is ToolExecutionResult.Cancelled -> AgentVerificationStatus.CANCELLED
                        is ToolExecutionResult.Failed -> when (result.errorType) {
                            com.example.domain.model.ToolErrorType.PERMISSION_DENIED ->
                                AgentVerificationStatus.WAITING_FOR_PERMISSION
                            com.example.domain.model.ToolErrorType.UNSUPPORTED_OPERATION ->
                                AgentVerificationStatus.UNSUPPORTED
                            com.example.domain.model.ToolErrorType.CANCELLED ->
                                AgentVerificationStatus.CANCELLED
                            else -> AgentVerificationStatus.FAILED
                        }
                        else -> AgentVerificationStatus.FAILED
                    }
                    val failedStep = startedStep.copy(
                        status = AgentStepStatus.FAILED,
                        errorCategory = classified.category,
                        errorDetail = SecretRedactor.redact(
                            outcomeEval?.rationale?.takeIf { loopBlocked } ?: classified.message
                        ),
                        verificationStatus = failVerification,
                        finishedAt = clockFn()
                    )
                    agentRepository.upsertStep(failedStep)
                    recordEvent(runId, "STEP_FAILED", "${readyStep.toolId} failed (${failVerification.label})", classified.message)

                    val canReplan = !loopBlocked &&
                        classified.shouldReplan &&
                        AgentBudgetManager.canReplan(usage.replansUsed, run.budgetLimits) &&
                        AgentBudgetManager.checkBeforeAiRequest(run.budgetLimits, usage) is BudgetCheckResult.WithinLimits

                    if (canReplan) {
                        run = transitionRun(run, AgentTaskState.REPLANNING) ?: return agentRepository.getRun(runId)
                        val updatedSteps = agentRepository.getSteps(runId)
                        val workingCtx = workingContextProvider(updatedSteps)
                        val outcome = replanner.replan(
                            runId = runId,
                            goal = run.goal,
                            currentPlanVersion = run.planVersion,
                            existingSteps = updatedSteps,
                            failedStep = failedStep,
                            error = classified,
                            workingContext = workingCtx,
                            config = config,
                            apiKey = apiKey,
                            limits = run.budgetLimits
                        )
                        usage = usage.copy(
                            replansUsed = usage.replansUsed + 1,
                            aiRequestsUsed = usage.aiRequestsUsed + 1,
                            tokensUsed = usage.tokensUsed + (
                                (outcome as? AgentReplanOutcome.Revised)?.usage?.resolvedTotal() ?: 0
                                )
                        )
                        if (outcome is AgentReplanOutcome.Revised) {
                            agentRepository.replaceSteps(runId, outcome.plan.steps)
                            val updatedRun = run.copy(
                                planVersion = outcome.plan.version,
                                planRationale = outcome.plan.rationale,
                                completionCriteria = outcome.plan.completionCriteria,
                                budgetUsage = usage,
                                updatedAt = clockFn()
                            )
                            run = transitionRun(updatedRun, AgentTaskState.PLAN_READY) ?: return agentRepository.getRun(runId)
                            recordEvent(runId, "REPLAN_APPLIED", outcome.changeSummary, outcome.plan.replanReason)
                            onAuditLog("Agent Replanned", outcome.changeSummary, runId, false, null)
                            continue
                        } else if (outcome is AgentReplanOutcome.CannotReplan) {
                            recordEvent(runId, "REPLAN_STOPPED", outcome.reason)
                            run = run.copy(budgetUsage = usage)
                            agentRepository.upsertRun(run)
                        }
                    }

                    // If no retry or replan succeeded, verify honestly with whatever evidence exists.
                    return finalizeAndVerify(run.copy(budgetUsage = usage), agentRepository.getSteps(runId))
                }
            }
        }
    }

    private suspend fun finalizeAndVerify(run: AgentRun, steps: List<AgentPlanStep>): AgentRun {
        val verifying = transitionRun(run, AgentTaskState.VERIFYING) ?: run
        val verification = AgentResultVerifier.verify(verifying, steps)
        val hasNonTerminalSteps = steps.any { !it.status.isTerminal }
        val terminalState = when (verification.status) {
            AgentVerificationStatus.VERIFIED_SUCCESS ->
                if (hasNonTerminalSteps) AgentTaskState.PARTIALLY_COMPLETED else AgentTaskState.COMPLETED
            AgentVerificationStatus.WAITING_FOR_USER_INTERACTION -> AgentTaskState.WAITING_FOR_USER_INTERACTION
            AgentVerificationStatus.COMPLETED_UNVERIFIED -> AgentTaskState.PARTIALLY_COMPLETED
            AgentVerificationStatus.PARTIAL -> AgentTaskState.PARTIALLY_COMPLETED
            AgentVerificationStatus.FAILED,
            AgentVerificationStatus.UNSUPPORTED -> AgentTaskState.FAILED
            AgentVerificationStatus.WAITING_FOR_APPROVAL -> AgentTaskState.WAITING_FOR_APPROVAL
            AgentVerificationStatus.WAITING_FOR_PERMISSION -> AgentTaskState.PAUSED
            AgentVerificationStatus.CANCELLED -> AgentTaskState.CANCELLED
            AgentVerificationStatus.UNVERIFIABLE,
            AgentVerificationStatus.UNVERIFIED -> AgentTaskState.PARTIALLY_COMPLETED
        }
        val report = AgentResultVerifier.buildFinalReport(verifying, steps, verification, terminalState)
        val synthesized = AgentResponseSynthesizer.synthesize(verifying, steps, verification, terminalState)
        val finished = verifying.copy(
            state = terminalState,
            verificationStatus = verification.status,
            finalReportSummary = synthesized,
            stopReason = if (terminalState == AgentTaskState.COMPLETED) null else verification.summary,
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(finished)
        runCatching { notificationCoordinator?.cancelApprovalNotification(run.id) }
        recordEvent(run.id, "VERIFIED_${terminalState.name}", report.headline, report.toDisplayText())
        onAuditLog(
            "Agent ${terminalState.label}",
            report.headline,
            run.id,
            terminalState == AgentTaskState.FAILED,
            if (terminalState == AgentTaskState.FAILED) verification.summary else null
        )
        runCatching { onRunVerifiedForMemory?.invoke(finished, steps, verification) }
        return finished
    }

    private suspend fun finishAsCancelled(run: AgentRun, steps: List<AgentPlanStep>): AgentRun {
        val verification = AgentResultVerifier.verify(run, steps)
        val report = AgentResultVerifier.buildFinalReport(run, steps, verification, AgentTaskState.CANCELLED)
        val synthesized = AgentResponseSynthesizer.synthesize(run, steps, verification, AgentTaskState.CANCELLED)
        val cancelled = run.copy(
            state = AgentTaskState.CANCELLED,
            verificationStatus = verification.status,
            finalReportSummary = synthesized,
            stopReason = "Cancelled by user.",
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(cancelled)
        runCatching { notificationCoordinator?.cancelApprovalNotification(run.id) }
        recordEvent(run.id, "CANCELLED", "Agent run cancelled by user.", report.toDisplayText())
        onAuditLog("Agent Cancelled", "Cancelled run for goal: ${run.goal.take(60)}", run.id, false, null)
        return cancelled
    }

    private suspend fun transitionRun(
        run: AgentRun,
        target: AgentTaskState,
        stopReason: String? = run.stopReason
    ): AgentRun? {
        val check = AgentStateManager.validateTransition(run.state, target)
        if (check is AgentTransitionResult.Rejected) {
            recordEvent(run.id, "INVALID_TRANSITION", check.reason)
            return null
        }
        val updated = run.copy(
            state = target,
            stopReason = stopReason,
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(updated)
        return updated
    }

    private suspend fun recordEvent(
        runId: String,
        eventType: String,
        message: String,
        detail: String? = null
    ) {
        agentRepository.appendEvent(
            AgentEventRecord(
                id = UUID.randomUUID().toString(),
                runId = runId,
                eventType = eventType,
                message = SecretRedactor.redact(message),
                detail = detail?.let { SecretRedactor.redact(it) },
                timestamp = clockFn()
            )
        )
    }

    companion object {
        const val APPROVED_FINGERPRINT_KEY = "_approved_fingerprint"

        private val INTENT_HANDOFF_TOOL_IDS = setOf(
            "device_actions",
            "app_control",
            "browser_control",
            "system_settings",
            "media_control",
            "ui_automation"
        )

        internal fun resolveArgumentTemplates(
            rawArgs: Map<String, String>,
            completedSteps: List<AgentPlanStep>
        ): Map<String, String> {
            if (completedSteps.isEmpty() || rawArgs.values.none { it.contains("{{") }) {
                return rawArgs
            }
            val ordered = completedSteps.sortedBy { it.orderIndex }
            val combinedEvidence = linkedMapOf<String, String>()
            ordered.forEach { step ->
                step.resultEvidence.forEach { (k, v) ->
                    if (v.isNotBlank()) combinedEvidence[k.lowercase()] = v
                }
            }
            val prevSummary = ordered.mapNotNull { step ->
                val formatted = buildReadableStepOutput(step)
                formatted.takeIf { it.isNotBlank() }
            }.joinToString("\n")

            val placeholderRegex = Regex("""\{\{\s*([a-zA-Z0-9_]+)\s*\}\}""")
            return rawArgs.mapValues { (_, rawValue) ->
                if (!rawValue.contains("{{")) {
                    rawValue
                } else {
                    placeholderRegex.replace(rawValue) { match ->
                        val token = match.groupValues[1].lowercase()
                        when {
                            token == "prev_results" || token == "previous_results" -> prevSummary
                            token.startsWith("step_") -> {
                                val index = token.removePrefix("step_").toIntOrNull()
                                val target = index?.let { idx -> ordered.getOrNull(idx - 1) }
                                target?.let { buildReadableStepOutput(it) }.orEmpty()
                            }
                            token == "battery" -> combinedEvidence["battery"]
                                ?: combinedEvidence["battery_percent"]?.let { "$it%" }
                                ?: ""
                            token == "storage" -> combinedEvidence["storage"]
                                ?: combinedEvidence["storage_summary"]
                                ?: ""
                            token == "memory" || token == "ram" -> combinedEvidence["memory"]
                                ?: combinedEvidence["memory_summary"]
                                ?: ""
                            token == "network" -> combinedEvidence["network"]
                                ?: combinedEvidence["network_summary"]
                                ?: ""
                            token == "device" -> combinedEvidence["device"] ?: ""
                            else -> combinedEvidence[token] ?: match.value
                        }
                    }.trim()
                }
            }
        }

        private fun buildReadableStepOutput(step: AgentPlanStep): String {
            val ev = step.resultEvidence
            if (step.toolId == "device_info") {
                return buildList {
                    ev["device"]?.let { add("Device: $it${ev["android"]?.let { a -> " ($a)" }.orEmpty()}") }
                    (ev["battery"] ?: ev["battery_percent"]?.let { "$it%" })?.let { add("Battery: $it") }
                    (ev["storage"] ?: ev["storage_summary"])?.let { add("Storage: $it") }
                    (ev["memory"] ?: ev["memory_summary"])?.let { add("RAM: $it") }
                    (ev["network"] ?: ev["network_summary"])?.let { add("Network: $it") }
                }.joinToString("\n").ifBlank { step.resultSummary.orEmpty() }
            }
            return step.resultSummary?.takeIf { it.isNotBlank() }
                ?: ev.filterKeys { !it.startsWith("_") && it != "execution_source" }
                    .entries
                    .take(8)
                    .joinToString("\n") { "${it.key}: ${it.value}" }
        }

        internal fun classifyStepVerificationStatus(
            toolId: String,
            result: ToolExecutionResult.Succeeded
        ): AgentVerificationStatus {
            val requiresInteraction =
                result.output[com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY]?.lowercase()
            val verifiedFlag = result.output["verified"]?.lowercase()

            if (toolId == com.example.automation.CrossAppWorkflowTool.TOOL_ID) {
                val stageCode = result.output["workflow_stage_code"]?.uppercase().orEmpty()
                if (stageCode in setOf("CONTENT_SAVED", "MESSAGE_SENT", "FINAL_VERIFIED") && verifiedFlag == "true") {
                    return AgentVerificationStatus.VERIFIED_SUCCESS
                }
                if (requiresInteraction == "true") {
                    return AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
                }
                return AgentVerificationStatus.COMPLETED_UNVERIFIED
            }

            if (requiresInteraction == "true") {
                return AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
            }
            val messageSentFlag = result.output[com.example.domain.model.ExecutionMethod.MESSAGE_SENT_KEY]?.lowercase()
            if (messageSentFlag == "false") {
                return AgentVerificationStatus.COMPLETED_UNVERIFIED
            }
            if (verifiedFlag == "true") return AgentVerificationStatus.VERIFIED_SUCCESS
            if (verifiedFlag == "false") return AgentVerificationStatus.COMPLETED_UNVERIFIED
            if (toolId in INTENT_HANDOFF_TOOL_IDS) return AgentVerificationStatus.COMPLETED_UNVERIFIED
            if (toolId == "file_management") {
                val action = result.output["action"]?.lowercase().orEmpty()
                if (action in setOf("create_text", "write_text", "export", "copy", "rename", "delete")) {
                    return AgentVerificationStatus.COMPLETED_UNVERIFIED
                }
            }
            return AgentVerificationStatus.VERIFIED_SUCCESS
        }
    }
}
