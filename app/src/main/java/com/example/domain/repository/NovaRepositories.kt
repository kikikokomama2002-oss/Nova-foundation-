package com.example.domain.repository

import com.example.domain.model.ActivityLog
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ChatMessage
import com.example.domain.model.Conversation
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.MemoryRecord
import com.example.domain.model.NotificationRecord
import com.example.domain.model.NovaTask
import com.example.domain.model.ReliabilitySnapshot
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.UsageRecord
import com.example.domain.model.UsageSummary
import com.example.domain.model.VoiceSettings
import kotlinx.coroutines.flow.Flow

interface ConversationRepository {
    fun observeConversations(): Flow<List<Conversation>>
    fun observeMessages(conversationId: String): Flow<List<ChatMessage>>
    suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage>
    suspend fun createConversation(
        title: String,
        providerType: AiProviderType,
        modelId: String
    ): Conversation
    suspend fun updateConversationTitle(conversationId: String, title: String)
    suspend fun updateConversationProvider(
        conversationId: String,
        providerType: AiProviderType,
        modelId: String
    )
    suspend fun upsertMessage(message: ChatMessage)
    suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long)
    suspend fun deleteConversation(conversationId: String)
    suspend fun deleteAllConversations()
}

interface UsageRepository {
    fun observeUsageRecords(): Flow<List<UsageRecord>>
    fun observeUsageSummary(): Flow<UsageSummary>
    suspend fun recordUsage(record: UsageRecord)
    suspend fun clearAll()
}

interface TaskRepository {
    fun observeTasks(): Flow<List<NovaTask>>
    suspend fun getTask(taskId: String): NovaTask? = null
    suspend fun upsertTask(task: NovaTask)
    suspend fun updateTaskStatus(taskId: String, status: TaskStatus, errorDetail: String? = null)
    suspend fun updateTaskProgress(
        taskId: String,
        status: TaskStatus,
        completedSteps: Int,
        summaryOutput: String? = null,
        errorDetail: String? = null
    ) {
        updateTaskStatus(taskId, status, errorDetail)
    }
    suspend fun recoverInterruptedTasks(): Int = 0
    suspend fun deleteTask(taskId: String)
}

interface ToolExecutionRepository {
    fun observeStepsForTask(taskId: String): Flow<List<ToolExecutionStep>>
    suspend fun getStepsForTask(taskId: String): List<ToolExecutionStep>
    suspend fun upsertStep(step: ToolExecutionStep)
    suspend fun upsertSteps(steps: List<ToolExecutionStep>)
    suspend fun deleteStepsForTask(taskId: String)
    suspend fun clearAll()
}

interface NotificationHistoryRepository {
    fun observeNotifications(): Flow<List<NotificationRecord>>
    suspend fun recordNotification(record: NotificationRecord)
    suspend fun clearAll()
}

interface SafGrantRepository {
    fun getPersistedTreeUris(): List<String>
    fun persistTreeUri(uriString: String)
    fun revokeTreeUri(uriString: String)
    fun hasValidGrant(): Boolean

    fun persistTreeUriWithResult(uriString: String): Boolean {
        return runCatching {
            persistTreeUri(uriString)
            getPersistedTreeUris().contains(uriString)
        }.getOrDefault(false)
    }

    fun getReadableFolderName(uriString: String): String {
        val decoded = runCatching { java.net.URLDecoder.decode(uriString, "UTF-8") }.getOrDefault(uriString)
        val afterTree = decoded.substringAfter("/tree/", decoded)
        return afterTree.substringAfter(':', afterTree).substringAfterLast('/').ifBlank { "Selected Folder" }
    }

    fun isGrantWritable(uriString: String): Boolean = getPersistedTreeUris().contains(uriString)

    fun getGrantStatusSummary(uriString: String?): String = when {
        uriString.isNullOrBlank() -> "Not Granted"
        !getPersistedTreeUris().contains(uriString) -> "Revoked / Invalid"
        isGrantWritable(uriString) -> "Granted (Read/Write)"
        else -> "Granted (Read-only)"
    }
}

interface MemoryRepository {
    fun observeMemories(): Flow<List<MemoryRecord>>
    suspend fun getAllMemoriesSnapshot(): List<MemoryRecord> = emptyList()
    suspend fun getMemoryById(id: String): MemoryRecord? = null
    suspend fun upsertMemory(record: MemoryRecord)
    suspend fun upsertMemories(records: List<MemoryRecord>) {
        records.forEach { upsertMemory(it) }
    }
    suspend fun deleteMemory(id: String)
    suspend fun deleteMemoriesByCategory(category: com.example.domain.model.MemoryCategory) {}
    suspend fun deleteAllMemories()
    suspend fun recordAccess(id: String, accessedAt: Long = System.currentTimeMillis()) {}
    suspend fun getRejectedSignatures(): List<com.example.domain.model.RejectedMemorySignature> = emptyList()
    suspend fun saveRejectedSignature(signature: com.example.domain.model.RejectedMemorySignature) {}
    suspend fun clearRejectedSignatures() {}
}

interface ActivityRepository {
    fun observeActivityLogs(): Flow<List<ActivityLog>>
    suspend fun log(entry: ActivityLog)
    suspend fun pruneOlderThanCount(keepCount: Int = 200): Int = 0
    suspend fun clearAll()
}

