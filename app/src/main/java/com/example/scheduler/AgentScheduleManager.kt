package com.example.scheduler

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ScheduleCreationResult(
    val task: ScheduledTask,
    val deduplicated: Boolean,
    val workEnqueued: Boolean,
    val message: String
)

/**
 * High-level manager for creating, updating, pausing, resuming, cancelling, and triggering
 * WorkManager-backed background tasks with strict duplicate-prevention and safety boundaries.
 */
class AgentScheduleManager(
    private val context: Context,
    private val scheduledTaskRepository: ScheduledTaskRepository,
    private val triggerEngine: TaskTriggerEngine,
    private val executionCoordinator: BackgroundExecutionCoordinator,
    private val preferencesRepository: PreferencesRepository,
    private val activityRepository: ActivityRepository
) {
    suspend fun scheduleTask(
        title: String,
        goalOrCommand: String,
        triggerType: ScheduledTriggerType = ScheduledTriggerType.ONE_TIME,
        intervalMinutes: Long = ScheduledTask.DEFAULT_PERIODIC_INTERVAL_MINUTES,
        initialDelayMinutes: Long = 1L,
        constraints: ScheduleConstraintSpec = ScheduleConstraintSpec(),
        requiresApprovalBeforeExecution: Boolean = true
    ): ScheduleCreationResult {
        val cleanGoal = SecretRedactor.redact(goalOrCommand.trim())
        val cleanTitle = SecretRedactor.redact(
            title.trim().ifBlank { cleanGoal.take(42) }
        )
        require(cleanGoal.isNotEmpty()) { "Scheduled goal cannot be blank." }

        val safeInterval = if (triggerType == ScheduledTriggerType.ONE_TIME) {
            0L
        } else {
            intervalMinutes.coerceAtLeast(ScheduledTask.MIN_PERIODIC_INTERVAL_MINUTES)
        }
        val safeDelay = initialDelayMinutes.coerceAtLeast(0L)
        val dedupKey = ScheduledTask.buildDedupKey(cleanGoal, triggerType, safeInterval)

        val existing = scheduledTaskRepository.findActiveByDedupKey(dedupKey)
        if (existing != null) {
            val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
            val bgEnabled = prefs?.backgroundExecutionEnabled ?: true
            val refreshed = existing.copy(
                title = cleanTitle,
                constraints = constraints,
                requiresApprovalBeforeExecution = requiresApprovalBeforeExecution,
                updatedAt = System.currentTimeMillis()
            )
            scheduledTaskRepository.upsertScheduledTask(refreshed)
            val enqueued = if (bgEnabled && refreshed.status == ScheduledTaskStatus.SCHEDULED) {
                enqueueWork(refreshed, replaceExisting = true)
            } else false
            return ScheduleCreationResult(
                task = refreshed,
                deduplicated = true,
                workEnqueued = enqueued,
                message = "Updated existing active schedule \"${refreshed.title}\" (duplicate prevented)."
            )
        }

        val now = System.currentTimeMillis()
        val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
        val bgEnabled = prefs?.backgroundExecutionEnabled ?: true
        val initialStatus = if (bgEnabled) ScheduledTaskStatus.SCHEDULED else ScheduledTaskStatus.PAUSED
        val taskId = UUID.randomUUID().toString()
        val nextRunAt = triggerEngine.computeNextRunAt(triggerType, safeInterval, safeDelay, now)

        var task = ScheduledTask(
            id = taskId,
            title = cleanTitle,
            goalOrCommand = cleanGoal,
            triggerType = triggerType,
            status = initialStatus,
            intervalMinutes = safeInterval,
            initialDelayMinutes = safeDelay,
            constraints = constraints,
            requiresApprovalBeforeExecution = requiresApprovalBeforeExecution,
            dedupKey = dedupKey,
            nextRunAt = if (bgEnabled) nextRunAt else null,
            createdAt = now,
            updatedAt = now
        )

        scheduledTaskRepository.upsertScheduledTask(task)

        var enqueuedReqId: String? = null
        val enqueued = if (bgEnabled) {
            enqueueWork(task, replaceExisting = true) { reqId ->
                enqueuedReqId = reqId
            }
        } else false

        if (enqueuedReqId != null) {
            scheduledTaskRepository.updateWorkRequestId(task.id, enqueuedReqId)
            task = task.copy(workRequestId = enqueuedReqId)
        }
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "Task Scheduled",
                description = "${task.title} (${task.triggerType.label}, ${task.constraints.summary()})",
                status = ActivityStatus.INFO,
                timestamp = now
            )
        )

        val note = if (bgEnabled) {
            "Scheduled \"${task.title}\" (${task.triggerType.label})."
        } else {
            "Saved \"${task.title}\" as Paused because background automation is disabled in Settings."
        }
        return ScheduleCreationResult(
            task = task,
            deduplicated = false,
            workEnqueued = enqueued,
            message = note
        )
    }

    suspend fun pauseSchedule(id: String): ScheduledTask? {
        val existing = scheduledTaskRepository.getScheduledTask(id) ?: return null
        if (existing.status.isTerminal) return existing
        cancelWork(existing.id)
        val updated = existing.copy(
            status = ScheduledTaskStatus.PAUSED,
            updatedAt = System.currentTimeMillis()
        )
        scheduledTaskRepository.upsertScheduledTask(updated)
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "Schedule Paused",
                description = "Paused \"${updated.title}\".",
                status = ActivityStatus.INFO,
                timestamp = System.currentTimeMillis()
            )
        )
        return updated
    }

    suspend fun resumeSchedule(id: String): ScheduledTask? {
        val existing = scheduledTaskRepository.getScheduledTask(id) ?: return null
        if (existing.status == ScheduledTaskStatus.CANCELLED) return existing
        val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
        val bgEnabled = prefs?.backgroundExecutionEnabled ?: true
        val now = System.currentTimeMillis()
        var resumed = existing.copy(
            status = if (bgEnabled) ScheduledTaskStatus.SCHEDULED else ScheduledTaskStatus.PAUSED,
            nextRunAt = if (bgEnabled) {
                triggerEngine.computeNextRunAt(
                    existing.triggerType,
                    existing.intervalMinutes,
                    existing.initialDelayMinutes,
                    now
                )
            } else null,
            lastError = if (bgEnabled) null else "Enable background automation in Settings to run automatically.",
            updatedAt = now
        )
        scheduledTaskRepository.upsertScheduledTask(resumed)
        var enqueuedReqId: String? = null
        if (bgEnabled) {
            enqueueWork(resumed, replaceExisting = true) { reqId ->
                enqueuedReqId = reqId
            }
        }
        if (enqueuedReqId != null) {
            scheduledTaskRepository.updateWorkRequestId(resumed.id, enqueuedReqId)
            resumed = resumed.copy(workRequestId = enqueuedReqId)
        }
        return resumed
    }

    suspend fun cancelSchedule(id: String): ScheduledTask? {
        val existing = scheduledTaskRepository.getScheduledTask(id) ?: return null
        cancelWork(existing.id)
        val updated = existing.copy(
            status = ScheduledTaskStatus.CANCELLED,
            nextRunAt = null,
            updatedAt = System.currentTimeMillis()
        )
        scheduledTaskRepository.upsertScheduledTask(updated)
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "Schedule Cancelled",
                description = "Cancelled \"${updated.title}\".",
                status = ActivityStatus.INFO,
                timestamp = System.currentTimeMillis()
            )
        )
        return updated
    }

    suspend fun deleteSchedule(id: String) {
        cancelWork(id)
        scheduledTaskRepository.deleteScheduledTask(id)
    }

    suspend fun runNow(id: String): BackgroundExecutionOutcome {
        return executionCoordinator.executeScheduledTask(id, triggeredByWorker = false)
    }

    suspend fun ensureEnqueuedIfEligible(task: ScheduledTask): Boolean {
        if (task.status != ScheduledTaskStatus.SCHEDULED) return false
        return enqueueWork(task, replaceExisting = false)
    }

    suspend fun pauseAllActiveDueToSetting() {
        val active = scheduledTaskRepository.getAllScheduledTasks()
            .filter { it.status == ScheduledTaskStatus.SCHEDULED }
        active.forEach { pauseSchedule(it.id) }
    }

    private fun enqueueWork(
        task: ScheduledTask,
        replaceExisting: Boolean,
        onRequestId: (String) -> Unit = {}
    ): Boolean {
        val workManager = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return false
        val data = Data.Builder()
            .putString(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID, task.id)
            .build()
        val wmConstraints = triggerEngine.toWorkManagerConstraints(task.constraints)
        val uniqueName = uniqueWorkName(task.id)
        val tag = workTag(task.id)

        return runCatching {
            when (task.triggerType) {
                ScheduledTriggerType.ONE_TIME -> {
                    val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
                        .setInputData(data)
                        .setConstraints(wmConstraints)
                        .setInitialDelay(task.initialDelayMinutes.coerceAtLeast(0L), TimeUnit.MINUTES)
                        .addTag(tag)
                        .build()
                    onRequestId(req.id.toString())
                    workManager.enqueueUniqueWork(
                        uniqueName,
                        if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                        req
                    )
                }

                ScheduledTriggerType.PERIODIC,
                ScheduledTriggerType.CONSTRAINT_BASED -> {
                    val safeInterval = task.intervalMinutes.coerceAtLeast(ScheduledTask.MIN_PERIODIC_INTERVAL_MINUTES)
                    val remainingDelayMs = task.nextRunAt?.let { it - System.currentTimeMillis() }
                        ?: (task.initialDelayMinutes.coerceAtLeast(0L) * 60_000L)
                    val builder = PeriodicWorkRequestBuilder<ScheduledTaskWorker>(
                        safeInterval,
                        TimeUnit.MINUTES
                    )
                        .setInputData(data)
                        .setConstraints(wmConstraints)
                        .addTag(tag)
                    if (remainingDelayMs > 0L) {
                        builder.setInitialDelay(remainingDelayMs, TimeUnit.MILLISECONDS)
                    }
                    val req = builder.build()
                    onRequestId(req.id.toString())
                    workManager.enqueueUniquePeriodicWork(
                        uniqueName,
                        if (replaceExisting) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
                        req
                    )
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun cancelWork(taskId: String) {
        val workManager = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
        runCatching {
            workManager.cancelUniqueWork(uniqueWorkName(taskId))
            workManager.cancelAllWorkByTag(workTag(taskId))
        }
    }

    companion object {
        fun uniqueWorkName(taskId: String) = "nova_schedule_$taskId"
        fun workTag(taskId: String) = "nova_tag_$taskId"
    }
}
