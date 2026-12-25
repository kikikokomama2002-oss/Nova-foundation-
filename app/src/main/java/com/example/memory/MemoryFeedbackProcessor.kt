package com.example.memory

import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryFeedbackType
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.RejectedMemorySignature
import com.example.domain.repository.MemoryRepository

/**
 * Processes explicit user feedback on memories: confirming AI suggestions,
 * rejecting unwanted suggestions (persisting a rejection signature so they are
 * not silently reintroduced), applying corrections, and tracking helpfulness.
 */
class MemoryFeedbackProcessor(
    private val memoryRepository: MemoryRepository,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {

    suspend fun applyFeedback(
        memoryId: String,
        feedbackType: MemoryFeedbackType,
        correctedTitle: String? = null,
        correctedContent: String? = null
    ): MemoryRecord? {
        val existing = memoryRepository.getMemoryById(memoryId)
            ?: memoryRepository.getAllMemoriesSnapshot().find { it.id == memoryId }
            ?: return null
        val now = clockFn()

        return when (feedbackType) {
            MemoryFeedbackType.CONFIRM -> {
                val upgradedProvenance = when (existing.provenance) {
                    MemoryProvenance.AI_SUGGESTED_UNCONFIRMED,
                    MemoryProvenance.OBSERVED_PATTERN -> MemoryProvenance.USER_CONFIRMED_PREFERENCE
                    else -> existing.provenance
                }
                val updated = existing.copy(
                    provenance = upgradedProvenance,
                    confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                    confidence = maxOf(existing.confidence, 0.92f),
                    positiveFeedbackCount = existing.positiveFeedbackCount + 1,
                    relevanceWeight = (existing.relevanceWeight + 0.15f).coerceAtMost(2.0f),
                    updatedAt = now
                )
                memoryRepository.upsertMemory(updated)
                updated
            }

            MemoryFeedbackType.REJECT -> {
                val sig = RejectedMemorySignature(
                    signatureHash = MemoryRecord.computeContentSignature(existing.title, existing.content),
                    normalizedText = MemoryRecord.normalizeText("${existing.title} ${existing.content}"),
                    category = existing.category,
                    reason = "Rejected by user",
                    rejectedAt = now
                )
                memoryRepository.saveRejectedSignature(sig)
                // Remove from active memories and clean any conflict links pointing to this record
                memoryRepository.deleteMemory(existing.id)
                cleanupConflictReferences(removedId = existing.id, now = now)
                existing.copy(
                    confirmationStatus = MemoryConfirmationStatus.REJECTED,
                    updatedAt = now
                )
            }

            MemoryFeedbackType.HELPFUL -> {
                val updated = existing.copy(
                    positiveFeedbackCount = existing.positiveFeedbackCount + 1,
                    relevanceWeight = (existing.relevanceWeight + 0.12f).coerceAtMost(2.0f),
                    confidence = (existing.confidence + 0.03f).coerceAtMost(1.0f),
                    updatedAt = now
                )
                memoryRepository.upsertMemory(updated)
                updated
            }

            MemoryFeedbackType.NOT_HELPFUL -> {
                val updated = existing.copy(
                    negativeFeedbackCount = existing.negativeFeedbackCount + 1,
                    relevanceWeight = (existing.relevanceWeight - 0.18f).coerceAtLeast(0.25f),
                    confidence = (existing.confidence - 0.08f).coerceAtLeast(0.2f),
                    updatedAt = now
                )
                memoryRepository.upsertMemory(updated)
                updated
            }

            MemoryFeedbackType.CORRECT -> {
                val newTitle = correctedTitle?.trim().takeUnless { it.isNullOrBlank() } ?: existing.title
                val newContent = correctedContent?.trim().takeUnless { it.isNullOrBlank() } ?: existing.content
                val sanitized = MemoryPrivacyGuard.sanitizeForStorage(newTitle, newContent) ?: return null
                val updated = existing.copy(
                    title = sanitized.first,
                    content = sanitized.second,
                    provenance = MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                    confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                    confidence = 0.96f,
                    conflictGroupId = null,
                    conflictingMemoryIds = emptyList(),
                    contentHash = MemoryRecord.computeSignatureHash(existing.category, sanitized.first, sanitized.second),
                    updatedAt = now
                )
                memoryRepository.upsertMemory(updated)
                updated
            }
        }
    }

    suspend fun resolveConflict(keepId: String, discardId: String): MemoryRecord? {
        val all = memoryRepository.getAllMemoriesSnapshot()
        val keep = all.find { it.id == keepId } ?: return null
        val discard = all.find { it.id == discardId }
        val now = clockFn()

        if (discard != null) {
            if (discard.confirmationStatus == MemoryConfirmationStatus.SUGGESTED ||
                discard.provenance == MemoryProvenance.AI_SUGGESTED_UNCONFIRMED
            ) {
                memoryRepository.saveRejectedSignature(
                    RejectedMemorySignature(
                        signatureHash = MemoryRecord.computeContentSignature(discard.title, discard.content),
                        normalizedText = MemoryRecord.normalizeText("${discard.title} ${discard.content}"),
                        category = discard.category,
                        reason = "Superseded in conflict resolution",
                        rejectedAt = now
                    )
                )
            }
            memoryRepository.deleteMemory(discard.id)
        }

        val cleanedKeep = keep.copy(
            confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
            provenance = if (keep.provenance == MemoryProvenance.AI_SUGGESTED_UNCONFIRMED) {
                MemoryProvenance.USER_CONFIRMED_PREFERENCE
            } else keep.provenance,
            confidence = maxOf(keep.confidence, 0.95f),
            conflictGroupId = null,
            conflictingMemoryIds = emptyList(),
            updatedAt = now
        )
        memoryRepository.upsertMemory(cleanedKeep)
        cleanupConflictReferences(removedId = discardId, now = now)
        return cleanedKeep
    }

    private suspend fun cleanupConflictReferences(removedId: String, now: Long) {
        val all = memoryRepository.getAllMemoriesSnapshot()
        all.filter { removedId in it.conflictingMemoryIds }.forEach { sibling ->
            val remaining = sibling.conflictingMemoryIds.filterNot { it == removedId }
            memoryRepository.upsertMemory(
                sibling.copy(
                    conflictingMemoryIds = remaining,
                    conflictGroupId = if (remaining.isEmpty()) null else sibling.conflictGroupId,
                    updatedAt = now
                )
            )
        }
    }
}
