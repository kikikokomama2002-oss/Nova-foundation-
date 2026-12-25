package com.example.memory

import com.example.ai.AiProviderFactory
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AppPreferences
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConsolidationReport
import com.example.domain.model.MemoryContextPackage
import com.example.domain.model.MemoryDomain
import com.example.domain.model.MemoryExtractionResult
import com.example.domain.model.MemoryFeedbackType
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MemoryRetrievalMode
import com.example.domain.model.MemoryRetrievalQuery
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Unified coordinator for NOVA Phase 5 Long-Term Memory & Adaptive Intelligence.
 * Bridges retrieval, privacy filtering, extraction, experience learning, user feedback,
 * consolidation, and AppPreferences controls.
 */
class LongTermMemoryManager(
    private val memoryRepository: MemoryRepository,
    private val preferencesRepository: PreferencesRepository,
    providerFactory: AiProviderFactory? = null,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {
    private val extractor = MemoryExtractor(providerFactory = providerFactory, clockFn = clockFn)
    private val consolidator = MemoryConsolidator(memoryRepository = memoryRepository, clockFn = clockFn)
    private val feedbackProcessor = MemoryFeedbackProcessor(memoryRepository = memoryRepository, clockFn = clockFn)

    fun observeMemories(): Flow<List<MemoryRecord>> = memoryRepository.observeMemories()

    suspend fun retrieveForChat(
        queryText: String,
        conversationId: String? = null,
        projectId: String? = null,
        maxResults: Int = 5,
        maxChars: Int = 1_200
    ): MemoryContextPackage {
        val all = memoryRepository.getAllMemoriesSnapshot()
        val pkg = MemoryRetriever.retrieve(
            memories = all,
            query = MemoryRetrievalQuery(
                queryText = queryText,
                projectId = projectId,
                conversationId = conversationId,
                mode = MemoryRetrievalMode.CHAT,
                allowedDomains = MemoryDomain.entries.toSet(),
                includeSuggested = false,
                includeRestrictedLocal = false,
                maxResults = maxResults,
                maxChars = maxChars,
                nowMillis = clockFn()
            ),
            allowPinnedGlobalPreferences = true
        )
        recordAccessSafe(pkg)
        return pkg
    }

    suspend fun retrieveForAgentPlanning(
        goal: String,
        conversationId: String? = null,
        projectId: String? = null,
        maxResults: Int = 6,
        maxChars: Int = 1_400
    ): MemoryContextPackage {
        val all = memoryRepository.getAllMemoriesSnapshot()
        val pkg = MemoryRetriever.retrieve(
            memories = all,
            query = MemoryRetrievalQuery(
                queryText = goal,
                projectId = projectId,
                conversationId = conversationId,
                mode = MemoryRetrievalMode.PLANNING,
                allowedDomains = MemoryDomain.entries.toSet(),
                includeSuggested = false,
                includeRestrictedLocal = false,
                maxResults = maxResults,
                maxChars = maxChars,
                nowMillis = clockFn()
            ),
            allowPinnedGlobalPreferences = false
        )
        recordAccessSafe(pkg)
        return pkg
    }

    suspend fun retrieveForAgentReplanning(
        goal: String,
        failedToolId: String,
        errorDetail: String,
        conversationId: String? = null,
        projectId: String? = null,
        maxResults: Int = 5,
        maxChars: Int = 1_100
    ): MemoryContextPackage {
        val all = memoryRepository.getAllMemoriesSnapshot()
        val pkg = MemoryRetriever.retrieve(
            memories = all,
            query = MemoryRetrievalQuery(
                queryText = "$goal $failedToolId $errorDetail",
                projectId = projectId,
                conversationId = conversationId,
                mode = MemoryRetrievalMode.REPLANNING,
                allowedDomains = setOf(MemoryDomain.EPISODIC, MemoryDomain.PROJECT, MemoryDomain.USER_PREFERENCE),
                includeSuggested = false,
                includeRestrictedLocal = false,
                maxResults = maxResults,
                maxChars = maxChars,
                nowMillis = clockFn()
            ),
            allowPinnedGlobalPreferences = false
        )
        recordAccessSafe(pkg)
        return pkg
    }

    suspend fun learnFromConversationTurn(
        userMessage: String,
        assistantMessage: String?,
        conversationId: String?,
        projectId: String? = null,
        aiConfig: AiProviderConfig? = null,
        apiKey: String? = null,
        useAiExtraction: Boolean = false
    ): MemoryExtractionResult {
        val prefs = currentPrefsSafe()
        if (!prefs.autoExtractMemories) {
            return MemoryExtractionResult(summary = "Automatic memory extraction is disabled in Settings.")
        }

        val existing = memoryRepository.getAllMemoriesSnapshot()
        val rejected = memoryRepository.getRejectedSignatures()
        val outcome = extractor.extractFromConversationTurn(
            userMessage = userMessage,
            assistantMessage = assistantMessage,
            conversationId = conversationId,
            projectId = projectId,
            aiConfig = aiConfig,
            apiKey = apiKey,
            existingMemories = existing,
            rejectedSignatures = rejected,
            useAiExtraction = useAiExtraction
        )

        applyOutcome(outcome)
        if (prefs.memoryConsolidationEnabled && outcome.toUpsert.isNotEmpty() && existing.size >= 16) {
            consolidator.consolidate()
        }
        return outcome.result
    }

    suspend fun learnFromAgentRun(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        verification: AgentVerificationReport,
        events: List<com.example.domain.model.AgentEventRecord> = emptyList()
    ): MemoryExtractionResult {
        val prefs = currentPrefsSafe()
        if (!prefs.retainTaskExperiences) {
            return MemoryExtractionResult(summary = "Task experience retention is disabled in Settings.")
        }

        val existing = memoryRepository.getAllMemoriesSnapshot()
        val rejected = memoryRepository.getRejectedSignatures()
        val outcome = extractor.extractFromVerifiedAgentRun(
            run = run,
            steps = steps,
            verification = verification,
            existingMemories = existing,
            rejectedSignatures = rejected,
            events = events
        )
        applyOutcome(outcome)
        if (prefs.memoryConsolidationEnabled && existing.count { it.category == MemoryCategory.EPISODIC } >= 10) {
            consolidator.consolidate()
        }
        return outcome.result
    }

    suspend fun applyFeedback(
        memoryId: String,
        feedbackType: MemoryFeedbackType,
        correctedTitle: String? = null,
        correctedContent: String? = null
    ): MemoryRecord? = feedbackProcessor.applyFeedback(memoryId, feedbackType, correctedTitle, correctedContent)

    suspend fun resolveConflict(keepId: String, discardId: String): MemoryRecord? =
        feedbackProcessor.resolveConflict(keepId, discardId)

    suspend fun consolidateNow(): MemoryConsolidationReport = consolidator.consolidate()

    suspend fun clearCategory(category: MemoryCategory) {
        memoryRepository.deleteMemoriesByCategory(category)
    }

    suspend fun clearAllLongTermMemories(preserveDemoData: Boolean = false) {
        if (!preserveDemoData) {
            memoryRepository.deleteAllMemories()
            memoryRepository.clearRejectedSignatures()
            return
        }
        val all = memoryRepository.getAllMemoriesSnapshot()
        all.filterNot { it.isDemoData }.forEach { memoryRepository.deleteMemory(it.id) }
    }

    private suspend fun applyOutcome(outcome: MemoryExtractor.ExtractionOutcome) {
        outcome.toDeleteIds.forEach { memoryRepository.deleteMemory(it) }
        if (outcome.toUpsert.isNotEmpty()) {
            memoryRepository.upsertMemories(outcome.toUpsert)
        }
    }

    private suspend fun recordAccessSafe(pkg: MemoryContextPackage) {
        val now = clockFn()
        pkg.selectedMemories.forEach { ranked ->
            runCatching { memoryRepository.recordAccess(ranked.record.id, now) }
        }
    }

    private suspend fun currentPrefsSafe(): AppPreferences =
        runCatching { preferencesRepository.preferencesFlow.first() }.getOrDefault(AppPreferences())
}
