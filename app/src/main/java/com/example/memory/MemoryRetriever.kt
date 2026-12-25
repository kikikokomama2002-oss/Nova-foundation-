package com.example.memory

import com.example.domain.model.MemoryConflictGroup
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryContextPackage
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MemoryRetrievalMode
import com.example.domain.model.MemoryRetrievalQuery
import com.example.domain.model.RankedMemory

/**
 * Retrieves and filters candidate long-term memories across domains while preserving
 * privacy constraints, confirmation precedence, and unresolved conflict visibility.
 */
object MemoryRetriever {

    fun retrieve(
        memories: List<MemoryRecord>,
        query: MemoryRetrievalQuery,
        allowPinnedGlobalPreferences: Boolean = query.mode == MemoryRetrievalMode.CHAT
    ): MemoryContextPackage {
        if (memories.isEmpty() || query.maxResults <= 0 || query.maxChars <= 0) {
            return MemoryContextPackage(totalCandidatesEvaluated = memories.size)
        }

        var excludedPrivacy = 0
        var excludedUnconfirmed = 0
        val eligible = mutableListOf<MemoryRecord>()

        memories.forEach { record ->
            if (record.isDemoData || record.confirmationStatus == MemoryConfirmationStatus.REJECTED) {
                return@forEach
            }
            val expiresAt = record.expiresAt
            if (expiresAt != null && expiresAt <= query.nowMillis) {
                return@forEach
            }
            if (!query.includeRestrictedLocal && record.privacyLevel == MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY) {
                excludedPrivacy++
                return@forEach
            }
            if (MemoryPrivacyGuard.containsSensitiveSecret(record.title) ||
                MemoryPrivacyGuard.containsSensitiveSecret(record.content)
            ) {
                excludedPrivacy++
                return@forEach
            }
            if (!query.includeSuggested && record.confirmationStatus == MemoryConfirmationStatus.SUGGESTED) {
                excludedUnconfirmed++
                return@forEach
            }
            if (MemoryPrivacyGuard.isEligibleForRetrieval(record, query)) {
                eligible.add(record)
            }
        }

        val rankedAll = eligible
            .mapNotNull { record ->
                MemoryRanker.score(
                    record = record,
                    query = query,
                    allowPinnedGlobalPreferences = allowPinnedGlobalPreferences
                )
            }
            .sortedWith(
                compareByDescending<RankedMemory> { it.record.confirmationStatus == MemoryConfirmationStatus.CONFIRMED }
                    .thenByDescending { it.score }
                    .thenByDescending { it.record.updatedAt }
            )

        val selected = rankedAll.take(query.maxResults)
        val selectedIds = selected.map { it.record.id }.toSet()

        // Surface unresolved conflicts linked to any selected record so conflicting facts aren't hidden.
        val conflictsByGroup = linkedMapOf<String, MutableList<MemoryRecord>>()
        selected.forEach { ranked ->
            val rec = ranked.record
            val groupId = rec.conflictGroupId
            if (!groupId.isNullOrBlank()) {
                val list = conflictsByGroup.getOrPut(groupId) { mutableListOf() }
                if (list.none { it.id == rec.id }) list.add(rec)
                eligible.filter { it.conflictGroupId == groupId && it.id !in selectedIds }.forEach { sibling ->
                    if (list.none { it.id == sibling.id }) list.add(sibling)
                }
            } else if (rec.conflictingMemoryIds.isNotEmpty()) {
                val syntheticKey = "pair_${minOf(rec.id, rec.conflictingMemoryIds.first())}"
                val list = conflictsByGroup.getOrPut(syntheticKey) { mutableListOf() }
                if (list.none { it.id == rec.id }) list.add(rec)
                rec.conflictingMemoryIds.forEach { otherId ->
                    eligible.find { it.id == otherId }?.let { other ->
                        if (list.none { it.id == other.id }) list.add(other)
                    }
                }
            }
        }

        val unresolvedConflicts = conflictsByGroup.entries
            .filter { it.value.size >= 2 }
            .map { (groupId, groupRecords) ->
                MemoryConflictGroup(
                    conflictGroupId = groupId,
                    records = groupRecords,
                    reason = "Conflicting stored records require user confirmation."
                )
            }

        val built = MemoryContextBuilder.buildPromptContext(
            selected = selected,
            conflicts = unresolvedConflicts,
            maxChars = query.maxChars
        )

        return MemoryContextPackage(
            selectedMemories = selected,
            unresolvedConflicts = unresolvedConflicts,
            formattedPromptContext = built.first,
            totalCandidatesEvaluated = memories.size,
            excludedPrivacyCount = excludedPrivacy,
            excludedUnconfirmedCount = excludedUnconfirmed,
            truncatedByBudget = built.second || rankedAll.size > selected.size
        )
    }
}
