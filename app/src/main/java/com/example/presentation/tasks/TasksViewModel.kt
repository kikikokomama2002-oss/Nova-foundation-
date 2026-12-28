package com.example.presentation.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AgentOrchestrator
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentTaskState
import com.example.domain.model.NovaTask
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolStepStatus
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolExecutionRepository
import com.example.scheduler.AgentScheduleManager
import com.example.scheduler.BackgroundExecutionOutcome
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class TasksDisplayMode(val label: String) {
    TASKS("Task Queue"),
    AGENT("Agent Runs"),
    SCHEDULED("Scheduled")
}

data class TasksUiState(
    val displayMode: TasksDisplayMode = TasksDisplayMode.TASKS,
    val selectedStatus: TaskStatus = TaskStatus.ACTIVE,
    val allTasks: List<NovaTask> = emptyList(),
    val filteredTasks: List<NovaTask> = emptyList(),
    val selectedTaskId: String? = null,
    val selectedTaskSteps: List<ToolExecutionStep> = emptyList(),
    val showPlanDialog: Boolean = false,
    val planDraft: String = "",
    val feedbackMessage: String? = null,
    val runningTaskId: String? = null,
    val agentAvailable: Boolean = false,
    val agentRuns: List<AgentRun> = emptyList(),
    val selectedAgentRunId: String? = null,
    val selectedAgentSteps: List<AgentPlanStep> = emptyList(),
    val selectedAgentEvents: List<AgentEventRecord> = emptyList(),
    val showAgentGoalDialog: Boolean = false,
    val agentGoalDraft: String = "",
    val activeAgentRunId: String? = null,
    val scheduleAvailable: Boolean = false,
    val scheduledTasks: List<ScheduledTask> = emptyList(),
    val scheduledExecutions: List<ScheduledTaskExecutionRecord> = emptyList(),
    val showCreateScheduleDialog: Boolean = false,
    val runningScheduleId: String? = null
) {
    val recoveredCount: Int
        get() = allTasks.count { it.recoveredAfterRestart && !it.status.isTerminal }

    val recoveredAgentCount: Int
        get() = agentRuns.count { it.recoveredAfterRestart && !it.state.isTerminal }

    val needsRecoveryScheduleCount: Int
        get() = scheduledTasks.count { it.status == ScheduledTaskStatus.NEEDS_RECOVERY }

    val selectedTask: NovaTask?
        get() = allTasks.find { it.id == selectedTaskId }

    val awaitingAgentApprovalCount: Int
        get() = agentRuns.count { it.state == AgentTaskState.WAITING_FOR_APPROVAL }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TasksViewModel(
    private val taskRepository: TaskRepository,
    private val toolExecutionRepository: ToolExecutionRepository? = null,
    private val toolExecutionEngine: ToolExecutionEngine? = null,
    private val commandPlanner: CommandPlanner? = null,
    private val preferencesRepository: PreferencesRepository? = null,
    private val agentOrchestrator: AgentOrchestrator? = null,
    private val agentRepository: AgentRepository? = null,
    private val credentialRepository: CredentialRepository? = null,
    private val scheduledTaskRepository: ScheduledTaskRepository? = null,
    private val agentScheduleManager: AgentScheduleManager? = null,
    private val dispatchGateway: com.example.agent.control.ExecutionDispatchGateway? = null
) : ViewModel() {

    private val displayModeFlow = MutableStateFlow(TasksDisplayMode.TASKS)
    private val selectedStatusFlow = MutableStateFlow(TaskStatus.ACTIVE)
    private val selectedTaskIdFlow = MutableStateFlow<String?>(null)
    private val showPlanDialogFlow = MutableStateFlow(false)
    private val planDraftFlow = MutableStateFlow("")
    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val runningTaskIdFlow = MutableStateFlow<String?>(null)

    private val selectedAgentRunIdFlow = MutableStateFlow<String?>(null)
    private val showAgentGoalDialogFlow = MutableStateFlow(false)
    private val agentGoalDraftFlow = MutableStateFlow("")
    private val activeAgentRunIdFlow = MutableStateFlow<String?>(null)

    private val showCreateScheduleDialogFlow = MutableStateFlow(false)
    private val runningScheduleIdFlow = MutableStateFlow<String?>(null)

    private var activeExecutionJob: Job? = null
    private var activeAgentJob: Job? = null

    private val scheduledTasksFlow = scheduledTaskRepository?.observeScheduledTasks() ?: flowOf(emptyList())
    private val scheduledExecutionsFlow = scheduledTaskRepository?.observeExecutions(30) ?: flowOf(emptyList())

    private val scheduleSliceFlow = combine(
        scheduledTasksFlow,
        scheduledExecutionsFlow,
        showCreateScheduleDialogFlow,
        runningScheduleIdFlow
    ) { schedules, executions, showDialog, runningId ->
        ScheduleUiSlice(schedules, executions, showDialog, runningId)
    }

    private val selectedStepsFlow = selectedTaskIdFlow.flatMapLatest { taskId ->
        if (taskId == null || toolExecutionRepository == null) {
            flowOf(emptyList())
        } else {
            toolExecutionRepository.observeStepsForTask(taskId)
        }
    }

    private val agentRunsFlow = agentRepository?.observeRuns()
        ?: agentOrchestrator?.observeRuns()
        ?: flowOf(emptyList())

    private val selectedAgentStepsFlow = selectedAgentRunIdFlow.flatMapLatest { runId ->
        when {
            runId == null -> flowOf(emptyList())
            agentRepository != null -> agentRepository.observeSteps(runId)
            agentOrchestrator != null -> agentOrchestrator.observeSteps(runId)
            else -> flowOf(emptyList())
        }
    }

    private val selectedAgentEventsFlow = selectedAgentRunIdFlow.flatMapLatest { runId ->
        when {
            runId == null -> flowOf(emptyList())
            agentRepository != null -> agentRepository.observeEvents(runId)
            agentOrchestrator != null -> agentOrchestrator.observeEvents(runId)
            else -> flowOf(emptyList())
        }
    }

    private val planSliceFlow = combine(
        showPlanDialogFlow,
        planDraftFlow,
        feedbackFlow,
        runningTaskIdFlow,
        displayModeFlow
    ) { show, draft, feedback, running, mode ->
        PlanUiSlice(show, draft, feedback, running, mode)
    }

    private val agentSliceFlow = combine(
        agentRunsFlow,
        selectedAgentRunIdFlow,
        selectedAgentStepsFlow,
        selectedAgentEventsFlow,
        combine(showAgentGoalDialogFlow, agentGoalDraftFlow, activeAgentRunIdFlow) { show, draft, activeId ->
            Triple(show, draft, activeId)
        }
    ) { runs, selectedId, steps, events, (showDialog, draft, activeId) ->
        AgentUiSlice(runs, selectedId, steps, events, showDialog, draft, activeId)
    }

    val uiState: StateFlow<TasksUiState> = combine(
        taskRepository.observeTasks(),
        selectedStatusFlow,
        selectedTaskIdFlow,
        selectedStepsFlow,
        combine(planSliceFlow, agentSliceFlow, scheduleSliceFlow) { plan, agent, sched ->
            Triple(plan, agent, sched)
        }
    ) { tasks, status, selectedId, steps, (slice, agent, sched) ->
        TasksUiState(
            displayMode = slice.displayMode,
            selectedStatus = status,
            allTasks = tasks,
            filteredTasks = tasks.filter { it.status == status },
            selectedTaskId = selectedId,
            selectedTaskSteps = steps,
            showPlanDialog = slice.showPlanDialog,
            planDraft = slice.planDraft,
            feedbackMessage = slice.feedback,
            runningTaskId = slice.runningTaskId,
            agentAvailable = agentOrchestrator != null || agentRepository != null,
            agentRuns = agent.runs,
            selectedAgentRunId = agent.selectedRunId,
            selectedAgentSteps = agent.steps,
            selectedAgentEvents = agent.events,
            showAgentGoalDialog = agent.showGoalDialog,
            agentGoalDraft = agent.goalDraft,
            activeAgentRunId = agent.activeRunId,
            scheduleAvailable = agentScheduleManager != null || scheduledTaskRepository != null,
            scheduledTasks = sched.tasks,
            scheduledExecutions = sched.executions,
            showCreateScheduleDialog = sched.showDialog,
            runningScheduleId = sched.runningId
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = TasksUiState(
            agentAvailable = agentOrchestrator != null || agentRepository != null,
            scheduleAvailable = agentScheduleManager != null || scheduledTaskRepository != null
        )
    )

    fun selectStatus(status: TaskStatus) {
        selectedStatusFlow.value = status
    }

    fun selectTask(taskId: String?) {
        selectedTaskIdFlow.value = if (selectedTaskIdFlow.value == taskId) null else taskId
    }

    fun openPlanDialog() {
        feedbackFlow.value = null
        showPlanDialogFlow.value = true
    }

    fun dismissPlanDialog() {
        showPlanDialogFlow.value = false
        planDraftFlow.value = ""
    }

    fun updatePlanDraft(text: String) {
        planDraftFlow.value = text
    }

    fun dismissFeedback() {
        feedbackFlow.value = null
    }

    fun createPlanFromDraft() {
        val planner = commandPlanner ?: return
        val clean = planDraftFlow.value.trim()
        if (clean.isEmpty()) return

        viewModelScope.launch {
            val bundle = planner.buildPlanFromCommand(clean)
            taskRepository.upsertTask(bundle.task)
            if (bundle.steps.isNotEmpty()) {
                toolExecutionRepository?.upsertSteps(bundle.steps)
            }
            showPlanDialogFlow.value = false
            planDraftFlow.value = ""
            selectedStatusFlow.value = bundle.task.status
            selectedTaskIdFlow.value = bundle.task.id
            feedbackFlow.value = if (bundle.steps.isEmpty()) {
                "Saved draft task. No matching local tool steps were inferred."
            } else {
                "Planned ${bundle.steps.size} step(s). Review and tap Approve & Execute to run."
            }
        }
    }

    fun approveAndExecuteTask(taskId: String) {
        val engine = toolExecutionEngine ?: return
        val stepsRepo = toolExecutionRepository ?: return
        if (runningTaskIdFlow.value != null) return

        activeExecutionJob = viewModelScope.launch {
            val task = taskRepository.getTask(taskId) ?: return@launch
            val steps = stepsRepo.getStepsForTask(taskId).sortedBy { it.stepIndex }
            if (steps.isEmpty()) {
                taskRepository.updateTaskStatus(
                    taskId,
                    TaskStatus.FAILED,
                    "No executable tool steps attached to this task."
                )
                return@launch
            }

            val redact = runCatching {
                preferencesRepository?.preferencesFlow?.first()?.privacyRedactLogs ?: true
            }.getOrDefault(true)

            runningTaskIdFlow.value = taskId
            selectedStatusFlow.value = TaskStatus.RUNNING
            var completedCount = 0
            val summaries = mutableListOf<String>()

            taskRepository.updateTaskProgress(
                taskId = taskId,
                status = TaskStatus.RUNNING,
                completedSteps = 0,
                summaryOutput = null,
                errorDetail = null
            )

            val controller = agentOrchestrator?.controlPlaneController
            val stepFingerprints = steps.associate { s ->
                s.id to engine.canonicalApprovalFingerprint(s.toolId, CommandPlanner.decodeArgsJson(s.argumentsJson))
            }
            if (controller != null) {
                val kinds = steps.map { s ->
                    com.example.agent.control.ControlPlaneProposal.inferActionKind(
                        s.toolId,
                        CommandPlanner.decodeArgsJson(s.argumentsJson)
                    )
                }.toSet()
                val maxRisk = steps.maxByOrNull { it.riskLevel.ordinal }?.riskLevel
                    ?: com.example.domain.model.ToolRiskLevel.LOW
                val policy = com.example.agent.control.TaskApprovalPolicy(
                    taskId = taskId,
                    approvedObjective = task.title,
                    approvedPlanVersion = 1,
                    allowedActionKinds = com.example.agent.control.TaskApprovalPolicy.DEFAULT_ORDINARY_KINDS,
                    allowedMaxRiskLevel = com.example.domain.model.ToolRiskLevel.MODERATE,
                    approvedStepFingerprints = stepFingerprints
                )
                controller.registerApprovalPolicy(policy)
                controller.syncPlanGeneration(
                    taskId = taskId,
                    objective = task.title,
                    planVersion = 1,
                    stepIds = steps.map { it.id },
                    requiresFinalCommit = kinds.any { it.isFinalCommit },
                    plannedActionKinds = kinds,
                    maxRiskLevel = maxRisk,
                    maxIterations = (steps.size * 2).coerceAtLeast(4),
                    maxDurationMs = 120_000L
                )
            }

            var hasUnverifiedStep = false
            val unverifiedReasons = mutableListOf<String>()

            try {
                for (step in steps) {
                    if (step.status == ToolStepStatus.COMPLETED) {
                        completedCount += 1
                        step.resultSummary?.let { summaries.add(it) }
                        continue
                    }

                    val runningStep = step.copy(
                        status = ToolStepStatus.RUNNING,
                        startedAt = System.currentTimeMillis(),
                        errorMessage = null
                    )
                    stepsRepo.upsertStep(runningStep)

                    val args = CommandPlanner.decodeArgsJson(step.argumentsJson)
                    val fingerprint = stepFingerprints[step.id]
                        ?: engine.canonicalApprovalFingerprint(step.toolId, args)

                    val result: ToolExecutionResult
                    var verificationState: com.example.agent.control.ActionVerificationState? = null
                    var verificationSummary: String? = null
                    var verificationRequiresUser = false

                    if (controller != null) {
                        val actionKind = com.example.agent.control.ControlPlaneProposal.inferActionKind(step.toolId, args)
                        val proposal = com.example.agent.control.ControlPlaneProposal(
                            proposalId = "${step.id}_task_v1",
                            taskId = taskId,
                            stepId = step.id,
                            generation = 1,
                            observationId = null,
                            toolId = step.toolId,
                            description = step.toolName,
                            arguments = args,
                            actionKind = actionKind,
                            targetPackage = args["target_package"],
                            targetDescription = args["target_app"] ?: args["contact"] ?: args["target"],
                            isFinalCommit = actionKind.isFinalCommit,
                            requiresObservation = step.toolId == "ui_automation",
                            riskLevel = step.riskLevel,
                            expectedOutcomeSummary = step.toolName,
                            expectedPackageAfter = args["expected_package_after"],
                            expectedTextAfter = args["expected_text_after"],
                            requiresUserConfirmation = step.requiresApproval,
                            approvedFingerprint = fingerprint,
                            currentFingerprint = fingerprint
                        )
                        val cpOutcome = controller.executeAuthoritativeStep(
                            taskId = taskId,
                            objective = task.title,
                            proposal = proposal,
                            executionContext = ToolExecutionContext(
                                conversationId = task.sourceConversationId,
                                taskId = taskId,
                                stepIndex = step.stepIndex,
                                source = "TASKS_QUEUE_CONTROLLER",
                                userConfirmed = true,
                                privacyRedactLogs = redact,
                                approvedActionFingerprint = fingerprint
                            ),
                            settleDelayMs = if (proposal.requiresObservation) 150L else 0L
                        )
                        verificationState = cpOutcome.verification.state
                        verificationSummary = cpOutcome.verification.summary
                        verificationRequiresUser = cpOutcome.verification.requiresUserAction
                        result = if (!cpOutcome.decision.isAllowed) {
                            when (cpOutcome.decision.verdict) {
                                com.example.agent.control.AdmissionVerdict.REQUIRE_CONFIRMATION ->
                                    ToolExecutionResult.NeedsConfirmation(
                                        toolId = step.toolId,
                                        toolName = step.toolName,
                                        riskLevel = step.riskLevel,
                                        reason = cpOutcome.decision.reason,
                                        parameters = args
                                    )
                                com.example.agent.control.AdmissionVerdict.BLOCKED_BY_CAPABILITY ->
                                    ToolExecutionResult.MissingPermission(
                                        toolId = step.toolId,
                                        missingPermissionIds = emptyList(),
                                        detail = cpOutcome.decision.reason
                                    )
                                else -> ToolExecutionResult.Denied(
                                    reason = cpOutcome.decision.reason
                                )
                            }
                        } else {
                            cpOutcome.dispatch?.rawToolResult ?: ToolExecutionResult.Failed(
                                error = cpOutcome.verification.summary,
                                errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
                            )
                        }
                    } else {
                        val gateway = dispatchGateway
                        result = if (gateway != null) {
                            gateway.dispatchToolAction(
                                request = ToolExecutionRequest(
                                    toolId = step.toolId,
                                    parameters = args,
                                    requestedByConversationId = task.sourceConversationId,
                                    userConfirmed = true,
                                    context = ToolExecutionContext(
                                        conversationId = task.sourceConversationId,
                                        taskId = taskId,
                                        stepIndex = step.stepIndex,
                                        source = com.example.agent.control.ExecutionDispatchGateway.SOURCE_TASKS_QUEUE,
                                        userConfirmed = true,
                                        privacyRedactLogs = redact,
                                        approvedActionFingerprint = fingerprint
                                    )
                                ),
                                sourceTag = com.example.agent.control.ExecutionDispatchGateway.SOURCE_TASKS_QUEUE,
                                taskId = taskId,
                                stepId = step.id,
                                planVersion = 1,
                                objective = task.title
                            )
                        } else {
                            ToolExecutionResult.Failed(
                                error = "ExecutionDispatchGateway unavailable; direct task dispatch is disabled.",
                                errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
                            )
                        }
                    }

                    when (result) {
                        is ToolExecutionResult.Succeeded -> {
                            val outputRequiresUser =
                                result.output[com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY]
                                    ?.equals("true", ignoreCase = true) == true
                            val outputVerifiedFalse =
                                result.output["verified"]?.equals("false", ignoreCase = true) == true
                            val stepVerified = when {
                                verificationState != null ->
                                    verificationState == com.example.agent.control.ActionVerificationState.VERIFIED &&
                                        !verificationRequiresUser && !outputRequiresUser && !outputVerifiedFalse
                                else -> !outputRequiresUser && !outputVerifiedFalse
                            }

                            completedCount += 1
                            val statusPrefix = if (stepVerified) "" else "[Unverified] "
                            summaries.add("${step.toolName}: $statusPrefix${result.summary}")
                            if (!stepVerified) {
                                hasUnverifiedStep = true
                                unverifiedReasons.add(
                                    verificationSummary ?: if (outputRequiresUser) {
                                        "${step.toolName} requires manual confirmation in the target app."
                                    } else {
                                        "${step.toolName} completed without independent verification."
                                    }
                                )
                            }
                            stepsRepo.upsertStep(
                                runningStep.copy(
                                    status = ToolStepStatus.COMPLETED,
                                    resultSummary = "$statusPrefix${result.summary}",
                                    finishedAt = System.currentTimeMillis()
                                )
                            )
                            taskRepository.updateTaskProgress(
                                taskId = taskId,
                                status = TaskStatus.RUNNING,
                                completedSteps = completedCount,
                                summaryOutput = summaries.joinToString("\n")
                            )
                        }

                        is ToolExecutionResult.Cancelled -> {
                            stepsRepo.upsertStep(
                                runningStep.copy(
                                    status = ToolStepStatus.CANCELLED,
                                    errorMessage = result.reason,
                                    finishedAt = System.currentTimeMillis()
                                )
                            )
                            taskRepository.updateTaskProgress(
                                taskId = taskId,
                                status = TaskStatus.CANCELLED,
                                completedSteps = completedCount,
                                summaryOutput = summaries.joinToString("\n").ifBlank { null },
                                errorDetail = result.reason
                            )
                            selectedStatusFlow.value = TaskStatus.CANCELLED
                            feedbackFlow.value = "Task cancelled."
                            return@launch
                        }

                        else -> {
                            val errMsg = when (result) {
                                is ToolExecutionResult.MissingPermission -> result.detail
                                is ToolExecutionResult.Denied -> result.reason
                                is ToolExecutionResult.TimedOut -> "Timed out after ${result.timeoutMs} ms."
                                is ToolExecutionResult.NotImplemented -> "Not implemented (${result.targetPhase})."
                                is ToolExecutionResult.NeedsConfirmation -> result.reason
                                is ToolExecutionResult.Failed -> result.error
                                else -> "Step failed."
                            }
                            stepsRepo.upsertStep(
                                runningStep.copy(
                                    status = ToolStepStatus.FAILED,
                                    errorMessage = errMsg,
                                    finishedAt = System.currentTimeMillis()
                                )
                            )
                            taskRepository.updateTaskProgress(
                                taskId = taskId,
                                status = TaskStatus.FAILED,
                                completedSteps = completedCount,
                                summaryOutput = summaries.joinToString("\n").ifBlank { null },
                                errorDetail = errMsg
                            )
                            selectedStatusFlow.value = TaskStatus.FAILED
                            feedbackFlow.value = "Task paused on step ${step.stepIndex + 1}: $errMsg"
                            return@launch
                        }
                    }
                }

                if (hasUnverifiedStep) {
                    val detail = unverifiedReasons.joinToString(" | ")
                    taskRepository.updateTaskProgress(
                        taskId = taskId,
                        status = TaskStatus.PAUSED,
                        completedSteps = completedCount,
                        summaryOutput = summaries.joinToString("\n"),
                        errorDetail = "Partially completed — verification pending: $detail"
                    )
                    selectedStatusFlow.value = TaskStatus.PAUSED
                    feedbackFlow.value = "Steps ran, but final result could not be verified: $detail"
                } else {
                    taskRepository.updateTaskProgress(
                        taskId = taskId,
                        status = TaskStatus.COMPLETED,
                        completedSteps = completedCount,
                        summaryOutput = summaries.joinToString("\n"),
                        errorDetail = null
                    )
                    selectedStatusFlow.value = TaskStatus.COMPLETED
                    feedbackFlow.value = "Completed and verified $completedCount step(s)."
                }
            } catch (ce: CancellationException) {
                taskRepository.updateTaskStatus(taskId, TaskStatus.PAUSED, "Paused by user.")
                selectedStatusFlow.value = TaskStatus.PAUSED
                throw ce
            } finally {
                runningTaskIdFlow.value = null
            }
        }
    }

    fun pauseTask(taskId: String) {
        if (runningTaskIdFlow.value == taskId) {
            activeExecutionJob?.cancel()
            activeExecutionJob = null
            runningTaskIdFlow.value = null
        }
        viewModelScope.launch {
            taskRepository.updateTaskStatus(taskId, TaskStatus.PAUSED, "Paused by user.")
            selectedStatusFlow.value = TaskStatus.PAUSED
            feedbackFlow.value = "Task paused."
        }
    }

    fun cancelTask(taskId: String) {
        if (runningTaskIdFlow.value == taskId) {
            activeExecutionJob?.cancel()
            activeExecutionJob = null
            runningTaskIdFlow.value = null
        }
        viewModelScope.launch {
            taskRepository.updateTaskStatus(taskId, TaskStatus.CANCELLED, "Cancelled by user.")
            selectedStatusFlow.value = TaskStatus.CANCELLED
            feedbackFlow.value = "Task cancelled."
        }
    }

    fun deleteTask(taskId: String) {
        if (runningTaskIdFlow.value == taskId) {
            activeExecutionJob?.cancel()
            activeExecutionJob = null
            runningTaskIdFlow.value = null
        }
        viewModelScope.launch {
            toolExecutionRepository?.deleteStepsForTask(taskId)
            taskRepository.deleteTask(taskId)
            if (selectedTaskIdFlow.value == taskId) {
                selectedTaskIdFlow.value = null
            }
            feedbackFlow.value = "Task deleted."
        }
    }

    fun setDisplayMode(mode: TasksDisplayMode) {
        displayModeFlow.value = mode
        feedbackFlow.value = null
    }

    fun selectAgentRun(runId: String?) {
        selectedAgentRunIdFlow.value = if (selectedAgentRunIdFlow.value == runId) null else runId
    }

    fun openAgentGoalDialog() {
        feedbackFlow.value = null
        showAgentGoalDialogFlow.value = true
    }

    fun dismissAgentGoalDialog() {
        showAgentGoalDialogFlow.value = false
        agentGoalDraftFlow.value = ""
    }

    fun updateAgentGoalDraft(text: String) {
        agentGoalDraftFlow.value = text
    }

    fun launchAgentGoal() {
        val orchestrator = agentOrchestrator ?: return
        val goal = agentGoalDraftFlow.value.trim()
        if (goal.isEmpty() || activeAgentRunIdFlow.value != null) return

        showAgentGoalDialogFlow.value = false
        agentGoalDraftFlow.value = ""
        displayModeFlow.value = TasksDisplayMode.AGENT

        activeAgentJob = viewModelScope.launch {
            val prefs = runCatching { preferencesRepository?.preferencesFlow?.first() }.getOrNull()
            val config = prefs?.aiConfig ?: com.example.domain.model.AiProviderConfig()
            val apiKey = resolveAgentApiKey(config)
            val redact = prefs?.privacyRedactLogs ?: true

            activeAgentRunIdFlow.value = "starting"
            try {
                val run = orchestrator.startGoal(
                    goal = goal,
                    config = config,
                    apiKey = apiKey,
                    privacyRedactLogs = redact
                )
                selectedAgentRunIdFlow.value = run.id
                feedbackFlow.value = "Agent run: ${run.state.label}" +
                    (run.stopReason?.let { " — $it" }.orEmpty())
            } finally {
                activeAgentRunIdFlow.value = null
            }
        }
    }

    fun approveAgentStep(runId: String, stepId: String) {
        val orchestrator = agentOrchestrator ?: return
        if (activeAgentRunIdFlow.value != null) return
        activeAgentJob = viewModelScope.launch {
            val prefs = runCatching { preferencesRepository?.preferencesFlow?.first() }.getOrNull()
            val config = prefs?.aiConfig ?: com.example.domain.model.AiProviderConfig()
            val apiKey = resolveAgentApiKey(config)
            val redact = prefs?.privacyRedactLogs ?: true
            activeAgentRunIdFlow.value = runId
            try {
                val run = orchestrator.approveStep(runId, stepId, config, apiKey, redact)
                feedbackFlow.value = run?.let { "Agent run: ${it.state.label}" }
            } finally {
                activeAgentRunIdFlow.value = null
            }
        }
    }

    fun denyAgentStep(runId: String, stepId: String) {
        val orchestrator = agentOrchestrator ?: return
        viewModelScope.launch {
            val run = orchestrator.denyStep(runId, stepId)
            feedbackFlow.value = run?.stopReason ?: "Step denied."
        }
    }

    fun pauseAgentRun(runId: String) {
        val orchestrator = agentOrchestrator ?: return
        viewModelScope.launch {
            orchestrator.pauseRun(runId)
            feedbackFlow.value = "Agent pause requested."
        }
    }

    fun resumeAgentRun(runId: String) {
        val orchestrator = agentOrchestrator ?: return
        if (activeAgentRunIdFlow.value != null) return
        activeAgentJob = viewModelScope.launch {
            val prefs = runCatching { preferencesRepository?.preferencesFlow?.first() }.getOrNull()
            val config = prefs?.aiConfig ?: com.example.domain.model.AiProviderConfig()
            val apiKey = resolveAgentApiKey(config)
            val redact = prefs?.privacyRedactLogs ?: true
            activeAgentRunIdFlow.value = runId
            try {
                val run = orchestrator.resumeRun(runId, config, apiKey, redact)
                feedbackFlow.value = run?.let { "Agent run: ${it.state.label}" }
            } finally {
                activeAgentRunIdFlow.value = null
            }
        }
    }

    fun extendAgentBudget(runId: String) {
        val orchestrator = agentOrchestrator ?: return
        if (activeAgentRunIdFlow.value != null) return
        activeAgentJob = viewModelScope.launch {
            val prefs = runCatching { preferencesRepository?.preferencesFlow?.first() }.getOrNull()
            val config = prefs?.aiConfig ?: com.example.domain.model.AiProviderConfig()
            val apiKey = resolveAgentApiKey(config)
            val redact = prefs?.privacyRedactLogs ?: true
            activeAgentRunIdFlow.value = runId
            try {
                val run = orchestrator.extendBudgetAndResume(runId, config, apiKey, redact)
                feedbackFlow.value = run?.let { "Budget extended. Agent run: ${it.state.label}" }
            } finally {
                activeAgentRunIdFlow.value = null
            }
        }
    }

    fun clarifyAgentRun(runId: String, reply: String) {
        val orchestrator = agentOrchestrator ?: return
        val clean = reply.trim()
        if (clean.isEmpty() || activeAgentRunIdFlow.value != null) return
        activeAgentJob = viewModelScope.launch {
            val prefs = runCatching { preferencesRepository?.preferencesFlow?.first() }.getOrNull()
            val config = prefs?.aiConfig ?: com.example.domain.model.AiProviderConfig()
            val apiKey = resolveAgentApiKey(config)
            val redact = prefs?.privacyRedactLogs ?: true
            activeAgentRunIdFlow.value = runId
            try {
                val run = orchestrator.clarifyAndResume(runId, clean, config, apiKey, redact)
                feedbackFlow.value = run?.let { "Clarified. Agent run: ${it.state.label}" }
            } finally {
                activeAgentRunIdFlow.value = null
            }
        }
    }

    fun cancelAgentRun(runId: String) {
        val orchestrator = agentOrchestrator ?: return
        viewModelScope.launch {
            orchestrator.cancelRun(runId)
            feedbackFlow.value = "Agent run cancelled."
        }
    }

    fun deleteAgentRun(runId: String) {
        val orchestrator = agentOrchestrator ?: return
        viewModelScope.launch {
            orchestrator.deleteRun(runId)
            if (selectedAgentRunIdFlow.value == runId) {
                selectedAgentRunIdFlow.value = null
            }
            feedbackFlow.value = "Agent run deleted."
        }
    }

    private fun resolveAgentApiKey(config: com.example.domain.model.AiProviderConfig): String? {
        val customId = config.agentCustomProviderId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomProviderId?.takeIf { it.isNotBlank() }
        return runCatching {
            if (!customId.isNullOrBlank()) {
                credentialRepository?.getCustomApiKey(customId)
            } else {
                credentialRepository?.getApiKey(config.providerType)
            }
        }.getOrNull()
    }

    fun openCreateScheduleDialog() {
        feedbackFlow.value = null
        showCreateScheduleDialogFlow.value = true
    }

    fun dismissCreateScheduleDialog() {
        showCreateScheduleDialogFlow.value = false
    }

    fun createSchedule(
        title: String,
        goal: String,
        triggerType: ScheduledTriggerType,
        intervalMinutes: Long,
        initialDelayMinutes: Long,
        requiresUnmeteredNetwork: Boolean,
        requiresCharging: Boolean,
        requiresBatteryNotLow: Boolean,
        requiresApprovalBeforeExecution: Boolean
    ) {
        val manager = agentScheduleManager ?: return
        if (goal.isBlank()) return
        viewModelScope.launch {
            val outcome = manager.scheduleTask(
                title = title,
                goalOrCommand = goal,
                triggerType = triggerType,
                intervalMinutes = intervalMinutes,
                initialDelayMinutes = initialDelayMinutes,
                constraints = ScheduleConstraintSpec(
                    requiresUnmeteredNetwork = requiresUnmeteredNetwork,
                    requiresCharging = requiresCharging,
                    requiresBatteryNotLow = requiresBatteryNotLow
                ),
                requiresApprovalBeforeExecution = requiresApprovalBeforeExecution
            )
            showCreateScheduleDialogFlow.value = false
            displayModeFlow.value = TasksDisplayMode.SCHEDULED
            feedbackFlow.value = outcome.message
        }
    }

    fun pauseSchedule(id: String) {
        val manager = agentScheduleManager ?: return
        viewModelScope.launch {
            manager.pauseSchedule(id)
            feedbackFlow.value = "Schedule paused."
        }
    }

    fun resumeSchedule(id: String) {
        val manager = agentScheduleManager ?: return
        viewModelScope.launch {
            manager.resumeSchedule(id)
            feedbackFlow.value = "Schedule resumed."
        }
    }

    fun cancelSchedule(id: String) {
        val manager = agentScheduleManager ?: return
        viewModelScope.launch {
            manager.cancelSchedule(id)
            feedbackFlow.value = "Schedule cancelled."
        }
    }

    fun deleteSchedule(id: String) {
        val manager = agentScheduleManager ?: return
        viewModelScope.launch {
            manager.deleteSchedule(id)
            feedbackFlow.value = "Schedule deleted."
        }
    }

    fun runScheduleNow(id: String) {
        val manager = agentScheduleManager ?: return
        if (runningScheduleIdFlow.value != null) return
        viewModelScope.launch {
            runningScheduleIdFlow.value = id
            try {
                when (val outcome = manager.runNow(id)) {
                    is BackgroundExecutionOutcome.Succeeded ->
                        feedbackFlow.value = "Executed \"${outcome.task.title}\"."
                    is BackgroundExecutionOutcome.AwaitingApproval ->
                        feedbackFlow.value = "Paused for approval — review in Agent Runs."
                    is BackgroundExecutionOutcome.Paused ->
                        feedbackFlow.value = "Schedule paused — review details before resuming."
                    is BackgroundExecutionOutcome.StillRunning ->
                        feedbackFlow.value = outcome.reason
                    is BackgroundExecutionOutcome.Skipped ->
                        feedbackFlow.value = outcome.reason
                    is BackgroundExecutionOutcome.Failed ->
                        feedbackFlow.value = outcome.reason
                }
            } finally {
                runningScheduleIdFlow.value = null
            }
        }
    }

    override fun onCleared() {
        activeExecutionJob?.cancel()
        activeAgentJob?.cancel()
        super.onCleared()
    }

    private data class PlanUiSlice(
        val showPlanDialog: Boolean,
        val planDraft: String,
        val feedback: String?,
        val runningTaskId: String?,
        val displayMode: TasksDisplayMode
    )

    private data class AgentUiSlice(
        val runs: List<AgentRun>,
        val selectedRunId: String?,
        val steps: List<AgentPlanStep>,
        val events: List<AgentEventRecord>,
        val showGoalDialog: Boolean,
        val goalDraft: String,
        val activeRunId: String?
    )

    private data class ScheduleUiSlice(
        val tasks: List<ScheduledTask>,
        val executions: List<ScheduledTaskExecutionRecord>,
        val showDialog: Boolean,
        val runningId: String?
    )
}
