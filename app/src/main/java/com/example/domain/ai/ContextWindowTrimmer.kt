package com.example.domain.ai

import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.MessageDeliveryState

/**
 * Reconstructs clean chronological conversation payloads for AI providers
 * and safely trims old turns to stay within configured context limits.
 * Does NOT include internal logs, API keys, permissions, or memory records.
 */
object ContextWindowTrimmer {

    fun prepareMessagesForProvider(
        rawHistory: List<ChatMessage>,
        maxMessages: Int = 24,
        maxTotalChars: Int = 32_000
    ): List<ChatMessage> {
        val eligible = rawHistory
            .asSequence()
            .filter { it.content.isNotBlank() }
            .filter { it.errorMessage == null }
            .filter { it.deliveryState == MessageDeliveryState.SENT }
            .mapNotNull { msg ->
                when {
                    msg.role == ChatRole.USER || msg.role == ChatRole.ASSISTANT ->
                        msg.copy(content = msg.content.trim())
                    msg.role == ChatRole.SYSTEM && msg.content.trim().startsWith("Tool result [") ->
                        // Preserve redacted tool execution evidence as a user-side context turn
                        // so follow-up summarization actually sees tool results across all providers.
                        msg.copy(
                            role = ChatRole.USER,
                            content = "[Verified ${msg.content.trim()}]"
                        )
                    else -> null
                }
            }
            .filter { it.content.isNotBlank() }
            .sortedBy { it.timestamp }
            .toList()

        if (eligible.isEmpty() || maxMessages <= 0 || maxTotalChars <= 0) {
            return emptyList()
        }

        val kept = ArrayDeque<ChatMessage>()
        var charTotal = 0
        for (i in eligible.lastIndex downTo 0) {
            val msg = eligible[i]
            val msgChars = msg.content.length
            if (kept.isNotEmpty() && (kept.size >= maxMessages || charTotal + msgChars > maxTotalChars)) {
                break
            }
            kept.addFirst(msg)
            charTotal += msgChars
        }

        // Most providers (especially Anthropic & Gemini) expect the first turn to be from the user.
        while (kept.isNotEmpty() && kept.first().role != ChatRole.USER) {
            kept.removeFirst()
        }
        return kept.toList()
    }
}
