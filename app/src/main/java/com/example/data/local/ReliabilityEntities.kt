package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "improvement_candidates",
    indices = [
        Index(value = ["status"]),
        Index(value = ["targetKey"])
    ]
)
data class ImprovementCandidateEntity(
    @PrimaryKey val id: String,
    val title: String,
    val rationale: String,
    val category: String,
    val targetKey: String,
    val proposedValue: String,
    val expectedBenefit: String,
    val status: String,
    val baselineScore: Int,
    val requiresUserConfirmation: Boolean,
    val statusNote: String?,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "reliability_snapshots",
    indices = [
        Index(value = ["capturedAt"])
    ]
)
data class ReliabilitySnapshotEntity(
    @PrimaryKey val id: String,
    val overallScore: Int,
    val agentSuccessRate: Float,
    val retryRate: Float,
    val replanRate: Float,
    val toolHealthAverage: Int,
    val scheduleSuccessRate: Float,
    val totalRunsEvaluated: Int,
    val totalToolAttempts: Int,
    val summary: String,
    val capturedAt: Long
)

@Dao
interface ImprovementCandidateDao {
    @Query("SELECT * FROM improvement_candidates ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ImprovementCandidateEntity>>

    @Query("SELECT * FROM improvement_candidates ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ImprovementCandidateEntity>

    @Query("SELECT * FROM improvement_candidates WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ImprovementCandidateEntity?

    @Upsert
    suspend fun upsert(entity: ImprovementCandidateEntity)

    @Query("DELETE FROM improvement_candidates WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM improvement_candidates")
    suspend fun clearAll()
}

@Dao
interface ReliabilitySnapshotDao {
    @Query("SELECT * FROM reliability_snapshots ORDER BY capturedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ReliabilitySnapshotEntity>>

    @Query("SELECT * FROM reliability_snapshots ORDER BY capturedAt DESC LIMIT 1")
    suspend fun getLatest(): ReliabilitySnapshotEntity?

    @Upsert
    suspend fun upsert(entity: ReliabilitySnapshotEntity)

    @Query("DELETE FROM reliability_snapshots WHERE id NOT IN (SELECT id FROM reliability_snapshots ORDER BY capturedAt DESC LIMIT :keepCount)")
    suspend fun pruneOlderThanCount(keepCount: Int): Int

    @Query("DELETE FROM reliability_snapshots")
    suspend fun clearAll()
}
