package com.example.tools.intelligence

import com.example.domain.model.InterpretedToolOutcome
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolOutcomeCategory
import com.example.domain.repository.ToolHealthRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.Flow

/**
 * Tracks persistent tool health and reliability across runs in Room without ever
 * permanently blacklisting tools on transient failures or user rejections.
 */
class ToolCapabilityHealthMonitor(
    private val repository: ToolHealthRepository,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {

    fun observeAll(): Flow<List<ToolHealthRecord>> = repository.observeAllHealth()

    suspend fun getAllRecords(): List<ToolHealthRecord> = repository.getAllHealth()

    suspend fun getReliabilityScoresMap(): Map<String, Int> =
        repository.getAllHealth().associate { it.toolId to it.reliabilityScore }

    suspend fun recordOutcome(
        toolId: String,
        result: ToolExecutionResult,
        durationMs: Long = 0L
    ): ToolHealthRecord? {
        val interpreted: InterpretedToolOutcome = ToolResultInterpreter.interpret(toolId, result)
        val existing = repository.getHealth(toolId) ?: ToolHealthRecord(toolId = toolId)
        val now = clockFn()

        return when (interpreted.category) {
            ToolOutcomeCategory.VERIFIED_SUCCESS -> {
                val total = existing.totalAttempts + 1
                val avgLatency = if (existing.totalAttempts == 0) durationMs
                else ((existing.averageLatencyMs * existing.totalAttempts) + durationMs) / total
                val updated = existing.copy(
                    totalAttempts = total,
                    successCount = existing.successCount + 1,
                    consecutiveFailures = 0,
                    lastSuccessAt = now,
                    lastFailureReason = null,
                    averageLatencyMs = avgLatency.coerceAtLeast(0L),
                    updatedAt = now
                )
                repository.upsertHealth(updated)
                updated
            }

            ToolOutcomeCategory.TRANSIENT_FAILURE,
            ToolOutcomeCategory.NON_RETRYABLE_ERROR -> {
                if (!interpreted.countsTowardHealthFailure) {
                    return existing
                }
                val isTimeout = result is ToolExecutionResult.TimedOut
                val updated = existing.copy(
                    totalAttempts = existing.totalAttempts + 1,
                    failureCount = existing.failureCount + 1,
                    timeoutCount = existing.timeoutCount + if (isTimeout) 1 else 0,
                    consecutiveFailures = existing.consecutiveFailures + 1,
                    lastFailureAt = now,
                    lastFailureReason = SecretRedactor.redact(interpreted.redactedSummary.take(200)),
                    updatedAt = now
                )
                repository.upsertHealth(updated)
                updated
            }

            // Do not degrade tool reliability because user cancelled, denied permission, confirmation was requested,
            // or the action handed off / awaits user interaction.
            ToolOutcomeCategory.UNVERIFIED_OR_HANDOFF,
            ToolOutcomeCategory.REQUIRES_USER_INTERACTION,
            ToolOutcomeCategory.REQUIRES_CONFIRMATION,
            ToolOutcomeCategory.MISSING_PERMISSION,
            ToolOutcomeCategory.UNSUPPORTED_OR_RESTRICTED,
            ToolOutcomeCategory.CANCELLED -> existing
        }
    }
}
