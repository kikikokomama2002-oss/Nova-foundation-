package com.example.reliability

import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementCategory

sealed interface RegressionCheckResult {
    data object Approved : RegressionCheckResult
    data class Blocked(val reason: String) : RegressionCheckResult
}

/**
 * Safety & regression gate preventing unconfirmed, out-of-bounds, or regression-inducing
 * self-improvement adjustments from ever taking effect.
 */
class RegressionGuard {

    fun validateApplication(
        candidate: ImprovementCandidate,
        currentScore: Int,
        userConfirmed: Boolean
    ): RegressionCheckResult {
        if (candidate.requiresUserConfirmation && !userConfirmed) {
            return RegressionCheckResult.Blocked(
                "Explicit user confirmation is required before applying \"${candidate.title}\"."
            )
        }

        if (currentScore < MIN_SAFE_RELIABILITY_FLOOR) {
            return RegressionCheckResult.Blocked(
                "Reliability score ($currentScore) is below safe floor ($MIN_SAFE_RELIABILITY_FLOOR); resolve tool/run failures before applying tuning."
            )
        }

        if (candidate.baselineScore - currentScore > MAX_REGRESSION_DROP) {
            return RegressionCheckResult.Blocked(
                "Reliability regressed from baseline ${candidate.baselineScore} to $currentScore; candidate blocked."
            )
        }

        val boundError = validateParameterBounds(candidate)
        if (boundError != null) {
            return RegressionCheckResult.Blocked(boundError)
        }

        return RegressionCheckResult.Approved
    }

    private fun validateParameterBounds(candidate: ImprovementCandidate): String? {
        if (candidate.targetKey !in ALLOWED_KEYS) {
            return "Target parameter \"${candidate.targetKey}\" is outside bounded tuning allowlist."
        }
        return when (candidate.category) {
            ImprovementCategory.TOOL_TIMEOUT_BUFFER -> {
                val mult = candidate.proposedValue.toFloatOrNull()
                    ?: return "Timeout multiplier must be numeric."
                if (mult !in 1.0f..1.5f) {
                    "Timeout multiplier $mult exceeds bounded range [1.0, 1.5]."
                } else null
            }
            ImprovementCategory.TOOL_HEALTH_THRESHOLD -> {
                val streak = candidate.proposedValue.toIntOrNull()
                    ?: return "Failure streak threshold must be an integer."
                if (streak !in 2..5) {
                    "Health deprioritize streak $streak exceeds bounded range [2, 5]."
                } else null
            }
            ImprovementCategory.STRATEGY_PREFERENCE -> {
                if (candidate.proposedValue !in setOf("offline_first", "balanced", "verify_strict")) {
                    "Unsupported strategy value \"${candidate.proposedValue}\"."
                } else null
            }
            ImprovementCategory.MEMORY_MAINTENANCE -> {
                val days = candidate.proposedValue.toIntOrNull()
                    ?: return "Consolidation cadence must be an integer."
                if (days !in 3..30) {
                    "Consolidation cadence $days exceeds bounded range [3, 30] days."
                } else null
            }
        }
    }

    companion object {
        const val MIN_SAFE_RELIABILITY_FLOOR = 45
        const val MAX_REGRESSION_DROP = 15

        val ALLOWED_KEYS = setOf(
            "tool_timeout_multiplier",
            "tool_health_deprioritize_streak",
            "agent_strategy_bias",
            "memory_consolidation_cadence_days"
        )
    }
}
