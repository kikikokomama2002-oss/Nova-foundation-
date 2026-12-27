package com.example.scheduler

import com.example.agent.AgentOrchestrator
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed interface BackgroundExecutionOutcome {
    data class Succeeded(val task: ScheduledTask, val record: ScheduledTaskExecutionRecord) : BackgroundExecutionOutcome
    data class AwaitingApproval(val task: ScheduledTask, val record: ScheduledTaskExecutionRecord) : BackgroundExecutionOutcome
    data class Paused(val task: ScheduledTask, val record: ScheduledTaskExecutionRecord) : BackgroundExecutionOutcome
    data class StillRunning(val taskId: String, val agentRunId: String?, val reason: String) : BackgroundExecutionOutcome
    data class Skipped(val reason: String, val retryLater: Boolean = false) : BackgroundExecutionOutcome
    data class Failed(val reason: String, val retryLater: Boolean = false) : BackgroundExecutionOutcome
}

/**
 * Executes a persisted [ScheduledTask] inside WorkManager or immediate user-triggered runs.
 * Strictly enforces:
 * - Single in-flight execution per scheduled task (in-process guard + atomic DB claim).
 * - Verified completion only: partial, unverified, paused, approval-gated, cancelled, failed,
 *   and nonterminal/RUNNING agent runs can never be reported as completed/succeeded.
 * - Completion notifications are posted exclusively after verified success.
 */
