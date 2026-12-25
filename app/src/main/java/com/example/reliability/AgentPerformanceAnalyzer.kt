package com.example.reliability

import com.example.domain.model.AgentPerformanceTelemetry
import com.example.domain.model.AgentTaskState
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.domain.repository.ToolHealthRepository
import kotlinx.coroutines.flow.first

/**
 * Aggregates real on-device execution telemetry across Agent runs, Tool health records,
 * and Scheduled background executions.
 */
class AgentPerformanceAnalyzer(
    private val agentRepository: AgentRepository,
    private val toolHealthRepository: ToolHealthRepository,
    private val scheduledTaskRepository: ScheduledTaskRepository
) {
    suspend fun analyze(): AgentPerformanceTelemetry {
        val runs = runCatching { agentRepository.observeRuns().first() }.getOrDefault(emptyList())
        val terminalRuns = runs.filter {
            it.state == AgentTaskState.COMPLETED ||
                it.state == AgentTaskState.PARTIALLY_COMPLETED ||
                it.state == AgentTaskState.FAILED
        }
        val completed = terminalRuns.count { it.state == AgentTaskState.COMPLETED }
        val partial = terminalRuns.count { it.state == AgentTaskState.PARTIALLY_COMPLETED }
        val failed = terminalRuns.count { it.state == AgentTaskState.FAILED }

        val successRate = if (terminalRuns.isEmpty()) 1.0f else {
            (completed + partial * 0.5f) / terminalRuns.size.toFloat()
        }

        val totalReplans = terminalRuns.sumOf { it.budgetUsage.replansUsed }
        val replanRate = if (terminalRuns.isEmpty()) 0f else totalReplans.toFloat() / terminalRuns.size.toFloat()

        var stepRetries = 0
        var totalSteps = 0
        for (run in terminalRuns.take(25)) {
            val steps = runCatching { agentRepository.getSteps(run.id) }.getOrDefault(emptyList())
            totalSteps += steps.size
            stepRetries += steps.sumOf { it.retryCount }
        }
        val retryRate = if (totalSteps == 0) 0f else stepRetries.toFloat() / totalSteps.toFloat()

        val healthRecords = runCatching { toolHealthRepository.getAllHealth() }.getOrDefault(emptyList())
        val toolHealthAverage = if (healthRecords.isEmpty()) 85 else {
            healthRecords.map { it.reliabilityScore }.average().toInt().coerceIn(0, 100)
        }
        val totalAttempts = healthRecords.sumOf { it.totalAttempts }
        val avgLatency = if (healthRecords.isEmpty()) 0L else {
            val withLatency = healthRecords.filter { it.averageLatencyMs > 0L }
            if (withLatency.isEmpty()) 0L else withLatency.map { it.averageLatencyMs }.average().toLong()
        }
        val degradedTools = healthRecords
            .filter { it.isTemporarilyDeprioritized || it.reliabilityScore < 65 }
            .map { it.toolId }

        val scheduleExecs = runCatching { scheduledTaskRepository.getRecentExecutionsSnapshot(40) }
            .getOrDefault(emptyList())
        val finishedScheduleExecs = scheduleExecs.filter {
            it.status == ScheduledExecutionStatus.SUCCEEDED || it.status == ScheduledExecutionStatus.FAILED
        }
        val schedSuccessRate = if (finishedScheduleExecs.isEmpty()) 1.0f else {
            finishedScheduleExecs.count { it.status == ScheduledExecutionStatus.SUCCEEDED }.toFloat() /
                finishedScheduleExecs.size.toFloat()
        }

        return AgentPerformanceTelemetry(
            totalRuns = terminalRuns.size,
            completedRuns = completed,
            failedRuns = failed,
            partialRuns = partial,
            agentSuccessRate = successRate.coerceIn(0f, 1f),
            retryRate = retryRate.coerceAtLeast(0f),
            replanRate = replanRate.coerceAtLeast(0f),
            toolHealthAverage = toolHealthAverage,
            totalToolAttempts = totalAttempts,
            averageToolLatencyMs = avgLatency,
            degradedToolIds = degradedTools,
            totalScheduleRuns = finishedScheduleExecs.size,
            scheduleSuccessRate = schedSuccessRate.coerceIn(0f, 1f)
        )
    }
}
