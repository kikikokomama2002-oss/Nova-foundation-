package com.example.presentation.tasks

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.util.TimeFormatter
import com.example.domain.model.NovaTask
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ToolStepStatus
import com.example.presentation.components.EmptyStatePanel
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun TasksScreen(
    viewModel: TasksViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    TasksScreenContent(
        state = state,
        onBack = onBack,
        onSelectDisplayMode = viewModel::setDisplayMode,
        onSelectStatus = viewModel::selectStatus,
        onSelectTask = viewModel::selectTask,
        onOpenPlanDialog = viewModel::openPlanDialog,
        onDismissPlanDialog = viewModel::dismissPlanDialog,
        onUpdatePlanDraft = viewModel::updatePlanDraft,
        onCreatePlan = viewModel::createPlanFromDraft,
        onApproveAndExecute = viewModel::approveAndExecuteTask,
        onPauseTask = viewModel::pauseTask,
        onCancelTask = viewModel::cancelTask,
        onDeleteTask = viewModel::deleteTask,
        onOpenAgentGoalDialog = viewModel::openAgentGoalDialog,
        onDismissAgentGoalDialog = viewModel::dismissAgentGoalDialog,
        onUpdateAgentGoalDraft = viewModel::updateAgentGoalDraft,
        onLaunchAgentGoal = viewModel::launchAgentGoal,
        onSelectAgentRun = viewModel::selectAgentRun,
        onApproveAgentStep = viewModel::approveAgentStep,
        onDenyAgentStep = viewModel::denyAgentStep,
        onPauseAgentRun = viewModel::pauseAgentRun,
        onResumeAgentRun = viewModel::resumeAgentRun,
        onExtendAgentBudget = viewModel::extendAgentBudget,
        onClarifyAgentRun = viewModel::clarifyAgentRun,
        onCancelAgentRun = viewModel::cancelAgentRun,
        onDeleteAgentRun = viewModel::deleteAgentRun,
        onOpenCreateScheduleDialog = viewModel::openCreateScheduleDialog,
        onDismissCreateScheduleDialog = viewModel::dismissCreateScheduleDialog,
        onCreateSchedule = viewModel::createSchedule,
        onRunScheduleNow = viewModel::runScheduleNow,
        onPauseSchedule = viewModel::pauseSchedule,
        onResumeSchedule = viewModel::resumeSchedule,
        onCancelSchedule = viewModel::cancelSchedule,
        onDeleteSchedule = viewModel::deleteSchedule,
        modifier = modifier
    )
}

