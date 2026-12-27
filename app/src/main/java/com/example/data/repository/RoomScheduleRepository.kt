package com.example.data.repository

import com.example.data.local.ScheduledTaskDao
import com.example.data.local.ScheduledTaskEntity
import com.example.data.local.ScheduledTaskExecutionDao
import com.example.data.local.ScheduledTaskExecutionEntity
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.repository.ScheduledTaskRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomScheduledTaskRepository(
    private val taskDao: ScheduledTaskDao,
    private val executionDao: ScheduledTaskExecutionDao
) : ScheduledTaskRepository {

    override fun observeScheduledTasks(): Flow<List<ScheduledTask>> =
        taskDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getAllScheduledTasks(): List<ScheduledTask> =
        taskDao.getAll().map { it.toDomain() }

    override suspend fun getScheduledTask(id: String): ScheduledTask? =
        taskDao.getById(id)?.toDomain()

    override suspend fun findActiveByDedupKey(dedupKey: String): ScheduledTask? =
        taskDao.findActiveByDedupKey(dedupKey)?.toDomain()

    override suspend fun upsertScheduledTask(task: ScheduledTask) =
        taskDao.upsert(task.toEntity())

    override suspend fun tryMarkRunning(
        id: String,
        expectedStatus: ScheduledTaskStatus,
        startedAt: Long
    ): Boolean = taskDao.tryTransitionToRunning(id, expectedStatus.name, startedAt) > 0

    override suspend fun updateWorkRequestId(id: String, workRequestId: String) {
        taskDao.updateWorkRequestId(id, workRequestId)
    }

    override suspend fun deleteScheduledTask(id: String) =
        taskDao.deleteById(id)

    override fun observeExecutions(limit: Int): Flow<List<ScheduledTaskExecutionRecord>> =
        executionDao.observeRecent(limit).map { rows -> rows.map { it.toDomain() } }

    override fun observeExecutionsForTask(taskId: String): Flow<List<ScheduledTaskExecutionRecord>> =
        executionDao.observeForTask(taskId).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getRecentExecutionsSnapshot(limit: Int): List<ScheduledTaskExecutionRecord> =
        executionDao.getRecentSnapshot(limit).map { it.toDomain() }

    override suspend fun recordExecution(record: ScheduledTaskExecutionRecord) =
        executionDao.upsert(record.toEntity())

    override suspend fun pruneExecutionsKeepingLatest(keepCount: Int): Int =
        executionDao.pruneOlderThanCount(keepCount)

    override suspend fun clearAll() {
        executionDao.clearAll()
        taskDao.clearAll()
    }

    private fun ScheduledTaskEntity.toDomain() = ScheduledTask(
        id = id,
        title = title,
        goalOrCommand = goalOrCommand,
        triggerType = ScheduledTriggerType.fromStorageName(triggerType),
        status = ScheduledTaskStatus.fromStorageName(status),
        intervalMinutes = intervalMinutes,
        initialDelayMinutes = initialDelayMinutes,
        constraints = ScheduleConstraintSpec(
            requiresUnmeteredNetwork = requiresUnmeteredNetwork,
            requiresCharging = requiresCharging,
            requiresBatteryNotLow = requiresBatteryNotLow
        ),
        requiresApprovalBeforeExecution = requiresApprovalBeforeExecution,
        dedupKey = dedupKey,
        workRequestId = workRequestId,
        nextRunAt = nextRunAt,
        lastRunAt = lastRunAt,
        lastRunSummary = lastRunSummary,
        lastError = lastError,
        lastAgentRunId = lastAgentRunId,
        runCount = runCount,
        failureCount = failureCount,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun ScheduledTask.toEntity() = ScheduledTaskEntity(
        id = id,
        title = title,
        goalOrCommand = goalOrCommand,
        triggerType = triggerType.name,
        status = status.name,
        intervalMinutes = intervalMinutes,
        initialDelayMinutes = initialDelayMinutes,
        requiresUnmeteredNetwork = constraints.requiresUnmeteredNetwork,
        requiresCharging = constraints.requiresCharging,
        requiresBatteryNotLow = constraints.requiresBatteryNotLow,
        requiresApprovalBeforeExecution = requiresApprovalBeforeExecution,
        dedupKey = dedupKey,
        workRequestId = workRequestId,
        nextRunAt = nextRunAt,
        lastRunAt = lastRunAt,
        lastRunSummary = lastRunSummary,
        lastError = lastError,
        lastAgentRunId = lastAgentRunId,
        runCount = runCount,
        failureCount = failureCount,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun ScheduledTaskExecutionEntity.toDomain() = ScheduledTaskExecutionRecord(
        id = id,
        scheduledTaskId = scheduledTaskId,
        scheduledTaskTitle = scheduledTaskTitle,
        status = ScheduledExecutionStatus.fromStorageName(status),
        startedAt = startedAt,
        finishedAt = finishedAt,
        summary = summary,
        errorMessage = errorMessage,
        agentRunId = agentRunId,
        notificationPosted = notificationPosted
    )

    private fun ScheduledTaskExecutionRecord.toEntity() = ScheduledTaskExecutionEntity(
        id = id,
        scheduledTaskId = scheduledTaskId,
        scheduledTaskTitle = scheduledTaskTitle,
        status = status.name,
        startedAt = startedAt,
        finishedAt = finishedAt,
        summary = summary,
        errorMessage = errorMessage,
        agentRunId = agentRunId,
        notificationPosted = notificationPosted
    )
}
