package com.example.data.repository

import com.example.data.local.ActivityLogDao
import com.example.data.local.ActivityLogEntity
import com.example.data.local.MemoryDao
import com.example.data.local.MemoryEntity
import com.example.data.local.NotificationHistoryDao
import com.example.data.local.NotificationRecordEntity
import com.example.data.local.RejectedMemoryEntity
import com.example.data.local.TaskDao
import com.example.data.local.TaskEntity
import com.example.data.local.ToolExecutionStepDao
import com.example.data.local.ToolExecutionStepEntity
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.NotificationRecord
import com.example.domain.model.NovaTask
import com.example.domain.model.RejectedMemorySignature
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ToolStepStatus
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolExecutionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomTaskRepository(
    private val taskDao: TaskDao
) : TaskRepository {
    override fun observeTasks(): Flow<List<NovaTask>> =
        taskDao.observeTasks().map { list -> list.map { it.toDomain() } }

    override suspend fun getTask(taskId: String): NovaTask? =
        taskDao.getTask(taskId)?.toDomain()

    override suspend fun upsertTask(task: NovaTask) = taskDao.upsertTask(task.toEntity())

    override suspend fun updateTaskStatus(taskId: String, status: TaskStatus, errorDetail: String?) =
        taskDao.updateStatus(taskId, status.name, errorDetail, System.currentTimeMillis())

    override suspend fun updateTaskProgress(
        taskId: String,
        status: TaskStatus,
        completedSteps: Int,
        summaryOutput: String?,
        errorDetail: String?
    ) {
        taskDao.updateProgress(
            taskId = taskId,
            status = status.name,
            completedSteps = completedSteps,
            summaryOutput = summaryOutput,
            errorDetail = errorDetail,
            updatedAt = System.currentTimeMillis()
        )
    }

    override suspend fun recoverInterruptedTasks(): Int =
        taskDao.recoverRunningTasks(
            note = "Paused safely after app restart. Review before resuming.",
            updatedAt = System.currentTimeMillis()
        )

    override suspend fun deleteTask(taskId: String) = taskDao.deleteById(taskId)

    private fun TaskEntity.toDomain() = NovaTask(
        id = id,
        title = title,
        description = description,
        status = TaskStatus.fromStorageName(status),
        category = category,
        createdAt = createdAt,
        updatedAt = updatedAt,
        isDemoData = isDemoData,
        errorDetail = errorDetail,
        riskLevel = ToolRiskLevel.entries.find { it.name == riskLevel } ?: ToolRiskLevel.LOW,
        requiredPermissionIds = requiredPermissionsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() },
        estimatedSteps = estimatedSteps,
        completedSteps = completedSteps,
        sourceConversationId = sourceConversationId,
        summaryOutput = summaryOutput,
        recoveredAfterRestart = recoveredAfterRestart
    )

    private fun NovaTask.toEntity() = TaskEntity(
        id = id,
        title = title,
        description = description,
        status = status.name,
        category = category,
        createdAt = createdAt,
        updatedAt = updatedAt,
        isDemoData = isDemoData,
        errorDetail = errorDetail,
        riskLevel = riskLevel.name,
        requiredPermissionsCsv = requiredPermissionIds.joinToString(","),
        estimatedSteps = estimatedSteps,
        completedSteps = completedSteps,
        sourceConversationId = sourceConversationId,
        summaryOutput = summaryOutput,
        recoveredAfterRestart = recoveredAfterRestart
    )
}

