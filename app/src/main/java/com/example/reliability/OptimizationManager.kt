package com.example.reliability

import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.MaintenanceReport
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.memory.LongTermMemoryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Performs bounded background database & memory maintenance off the main thread.
 */
class OptimizationManager(
    private val activityRepository: ActivityRepository,
    private val scheduledTaskRepository: ScheduledTaskRepository,
    private val memoryRepository: MemoryRepository,
    private val longTermMemoryManager: LongTermMemoryManager? = null
) {
    suspend fun runMaintenance(
        maxActivityLogs: Int = DEFAULT_MAX_ACTIVITY_LOGS,
        maxScheduleExecutions: Int = DEFAULT_MAX_SCHEDULE_EXECUTIONS,
        now: Long = System.currentTimeMillis()
    ): MaintenanceReport = withContext(Dispatchers.IO) {
        val prunedLogs = activityRepository.pruneOlderThanCount(maxActivityLogs)
        val prunedExecs = scheduledTaskRepository.pruneExecutionsKeepingLatest(maxScheduleExecutions)

        var expiredRemoved = 0
        val memories = memoryRepository.getAllMemoriesSnapshot()
        for (mem in memories) {
            if (!mem.isPinned && mem.expiresAt != null && mem.expiresAt < now) {
                memoryRepository.deleteMemory(mem.id)
                expiredRemoved += 1
            }
        }

        val consolidated = longTermMemoryManager?.let { manager ->
            runCatching {
                manager.consolidateNow()
                true
            }.getOrDefault(false)
        } ?: false

        val summary = "Maintenance complete: pruned $prunedLogs log(s), $prunedExecs execution record(s), removed $expiredRemoved expired memory entry(s)."
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "Storage & Memory Optimization",
                description = summary,
                status = ActivityStatus.SUCCESS,
                timestamp = now
            )
        )

        MaintenanceReport(
            prunedActivityLogs = prunedLogs,
            prunedScheduleExecutions = prunedExecs,
            expiredMemoriesRemoved = expiredRemoved,
            consolidatedMemories = consolidated,
            summary = summary
        )
    }

    companion object {
        const val DEFAULT_MAX_ACTIVITY_LOGS = 200
        const val DEFAULT_MAX_SCHEDULE_EXECUTIONS = 100
    }
}
