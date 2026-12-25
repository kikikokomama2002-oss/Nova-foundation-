package com.example.reasoning

import com.example.domain.model.ChatMessage
import com.example.domain.model.DecisionAssessment
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.ReasoningContextSnapshot
import com.example.domain.model.StructuredGoal
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolDefinition
import com.example.security.SecretRedactor
import java.security.MessageDigest

/**
 * Builds compact, secret-redacted reasoning context and provides bounded LRU caching
 * so identical goal assessments are not recomputed redundantly inside tight loops.
 */
class ReasoningContextBuilder(
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS
) {
    private val assessmentCache = object : LinkedHashMap<String, CachedDecisionEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDecisionEntry>?): Boolean =
            size > maxCacheEntries
    }

    @Synchronized
    fun getCachedAssessment(cacheKey: String): DecisionAssessment? {
        val entry = assessmentCache[cacheKey] ?: return null
        if (clockFn() - entry.timestampMs > cacheTtlMs) {
            assessmentCache.remove(cacheKey)
            return null
        }
        return entry.assessment.copy(usedCachedReasoning = true)
    }

    @Synchronized
    fun putCachedAssessment(cacheKey: String, assessment: DecisionAssessment) {
        assessmentCache[cacheKey] = CachedDecisionEntry(
            assessment = assessment.copy(usedCachedReasoning = false),
            timestampMs = clockFn()
        )
    }

    @Synchronized
    fun invalidateCache() {
        assessmentCache.clear()
    }

    fun buildCacheKey(
        goal: String,
        providerSignature: String,
        toolIds: List<String>,
        permissionSignature: String,
        memorySignature: String
    ): String {
        val raw = "${goal.trim().lowercase()}|$providerSignature|${toolIds.sorted().joinToString(",")}|$permissionSignature|$memorySignature"
        return sha256Short(raw)
    }

    fun buildSnapshot(
        structuredGoal: StructuredGoal,
        memories: List<MemoryRecord>,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState>,
        recentMessages: List<ChatMessage> = emptyList(),
        maxContextChars: Int = 2_400
    ): ReasoningContextSnapshot {
        val memoryNotes = memories
            .filter { !it.isDemoData }
            .take(6)
            .map { "${it.category.label}: ${SecretRedactor.redact(it.title)} — ${SecretRedactor.redact(it.content).take(120)}" }

        val failureWarnings = memories
            .filter {
                !it.isDemoData && it.category == MemoryCategory.EPISODIC &&
                    (it.content.contains("fail", ignoreCase = true) ||
                        it.content.contains("avoid", ignoreCase = true) ||
                        it.title.contains("lesson", ignoreCase = true))
            }
            .take(4)
            .map { "Avoid prior mistake: ${SecretRedactor.redact(it.content).take(140)}" }

        val missingPermIds = permissions
            .filter { it.status != PermissionStatus.GRANTED }
            .map { it.type.id }

        val compact = buildString {
            appendLine("PRIMARY OBJECTIVE: ${SecretRedactor.redact(structuredGoal.primaryObjective)}")
            if (structuredGoal.secondaryObjectives.isNotEmpty()) {
                appendLine("SECONDARY OBJECTIVES: ${structuredGoal.secondaryObjectives.joinToString("; ") { SecretRedactor.redact(it) }}")
            }
            if (structuredGoal.constraints.isNotEmpty()) {
                appendLine("CONSTRAINTS: ${structuredGoal.constraints.joinToString("; ")}")
            }
            if (structuredGoal.deadlineHint != null) {
                appendLine("TIMING HINT: ${structuredGoal.deadlineHint}")
            }
            if (failureWarnings.isNotEmpty()) {
                appendLine("PRIOR FAILURE LESSONS:")
                failureWarnings.forEach { appendLine("- $it") }
            }
            if (memoryNotes.isNotEmpty()) {
                appendLine("RELEVANT MEMORY:")
                memoryNotes.forEach { appendLine("- $it") }
            }
            val recentUser = recentMessages.filter { it.content.isNotBlank() }.takeLast(3)
            if (recentUser.isNotEmpty()) {
                appendLine("RECENT CHAT:")
                recentUser.forEach { msg ->
                    appendLine("- ${msg.role.name}: ${SecretRedactor.redact(msg.content).take(120)}")
                }
            }
        }.trim().let { text ->
            if (text.length <= maxContextChars) text else text.take(maxContextChars - 16) + "\n…[trimmed]"
        }

        return ReasoningContextSnapshot(
            goalHash = sha256Short(structuredGoal.rawGoal.lowercase()),
            structuredGoal = structuredGoal,
            memoryNotes = memoryNotes,
            failureWarnings = failureWarnings,
            availableToolIds = tools.map { it.id },
            missingPermissionIds = missingPermIds,
            compactContext = compact,
            createdAtMs = clockFn()
        )
    }

    private data class CachedDecisionEntry(
        val assessment: DecisionAssessment,
        val timestampMs: Long
    )

    companion object {
        private const val DEFAULT_MAX_CACHE_ENTRIES = 16
        private const val DEFAULT_CACHE_TTL_MS = 5 * 60_000L

        internal fun sha256Short(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