class RoomToolExecutionRepository(
    private val stepDao: ToolExecutionStepDao
) : ToolExecutionRepository {
    override fun observeStepsForTask(taskId: String): Flow<List<ToolExecutionStep>> =
        stepDao.observeStepsForTask(taskId).map { list -> list.map { it.toDomain() } }

    override suspend fun getStepsForTask(taskId: String): List<ToolExecutionStep> =
        stepDao.getStepsForTask(taskId).map { it.toDomain() }

    override suspend fun upsertStep(step: ToolExecutionStep) = stepDao.upsertStep(step.toEntity())

    override suspend fun upsertSteps(steps: List<ToolExecutionStep>) =
        stepDao.upsertSteps(steps.map { it.toEntity() })

    override suspend fun deleteStepsForTask(taskId: String) = stepDao.deleteByTask(taskId)

    override suspend fun clearAll() = stepDao.clearAll()

    private fun ToolExecutionStepEntity.toDomain() = ToolExecutionStep(
        id = id,
        taskId = taskId,
        stepIndex = stepIndex,
        toolId = toolId,
        toolName = toolName,
        argumentsJson = argumentsJson,
        status = ToolStepStatus.entries.find { it.name == status } ?: ToolStepStatus.PENDING,
        riskLevel = ToolRiskLevel.entries.find { it.name == riskLevel } ?: ToolRiskLevel.LOW,
        requiresApproval = requiresApproval,
        resultSummary = resultSummary,
        errorMessage = errorMessage,
        startedAt = startedAt,
        finishedAt = finishedAt
    )

    private fun ToolExecutionStep.toEntity() = ToolExecutionStepEntity(
        id = id,
        taskId = taskId,
        stepIndex = stepIndex,
        toolId = toolId,
        toolName = toolName,
        argumentsJson = argumentsJson,
        status = status.name,
        riskLevel = riskLevel.name,
        requiresApproval = requiresApproval,
        resultSummary = resultSummary,
        errorMessage = errorMessage,
        startedAt = startedAt,
        finishedAt = finishedAt
    )
}

class RoomNotificationHistoryRepository(
    private val dao: NotificationHistoryDao
) : NotificationHistoryRepository {
    override fun observeNotifications(): Flow<List<NotificationRecord>> =
        dao.observeNotifications().map { list -> list.map { it.toDomain() } }

    override suspend fun recordNotification(record: NotificationRecord) = dao.insert(record.toEntity())

    override suspend fun clearAll() = dao.clearAll()

    private fun NotificationRecordEntity.toDomain() = NotificationRecord(
        id = id,
        sourcePackage = sourcePackage,
        title = title,
        body = body,
        timestamp = timestamp,
        isLocalNova = isLocalNova
    )

    private fun NotificationRecord.toEntity() = NotificationRecordEntity(
        id = id,
        sourcePackage = sourcePackage,
        title = title,
        body = body,
        timestamp = timestamp,
        isLocalNova = isLocalNova
    )
}