interface PreferencesRepository {
    val preferencesFlow: Flow<AppPreferences>
    suspend fun updateThemeMode(mode: AppThemeMode)
    suspend fun updateLanguage(language: AppLanguage)
    suspend fun updateNotificationsEnabled(enabled: Boolean)
    suspend fun updateSaveConversationHistory(enabled: Boolean)
    suspend fun updatePrivacyRedactLogs(enabled: Boolean)
    suspend fun updateAutoExtractMemories(enabled: Boolean) {}
    suspend fun updateRetainTaskExperiences(enabled: Boolean) {}
    suspend fun updateMemoryConsolidationEnabled(enabled: Boolean) {}
    suspend fun updateBackgroundExecutionEnabled(enabled: Boolean) {}
    suspend fun updateProactiveSuggestionsEnabled(enabled: Boolean) {}
    suspend fun updateAiConfig(config: AiProviderConfig)
    suspend fun updateVoiceSettings(settings: VoiceSettings)
}

interface CredentialRepository {
    fun hasApiKey(providerType: AiProviderType): Boolean
    fun getApiKey(providerType: AiProviderType): String?
    fun saveApiKey(providerType: AiProviderType, apiKey: String): Boolean
    fun clearApiKey(providerType: AiProviderType)
    fun getMaskedHint(providerType: AiProviderType): String?
    fun getKeyStorageStatus(): String

    fun hasCustomApiKey(providerId: String): Boolean = false
    fun getCustomApiKey(providerId: String): String? = null
    fun saveCustomApiKey(providerId: String, apiKey: String): Boolean = false
    fun clearCustomApiKey(providerId: String) {}
    fun clearAllCustomApiKeys() {}
    fun getCustomMaskedHint(providerId: String): String? = null
}

interface PermissionRepository {
    fun checkAllPermissions(): List<SystemPermissionState>
}

interface ToolCatalogueRepository {
    fun getToolCatalogue(): List<ToolDefinition>
}

interface ToolHealthRepository {
    fun observeAllHealth(): Flow<List<ToolHealthRecord>>
    suspend fun getAllHealth(): List<ToolHealthRecord>
    suspend fun getHealth(toolId: String): ToolHealthRecord?
    suspend fun upsertHealth(record: ToolHealthRecord)
    suspend fun clearAll()
}

interface ScheduledTaskRepository {
    fun observeScheduledTasks(): Flow<List<ScheduledTask>>
    suspend fun getAllScheduledTasks(): List<ScheduledTask>
    suspend fun getScheduledTask(id: String): ScheduledTask?
    suspend fun findActiveByDedupKey(dedupKey: String): ScheduledTask?
    suspend fun upsertScheduledTask(task: ScheduledTask)
    suspend fun tryMarkRunning(
        id: String,
        expectedStatus: ScheduledTaskStatus,
        startedAt: Long
    ): Boolean {
        val current = getScheduledTask(id) ?: return false
        if (current.status != expectedStatus || current.status == ScheduledTaskStatus.RUNNING) {
            return false
        }
        upsertScheduledTask(
            current.copy(
                status = ScheduledTaskStatus.RUNNING,
                lastError = null,
                updatedAt = startedAt
            )
        )
        return true
    }
    suspend fun updateWorkRequestId(id: String, workRequestId: String) {
        val current = getScheduledTask(id) ?: return
        upsertScheduledTask(current.copy(workRequestId = workRequestId))
    }
    suspend fun deleteScheduledTask(id: String)
    fun observeExecutions(limit: Int = 50): Flow<List<ScheduledTaskExecutionRecord>>
    fun observeExecutionsForTask(taskId: String): Flow<List<ScheduledTaskExecutionRecord>>
    suspend fun getRecentExecutionsSnapshot(limit: Int = 50): List<ScheduledTaskExecutionRecord> = emptyList()
    suspend fun recordExecution(record: ScheduledTaskExecutionRecord)
    suspend fun pruneExecutionsKeepingLatest(keepCount: Int = 100): Int = 0
    suspend fun clearAll()
}

interface ReliabilityRepository {
    fun observeImprovementCandidates(): Flow<List<ImprovementCandidate>>
    suspend fun getImprovementCandidatesSnapshot(): List<ImprovementCandidate>
    suspend fun getCandidate(id: String): ImprovementCandidate?
    suspend fun upsertCandidate(candidate: ImprovementCandidate)
    suspend fun deleteCandidate(id: String)
    fun observeReliabilitySnapshots(limit: Int = 20): Flow<List<ReliabilitySnapshot>>
    suspend fun getLatestSnapshot(): ReliabilitySnapshot?
    suspend fun recordSnapshot(snapshot: ReliabilitySnapshot)
    suspend fun clearAll()
}

interface CustomProviderRepository {
    fun observeProviders(): Flow<List<CustomProviderConfig>>
    suspend fun getProvidersSnapshot(): List<CustomProviderConfig>
    suspend fun getProvider(id: String): CustomProviderConfig?
    suspend fun upsertProvider(config: CustomProviderConfig)
    suspend fun deleteProvider(id: String)

    fun observeAllModels(): Flow<List<CustomModelEntry>>
    fun observeModelsForProvider(providerId: String): Flow<List<CustomModelEntry>>
    suspend fun getModelsForProvider(providerId: String): List<CustomModelEntry>
    suspend fun getModel(providerId: String, modelId: String): CustomModelEntry?
    suspend fun upsertModel(entry: CustomModelEntry)
    suspend fun upsertModels(entries: List<CustomModelEntry>)
    suspend fun deleteModel(id: String)
    suspend fun clearAll()
}
