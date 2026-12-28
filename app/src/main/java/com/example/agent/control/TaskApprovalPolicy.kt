package com.example.agent.control

import com.example.domain.model.ToolRiskLevel

/**
 * Outcome returned when evaluating a proposed action against a durable TaskApprovalPolicy.
 */
sealed interface ApprovalPolicyDecision {
    data class ApprovedByPolicy(val reason: String) : ApprovalPolicyDecision
    data class ApprovedByStepFingerprint(val fingerprint: String) : ApprovalPolicyDecision
    data class RequiresFreshConfirmation(val reason: String, val ruleId: String) : ApprovalPolicyDecision
}

/**
 * Durable, controller-owned task-scoped approval policy.
 * Allows ordinary permitted actions to execute without repeated per-step approval loops
 * while strictly requiring fresh exact-fingerprint confirmation for sensitive, destructive,
 * irreversible, or out-of-scope actions.
 */
data class TaskApprovalPolicy(
    val taskId: String,
    val approvedObjective: String,
    val approvedPlanVersion: Int = 1,
    val allowedActionKinds: Set<ActionKind> = DEFAULT_ORDINARY_KINDS,
    val allowedMaxRiskLevel: ToolRiskLevel = ToolRiskLevel.MODERATE,
    val approvedStepFingerprints: Map<String, String> = emptyMap(),
    val requiresFreshConsentKinds: Set<ActionKind> = ALWAYS_FRESH_CONSENT_KINDS,
    val invalidateOnScopeExpansion: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
    val expiresAtMs: Long? = createdAtMs + DEFAULT_TTL_MS,
    val cancelled: Boolean = false,
    val explicitUserConsent: Boolean = false
) {
    private val normalizedApprovedObjective: String = approvedObjective.trim().lowercase()

    fun isExpiredAt(nowMs: Long): Boolean = expiresAtMs != null && nowMs >= expiresAtMs

    fun withStepFingerprint(stepId: String, fingerprint: String): TaskApprovalPolicy =
        copy(approvedStepFingerprints = approvedStepFingerprints + (stepId to fingerprint))

    fun withCancelled(): TaskApprovalPolicy = copy(cancelled = true)

    /**
     * Checks whether this policy remains valid for a replanned objective/version/action set.
     * Any objective change or introduction of unapproved high-risk/sensitive kinds invalidates reuse.
     */
    fun isValidForPlan(
        objective: String,
        plannedActionKinds: Set<ActionKind>,
        maxRiskLevel: ToolRiskLevel,
        nowMs: Long
    ): Boolean {
        if (cancelled || isExpiredAt(nowMs)) return false
        if (objective.trim().lowercase() != normalizedApprovedObjective) return false
        if (invalidateOnScopeExpansion) {
            if (maxRiskLevel.ordinal > allowedMaxRiskLevel.ordinal) return false
            val unapprovedNewKinds = plannedActionKinds.filter {
                it !in allowedActionKinds && it !in requiresFreshConsentKinds
            }
            if (unapprovedNewKinds.isNotEmpty()) return false
        }
        return true
    }

    fun evaluate(
        proposal: ControlPlaneProposal,
        currentObjective: String,
        nowMs: Long
    ): ApprovalPolicyDecision {
        if (cancelled) {
            return ApprovalPolicyDecision.RequiresFreshConfirmation(
                reason = "Task approval policy was cancelled.",
                ruleId = "policy_cancelled"
            )
        }
        if (isExpiredAt(nowMs)) {
            return ApprovalPolicyDecision.RequiresFreshConfirmation(
                reason = "Task approval policy expired; fresh confirmation required.",
                ruleId = "policy_expired"
            )
        }
        if (currentObjective.trim().lowercase() != normalizedApprovedObjective) {
            return ApprovalPolicyDecision.RequiresFreshConfirmation(
                reason = "Task objective changed after approval; fresh confirmation required.",
                ruleId = "objective_changed"
            )
        }

        // Exact step fingerprint match satisfies fresh consent for this exact tool + args.
        val storedFp = approvedStepFingerprints[proposal.stepId]
        val currentFp = proposal.currentFingerprint
        val effectiveApprovedFp = proposal.approvedFingerprint ?: storedFp
        val fingerprintMatches = effectiveApprovedFp != null &&
            currentFp != null &&
            effectiveApprovedFp == currentFp

        if (fingerprintMatches) {
            return ApprovalPolicyDecision.ApprovedByStepFingerprint(effectiveApprovedFp)
        }

        // Sensitive, destructive, irreversible, or final-commit actions always need fresh exact consent.
        // Auto-created policies (explicitUserConsent == false) never satisfy final commits either.
        val sensitiveKind = proposal.actionKind in requiresFreshConsentKinds ||
            proposal.actionKind.isFinalCommit ||
            (proposal.actionKind.isFinalCommit && proposal.actionKind.isPotentiallyIrreversible)
        val highRisk = proposal.riskLevel == ToolRiskLevel.HIGH || proposal.riskLevel == ToolRiskLevel.CRITICAL
        if (sensitiveKind || highRisk) {
            return ApprovalPolicyDecision.RequiresFreshConfirmation(
                reason = "Sensitive/irreversible action \"${proposal.description}\" (${proposal.actionKind.name}, ${proposal.riskLevel.label}) requires explicit confirmation matching current parameters.",
                ruleId = "sensitive_requires_fresh_consent"
            )
        }

        // Ordinary actions within the approved scope & risk level proceed without re-prompting.
        val withinRisk = proposal.riskLevel.ordinal <= allowedMaxRiskLevel.ordinal
        val withinKinds = proposal.actionKind in allowedActionKinds
        if (withinRisk && withinKinds) {
            return ApprovalPolicyDecision.ApprovedByPolicy(
                reason = "Covered by durable task approval policy (v$approvedPlanVersion, ${proposal.actionKind.name})."
            )
        }

        return ApprovalPolicyDecision.RequiresFreshConfirmation(
            reason = "Action \"${proposal.description}\" (${proposal.actionKind.name}, ${proposal.riskLevel.label}) is outside the approved task policy scope.",
            ruleId = "outside_policy_scope"
        )
    }

    companion object {
        val DEFAULT_ORDINARY_KINDS: Set<ActionKind> = setOf(
            ActionKind.OBSERVE,
            ActionKind.SYSTEM_READ,
            ActionKind.FILE_READ,
            ActionKind.OPEN_APP,
            ActionKind.NAVIGATE,
            ActionKind.SEARCH,
            ActionKind.FOCUS_INPUT,
            ActionKind.INPUT_TEXT,
            ActionKind.SCROLL,
            ActionKind.DISMISS_DIALOG,
            ActionKind.COMPOSE_DRAFT,
            ActionKind.WAIT
        )

        val ALWAYS_FRESH_CONSENT_KINDS: Set<ActionKind> = setOf(
            ActionKind.SEND_COMMIT,
            ActionKind.SUBMIT_COMMIT,
            ActionKind.CALL_COMMIT,
            ActionKind.FILE_WRITE,
            ActionKind.SYSTEM_MUTATION
        )

        const val DEFAULT_TTL_MS: Long = 15 * 60_000L

        fun defaultForTask(
            taskId: String,
            objective: String,
            planVersion: Int,
            nowMs: Long = System.currentTimeMillis(),
            ttlMs: Long = DEFAULT_TTL_MS
        ): TaskApprovalPolicy = TaskApprovalPolicy(
            taskId = taskId,
            approvedObjective = objective,
            approvedPlanVersion = planVersion,
            allowedActionKinds = DEFAULT_ORDINARY_KINDS,
            allowedMaxRiskLevel = ToolRiskLevel.MODERATE,
            requiresFreshConsentKinds = ALWAYS_FRESH_CONSENT_KINDS,
            invalidateOnScopeExpansion = true,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs.coerceAtLeast(1_000L),
            explicitUserConsent = false
        )
    }
}