class RoomMemoryRepository(
    private val memoryDao: MemoryDao
) : MemoryRepository {
    override fun observeMemories(): Flow<List<MemoryRecord>> =
        memoryDao.observeMemories().map { list -> list.map { it.toDomain() } }

    override suspend fun getAllMemoriesSnapshot(): List<MemoryRecord> =
        memoryDao.getAllMemoriesSnapshot().map { it.toDomain() }

    override suspend fun getMemoryById(id: String): MemoryRecord? =
        memoryDao.getMemoryById(id)?.toDomain()

    override suspend fun upsertMemory(record: MemoryRecord) = memoryDao.upsertMemory(record.toEntity())

    override suspend fun upsertMemories(records: List<MemoryRecord>) {
        if (records.isNotEmpty()) {
            memoryDao.upsertAll(records.map { it.toEntity() })
        }
    }

    override suspend fun deleteMemory(id: String) = memoryDao.deleteById(id)

    override suspend fun deleteMemoriesByCategory(category: MemoryCategory) =
        memoryDao.deleteByCategory(category.name)

    override suspend fun deleteAllMemories() = memoryDao.deleteAll()

    override suspend fun recordAccess(id: String, accessedAt: Long) =
        memoryDao.recordAccess(id, accessedAt)

    override suspend fun getRejectedSignatures(): List<RejectedMemorySignature> =
        memoryDao.getRejectedSignatures().map {
            RejectedMemorySignature(
                signatureHash = it.signatureHash,
                normalizedText = it.normalizedText,
                category = MemoryCategory.fromStorageName(it.category),
                reason = it.reason,
                rejectedAt = it.rejectedAt
            )
        }

    override suspend fun saveRejectedSignature(signature: RejectedMemorySignature) =
        memoryDao.upsertRejectedSignature(
            RejectedMemoryEntity(
                signatureHash = signature.signatureHash,
                normalizedText = signature.normalizedText,
                category = signature.category.name,
                reason = signature.reason,
                rejectedAt = signature.rejectedAt
            )
        )

    override suspend fun clearRejectedSignatures() = memoryDao.clearRejectedSignatures()

    private fun MemoryEntity.toDomain(): MemoryRecord {
        val cat = MemoryCategory.fromStorageName(category)
        val resolvedHash = contentHash.ifBlank { MemoryRecord.computeSignatureHash(cat, title, content) }
        return MemoryRecord(
            id = id,
            title = title,
            content = content,
            category = cat,
            createdAt = createdAt,
            updatedAt = updatedAt,
            isPinned = isPinned,
            isDemoData = isDemoData,
            provenance = MemoryProvenance.fromStorageName(provenance),
            confirmationStatus = MemoryConfirmationStatus.fromStorageName(confirmationStatus),
            privacyLevel = MemoryPrivacyLevel.fromStorageName(privacyLevel),
            confidence = confidence.coerceIn(0f, 1f),
            relevanceWeight = relevanceWeight.coerceAtLeast(0.1f),
            tags = decodeStringList(tagsJson),
            projectId = projectId,
            sourceConversationId = sourceConversationId,
            sourceTaskId = sourceTaskId,
            sourceSummary = sourceSummary,
            accessCount = accessCount,
            lastAccessedAt = lastAccessedAt,
            positiveFeedbackCount = positiveFeedbackCount,
            negativeFeedbackCount = negativeFeedbackCount,
            expiresAt = expiresAt,
            conflictGroupId = conflictGroupId,
            conflictingMemoryIds = decodeStringList(conflictingIdsJson),
            mergedFromIds = decodeStringList(mergedFromIdsJson),
            isConsolidated = isConsolidated,
            contentHash = resolvedHash
        )
    }

    private fun MemoryRecord.toEntity() = MemoryEntity(
        id = id,
        title = title,
        content = content,
        category = category.name,
        createdAt = createdAt,
        updatedAt = updatedAt,
        isPinned = isPinned,
        isDemoData = isDemoData,
        provenance = provenance.name,
        confirmationStatus = confirmationStatus.name,
        privacyLevel = privacyLevel.name,
        confidence = confidence.coerceIn(0f, 1f),
        relevanceWeight = relevanceWeight.coerceAtLeast(0.1f),
        tagsJson = encodeStringList(tags),
        projectId = projectId,
        sourceConversationId = sourceConversationId,
        sourceTaskId = sourceTaskId,
        sourceSummary = sourceSummary,
        accessCount = accessCount,
        lastAccessedAt = lastAccessedAt,
        positiveFeedbackCount = positiveFeedbackCount,
        negativeFeedbackCount = negativeFeedbackCount,
        expiresAt = expiresAt,
        conflictGroupId = conflictGroupId,
        conflictingIdsJson = encodeStringList(conflictingMemoryIds),
        mergedFromIdsJson = encodeStringList(mergedFromIds),
        isConsolidated = isConsolidated,
        contentHash = contentHash.ifBlank { MemoryRecord.computeSignatureHash(category, title, content) }
    )

    private fun encodeStringList(values: List<String>): String {
        val clean = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return "[]"
        val arr = org.json.JSONArray()
        clean.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun decodeStringList(json: String): List<String> {
        if (json.isBlank() || json == "[]") return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(json)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrDefault(emptyList())
    }
}

class RoomActivityRepository(
    private val activityLogDao: ActivityLogDao
) : ActivityRepository {
    override fun observeActivityLogs(): Flow<List<ActivityLog>> =
        activityLogDao.observeLogs().map { list -> list.map { it.toDomain() } }

    override suspend fun log(entry: ActivityLog) = activityLogDao.insertLog(entry.toEntity())

    override suspend fun pruneOlderThanCount(keepCount: Int): Int =
        activityLogDao.pruneOlderThanCount(keepCount)

    override suspend fun clearAll() = activityLogDao.clearAll()

    private fun ActivityLogEntity.toDomain() = ActivityLog(
        id = id,
        action = action,
        description = description,
        status = ActivityStatus.entries.find { it.name == status } ?: ActivityStatus.INFO,
        timestamp = timestamp,
        taskId = taskId,
        errorDetail = errorDetail
    )

    private fun ActivityLog.toEntity() = ActivityLogEntity(
        id = id,
        action = action,
        description = description,
        status = status.name,
        timestamp = timestamp,
        taskId = taskId,
        errorDetail = errorDetail
    )
}
