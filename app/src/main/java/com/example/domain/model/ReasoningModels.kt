package com.example.domain.model

/**
 * Calibrated semantic confidence levels grounded strictly in local tool compatibility,
 * ambiguity analysis, permission availability, risk, and execution evidence.
 * Avoids misleading fabricated percentage precision.
 */
enum class DecisionConfidenceLevel(val label: String) {
    HIGH_CONFIDENCE("High Confidence"),
    REASONABLE_WITH_GAPS("Reasonable (Minor Gaps)"),
    AMBIGUOUS_NEEDS_CLARIFICATION("Needs Clarification"),
    UNSUPPORTED("Unsupported"),
    HIGH_RISK_REQUIRES_APPROVAL("Approval Required");

    companion object {
        fun fromStorageName(raw: String?): DecisionConfidenceLevel? =
            raw?.let { name -> entries.find { it.name == name } }
    }
}

enum class GoalComplexity(val label: String) {
    SIMPLE("Simple"),
    MODERATE("Moderate"),
    COMPLEX("Complex")
}

enum class AmbiguitySeverity {
    NONE,
    LOW_SAFE_DEFAULT,
    HIGH_CLARIFICATION_NEEDED
}

data class StructuredGoal(
    val rawGoal: String,
    val primaryObjective: String,
    val secondaryObjectives: List<String> = emptyList(),
    val constraints: List<String> = emptyList(),
    val userPreferences: List<String> = emptyList(),
    val deadlineHint: String? = null,
    val expectedOutcome: String = "",
    val complexity: GoalComplexity = GoalComplexity.SIMPLE,
    val requiredCapabilities: List<String> = emptyList(),
    val missingInformation: List<String> = emptyList(),
    val conflictingInstructions: List<String> = emptyList(),
    val ambiguitySeverity: AmbiguitySeverity = AmbiguitySeverity.NONE,
    val clarificationQuestion: String? = null,
    val estimatedRisk: ToolRiskLevel = ToolRiskLevel.LOW,
    val requiresApprovalLikely: Boolean = false,
    val supportsLocalFastPath: Boolean = false,
    val memoryConstraintsApplied: List<String> = emptyList()
)

data class StrategyCandidate(
    val id: String,
    val title: String,
    val approachSummary: String,
    val proposedToolIds: List<String>,
    val stepCountEstimate: Int,
    val requiresApproval: Boolean,
    val estimatedRisk: ToolRiskLevel,
    val usesAiPlanner: Boolean = false,
    val memoryLessonApplied: String? = null
)

data class StrategyEvaluation(
    val candidate: StrategyCandidate,
    val goalAlignmentScore: Int,
    val capabilityFitScore: Int,
    val safetyScore: Int,
    val reliabilityScore: Int,
    val efficiencyScore: Int,
    val memoryAlignmentScore: Int,
    val totalScore: Int,
    val eligible: Boolean,
    val rejectionReason: String? = null,
    val tradeoffNote: String = ""
)

data class DecisionAssessment(
    val structuredGoal: StructuredGoal,
    val selectedStrategy: StrategyEvaluation?,
    val evaluatedStrategies: List<StrategyEvaluation>,
    val confidenceLevel: DecisionConfidenceLevel,
    val confidenceRationale: String,
    val shouldPauseForClarification: Boolean,
    val skippedDeliberation: Boolean,
    val usedCachedReasoning: Boolean = false,
    val reasoningSummary: String
)

enum class StepEvaluationDecision(val label: String) {
    CONTINUE("Continue Execution"),
    RETRY_STEP("Retry Bounded Step"),
    REPLAN_WITH_ALTERNATIVE("Replan With Alternative"),
    PAUSE_FOR_APPROVAL("Pause for Approval"),
    PAUSE_FOR_CLARIFICATION("Pause for Clarification"),
    STOP_UNSUPPORTED("Stop (Unsupported)"),
    COMPLETE_EARLY("Goal Already Satisfied")
}

data class StepOutcomeEvaluation(
    val stepId: String,
    val decision: StepEvaluationDecision,
    val goalAlignmentMet: Boolean,
    val expectedVsActualMatch: Boolean,
    val missingOrAmbiguousInfo: String? = null,
    val loopRiskDetected: Boolean = false,
    val rationale: String,
    val confidenceLevel: DecisionConfidenceLevel
)

data class ReasoningContextSnapshot(
    val goalHash: String,
    val structuredGoal: StructuredGoal,
    val memoryNotes: List<String>,
    val failureWarnings: List<String>,
    val availableToolIds: List<String>,
    val missingPermissionIds: List<String>,
    val compactContext: String,
    val createdAtMs: Long
)