@Composable
fun TasksScreenContent(
    state: TasksUiState,
    onBack: () -> Unit,
    onSelectDisplayMode: (TasksDisplayMode) -> Unit = {},
    onSelectStatus: (TaskStatus) -> Unit = {},
    onSelectTask: (String?) -> Unit = {},
    onOpenPlanDialog: () -> Unit = {},
    onDismissPlanDialog: () -> Unit = {},
    onUpdatePlanDraft: (String) -> Unit = {},
    onCreatePlan: () -> Unit = {},
    onApproveAndExecute: (String) -> Unit = {},
    onPauseTask: (String) -> Unit = {},
    onCancelTask: (String) -> Unit = {},
    onDeleteTask: (String) -> Unit = {},
    onOpenAgentGoalDialog: () -> Unit = {},
    onDismissAgentGoalDialog: () -> Unit = {},
    onUpdateAgentGoalDraft: (String) -> Unit = {},
    onLaunchAgentGoal: () -> Unit = {},
    onSelectAgentRun: (String?) -> Unit = {},
    onApproveAgentStep: (String, String) -> Unit = { _, _ -> },
    onDenyAgentStep: (String, String) -> Unit = { _, _ -> },
    onPauseAgentRun: (String) -> Unit = {},
    onResumeAgentRun: (String) -> Unit = {},
    onExtendAgentBudget: (String) -> Unit = {},
    onClarifyAgentRun: (String, String) -> Unit = { _, _ -> },
    onCancelAgentRun: (String) -> Unit = {},
    onDeleteAgentRun: (String) -> Unit = {},
    onOpenCreateScheduleDialog: () -> Unit = {},
    onDismissCreateScheduleDialog: () -> Unit = {},
    onCreateSchedule: (String, String, ScheduledTriggerType, Long, Long, Boolean, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _, _, _, _, _, _ -> },
    onRunScheduleNow: (String) -> Unit = {},
    onPauseSchedule: (String) -> Unit = {},
    onResumeSchedule: (String) -> Unit = {},
    onCancelSchedule: (String) -> Unit = {},
    onDeleteSchedule: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = when (state.displayMode) {
                TasksDisplayMode.AGENT -> "Agent Runs"
                TasksDisplayMode.SCHEDULED -> "Scheduled Tasks"
                TasksDisplayMode.TASKS -> "Tasks"
            },
            subtitle = when (state.displayMode) {
                TasksDisplayMode.AGENT -> "Autonomous Orchestrator • ${state.agentRuns.size} run(s)"
                TasksDisplayMode.SCHEDULED -> "WorkManager Automation • ${state.scheduledTasks.size} schedule(s)"
                TasksDisplayMode.TASKS -> "Execution Queue • ${state.allTasks.count { !it.isDemoData }} planned"
            },
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                if (state.agentAvailable) {
                    IconButton(
                        onClick = onOpenAgentGoalDialog,
                        modifier = Modifier.testTag("tasks_agent_goal_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = stringResource(R.string.cd_run_agent),
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                IconButton(
                    onClick = when {
                        state.displayMode == TasksDisplayMode.SCHEDULED && state.scheduleAvailable ->
                            onOpenCreateScheduleDialog
                        state.displayMode == TasksDisplayMode.AGENT && state.agentAvailable ->
                            onOpenAgentGoalDialog
                        else -> onOpenPlanDialog
                    },
                    modifier = Modifier.testTag("tasks_plan_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = stringResource(R.string.cd_plan_task),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (state.agentAvailable || state.agentRuns.isNotEmpty() || state.scheduleAvailable) {
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(
                                selected = state.displayMode == TasksDisplayMode.TASKS,
                                onClick = { onSelectDisplayMode(TasksDisplayMode.TASKS) },
                                label = { Text("Task Queue (${state.allTasks.size})") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("tasks_mode_tasks")
                            )
                        }
                        if (state.agentAvailable || state.agentRuns.isNotEmpty()) {
                            item {
                                FilterChip(
                                    selected = state.displayMode == TasksDisplayMode.AGENT,
                                    onClick = { onSelectDisplayMode(TasksDisplayMode.AGENT) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.AutoAwesome,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    label = { Text("Agent Runs (${state.agentRuns.size})") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("tasks_mode_agent")
                                )
                            }
                        }
                        if (state.scheduleAvailable || state.scheduledTasks.isNotEmpty()) {
                            item {
                                FilterChip(
                                    selected = state.displayMode == TasksDisplayMode.SCHEDULED,
                                    onClick = { onSelectDisplayMode(TasksDisplayMode.SCHEDULED) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Schedule,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    label = { Text("Scheduled (${state.scheduledTasks.size})") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("tasks_mode_scheduled")
                                )
                            }
                        }
                    }
                }
            }

            if (state.needsRecoveryScheduleCount > 0 && state.displayMode == TasksDisplayMode.SCHEDULED) {
                item {
                    PhaseNoticeBanner(
                        text = "${state.needsRecoveryScheduleCount} scheduled task(s) need recovery review after restart or missed window.",
                        tone = StatusTone.WARNING
                    )
                }
            }

            if (state.recoveredCount > 0 && state.displayMode == TasksDisplayMode.TASKS) {
                item {
                    PhaseNoticeBanner(
                        text = "${state.recoveredCount} interrupted task(s) were safely paused after app restart. Review steps and approve before resuming.",
                        tone = StatusTone.WARNING
                    )
                }
            }

            if (state.recoveredAgentCount > 0 && state.displayMode == TasksDisplayMode.AGENT) {
                item {
                    PhaseNoticeBanner(
                        text = "${state.recoveredAgentCount} interrupted agent run(s) were safely paused after restart. Review uncertain steps before resuming.",
                        tone = StatusTone.WARNING
                    )
                }
            }

            if (!state.feedbackMessage.isNullOrBlank()) {
                item {
                    PhaseNoticeBanner(text = state.feedbackMessage, tone = StatusTone.SUCCESS)
                }
            }

            if (state.displayMode == TasksDisplayMode.SCHEDULED) {
                item {
                    PhaseNoticeBanner(
                        text = "Scheduled jobs run via Android WorkManager. Approval-gated schedules pause and notify you before running risky tools.",
                        tone = StatusTone.ACCENT
                    )
                }
                if (state.scheduledTasks.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.Schedule,
                            title = "No scheduled automations",
                            message = "Schedule a one-time, periodic (min 15m), or constraint-triggered background goal.",
                            action = {
                                if (state.scheduleAvailable) {
                                    Button(
                                        onClick = onOpenCreateScheduleDialog,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("schedule_empty_create_button")
                                    ) {
                                        Text("Create Schedule")
                                    }
                                }
                            }
                        )
                    }
                } else {
                    items(state.scheduledTasks, key = { it.id }) { schedule ->
                        ScheduledTaskCard(
                            task = schedule,
                            isRunningNow = state.runningScheduleId == schedule.id,
                            onRunNow = { onRunScheduleNow(schedule.id) },
                            onPause = { onPauseSchedule(schedule.id) },
                            onResume = { onResumeSchedule(schedule.id) },
                            onCancel = { onCancelSchedule(schedule.id) },
                            onDelete = { onDeleteSchedule(schedule.id) },
                            onOpenAgentRun = schedule.lastAgentRunId?.let { runId ->
                                {
                                    onSelectDisplayMode(TasksDisplayMode.AGENT)
                                    onSelectAgentRun(runId)
                                }
                            }
                        )
                    }
                }
                if (state.scheduledExecutions.isNotEmpty()) {
                    item {
                        Text(
                            text = "RECENT BACKGROUND EXECUTIONS",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                    items(state.scheduledExecutions.take(10), key = { it.id }) { rec ->
                        ScheduledExecutionHistoryCard(rec)
                    }
                }
            } else if (state.displayMode == TasksDisplayMode.AGENT) {
                item {
                    PhaseNoticeBanner(
                        text = "Autonomous runs plan, validate safety locally, execute permitted tools with bounded retries/replans, and verify evidence honestly.",
                        tone = StatusTone.ACCENT
                    )
                }
                if (state.agentRuns.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.AutoAwesome,
                            title = "No autonomous agent runs",
                            message = "Launch a multi-step goal to inspect plans, dependencies, approvals, retries, and verified reports.",
                            action = {
                                if (state.agentAvailable) {
                                    Button(
                                        onClick = onOpenAgentGoalDialog,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("agent_empty_launch_button")
                                    ) {
                                        Text("Run Agent Goal")
                                    }
                                }
                            }
                        )
                    }
                } else {
                    items(state.agentRuns, key = { it.id }) { run ->
                        val expanded = state.selectedAgentRunId == run.id
                        AgentRunCard(
                            run = run,
                            expanded = expanded,
                            steps = if (expanded) state.selectedAgentSteps else emptyList(),
                            events = if (expanded) state.selectedAgentEvents else emptyList(),
                            isActive = state.activeAgentRunId == run.id,
                            onToggleExpand = { onSelectAgentRun(run.id) },
                            onApproveStep = { stepId -> onApproveAgentStep(run.id, stepId) },
                            onDenyStep = { stepId -> onDenyAgentStep(run.id, stepId) },
                            onPause = { onPauseAgentRun(run.id) },
                            onResume = { onResumeAgentRun(run.id) },
                            onExtendBudget = { onExtendAgentBudget(run.id) },
                            onClarify = { reply -> onClarifyAgentRun(run.id, reply) },
                            onCancel = { onCancelAgentRun(run.id) },
                            onDelete = { onDeleteAgentRun(run.id) }
                        )
                    }
                }
            } else {
                item {
                    PhaseNoticeBanner(
                        text = "Tap + to plan a multi-step command. Demo Preview entries illustrate the queue layout; real tasks require your approval before executing.",
                        tone = StatusTone.ACCENT
                    )
                }

                item {
                    val visibleStatuses = listOf(
                        TaskStatus.AWAITING_APPROVAL,
                        TaskStatus.READY,
                        TaskStatus.RUNNING,
                        TaskStatus.ACTIVE,
                        TaskStatus.PENDING,
                        TaskStatus.PAUSED,
                        TaskStatus.COMPLETED,
                        TaskStatus.FAILED,
                        TaskStatus.CANCELLED,
                        TaskStatus.DRAFT
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(visibleStatuses) { status ->
                            val count = state.allTasks.count { it.status == status }
                            FilterChip(
                                selected = state.selectedStatus == status,
                                onClick = { onSelectStatus(status) },
                                label = { Text("${status.label} ($count)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("tasks_filter_${status.name.lowercase()}")
                            )
                        }
                    }
                }

                if (state.filteredTasks.isEmpty()) {
                    item {
                        EmptyStatePanel(
                            icon = Icons.Outlined.TaskAlt,
                            title = "No ${state.selectedStatus.label.lowercase()} tasks",
                            message = "Tap + to plan a device check, open an app, adjust media, or browse SAF files.",
                            action = {
                                Button(
                                    onClick = onOpenPlanDialog,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("tasks_empty_plan_button")
                                ) {
                                    Text("Plan a Task")
                                }
                            }
                        )
                    }
                } else {
                    items(state.filteredTasks, key = { it.id }) { task ->
                        val expanded = state.selectedTaskId == task.id
                        TaskItemCard(
                            task = task,
                            expanded = expanded,
                            steps = if (expanded) state.selectedTaskSteps else emptyList(),
                            isRunning = state.runningTaskId == task.id,
                            onToggleExpand = { onSelectTask(task.id) },
                            onApproveAndExecute = { onApproveAndExecute(task.id) },
                            onPause = { onPauseTask(task.id) },
                            onCancel = { onCancelTask(task.id) },
                            onDelete = { onDeleteTask(task.id) }
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }

    if (state.showPlanDialog) {
        PlanTaskDialog(
            draft = state.planDraft,
            onDraftChange = onUpdatePlanDraft,
            onDismiss = onDismissPlanDialog,
            onSubmit = onCreatePlan
        )
    }

    if (state.showAgentGoalDialog) {
        AgentGoalDialog(
            draft = state.agentGoalDraft,
            onDraftChange = onUpdateAgentGoalDraft,
            onDismiss = onDismissAgentGoalDialog,
            onSubmit = onLaunchAgentGoal
        )
    }

    if (state.showCreateScheduleDialog) {
        CreateScheduleDialog(
            onDismiss = onDismissCreateScheduleDialog,
            onCreate = onCreateSchedule
        )
    }
}

@Composable
private fun TaskItemCard(
    task: NovaTask,
    expanded: Boolean,
    steps: List<ToolExecutionStep>,
    isRunning: Boolean,
    onToggleExpand: () -> Unit,
    onApproveAndExecute: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val tone = when (task.status) {
        TaskStatus.ACTIVE, TaskStatus.RUNNING, TaskStatus.READY -> StatusTone.ACCENT
        TaskStatus.AWAITING_APPROVAL, TaskStatus.PENDING, TaskStatus.PAUSED -> StatusTone.WARNING
        TaskStatus.COMPLETED -> StatusTone.SUCCESS
        TaskStatus.FAILED -> StatusTone.ERROR
        TaskStatus.CANCELLED, TaskStatus.DRAFT -> StatusTone.NEUTRAL
    }
    val riskTone = when (task.riskLevel) {
        ToolRiskLevel.LOW -> StatusTone.SUCCESS
        ToolRiskLevel.MODERATE -> StatusTone.ACCENT
        ToolRiskLevel.HIGH -> StatusTone.WARNING
        ToolRiskLevel.CRITICAL -> StatusTone.ERROR
    }

    NovaSurfaceCard(
        onClick = onToggleExpand,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("task_card_${task.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(label = task.status.label, tone = tone)
                if (!task.isDemoData) {
                    StatusPill(label = task.riskLevel.label, tone = riskTone, showDot = false)
                }
            }
            if (task.isDemoData) {
                StatusPill(label = "Demo Preview", tone = StatusTone.NEUTRAL, showDot = false)
            } else if (task.recoveredAfterRestart) {
                StatusPill(label = "Recovered", tone = StatusTone.WARNING, showDot = false)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = task.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = task.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (task.estimatedSteps > 0) {
            Spacer(modifier = Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (task.completedSteps.toFloat() / task.estimatedSteps.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Progress: ${task.completedSteps}/${task.estimatedSteps} step(s)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        if (!task.summaryOutput.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = task.summaryOutput,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (!task.errorDetail.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Detail: ${task.errorDetail}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        AnimatedVisibility(visible = expanded && !task.isDemoData) {
            Column(modifier = Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (steps.isNotEmpty()) {
                    Text(
                        text = "Planned Steps",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    steps.forEach { step ->
                        TaskStepRow(step)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val canExecute = task.status in setOf(
                        TaskStatus.AWAITING_APPROVAL,
                        TaskStatus.READY,
                        TaskStatus.PAUSED,
                        TaskStatus.FAILED
                    ) && !isRunning
                    if (canExecute) {
                        Button(
                            onClick = onApproveAndExecute,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("task_approve_${task.id}")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (task.status == TaskStatus.FAILED) "Retry" else "Approve & Run")
                        }
                    }
                    if (isRunning || task.status == TaskStatus.RUNNING) {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("task_pause_${task.id}")
                        ) {
                            Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Pause")
                        }
                    }
                    if (!task.status.isTerminal) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("task_cancel_${task.id}")
                        ) {
                            Icon(Icons.Outlined.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Cancel")
                        }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("task_delete_${task.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete task",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = task.category.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            Text(
                text = TimeFormatter.formatShortDateTime(task.updatedAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TaskStepRow(step: ToolExecutionStep) {
    val stepTone = when (step.status) {
        ToolStepStatus.COMPLETED -> StatusTone.SUCCESS
        ToolStepStatus.RUNNING -> StatusTone.ACCENT
        ToolStepStatus.AWAITING_APPROVAL, ToolStepStatus.PENDING -> StatusTone.WARNING
        ToolStepStatus.FAILED -> StatusTone.ERROR
        ToolStepStatus.CANCELLED, ToolStepStatus.SKIPPED -> StatusTone.NEUTRAL
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${step.stepIndex + 1}. ${step.toolName}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StatusPill(label = step.status.label, tone = stepTone, showDot = false)
            }
            Text(
                text = step.argumentsJson,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            if (!step.resultSummary.isNullOrBlank()) {
                Text(
                    text = step.resultSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (!step.errorMessage.isNullOrBlank()) {
                Text(
                    text = step.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun PlanTaskDialog(
    draft: String,
    onDraftChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Plan Automation Task") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Describe a device action (for example: \"Check battery and storage\", \"Open wifi settings\", \"Search Android Jetpack Compose\", or \"Pause music\").",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    placeholder = { Text("Check battery status") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("tasks_plan_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onSubmit,
                enabled = draft.isNotBlank(),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("tasks_plan_submit_button")
            ) {
                Text("Create Plan")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Cancel")
            }
        }
    )
}
