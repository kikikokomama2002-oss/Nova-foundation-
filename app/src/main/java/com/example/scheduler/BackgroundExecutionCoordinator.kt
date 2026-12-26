package com.example.scheduler

import com.example.agent.AgentOrchestrator
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AgentTaskState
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
import kotlinx.coroutines.flow.first
import java.util.UUID

sealed interface BackgroundExecutionOutcome {
    data class Succeeded(val task: ScheduledTask, val record: ScheduledTaskExecutionRecord) : BackgroundExecutionOutcome
    data class AwaitingApproval(val task: ScheduledTask, val record: ScheduledTaskExecutionRecord) : BackgroundExecutionOutcome
    data class Skipped(val reason: String, val retryLater: Boolean = false) : BackgroundExecutionOutcome
    data class Failed(val reason: String, val retryLater: Boolean = false) : BackgroundExecutionOutcome
}

/**
 * Executes a persisted [ScheduledTask] inside WorkManager or immediate user-triggered runs.
 * Strictly preserves approval gates: sensitive or approval-gated plans never auto-execute silently.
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
    suspend fun executeScheduledTask(
        scheduledTaskId: String,
        triggeredByWorker: Boolean
    ): BackgroundExecutionOutcome {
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
        scheduledTaskRepository.upsertScheduledTask(
            task.copy(
                status = ScheduledTaskStatus.RUNNING,
                lastError = null,
                updatedAt = startedAt
            )
        )

        return try {
            val aiConfig = prefs?.aiConfig ?: AiProviderConfig()
            val customAgentId = aiConfig.agentCustomProviderId?.takeIf { it.isNotBlank() }
                ?: aiConfig.activeCustomProviderId?.takeIf { it.isNotBlank() }
            val apiKey = runCatching {
                if (!customAgentId.isNullOrBlank()) {
                    credentialRepository.getCustomApiKey(customAgentId)
                } else {
                    credentialRepository.getApiKey(aiConfig.providerType)
                }
            }.getOrNull()

            val run = agentOrchestrator.startGoal(
                goal = task.goalOrCommand,
                config = aiConfig,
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
                AgentTaskState.WAITING_FOR_USER_INTERACTION,
                AgentTaskState.PLAN_READY,
                AgentTaskState.PAUSED -> {
                    val approvalReason = run.stopReason
                        ?: if (task.requiresApprovalBeforeExecution) {
                            "Planned ${task.title}; awaiting your approval before running."
                        } else {
                            "Approval or clarification needed before continuing."
                        }
                    val posted = notificationCoordinator.notifyApprovalNeeded(
                        taskTitle = task.title,
                        reason = approvalReason,
                        agentRunId = run.id
                    )
                    val updatedTask = task.copy(
                        status = ScheduledTaskStatus.AWAITING_APPROVAL,
                        lastRunAt = finishedAt,
                        lastRunSummary = SecretRedactor.redact(approvalReason),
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
                        summary = SecretRedactor.redact(approvalReason),
                        agentRunId = run.id,
                        notificationPosted = posted
                    )
                    scheduledTaskRepository.recordExecution(record)
                    logAudit(
                        action = "Scheduled Task Needs Approval",
                        detail = "${task.title}: $approvalReason",
                        status = ActivityStatus.PENDING
                    )
                    BackgroundExecutionOutcome.AwaitingApproval(updatedTask, record)
                }

                AgentTaskState.COMPLETED,
                AgentTaskState.PARTIALLY_COMPLETED -> {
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
                        isError = false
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
                    BackgroundExecutionOutcome.Succeeded(updatedTask, record)
                }

                AgentTaskState.CANCELLED -> {
                    val updatedTask = task.copy(
                        status = ScheduledTaskStatus.CANCELLED,
                        lastRunAt = finishedAt,
                        lastRunSummary = safeSummary,
                        lastAgentRunId = run.id,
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
                        agentRunId = run.id,
                        notificationPosted = false
                    )
                    scheduledTaskRepository.recordExecution(record)
                    BackgroundExecutionOutcome.Failed(safeSummary, retryLater = false)
                }

                else -> {
                    val err = SecretRedactor.redact(run.stopReason ?: "Scheduled execution failed.")
                    val newFailures = task.failureCount + 1
                    val nextStatus = if (task.triggerType == ScheduledTriggerType.ONE_TIME || newFailures >= 3) {
                        ScheduledTaskStatus.FAILED
                    } else {
                        ScheduledTaskStatus.SCHEDULED
                    }
                    val posted = notificationCoordinator.notifyScheduleOutcome(
                        taskTitle = task.title,
                        summary = err,
                        isError = true
                    )
                    val updatedTask = task.copy(
                        status = nextStatus,
                        nextRunAt = if (nextStatus == ScheduledTaskStatus.SCHEDULED) {
                            triggerEngine.computeNextRunAt(
                                task.triggerType,
                                task.intervalMinutes,
                                task.initialDelayMinutes,
                                finishedAt
                            )
                        } else null,
                        lastRunAt = finishedAt,
                        lastRunSummary = safeSummary,
                        lastError = err,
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
                        summary = safeSummary,
                        errorMessage = err,
                        agentRunId = run.id,
                        notificationPosted = posted
                    )
                    scheduledTaskRepository.recordExecution(record)
                    logAudit(
                        action = "Scheduled Task Failed",
                        detail = "${task.title}: $err",
                        status = ActivityStatus.FAILED,
                        errorDetail = err
                    )
                    BackgroundExecutionOutcome.Failed(err, retryLater = false)
                }
            }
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
