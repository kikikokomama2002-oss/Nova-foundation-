package com.example.presentation.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryFeedbackType
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.repository.MemoryRepository
import com.example.memory.LongTermMemoryManager
import com.example.memory.MemoryPrivacyGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

enum class MemoryFilterTab(val label: String) {
    ALL("All"),
    CONFIRMED("Confirmed"),
    SUGGESTED("Suggestions"),
    CONFLICTS("Conflicts")
}

data class MemoryUiState(
    val selectedCategory: MemoryCategory? = null,
    val selectedTab: MemoryFilterTab = MemoryFilterTab.ALL,
    val searchQuery: String = "",
    val allMemories: List<MemoryRecord> = emptyList(),
    val filteredMemories: List<MemoryRecord> = emptyList(),
    val pendingSuggestionsCount: Int = 0,
    val conflictCount: Int = 0,
    val isConsolidating: Boolean = false,
    val statusMessage: String? = null
)

class MemoryViewModel(
    private val memoryRepository: MemoryRepository,
    private val longTermMemoryManager: LongTermMemoryManager? = null
) : ViewModel() {

    private val selectedCategoryFlow = MutableStateFlow<MemoryCategory?>(null)
    private val selectedTabFlow = MutableStateFlow(MemoryFilterTab.ALL)
    private val searchQueryFlow = MutableStateFlow("")
    private val consolidatingFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<MemoryUiState> = combine(
        memoryRepository.observeMemories(),
        selectedCategoryFlow,
        selectedTabFlow,
        searchQueryFlow,
        combine(consolidatingFlow, statusMessageFlow) { busy, msg -> busy to msg }
    ) { list, category, tab, query, (isConsolidating, message) ->
        val cleanQuery = query.trim().lowercase()
        val filtered = list.filter { record ->
            val categoryMatch = category == null || record.category == category
            val tabMatch = when (tab) {
                MemoryFilterTab.ALL -> true
                MemoryFilterTab.CONFIRMED -> record.confirmationStatus == MemoryConfirmationStatus.CONFIRMED
                MemoryFilterTab.SUGGESTED -> record.confirmationStatus == MemoryConfirmationStatus.SUGGESTED
                MemoryFilterTab.CONFLICTS -> !record.conflictGroupId.isNullOrBlank() || record.conflictingMemoryIds.isNotEmpty()
            }
            val queryMatch = cleanQuery.isEmpty() ||
                record.title.lowercase().contains(cleanQuery) ||
                record.content.lowercase().contains(cleanQuery) ||
                (record.projectId?.lowercase()?.contains(cleanQuery) == true) ||
                record.tags.any { it.lowercase().contains(cleanQuery) }
            categoryMatch && tabMatch && queryMatch
        }
        MemoryUiState(
            selectedCategory = category,
            selectedTab = tab,
            searchQuery = query,
            allMemories = list,
            filteredMemories = filtered,
            pendingSuggestionsCount = list.count { it.confirmationStatus == MemoryConfirmationStatus.SUGGESTED },
            conflictCount = list.count { !it.conflictGroupId.isNullOrBlank() || it.conflictingMemoryIds.isNotEmpty() },
            isConsolidating = isConsolidating,
            statusMessage = message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = MemoryUiState()
    )

    fun selectCategory(category: MemoryCategory?) {
        selectedCategoryFlow.value = category
    }

    fun selectFilterTab(tab: MemoryFilterTab) {
        selectedTabFlow.value = tab
    }

    fun updateSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun dismissStatusMessage() {
        statusMessageFlow.value = null
    }

    fun saveMemory(
        existingId: String?,
        title: String,
        content: String,
        category: MemoryCategory,
        isPinned: Boolean,
        privacyLevel: MemoryPrivacyLevel = MemoryPrivacyLevel.STANDARD,
        projectId: String? = null
    ) {
        val cleanTitle = title.trim()
        val cleanContent = content.trim()
        if (cleanTitle.isEmpty() || cleanContent.isEmpty()) return

        val sanitized = MemoryPrivacyGuard.sanitizeForStorage(cleanTitle, cleanContent)
        if (sanitized == null) {
            statusMessageFlow.value = "Blocked saving credential or secret-like content into long-term memory."
            return
        }

        val now = System.currentTimeMillis()
        val cleanProject = projectId?.trim()?.ifBlank { null }
        viewModelScope.launch {
            val existing = uiState.value.allMemories.find { it.id == existingId }
            val record = MemoryRecord(
                id = existingId ?: UUID.randomUUID().toString(),
                title = sanitized.first,
                content = sanitized.second,
                category = category,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
                isPinned = isPinned,
                isDemoData = false,
                provenance = if (existing == null) MemoryProvenance.EXPLICIT_USER_STATEMENT else MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                privacyLevel = privacyLevel,
                confidence = if (existing == null) 0.98f else maxOf(existing.confidence, 0.95f),
                tags = existing?.tags ?: emptyList(),
                projectId = cleanProject,
                sourceConversationId = existing?.sourceConversationId,
                sourceTaskId = existing?.sourceTaskId,
                sourceSummary = existing?.sourceSummary ?: "Saved by user",
                accessCount = existing?.accessCount ?: 0,
                lastAccessedAt = existing?.lastAccessedAt,
                positiveFeedbackCount = existing?.positiveFeedbackCount ?: 0,
                negativeFeedbackCount = existing?.negativeFeedbackCount ?: 0,
                expiresAt = existing?.expiresAt,
                conflictGroupId = null,
                conflictingMemoryIds = emptyList(),
                mergedFromIds = existing?.mergedFromIds ?: emptyList(),
                isConsolidated = existing?.isConsolidated ?: false,
                contentHash = MemoryRecord.computeSignatureHash(category, sanitized.first, sanitized.second)
            )
            memoryRepository.upsertMemory(record)
            statusMessageFlow.value = if (existing == null) "Memory saved." else "Memory updated."
        }
    }

    fun confirmMemory(id: String) {
        viewModelScope.launch {
            val manager = longTermMemoryManager
            if (manager != null) {
                manager.applyFeedback(id, MemoryFeedbackType.CONFIRM)
            } else {
                uiState.value.allMemories.find { it.id == id }?.let { rec ->
                    memoryRepository.upsertMemory(
                        rec.copy(
                            confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                            provenance = MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                            confidence = maxOf(rec.confidence, 0.92f),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            statusMessageFlow.value = "Memory confirmed."
        }
    }

    fun rejectMemory(id: String) {
        viewModelScope.launch {
            val manager = longTermMemoryManager
            if (manager != null) {
                manager.applyFeedback(id, MemoryFeedbackType.REJECT)
            } else {
                memoryRepository.deleteMemory(id)
            }
            statusMessageFlow.value = "Suggestion rejected and blocked from auto-reintroduction."
        }
    }

    fun markHelpful(id: String) {
        viewModelScope.launch {
            longTermMemoryManager?.applyFeedback(id, MemoryFeedbackType.HELPFUL)
            statusMessageFlow.value = "Marked memory helpful."
        }
    }

    fun markNotHelpful(id: String) {
        viewModelScope.launch {
            longTermMemoryManager?.applyFeedback(id, MemoryFeedbackType.NOT_HELPFUL)
            statusMessageFlow.value = "Lowered relevance for future retrieval."
        }
    }

    fun resolveConflictKeep(keepId: String, discardId: String) {
        viewModelScope.launch {
            longTermMemoryManager?.resolveConflict(keepId, discardId)
            statusMessageFlow.value = "Conflict resolved."
        }
    }

    fun runConsolidation() {
        val manager = longTermMemoryManager ?: return
        viewModelScope.launch {
            consolidatingFlow.value = true
            try {
                val report = manager.consolidateNow()
                statusMessageFlow.value = report.summary
            } finally {
                consolidatingFlow.value = false
            }
        }
    }

    fun clearCategory(category: MemoryCategory) {
        viewModelScope.launch {
            longTermMemoryManager?.clearCategory(category)
                ?: memoryRepository.deleteMemoriesByCategory(category)
            statusMessageFlow.value = "Cleared ${category.label} memories."
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch {
            longTermMemoryManager?.clearAllLongTermMemories(preserveDemoData = false)
                ?: memoryRepository.deleteAllMemories()
            statusMessageFlow.value = "Cleared all long-term memories."
        }
    }

    fun deleteMemory(id: String) {
        viewModelScope.launch {
            memoryRepository.deleteMemory(id)
        }
    }
}
