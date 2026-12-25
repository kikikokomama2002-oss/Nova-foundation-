package com.example.reliability

import com.example.domain.model.AgentPerformanceTelemetry
import com.example.domain.model.ReliabilitySnapshot
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Computes an honest composite reliability snapshot from measured execution telemetry.
 */
class ReliabilityScorer {

    fun score(telemetry: AgentPerformanceTelemetry): ReliabilitySnapshot {
        val agentScore = (telemetry.agentSuccessRate * 100f).roundToInt().coerceIn(0, 100)
        val toolScore = telemetry.toolHealthAverage.coerceIn(0, 100)
        val schedScore = (telemetry.scheduleSuccessRate * 100f).roundToInt().coerceIn(0, 100)

        val retryPenalty = (telemetry.retryRate * 25f).roundToInt().coerceIn(0, 20)
        val replanPenalty = (telemetry.replanRate * 15f).roundToInt().coerceIn(0, 15)

        val rawComposite = if (telemetry.totalRuns == 0 && telemetry.totalToolAttempts == 0) {
            85
        } else {
            val weighted = (agentScore * 0.45f + toolScore * 0.35f + schedScore * 0.20f).roundToInt()
            (weighted - retryPenalty - replanPenalty).coerceIn(10, 100)
        }

        val summary = buildString {
            append("Reliability $rawComposite/100")
            append(" • Agent ${(telemetry.agentSuccessRate * 100).roundToInt()}%")
            append(" (${telemetry.totalRuns} runs)")
            append(" • Tools ${telemetry.toolHealthAverage}/100")
            if (telemetry.degradedToolIds.isNotEmpty()) {
                append(" • Degraded: ${telemetry.degradedToolIds.joinToString(", ")}")
            }
        }

        return ReliabilitySnapshot(
            id = UUID.randomUUID().toString(),
            overallScore = rawComposite,
            agentSuccessRate = telemetry.agentSuccessRate,
            retryRate = telemetry.retryRate,
            replanRate = telemetry.replanRate,
            toolHealthAverage = telemetry.toolHealthAverage,
            scheduleSuccessRate = telemetry.scheduleSuccessRate,
            totalRunsEvaluated = telemetry.totalRuns,
            totalToolAttempts = telemetry.totalToolAttempts,
            summary = summary
        )
    }
}
