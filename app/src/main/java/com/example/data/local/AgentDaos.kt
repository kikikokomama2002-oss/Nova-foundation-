package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AgentRunDao {
    @Query("SELECT * FROM agent_runs ORDER BY updatedAt DESC")
    fun observeRuns(): Flow<List<AgentRunEntity>>

    @Query("SELECT * FROM agent_runs WHERE id = :runId LIMIT 1")
    fun observeRun(runId: String): Flow<AgentRunEntity?>

    @Query("SELECT * FROM agent_runs WHERE id = :runId LIMIT 1")
    suspend fun getRun(runId: String): AgentRunEntity?

    @Upsert
    suspend fun upsertRun(entity: AgentRunEntity)

    @Query(
        """
        UPDATE agent_runs
        SET state = 'PAUSED',
            recoveredAfterRestart = 1,
            stopReason = :reason,
            updatedAt = :updatedAt
        WHERE state IN ('PLANNING', 'VALIDATING', 'RUNNING', 'RETRYING', 'REPLANNING', 'VERIFYING')
        """
    )
    suspend fun recoverInterruptedRuns(reason: String, updatedAt: Long): Int

    @Query("DELETE FROM agent_runs WHERE id = :runId")
    suspend fun deleteById(runId: String)

    @Query("DELETE FROM agent_runs")
    suspend fun clearAll()
}

@Dao
interface AgentStepDao {
    @Query("SELECT * FROM agent_steps WHERE runId = :runId ORDER BY orderIndex ASC")
    fun observeSteps(runId: String): Flow<List<AgentStepEntity>>

    @Query("SELECT * FROM agent_steps WHERE runId = :runId ORDER BY orderIndex ASC")
    suspend fun getSteps(runId: String): List<AgentStepEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStep(entity: AgentStepEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSteps(entities: List<AgentStepEntity>)

    @Query("UPDATE agent_steps SET status = 'UNCERTAIN_AFTER_RESTART', errorDetail = :note WHERE status IN ('RUNNING', 'RETRYING')")
    suspend fun markInFlightStepsUncertain(note: String): Int

    @Query("DELETE FROM agent_steps WHERE runId = :runId")
    suspend fun deleteByRun(runId: String)

    @Transaction
    suspend fun replaceSteps(runId: String, entities: List<AgentStepEntity>) {
        deleteByRun(runId)
        if (entities.isNotEmpty()) upsertSteps(entities)
    }

    @Query("DELETE FROM agent_steps")
    suspend fun clearAll()
}

@Dao
interface AgentEventDao {
    @Query("SELECT * FROM agent_events WHERE runId = :runId ORDER BY timestamp DESC")
    fun observeEvents(runId: String): Flow<List<AgentEventEntity>>

    @Query("SELECT * FROM agent_events WHERE runId = :runId ORDER BY timestamp ASC")
    suspend fun getEvents(runId: String): List<AgentEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(entity: AgentEventEntity)

    @Query("DELETE FROM agent_events")
    suspend fun clearAll()
}
