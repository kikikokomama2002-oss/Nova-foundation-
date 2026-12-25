package com.example.reasoning

import com.example.domain.model.AmbiguitySeverity
import com.example.domain.model.DecisionConfidenceLevel
import com.example.domain.model.StrategyEvaluation
import com.example.domain.model.StructuredGoal
import com.example.domain.model.ToolRiskLevel

/**
 * Computes calibrated, honest confidence levels strictly from observable evidence.
 * Local safety/policy/validation checks always override optimistic AI confidence claims.
 */
object DecisionConfidenceEstimator {

    fun estimateInitialConfidence(
        goal: StructuredGoal,
        selectedStrategy: StrategyEvaluation?
    ): Pair<DecisionConfidenceLevel, String> {
        val hasHardUnsupported = goal.missingInformation.any {
            it.contains("permanently blocked", ignoreCase = true) ||
                it.contains("Prohibited", ignoreCase = true) ||
                it.contains("does not send", ignoreCase = true) ||
                it.contains("not registered", ignoreCase = true)
        }

        return when {
            hasHardUnsupported -> DecisionConfidenceLevel.UNSUPPORTED to
                "Goal requires an unsupported or Play-restricted capability: ${goal.missingInformation.first()}."

            goal.conflictingInstructions.isNotEmpty() ||
                goal.ambiguitySeverity == AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED ->
                DecisionConfidenceLevel.AMBIGUOUS_NEEDS_CLARIFICATION to
                    (goal.clarificationQuestion ?: "Goal contains conflicting or ambiguous requirements requiring clarification.")

            selectedStrategy == null || !selectedStrategy.eligible ->
                DecisionConfidenceLevel.UNSUPPORTED to
                    (selectedStrategy?.rejectionReason ?: "No eligible safe tool strategy satisfies this goal under current capabilities.")

            goal.requiresApprovalLikely ||
                goal.estimatedRisk == ToolRiskLevel.HIGH ||
                goal.estimatedRisk == ToolRiskLevel.CRITICAL ||
                selectedStrategy.candidate.requiresApproval ->
                DecisionConfidenceLevel.HIGH_RISK_REQUIRES_APPROVAL to
                    "Clear strategy selected (${selectedStrategy.candidate.title}), gated on explicit user approval before side-effect execution."

            goal.missingInformation.isNotEmpty() ->
                DecisionConfidenceLevel.REASONABLE_WITH_GAPS to
                    "Viable strategy selected (${selectedStrategy.candidate.title}), with gap(s): ${goal.missingInformation.joinToString("; ")}."

            selectedStrategy.capabilityFitScore >= 75 && selectedStrategy.goalAlignmentScore >= 75 ->
                DecisionConfidenceLevel.HIGH_CONFIDENCE to
                    "Clear objective matched to verified local tool capabilities via \"${selectedStrategy.candidate.title}\"."

            else ->
                DecisionConfidenceLevel.REASONABLE_WITH_GAPS to
                    "Selected strategy \"${selectedStrategy.candidate.title}\" is viable but depends on runtime tool results."
        }
    }
}
