package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "tool_health")
data class ToolHealthEntity(
    @PrimaryKey val toolId: String,
    val totalAttempts: Int,
    val successCount: Int,
    val failureCount: Int,
    val timeoutCount: Int,
    val consecutiveFailures: Int,
    val lastSuccessAt: Long?,
    val lastFailureAt: Long?,
    val lastFailureReason: String?,
    val averageLatencyMs: Long,
    val updatedAt: Long
)

@Dao
interface ToolHealthDao {
    @Query("SELECT * FROM tool_health ORDER BY toolId ASC")
    fun observeAll(): Flow<List<ToolHealthEntity>>

    @Query("SELECT * FROM tool_health ORDER BY toolId ASC")
    suspend fun getAll(): List<ToolHealthEntity>

    @Query("SELECT * FROM tool_health WHERE toolId = :toolId LIMIT 1")
    suspend fun getByToolId(toolId: String): ToolHealthEntity?

    @Upsert
    suspend fun upsert(entity: ToolHealthEntity)

    @Query("DELETE FROM tool_health")
    suspend fun clearAll()
}
