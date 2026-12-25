package com.example.data.repository

import com.example.data.local.ConversationDao
import com.example.data.local.ConversationEntity
import com.example.data.local.MessageDao
import com.example.data.local.MessageEntity
import com.example.data.local.UsageDao
import com.example.data.local.UsageRecordEntity
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.Conversation
import com.example.domain.model.MessageDeliveryState
import com.example.domain.model.UsageRecord
import com.example.domain.model.UsageSummary
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.UsageRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

class RoomConversationRepository(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao
) : ConversationRepository {

    override fun observeConversations(): Flow<List<Conversation>> =
        conversationDao.observeConversations().map { list -> list.map { it.toDomain() } }

    override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> =
        messageDao.observeMessages(conversationId).map { list -> list.map { it.toDomain() } }

    override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> =
        messageDao.getMessagesSnapshot(conversationId).map { it.toDomain() }

    override suspend fun createConversation(
        title: String,
        providerType: AiProviderType,
        modelId: String
    ): Conversation {
        val now = System.currentTimeMillis()
        val entity = ConversationEntity(
            id = UUID.randomUUID().toString(),
            title = title.ifBlank { "New Session" },
            providerType = providerType.name,
            modelId = modelId,
            createdAt = now,
            updatedAt = now,
            lastMessagePreview = ""
        )
        conversationDao.upsertConversation(entity)
        return entity.toDomain()
    }

    override suspend fun updateConversationTitle(conversationId: String, title: String) {
        conversationDao.updateTitle(conversationId, title.take(64), System.currentTimeMillis())
    }

    override suspend fun updateConversationProvider(
        conversationId: String,
        providerType: AiProviderType,
        modelId: String
    ) {
        conversationDao.updateProvider(
            id = conversationId,
            providerType = providerType.name,
            modelId = modelId,
            updatedAt = System.currentTimeMillis()
        )
    }

    override suspend fun upsertMessage(message: ChatMessage) {
        messageDao.upsertMessage(message.toEntity())
        val preview = if (message.content.isNotBlank()) {
            message.content.replace("\n", " ").take(96)
        } else {
            message.errorMessage?.take(96).orEmpty()
        }
        conversationDao.updatePreview(
            id = message.conversationId,
            preview = preview,
            updatedAt = message.timestamp
        )
    }

    override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {
        messageDao.deleteMessagesAfter(conversationId, timestampExclusive)
    }

    override suspend fun deleteConversation(conversationId: String) {
        conversationDao.deleteById(conversationId)
    }

    override suspend fun deleteAllConversations() {
        conversationDao.deleteAll()
    }

    private fun ConversationEntity.toDomain() = Conversation(
        id = id,
        title = title,
        providerType = AiProviderType.fromStorageName(providerType),
        modelId = modelId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastMessagePreview = lastMessagePreview
    )

    private fun MessageEntity.toDomain() = ChatMessage(
        id = id,
        conversationId = conversationId,
        role = ChatRole.entries.find { it.name == role } ?: ChatRole.USER,
        content = content,
        timestamp = timestamp,
        deliveryState = MessageDeliveryState.entries.find { it.name == deliveryState }
            ?: MessageDeliveryState.SENT,
        errorMessage = errorMessage,
        modelUsed = modelUsed,
        providerUsed = providerUsed?.let { AiProviderType.fromStorageName(it) }
    )

    private fun ChatMessage.toEntity() = MessageEntity(
        id = id,
        conversationId = conversationId,
        role = role.name,
        content = content,
        timestamp = timestamp,
        deliveryState = deliveryState.name,
        errorMessage = errorMessage,
        modelUsed = modelUsed,
        providerUsed = providerUsed?.name
    )
}

class RoomUsageRepository(
    private val usageDao: UsageDao
) : UsageRepository {
    override fun observeUsageRecords(): Flow<List<UsageRecord>> =
        usageDao.observeUsageRecords().map { list -> list.map { it.toDomain() } }

    override fun observeUsageSummary(): Flow<UsageSummary> =
        observeUsageRecords().map { records ->
            var inputSum = 0
            var outputSum = 0
            var totalSum = 0
            var withReported = 0
            for (r in records) {
                if (!r.isEstimated && (r.inputTokens != null || r.outputTokens != null || r.totalTokens != null)) {
                    withReported += 1
                    inputSum += r.inputTokens ?: 0
                    outputSum += r.outputTokens ?: 0
                    totalSum += r.totalTokens ?: ((r.inputTokens ?: 0) + (r.outputTokens ?: 0))
                }
            }
            UsageSummary(
                totalRequests = records.size,
                successfulRequests = records.count { it.success },
                failedRequests = records.count { !it.success },
                reportedInputTokens = inputSum,
                reportedOutputTokens = outputSum,
                reportedTotalTokens = totalSum,
                requestsWithReportedUsage = withReported
            )
        }

    override suspend fun recordUsage(record: UsageRecord) {
        usageDao.insertUsage(record.toEntity())
    }

    override suspend fun clearAll() {
        usageDao.clearAll()
    }

    private fun UsageRecordEntity.toDomain() = UsageRecord(
        id = id,
        providerType = AiProviderType.fromStorageName(providerType),
        modelId = modelId,
        timestamp = timestamp,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        totalTokens = totalTokens,
        isEstimated = isEstimated,
        success = success,
        streamingMode = streamingMode,
        estimatedCostUsd = estimatedCostUsd
    )

    private fun UsageRecord.toEntity() = UsageRecordEntity(
        id = id,
        providerType = providerType.name,
        modelId = modelId,
        timestamp = timestamp,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        totalTokens = totalTokens,
        isEstimated = isEstimated,
        success = success,
        streamingMode = streamingMode,
        estimatedCostUsd = estimatedCostUsd
    )
}