class BackgroundExecutionCoordinator(
    private val scheduledTaskRepository: ScheduledTaskRepository,
    private val agentOrchestrator: AgentOrchestrator,
    private val preferencesRepository: PreferencesRepository,
    private val credentialRepository: CredentialRepository,
    private val activityRepository: ActivityRepository,
    private val triggerEngine: TaskTriggerEngine,
    private val notificationCoordinator: NotificationCoordinator
) {
    private val inFlightTaskIds = ConcurrentHashMap.newKeySet<String>()

    suspend fun executeScheduledTask(
        scheduledTaskId: String,
        triggeredByWorker: Boolean
    ): BackgroundExecutionOutcome {
        if (!inFlightTaskIds.add(scheduledTaskId)) {
            val active = scheduledTaskRepository.getScheduledTask(scheduledTaskId)
            return BackgroundExecutionOutcome.StillRunning(
                taskId = scheduledTaskId,
                agentRunId = active?.lastAgentRunId,
                reason = "Schedule is already running."
            )
        }

        try {
            val task = scheduledTaskRepository.getScheduledTask(scheduledTaskId)
                ?: return BackgroundExecutionOutcome.Failed("Scheduled task not found.")

            val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
            val backgroundEnabled = prefs?.backgroundExecutionEnabled ?: true
            val redactLogs = prefs?.privacyRedactLogs ?: true

            val now = System.currentTimeMillis()
            when (val evaluation = triggerEngine.evaluateEligibility(
                task = task,
                backgroundExecutionEnabled = backgroundEnabled,
                triggeredByWorker = triggeredByWorker,
                now = now
            )) {
                is TriggerEvaluation.Eligible -> Unit
                is TriggerEvaluation.SkipDuplicate -> {
                    if (task.status == ScheduledTaskStatus.RUNNING) {
                        return BackgroundExecutionOutcome.StillRunning(
                            taskId = task.id,
                            agentRunId = task.lastAgentRunId,
                            reason = evaluation.reason
                        )
                    }
                    recordSkipped(task, ScheduledExecutionStatus.SKIPPED_DUPLICATE, evaluation.reason, now)
                    return BackgroundExecutionOutcome.Skipped(evaluation.reason, retryLater = false)
                }
                is TriggerEvaluation.SkipConstraint -> {
                    recordSkipped(task, ScheduledExecutionStatus.SKIPPED_CONSTRAINT, evaluation.reason, now)
                    return BackgroundExecutionOutcome.Skipped(evaluation.reason, retryLater = true)
                }
                is TriggerEvaluation.SkipDisabled -> {
                    scheduledTaskRepository.upsertScheduledTask(
                        task.copy(status = ScheduledTaskStatus.PAUSED, lastError = evaluation.reason, updatedAt = now)
                    )
                    return BackgroundExecutionOutcome.Skipped(evaluation.reason, retryLater = false)
                }
                is TriggerEvaluation.SkipStatus -> {
                    return BackgroundExecutionOutcome.Skipped(evaluation.reason, retryLater = false)
                }
            }

            val startedAt = System.currentTimeMillis()
            val claimed = scheduledTaskRepository.tryMarkRunning(task.id, task.status, startedAt)
            if (!claimed) {
                val latest = scheduledTaskRepository.getScheduledTask(task.id)
                return if (latest?.status == ScheduledTaskStatus.RUNNING) {
                    BackgroundExecutionOutcome.StillRunning(
                        taskId = task.id,
                        agentRunId = latest.lastAgentRunId,
                        reason = "Schedule is already running."
                    )
                } else {
                    BackgroundExecutionOutcome.Skipped(
                        reason = "Schedule state changed concurrently before execution started.",
                        retryLater = false
                    )
                }
            }

            return executeClaimedTask(
                task = task,
                startedAt = startedAt,
                prefsConfig = prefs?.aiConfig ?: AiProviderConfig(),
                redactLogs = redactLogs
            )
        } finally {
            inFlightTaskIds.remove(scheduledTaskId)
        }
    }

    private suspend fun executeClaimedTask(
        task: ScheduledTask,
        startedAt: Long,
        prefsConfig: AiProviderConfig,
        redactLogs: Boolean
    ): BackgroundExecutionOutcome {
        return try {
            val customAgentId = prefsConfig.agentCustomProviderId?.takeIf { it.isNotBlank() }
                ?: prefsConfig.activeCustomProviderId?.takeIf { it.isNotBlank() }
            val apiKey = runCatching {
                if (!customAgentId.isNullOrBlank()) {
                    credentialRepository.getCustomApiKey(customAgentId)
                } else {
                    credentialRepository.getApiKey(prefsConfig.providerType)
                }
            }.getOrNull()

            val run = agentOrchestrator.startGoal(
                goal = task.goalOrCommand,
                config = prefsConfig,
                apiKey = apiKey,
                privacyRedactLogs = redactLogs,
                autoExecute = !task.requiresApprovalBeforeExecution
            )

            val finishedAt = System.currentTimeMillis()
            val safeSummary = SecretRedactor.redact(
                run.finalReportSummary ?: run.stopReason ?: "Agent run status: ${run.state.label}"
            )

            when (run.state) {
                AgentTaskState.WAITING_FOR_APPROVAL,
                AgentTaskState.WAITING_FOR_USER_INTERACTION -> {
                    handleAwaitingApproval(task, run, startedAt, finishedAt)
                }

                AgentTaskState.PLAN_READY -> {
                    if (task.requiresApprovalBeforeExecution) {
                        handleAwaitingApproval(task, run, startedAt, finishedAt)
                    } else {
                        val err = "Agent run stopped at ${run.state.label} without executing."
                        handleFailure(
                            task = task,
                            run = run,
                            startedAt = startedAt,
                            finishedAt = finishedAt,
                            summary = safeSummary,
                            errorMessage = err,
                            targetStatus = ScheduledTaskStatus.NEEDS_RECOVERY
                        )
                    }
                }

                AgentTaskState.PAUSED -> {
                    if (task.requiresApprovalBeforeExecution || !run.clarificationQuestion.isNullOrBlank()) {
                        handleAwaitingApproval(task, run, startedAt, finishedAt)
                    } else {
                        handlePaused(task, run, startedAt, finishedAt, safeSummary)
                    }
                }

                AgentTaskState.COMPLETED -> {
                    if (run.verificationStatus == AgentVerificationStatus.VERIFIED_SUCCESS) {
                        handleVerifiedSuccess(task, run, startedAt, finishedAt, safeSummary)
                    } else {
                        val err = "Agent run completed without verified success (${run.verificationStatus.label})."
                        handleFailure(
                            task = task,
                            run = run,
                            startedAt = startedAt,
                            finishedAt = finishedAt,
                            summary = safeSummary,
                            errorMessage = err,
                            targetStatus = ScheduledTaskStatus.NEEDS_RECOVERY
                        )
                    }
                }

                AgentTaskState.PARTIALLY_COMPLETED -> {
                    val err = SecretRedactor.redact(
                        "Partial completion (${run.verificationStatus.label}): ${run.stopReason ?: safeSummary}"
                    )
                    handleFailure(
                        task = task,
                        run = run,
                        startedAt = startedAt,
                        finishedAt = finishedAt,
                        summary = safeSummary,
                        errorMessage = err,
                        targetStatus = ScheduledTaskStatus.NEEDS_RECOVERY
                    )
                }

                AgentTaskState.CANCELLED -> {
                    handleCancelled(task, run, startedAt, finishedAt, safeSummary)
                }

                AgentTaskState.FAILED -> {
                    val err = SecretRedactor.redact(run.stopReason ?: "Scheduled execution failed.")
                    val newFailures = task.failureCount + 1
                    val nextStatus = if (task.triggerType == ScheduledTriggerType.ONE_TIME || newFailures >= 3) {
                        ScheduledTaskStatus.FAILED
                    } else {
                        ScheduledTaskStatus.SCHEDULED
                    }
                    handleFailure(
                        task = task,
                        run = run,
                        startedAt = startedAt,
                        finishedAt = finishedAt,
                        summary = safeSummary,
                        errorMessage = err,
                        targetStatus = nextStatus
                    )
                }

                AgentTaskState.RUNNING -> {
                    val reason = SecretRedactor.redact(
                        "Underlying agent run ${run.id.take(8)} is still running and has not reached a terminal state."
                    )
                    scheduledTaskRepository.upsertScheduledTask(
                        task.copy(
                            status = ScheduledTaskStatus.RUNNING,
                            lastRunAt = finishedAt,
                            lastRunSummary = "Agent run still ${run.state.label}.",
                            lastError = reason,
                            lastAgentRunId = run.id,
                            updatedAt = finishedAt
                        )
                    )
                    logAudit(
                        action = "Scheduled Task Still Running",
                        detail = "${task.title}: $reason",
                        status = ActivityStatus.PENDING
                    )
                    BackgroundExecutionOutcome.StillRunning(task.id, run.id, reason)
                }

                AgentTaskState.CREATED,
                AgentTaskState.PLANNING,
                AgentTaskState.VALIDATING,
                AgentTaskState.RETRYING,
                AgentTaskState.REPLANNING,
                AgentTaskState.VERIFYING -> {
                    val reason = SecretRedactor.redact(
                        "Underlying agent run ${run.id.take(8)} remained nonterminal (${run.state.label})."
                    )
                    handleFailure(
                        task = task,
                        run = run,
                        startedAt = startedAt,
                        finishedAt = finishedAt,
                        summary = safeSummary,
                        errorMessage = reason,
                        targetStatus = ScheduledTaskStatus.NEEDS_RECOVERY
                    )
                }
            }
        } catch (ce: CancellationException) {
            val finishedAt = System.currentTimeMillis()
            val err = "Background execution was cancelled before completion."
            scheduledTaskRepository.upsertScheduledTask(
                task.copy(
                    status = ScheduledTaskStatus.NEEDS_RECOVERY,
                    lastRunAt = finishedAt,
                    lastError = err,
                    updatedAt = finishedAt
                )
            )
            scheduledTaskRepository.recordExecution(
                ScheduledTaskExecutionRecord(
                    id = UUID.randomUUID().toString(),
                    scheduledTaskId = task.id,
                    scheduledTaskTitle = task.title,
                    status = ScheduledExecutionStatus.CANCELLED,
                    startedAt = startedAt,
                    finishedAt = finishedAt,
                    summary = err,
                    errorMessage = ce.message?.let { SecretRedactor.redact(it) },
                    notificationPosted = false
                )
            )
            logAudit("Scheduled Worker Cancelled", "${task.title}: $err", ActivityStatus.INFO)
            throw ce
        } catch (t: Throwable) {
            val finishedAt = System.currentTimeMillis()
            val err = SecretRedactor.redact(t.message ?: "Unexpected worker error.")
            scheduledTaskRepository.upsertScheduledTask(
                task.copy(
                    status = ScheduledTaskStatus.FAILED,
                    lastRunAt = finishedAt,
                    lastError = err,
                    failureCount = task.failureCount + 1,
                    updatedAt = finishedAt
                )
            )
            scheduledTaskRepository.recordExecution(
                ScheduledTaskExecutionRecord(
                    id = UUID.randomUUID().toString(),
                    scheduledTaskId = task.id,
                    scheduledTaskTitle = task.title,
                    status = ScheduledExecutionStatus.FAILED,
                    startedAt = startedAt,
                    finishedAt = finishedAt,
                    summary = "Worker execution threw an exception.",
                    errorMessage = err,
                    notificationPosted = false
                )
            )
            logAudit("Scheduled Worker Error", "${task.title}: $err", ActivityStatus.FAILED, err)
            BackgroundExecutionOutcome.Failed(err, retryLater = false)
        }
    }

    private suspend fun handleAwaitingApproval(
        task: ScheduledTask,
        run: AgentRun,
        startedAt: Long,
        finishedAt: Long
    ): BackgroundExecutionOutcome {
        val approvalReason = run.stopReason
            ?: if (task.requiresApprovalBeforeExecution) {
                "Planned ${task.title}; awaiting your approval before running."
            } else {
                "Approval or clarification needed before continuing."
            }
        val safeReason = SecretRedactor.redact(approvalReason)
        val posted = notificationCoordinator.notifyApprovalNeeded(
            taskTitle = task.title,
            reason = safeReason,
            agentRunId = run.id
        )
        val updatedTask = task.copy(
            status = ScheduledTaskStatus.AWAITING_APPROVAL,
            lastRunAt = finishedAt,
            lastRunSummary = safeReason,
            lastError = null,
            lastAgentRunId = run.id,
            runCount = task.runCount + 1,
            updatedAt = finishedAt
        )
        scheduledTaskRepository.upsertScheduledTask(updatedTask)
        val record = ScheduledTaskExecutionRecord(
            id = UUID.randomUUID().toString(),
            scheduledTaskId = task.id,
            scheduledTaskTitle = task.title,
            status = ScheduledExecutionStatus.AWAITING_APPROVAL,
            startedAt = startedAt,
            finishedAt = finishedAt,
            summary = safeReason,
            agentRunId = run.id,
            notificationPosted = posted
        )
        scheduledTaskRepository.recordExecution(record)
        logAudit(
            action = "Scheduled Task Needs Approval",
            detail = "${task.title}: $safeReason",
            status = ActivityStatus.PENDING
        )
        return BackgroundExecutionOutcome.AwaitingApproval(updatedTask, record)
    }

    private suspend fun handlePaused(
        task: ScheduledTask,
        run: AgentRun,
        startedAt: Long,
        finishedAt: Long,
        safeSummary: String
    ): BackgroundExecutionOutcome {
        val reason = SecretRedactor.redact(run.stopReason ?: safeSummary)
        val posted = notificationCoordinator.notifyScheduleOutcome(
            taskTitle = task.title,
            summary = reason,
            isError = true,
            taskKey = task.id
        )
        val updatedTask = task.copy(
            status = ScheduledTaskStatus.PAUSED,
            lastRunAt = finishedAt,
            lastRunSummary = safeSummary,
            lastError = reason,
            lastAgentRunId = run.id,
            runCount = task.runCount + 1,
            updatedAt = finishedAt
        )
        scheduledTaskRepository.upsertScheduledTask(updatedTask)
        val record = ScheduledTaskExecutionRecord(
            id = UUID.randomUUID().toString(),
            scheduledTaskId = task.id,
            scheduledTaskTitle = task.title,
            status = ScheduledExecutionStatus.PAUSED,
            startedAt = startedAt,
            finishedAt = finishedAt,
            summary = safeSummary,
            errorMessage = reason,
            agentRunId = run.id,
            notificationPosted = posted
        )
        scheduledTaskRepository.recordExecution(record)
        logAudit(
            action = "Scheduled Task Paused",
            detail = "${task.title}: $reason",
            status = ActivityStatus.PENDING
        )
        return BackgroundExecutionOutcome.Paused(updatedTask, record)
    }

    private suspend fun handleVerifiedSuccess(
        task: ScheduledTask,
        run: AgentRun,
        startedAt: Long,
        finishedAt: Long,
        safeSummary: String
    ): BackgroundExecutionOutcome {
        val nextStatus = if (task.triggerType == ScheduledTriggerType.ONE_TIME) {
            ScheduledTaskStatus.COMPLETED
        } else {
            ScheduledTaskStatus.SCHEDULED
        }
        val nextRun = if (nextStatus == ScheduledTaskStatus.SCHEDULED) {
            triggerEngine.computeNextRunAt(
                triggerType = task.triggerType,
                intervalMinutes = task.intervalMinutes,
                initialDelayMinutes = task.initialDelayMinutes,
                fromMs = finishedAt
            )
        } else null
        val posted = notificationCoordinator.notifyScheduleOutcome(
            taskTitle = task.title,
            summary = safeSummary,
            isError = false,
            taskKey = task.id
        )
        val updatedTask = task.copy(
            status = nextStatus,
            nextRunAt = nextRun,
            lastRunAt = finishedAt,
            lastRunSummary = safeSummary,
            lastError = null,
            lastAgentRunId = run.id,
            runCount = task.runCount + 1,
            updatedAt = finishedAt
        )
        scheduledTaskRepository.upsertScheduledTask(updatedTask)
        val record = ScheduledTaskExecutionRecord(
            id = UUID.randomUUID().toString(),
            scheduledTaskId = task.id,
            scheduledTaskTitle = task.title,
            status = ScheduledExecutionStatus.SUCCEEDED,
            startedAt = startedAt,
            finishedAt = finishedAt,
            summary = safeSummary,
            agentRunId = run.id,
            notificationPosted = posted
        )
        scheduledTaskRepository.recordExecution(record)
        logAudit(
            action = "Scheduled Task Completed",
            detail = "${task.title}: ${safeSummary.take(160)}",
            status = ActivityStatus.SUCCESS
        )
        return BackgroundExecutionOutcome.Succeeded(updatedTask, record)
    }

    private suspend fun handleCancelled(
        task: ScheduledTask,
        run: AgentRun,
        startedAt: Long,
        finishedAt: Long,
        safeSummary: String
    ): BackgroundExecutionOutcome {
        val updatedTask = task.copy(
            status = ScheduledTaskStatus.CANCELLED,
            nextRunAt = null,
            lastRunAt = finishedAt,
            lastRunSummary = safeSummary,
            lastError = run.stopReason?.let { SecretRedactor.redact(it) },
            lastAgentRunId = run.id,
            runCount = task.runCount + 1,
            updatedAt = finishedAt
        )
        scheduledTaskRepository.upsertScheduledTask(updatedTask)
        val record = ScheduledTaskExecutionRecord(
            id = UUID.randomUUID().toString(),
            scheduledTaskId = task.id,
            scheduledTaskTitle = task.title,
            status = ScheduledExecutionStatus.CANCELLED,
            startedAt = startedAt,
            finishedAt = finishedAt,
            summary = safeSummary,
            errorMessage = run.stopReason?.let { SecretRedactor.redact(it) },
            agentRunId = run.id,
            notificationPosted = false
        )
        scheduledTaskRepository.recordExecution(record)
        logAudit(
            action = "Scheduled Task Cancelled",
            detail = "${task.title}: $safeSummary",
            status = ActivityStatus.INFO
        )
        return BackgroundExecutionOutcome.Failed(safeSummary, retryLater = false)
    }

    private suspend fun handleFailure(
        task: ScheduledTask,
        run: AgentRun,
        startedAt: Long,
        finishedAt: Long,
        summary: String,
        errorMessage: String,
        targetStatus: ScheduledTaskStatus
    ): BackgroundExecutionOutcome {
        val safeErr = SecretRedactor.redact(errorMessage)
        val newFailures = task.failureCount + 1
        val posted = notificationCoordinator.notifyScheduleOutcome(
            taskTitle = task.title,
            summary = safeErr,
            isError = true,
            taskKey = task.id
        )
        val updatedTask = task.copy(
            status = targetStatus,
            nextRunAt = if (targetStatus == ScheduledTaskStatus.SCHEDULED) {
                triggerEngine.computeNextRunAt(
                    task.triggerType,
                    task.intervalMinutes,
                    task.initialDelayMinutes,
                    finishedAt
                )
            } else null,
            lastRunAt = finishedAt,
            lastRunSummary = summary,
            lastError = safeErr,
            lastAgentRunId = run.id,
            runCount = task.runCount + 1,
            failureCount = newFailures,
            updatedAt = finishedAt
        )
        scheduledTaskRepository.upsertScheduledTask(updatedTask)
        val record = ScheduledTaskExecutionRecord(
            id = UUID.randomUUID().toString(),
            scheduledTaskId = task.id,
            scheduledTaskTitle = task.title,
            status = ScheduledExecutionStatus.FAILED,
            startedAt = startedAt,
            finishedAt = finishedAt,
            summary = summary,
            errorMessage = safeErr,
            agentRunId = run.id,
            notificationPosted = posted
        )
        scheduledTaskRepository.recordExecution(record)
        logAudit(
            action = "Scheduled Task Failed",
            detail = "${task.title}: $safeErr",
            status = ActivityStatus.FAILED,
            errorDetail = safeErr
        )
        return BackgroundExecutionOutcome.Failed(safeErr, retryLater = false)
    }

    private suspend fun recordSkipped(
        task: ScheduledTask,
        status: ScheduledExecutionStatus,
        reason: String,
        now: Long
    ) {
        scheduledTaskRepository.recordExecution(
            ScheduledTaskExecutionRecord(
                id = UUID.randomUUID().toString(),
                scheduledTaskId = task.id,
                scheduledTaskTitle = task.title,
                status = status,
                startedAt = now,
                finishedAt = now,
                summary = SecretRedactor.redact(reason),
                notificationPosted = false
            )
        )
    }

    private suspend fun logAudit(
        action: String,
        detail: String,
        status: ActivityStatus,
        errorDetail: String? = null
    ) {
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = action,
                description = SecretRedactor.redact(detail),
                status = status,
                timestamp = System.currentTimeMillis(),
                errorDetail = errorDetail?.let { SecretRedactor.redact(it) }
            )
        )
    }
}
