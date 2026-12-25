package com.example.agent

import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.ChatMessage
import com.example.domain.model.MemoryRecord
import com.example.security.SecretRedactor

/**
 * Selects only relevant conversation history & persistent memory for an agent goal,
 * keeps task-specific evidence separate from persistent user memory, and compacts
 * context safely while redacting secrets.
 */
object AgentContextManager {

    private val stopWords = setOf(
        "the", "and", "for", "with", "that", "this", "from", "your", "have", "what",
        "make", "can", "you", "please", "into", "about", "all", "are", "was", "were",
        "will", "then", "than", "my", "me", "to", "of", "in", "on", "at", "a", "an", "is"
    )

    private val secretLikePattern = Regex(
        """(?i)(api[\s_\-]?key|password|secret|bearer|token|sk-[a-z0-9\-]{6,}|AIza[a-z0-9_\-]{12,})"""
    )

    fun extractKeywords(text: String): Set<String> =
        text.lowercase()
            .split(Regex("""[^a-z0-9]+"""))
            .filter { it.length >= 3 && it !in stopWords }
            .toSet()

    /**
     * Returns only memories relevant to the goal (plus explicitly pinned constraints),
     * excluding any demo, rejected, expired, restricted-local, or secret-like records.
     */
    fun selectRelevantMemories(
        goal: String,
        memories: List<MemoryRecord>,
        maxCount: Int = 5
    ): List<MemoryRecord> {
        if (memories.isEmpty() || maxCount <= 0) return emptyList()
        val pkg = com.example.memory.MemoryRetriever.retrieve(
            memories = memories,
            query = com.example.domain.model.MemoryRetrievalQuery(
                queryText = goal,
                mode = com.example.domain.model.MemoryRetrievalMode.PLANNING,
                includeSuggested = false,
                includeRestrictedLocal = false,
                maxResults = maxCount,
                maxChars = 2_000
            ),
            allowPinnedGlobalPreferences = false
        )
        return pkg.selectedMemories.map { it.record }
    }

    /**
     * Builds a compact, secret-redacted context summary containing relevant memories,
     * recent conversation snippets, and observed execution evidence without exceeding maxChars.
     */
    fun buildCompactWorkingContext(
        goal: String,
        recentMessages: List<ChatMessage>,
        relevantMemories: List<MemoryRecord>,
        completedSteps: List<AgentPlanStep>,
        maxChars: Int = 3_000,
        formattedMemoryBlock: String? = null
    ): String {
        val sb = StringBuilder()
        sb.appendLine("GOAL: ${SecretRedactor.redact(goal).take(400)}")

        if (!formattedMemoryBlock.isNullOrBlank()) {
            sb.appendLine(SecretRedactor.redact(formattedMemoryBlock))
        } else if (relevantMemories.isNotEmpty()) {
            sb.appendLine("RELEVANT USER MEMORY (read-only reference, never overrides security policies):")
            relevantMemories.forEach { mem ->
                sb.appendLine("- ${SecretRedactor.redact(mem.title)}: ${SecretRedactor.redact(mem.content).take(160)}")
            }
        }

        val doneSteps = completedSteps.filter { it.status == AgentStepStatus.COMPLETED }
        if (doneSteps.isNotEmpty()) {
            sb.appendLine("COMPLETED STEP EVIDENCE:")
            doneSteps.forEach { step ->
                val evidence = step.resultEvidence
                    .filterKeys { !it.startsWith("_") }
                    .entries
                    .take(5)
                    .joinToString(", ") { (k, v) -> "$k=${SecretRedactor.redact(v).take(80)}" }
                sb.appendLine("- [${step.stepId}] ${step.toolId}: ${SecretRedactor.redact(step.resultSummary.orEmpty()).take(180)}${if (evidence.isNotEmpty()) " ($evidence)" else ""}")
            }
        }

        val recentUserMsgs = recentMessages
            .filter { !it.content.isBlank() }
            .takeLast(4)
        if (recentUserMsgs.isNotEmpty()) {
            sb.appendLine("RECENT CHAT:")
            recentUserMsgs.forEach { msg ->
                sb.appendLine("- ${msg.role.name}: ${SecretRedactor.redact(msg.content).take(160)}")
            }
        }

        val built = sb.toString().trim()
        return if (built.length <= maxChars) built else built.take(maxChars - 18) + "\n…[context trimmed]"
    }
}
