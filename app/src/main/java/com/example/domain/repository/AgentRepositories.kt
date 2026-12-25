package com.example.domain.repository

import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import kotlinx.coroutines.flow.Flow

interface AgentRepository {
    fun observeRuns(): Flow<List<AgentRun>>
    fun observeRun(runId: String): Flow<AgentRun?>
    fun observeSteps(runId: String): Flow<List<AgentPlanStep>>
    fun observeEvents(runId: String): Flow<List<AgentEventRecord>>

    suspend fun getRun(runId: String): AgentRun?
    suspend fun getSteps(runId: String): List<AgentPlanStep>
    suspend fun getEvents(runId: String): List<AgentEventRecord>

    suspend fun upsertRun(run: AgentRun)
    suspend fun upsertStep(step: AgentPlanStep)
    suspend fun upsertSteps(steps: List<AgentPlanStep>)
    suspend fun replaceSteps(runId: String, steps: List<AgentPlanStep>)
    suspend fun appendEvent(event: AgentEventRecord)

    suspend fun recoverInterruptedRuns(): Int
    suspend fun deleteRun(runId: String)
    suspend fun clearAll()
}
