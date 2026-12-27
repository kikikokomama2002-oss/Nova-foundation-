package com.example.agent.control

import com.example.domain.model.AgentErrorCategory
import com.example.security.SecretRedactor
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class FailureSeverity(val label: String) {
    INFO("Info"),
    WARNING("Warning"),
    ERROR("Error"),
    CRITICAL("Critical")
}

/**
 * Single authoritative structured failure record linking task, step, tool call,
 * plan version, execution attempt, retry count, replan generation, and recovery outcome.
 */
data class StructuredFailureEvent(
    val errorEventId: String = "err_${UUID.randomUUID().toString().take(8)}",
    val taskId: String,
    val stepId: String,
    val toolCallId: String,
    val toolId: String,
    val planVersion: Int,
    val attemptNumber: Int,
    val retryNumber: Int,
    val replanGeneration: Int,
    val category: AgentErrorCategory,
    val retryEligible: Boolean,
    val recoveryResult: String,
    val severity: FailureSeverity,
    val userMessage: String,
    val diagnosticDetail: String,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val dedupKey: String
        get() = "$taskId|$stepId|$toolCallId|${category.name}|$attemptNumber|$planVersion"

    fun redacted(): StructuredFailureEvent = copy(
        userMessage = SecretRedactor.redact(userMessage).take(280),
        diagnosticDetail = SecretRedactor.redact(diagnosticDetail).take(600)
    )

    fun toLogDetail(): String =
        "errId=$errorEventId step=$stepId tool=$toolId v$planVersion/g$replanGeneration " +
            "attempt=$attemptNumber retry=$retryNumber cat=${category.name} retryable=$retryEligible " +
            "recovery=$recoveryResult | $diagnosticDetail"
}

/**
 * Deduplicates UI-visible failure emissions by underlying failure event while keeping
 * full diagnostic records intact inside the TaskLedger.
 */
class FailureDeduplicator {
    private val emittedKeys = ConcurrentHashMap.newKeySet<String>()
    private val events = mutableListOf<StructuredFailureEvent>()

    @Synchronized
    fun recordAndShouldEmitToUi(event: StructuredFailureEvent): Boolean {
        val safe = event.redacted()
        events.add(safe)
        if (events.size > MAX_EVENTS) events.removeAt(0)
        return emittedKeys.add(safe.dedupKey)
    }

    @Synchronized
    fun eventsForTask(taskId: String): List<StructuredFailureEvent> =
        events.filter { it.taskId == taskId }

    @Synchronized
    fun clearTask(taskId: String) {
        val prefix = "$taskId|"
        emittedKeys.removeIf { it.startsWith(prefix) }
        events.removeAll { it.taskId == taskId }
    }

    companion object {
        private const val MAX_EVENTS = 200
    }
}
