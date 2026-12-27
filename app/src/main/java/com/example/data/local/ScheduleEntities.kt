package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "scheduled_tasks",
    indices = [
        Index(value = ["status"]),
        Index(value = ["dedupKey"]),
        Index(value = ["updatedAt"])
    ]
)
data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val goalOrCommand: String,
    val triggerType: String,
    val status: String,
    val intervalMinutes: Long,
    val initialDelayMinutes: Long,
    val requiresUnmeteredNetwork: Boolean,
    val requiresCharging: Boolean,
    val requiresBatteryNotLow: Boolean,
    val requiresApprovalBeforeExecution: Boolean,
    val dedupKey: String,
    val workRequestId: String?,
    val nextRunAt: Long?,
    val lastRunAt: Long?,
    val lastRunSummary: String?,
    val lastError: String?,
    val lastAgentRunId: String?,
    val runCount: Int,
    val failureCount: Int,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "scheduled_task_executions",
    foreignKeys = [
        ForeignKey(
            entity = ScheduledTaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["scheduledTaskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["scheduledTaskId"]),
        Index(value = ["finishedAt"])
    ]
)
data class ScheduledTaskExecutionEntity(
    @PrimaryKey val id: String,
    val scheduledTaskId: String,
    val scheduledTaskTitle: String,
    val status: String,
    val startedAt: Long,
    val finishedAt: Long,
    val summary: String,
    val errorMessage: String?,
    val agentRunId: String?,
    val notificationPosted: Boolean
)

@Dao
interface ScheduledTaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ScheduledTaskEntity>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduledTaskEntity?

    @Query("SELECT * FROM scheduled_tasks WHERE dedupKey = :dedupKey AND status IN ('SCHEDULED', 'RUNNING', 'AWAITING_APPROVAL', 'PAUSED') LIMIT 1")
    suspend fun findActiveByDedupKey(dedupKey: String): ScheduledTaskEntity?

    @Upsert
    suspend fun upsert(entity: ScheduledTaskEntity)

    @Query(
        "UPDATE scheduled_tasks SET status = 'RUNNING', lastError = NULL, updatedAt = :startedAt " +
            "WHERE id = :id AND status = :expectedStatus AND status != 'RUNNING'"
    )
    suspend fun tryTransitionToRunning(id: String, expectedStatus: String, startedAt: Long): Int

    @Query("UPDATE scheduled_tasks SET workRequestId = :workRequestId WHERE id = :id")
    suspend fun updateWorkRequestId(id: String, workRequestId: String): Int

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM scheduled_tasks")
    suspend fun clearAll()
}

@Dao
interface ScheduledTaskExecutionDao {
    @Query("SELECT * FROM scheduled_task_executions ORDER BY finishedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ScheduledTaskExecutionEntity>>

    @Query("SELECT * FROM scheduled_task_executions WHERE scheduledTaskId = :taskId ORDER BY finishedAt DESC LIMIT 50")
    fun observeForTask(taskId: String): Flow<List<ScheduledTaskExecutionEntity>>

    @Query("SELECT * FROM scheduled_task_executions ORDER BY finishedAt DESC LIMIT :limit")
    suspend fun getRecentSnapshot(limit: Int): List<ScheduledTaskExecutionEntity>

    @Upsert
    suspend fun upsert(entity: ScheduledTaskExecutionEntity)

    @Query("DELETE FROM scheduled_task_executions WHERE id NOT IN (SELECT id FROM scheduled_task_executions ORDER BY finishedAt DESC LIMIT :keepCount)")
    suspend fun pruneOlderThanCount(keepCount: Int): Int

    @Query("DELETE FROM scheduled_task_executions")
    suspend fun clearAll()
}
