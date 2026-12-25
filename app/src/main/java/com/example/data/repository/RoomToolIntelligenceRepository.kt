package com.example.data.repository

import com.example.data.local.ToolHealthDao
import com.example.data.local.ToolHealthEntity
import com.example.domain.model.ToolHealthRecord
import com.example.domain.repository.ToolHealthRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomToolHealthRepository(
    private val dao: ToolHealthDao
) : ToolHealthRepository {

    override fun observeAllHealth(): Flow<List<ToolHealthRecord>> =
        dao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getAllHealth(): List<ToolHealthRecord> =
        dao.getAll().map { it.toDomain() }

    override suspend fun getHealth(toolId: String): ToolHealthRecord? =
        dao.getByToolId(toolId)?.toDomain()

    override suspend fun upsertHealth(record: ToolHealthRecord) {
        dao.upsert(record.toEntity())
    }

    override suspend fun clearAll() {
        dao.clearAll()
    }

    private fun ToolHealthEntity.toDomain(): ToolHealthRecord = ToolHealthRecord(
        toolId = toolId,
        totalAttempts = totalAttempts,
        successCount = successCount,
        failureCount = failureCount,
        timeoutCount = timeoutCount,
        consecutiveFailures = consecutiveFailures,
        lastSuccessAt = lastSuccessAt,
        lastFailureAt = lastFailureAt,
        lastFailureReason = lastFailureReason,
        averageLatencyMs = averageLatencyMs,
        updatedAt = updatedAt
    )

    private fun ToolHealthRecord.toEntity(): ToolHealthEntity = ToolHealthEntity(
        toolId = toolId,
        totalAttempts = totalAttempts,
        successCount = successCount,
        failureCount = failureCount,
        timeoutCount = timeoutCount,
        consecutiveFailures = consecutiveFailures,
        lastSuccessAt = lastSuccessAt,
        lastFailureAt = lastFailureAt,
        lastFailureReason = lastFailureReason?.let { SecretRedactor.redact(it.take(240)) },
        averageLatencyMs = averageLatencyMs,
        updatedAt = updatedAt
    )
}
