package com.example.agent

import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage

sealed interface BudgetCheckResult {
    data object WithinLimits : BudgetCheckResult
    data class Exhausted(val reason: String, val limitName: String) : BudgetCheckResult
}

/**
 * Enforces strict bounded autonomy limits to guarantee termination and cost/token safety.
 */
object AgentBudgetManager {

    fun checkBeforeIteration(
        limits: AgentBudgetLimits,
        usage: AgentBudgetUsage,
        nextStepCount: Int? = null
    ): BudgetCheckResult {
        if (nextStepCount != null && nextStepCount > limits.maxPlanSteps) {
            return BudgetCheckResult.Exhausted(
                reason = "Plan requires $nextStepCount steps, exceeding limit of ${limits.maxPlanSteps}.",
                limitName = "maxPlanSteps"
            )
        }
        if (usage.iterationsUsed >= limits.maxIterations) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum execution iterations (${limits.maxIterations}).",
                limitName = "maxIterations"
            )
        }
        if (usage.elapsedMs >= limits.maxDurationMs) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum task duration (${limits.maxDurationMs / 1000}s).",
                limitName = "maxDurationMs"
            )
        }
        if (usage.aiRequestsUsed >= limits.maxAiRequests) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum AI requests (${limits.maxAiRequests}).",
                limitName = "maxAiRequests"
            )
        }
        if (usage.tokensUsed >= limits.maxTotalTokens) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum token budget (${limits.maxTotalTokens} tokens).",
                limitName = "maxTotalTokens"
            )
        }
        if (usage.estimatedCostUsd >= limits.maxEstimatedCostUsd) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum estimated usage cost ($${String.format("%.2f", limits.maxEstimatedCostUsd)}).",
                limitName = "maxEstimatedCostUsd"
            )
        }
        return BudgetCheckResult.WithinLimits
    }

    fun canRetryStep(retryCount: Int, maxRetriesForStep: Int, limits: AgentBudgetLimits): Boolean {
        val effectiveCap = minOf(maxRetriesForStep, limits.maxRetriesPerStep)
        return retryCount < effectiveCap
    }

    fun canReplan(replansUsed: Int, limits: AgentBudgetLimits): Boolean =
        replansUsed < limits.maxReplans

    fun checkBeforeAiRequest(limits: AgentBudgetLimits, usage: AgentBudgetUsage): BudgetCheckResult {
        if (usage.aiRequestsUsed >= limits.maxAiRequests) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum AI requests (${limits.maxAiRequests}).",
                limitName = "maxAiRequests"
            )
        }
        if (usage.tokensUsed >= limits.maxTotalTokens) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum token budget (${limits.maxTotalTokens} tokens).",
                limitName = "maxTotalTokens"
            )
        }
        if (usage.estimatedCostUsd >= limits.maxEstimatedCostUsd) {
            return BudgetCheckResult.Exhausted(
                reason = "Reached maximum estimated usage cost ($${String.format("%.2f", limits.maxEstimatedCostUsd)}).",
                limitName = "maxEstimatedCostUsd"
            )
        }
        return BudgetCheckResult.WithinLimits
    }
}
