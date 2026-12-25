package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id LIMIT 1")
    suspend fun getConversation(id: String): ConversationEntity?

    @Upsert
    suspend fun upsertConversation(entity: ConversationEntity)

    @Query("UPDATE conversations SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, updatedAt: Long)

    @Query("UPDATE conversations SET providerType = :providerType, modelId = :modelId, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateProvider(id: String, providerType: String, modelId: String, updatedAt: Long)

    @Query("UPDATE conversations SET lastMessagePreview = :preview, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updatePreview(id: String, preview: String, updatedAt: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversations")
    suspend fun deleteAll()
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    fun observeMessages(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC")
    suspend fun getMessagesSnapshot(conversationId: String): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(entity: MessageEntity)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND timestamp > :timestampExclusive")
    suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long)

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
}

@Dao
interface UsageDao {
    @Query("SELECT * FROM usage_records ORDER BY timestamp DESC LIMIT 250")
    fun observeUsageRecords(): Flow<List<UsageRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUsage(entity: UsageRecordEntity)

    @Query("DELETE FROM usage_records")
    suspend fun clearAll()
}

@Dao
interface TaskDao {
    @Query("SELECT * FROM tasks ORDER BY updatedAt DESC")
    fun observeTasks(): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    suspend fun getTask(id: String): TaskEntity?

    @Query("SELECT COUNT(*) FROM tasks")
    suspend fun count(): Int

    @Upsert
    suspend fun upsertTask(entity: TaskEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(entities: List<TaskEntity>)

    @Query("UPDATE tasks SET status = :status, errorDetail = :errorDetail, updatedAt = :updatedAt WHERE id = :taskId")
    suspend fun updateStatus(taskId: String, status: String, errorDetail: String?, updatedAt: Long)

    @Query("UPDATE tasks SET status = :status, completedSteps = :completedSteps, summaryOutput = :summaryOutput, errorDetail = :errorDetail, updatedAt = :updatedAt WHERE id = :taskId")
    suspend fun updateProgress(
        taskId: String,
        status: String,
        completedSteps: Int,
        summaryOutput: String?,
        errorDetail: String?,
        updatedAt: Long
    )

    @Query("UPDATE tasks SET status = 'PAUSED', recoveredAfterRestart = 1, errorDetail = :note, updatedAt = :updatedAt WHERE status IN ('RUNNING', 'ACTIVE') AND isDemoData = 0")
    suspend fun recoverRunningTasks(note: String, updatedAt: Long): Int

    @Query("DELETE FROM tasks WHERE id = :taskId")
    suspend fun deleteById(taskId: String)
}

@Dao
interface ToolExecutionStepDao {
    @Query("SELECT * FROM tool_execution_steps WHERE taskId = :taskId ORDER BY stepIndex ASC")
    fun observeStepsForTask(taskId: String): Flow<List<ToolExecutionStepEntity>>

    @Query("SELECT * FROM tool_execution_steps WHERE taskId = :taskId ORDER BY stepIndex ASC")
    suspend fun getStepsForTask(taskId: String): List<ToolExecutionStepEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStep(entity: ToolExecutionStepEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSteps(entities: List<ToolExecutionStepEntity>)

    @Query("DELETE FROM tool_execution_steps WHERE taskId = :taskId")
    suspend fun deleteByTask(taskId: String)

    @Query("DELETE FROM tool_execution_steps")
    suspend fun clearAll()
}

@Dao
interface NotificationHistoryDao {
    @Query("SELECT * FROM notification_history ORDER BY timestamp DESC LIMIT 100")
    fun observeNotifications(): Flow<List<NotificationRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: NotificationRecordEntity)

    @Query("DELETE FROM notification_history")
    suspend fun clearAll()
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY isPinned DESC, updatedAt DESC")
    fun observeMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY isPinned DESC, updatedAt DESC")
    suspend fun getAllMemoriesSnapshot(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE id = :id LIMIT 1")
    suspend fun getMemoryById(id: String): MemoryEntity?

    @Query("SELECT COUNT(*) FROM memories")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(entity: MemoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<MemoryEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(entities: List<MemoryEntity>)

    @Query("UPDATE memories SET accessCount = accessCount + 1, lastAccessedAt = :accessedAt WHERE id = :id")
    suspend fun recordAccess(id: String, accessedAt: Long)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM memories WHERE category = :category")
    suspend fun deleteByCategory(category: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()

    @Query("SELECT * FROM rejected_memories ORDER BY rejectedAt DESC")
    suspend fun getRejectedSignatures(): List<RejectedMemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRejectedSignature(entity: RejectedMemoryEntity)

    @Query("DELETE FROM rejected_memories")
    suspend fun clearRejectedSignatures()
}

@Dao
interface ActivityLogDao {
    @Query("SELECT * FROM activity_logs ORDER BY timestamp DESC LIMIT 200")
    fun observeLogs(): Flow<List<ActivityLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(entity: ActivityLogEntity)

    @Query("DELETE FROM activity_logs WHERE id NOT IN (SELECT id FROM activity_logs ORDER BY timestamp DESC LIMIT :keepCount)")
    suspend fun pruneOlderThanCount(keepCount: Int): Int

    @Query("DELETE FROM activity_logs")
    suspend fun clearAll()
}
