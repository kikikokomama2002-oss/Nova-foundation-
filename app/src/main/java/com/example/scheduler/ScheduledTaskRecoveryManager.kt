package com.example.scheduler

import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ScheduledTaskRepository
import kotlinx.coroutines.flow.first
import java.util.UUID

data class ScheduleRecoveryReport(
    val pausedInterruptedCount: Int,
    val reEnqueuedCount: Int
)

/**
 * Reconciles persisted scheduled tasks safely on app launch or device reboot.
 * Interrupted background runs are paused for user review rather than blindly re-run.
 */
class ScheduledTaskRecoveryManager(
    private val scheduledTaskRepository: ScheduledTaskRepository,
    private val scheduleManager: AgentScheduleManager,
    private val preferencesRepository: PreferencesRepository,
    private val activityRepository: ActivityRepository
) {
    suspend fun reconcileOnStartup(source: String): ScheduleRecoveryReport {
        val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
        val backgroundEnabled = prefs?.backgroundExecutionEnabled ?: true
        val tasks = scheduledTaskRepository.getAllScheduledTasks()
        val now = System.currentTimeMillis()

        var pausedInterrupted = 0
        var reEnqueued = 0

        for (task in tasks) {
            when (task.status) {
                ScheduledTaskStatus.RUNNING -> {
                    pausedInterrupted += 1
                    scheduledTaskRepository.upsertScheduledTask(
                        task.copy(
                            status = ScheduledTaskStatus.NEEDS_RECOVERY,
                            lastError = "Interrupted during previous session ($source). Review before resuming.",
                            updatedAt = now
                        )
                    )
                }

                ScheduledTaskStatus.SCHEDULED -> {
                    if (!backgroundEnabled) {
                        scheduledTaskRepository.upsertScheduledTask(
                            task.copy(
                                status = ScheduledTaskStatus.PAUSED,
                                lastError = "Paused because background automation is disabled.",
                                updatedAt = now
                            )
                        )
                    } else if (
                        task.triggerType == ScheduledTriggerType.PERIODIC ||
                        task.triggerType == ScheduledTriggerType.CONSTRAINT_BASED ||
                        (task.nextRunAt != null && task.nextRunAt > now - 15 * 60_000L)
                    ) {
                        if (scheduleManager.ensureEnqueuedIfEligible(task)) {
                            reEnqueued += 1
                        }
                    } else {
                        scheduledTaskRepository.upsertScheduledTask(
                            task.copy(
                                status = ScheduledTaskStatus.NEEDS_RECOVERY,
                                lastError = "Missed scheduled window while device/app was inactive ($source).",
                                updatedAt = now
                            )
                        )
                    }
                }

                else -> Unit
            }
        }

        if (pausedInterrupted > 0 || reEnqueued > 0) {
            activityRepository.log(
                ActivityLog(
                    id = UUID.randomUUID().toString(),
                    action = "Schedule Recovery ($source)",
                    description = "Reconciled schedules: $reEnqueued re-armed, $pausedInterrupted marked for review.",
                    status = if (pausedInterrupted > 0) ActivityStatus.PENDING else ActivityStatus.INFO,
                    timestamp = now
                )
            )
        }

        return ScheduleRecoveryReport(
            pausedInterruptedCount = pausedInterrupted,
            reEnqueuedCount = reEnqueued
        )
    }
}
