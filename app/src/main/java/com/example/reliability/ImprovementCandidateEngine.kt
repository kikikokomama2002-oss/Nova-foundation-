package com.example.reliability

import com.example.domain.model.AgentPerformanceTelemetry
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementCategory
import com.example.domain.model.ImprovementStatus
import com.example.domain.repository.ReliabilityRepository

/**
 * Generates concrete, bounded improvement proposals from telemetry without ever auto-applying
 * unsafe or unconfirmed changes.
 */
class ImprovementCandidateEngine(
    private val reliabilityRepository: ReliabilityRepository
) {
    suspend fun evaluateAndPropose(
        telemetry: AgentPerformanceTelemetry,
        currentScore: Int
    ): List<ImprovementCandidate> {
        val existing = reliabilityRepository.getImprovementCandidatesSnapshot()
        val existingByKey = existing.associateBy { it.targetKey }
        val now = System.currentTimeMillis()
        val proposals = mutableListOf<ImprovementCandidate>()

        if (telemetry.averageToolLatencyMs > 1200L || telemetry.retryRate >= 0.25f) {
            val key = "tool_timeout_multiplier"
            val current = existingByKey[key]
            if (current == null || current.status == ImprovementStatus.ROLLED_BACK) {
                proposals.add(
                    ImprovementCandidate(
                        id = "cand_$key",
                        title = "Increase tool timeout buffer (1.25x)",
                        rationale = "Measured tool latency (${telemetry.averageToolLatencyMs}ms) or retry rate (${(telemetry.retryRate * 100).toInt()}%) suggests transient delays.",
                        category = ImprovementCategory.TOOL_TIMEOUT_BUFFER,
                        targetKey = key,
                        proposedValue = "1.25",
                        expectedBenefit = "Reduces premature transient timeout failures on slower devices.",
                        baselineScore = currentScore,
                        requiresUserConfirmation = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }

        if (telemetry.degradedToolIds.isNotEmpty()) {
            val key = "tool_health_deprioritize_streak"
            val current = existingByKey[key]
            if (current == null || current.status == ImprovementStatus.ROLLED_BACK) {
                proposals.add(
                    ImprovementCandidate(
                        id = "cand_$key",
                        title = "Faster fallback on degraded tools",
                        rationale = "Tools (${telemetry.degradedToolIds.joinToString(", ")}) recorded repeated failures.",
                        category = ImprovementCategory.TOOL_HEALTH_THRESHOLD,
                        targetKey = key,
                        proposedValue = "2",
                        expectedBenefit = "Switches to fallback strategies after 2 consecutive failures instead of 3.",
                        baselineScore = currentScore,
                        requiresUserConfirmation = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }

        if (telemetry.replanRate >= 0.35f) {
            val key = "agent_strategy_bias"
            val current = existingByKey[key]
            if (current == null || current.status == ImprovementStatus.ROLLED_BACK) {
                proposals.add(
                    ImprovementCandidate(
                        id = "cand_$key",
                        title = "Prefer offline deterministic tool planning",
                        rationale = "High replanning rate (${(telemetry.replanRate * 100).toInt()}%) observed across recent multi-step runs.",
                        category = ImprovementCategory.STRATEGY_PREFERENCE,
                        targetKey = key,
                        proposedValue = "offline_first",
                        expectedBenefit = "Improves determinism and lowers AI token & replan overhead.",
                        baselineScore = currentScore,
                        requiresUserConfirmation = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }

        proposals.forEach { reliabilityRepository.upsertCandidate(it) }
        return reliabilityRepository.getImprovementCandidatesSnapshot()
    }
}
