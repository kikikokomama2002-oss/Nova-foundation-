package com.example.domain.model

enum class ToolCompatibilityStatus(val label: String) {
    READY("Ready"),
    REQUIRES_PERMISSION("Needs Permission"),
    REQUIRES_CONFIRMATION("Approval Gated"),
    REQUIRES_SYSTEM_SUPPORT("System Check"),
    RESTRICTED_BY_POLICY("Compliant Alt"),
    UNAVAILABLE("Unavailable")
}

data class ToolCapabilityMetadata(
    val toolId: String,
    val capabilityTags: Set<String>,
    val preconditions: List<String> = emptyList(),
    val sideEffectsSummary: String,
    val outputSchemaSummary: String,
    val supportsDryRunOrInspection: Boolean = false,
    val fallbackToolIds: List<String> = emptyList(),
    val expectedLatencyMs: Long = 350L
)

data class ToolCompatibilityReport(
    val toolId: String,
    val status: ToolCompatibilityStatus,
    val isRunnableNow: Boolean,
    val missingPermissions: List<String> = emptyList(),
    val missingPreconditions: List<String> = emptyList(),
    val summary: String,
    val fallbackToolId: String? = null
)

data class ToolSelectionRecommendation(
    val toolId: String,
    val toolName: String,
    val rankScore: Int,
    val compatibility: ToolCompatibilityReport,
    val reliabilityScore: Int,
    val reason: String
)

enum class ToolOutcomeCategory(val label: String) {
    VERIFIED_SUCCESS("Verified Success"),
    UNVERIFIED_OR_HANDOFF("Unverified / Handoff"),
    REQUIRES_USER_INTERACTION("Requires User Interaction"),
    REQUIRES_CONFIRMATION("Awaiting Confirmation"),
    MISSING_PERMISSION("Missing Permission"),
    TRANSIENT_FAILURE("Transient Failure"),
    NON_RETRYABLE_ERROR("Non-Retryable Error"),
    UNSUPPORTED_OR_RESTRICTED("Unsupported / Restricted"),
    CANCELLED("Cancelled")
}

data class InterpretedToolOutcome(
    val toolId: String,
    val category: ToolOutcomeCategory,
    val shouldRetry: Boolean,
    val shouldTriggerFallback: Boolean,
    val suggestedNextStep: String? = null,
    val redactedSummary: String,
    val countsTowardHealthFailure: Boolean
)

data class ToolCompositionStep(
    val toolId: String,
    val arguments: Map<String, String> = emptyMap(),
    val stopOnFailure: Boolean = true
)

data class ToolCompositionStepResult(
    val stepIndex: Int,
    val toolId: String,
    val arguments: Map<String, String>,
    val result: ToolExecutionResult,
    val interpretedOutcome: InterpretedToolOutcome
)

data class ToolCompositionResult(
    val success: Boolean,
    val completedSteps: Int,
    val totalSteps: Int,
    val stepResults: List<ToolCompositionStepResult>,
    val haltedAtStepIndex: Int? = null,
    val haltedReason: String? = null,
    val summary: String
)

data class ToolHealthRecord(
    val toolId: String,
    val totalAttempts: Int = 0,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val timeoutCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastSuccessAt: Long? = null,
    val lastFailureAt: Long? = null,
    val lastFailureReason: String? = null,
    val averageLatencyMs: Long = 0L,
    val updatedAt: Long = 0L
) {
    /**
     * Non-destructive reliability score (20..100). Tools are never permanently blacklisted;
     * Laplace smoothing starts untested tools around 80 and recovers smoothly upon success.
     */
    val reliabilityScore: Int
        get() {
            if (totalAttempts <= 0) return 85
            val smoothed = ((successCount + 4.0) / (totalAttempts + 5.0)) * 100.0
            val streakPenalty = (consecutiveFailures.coerceAtMost(4)) * 7
            return (smoothed.toInt() - streakPenalty).coerceIn(20, 100)
        }

    val isTemporarilyDeprioritized: Boolean
        get() = consecutiveFailures >= 3
}
