package com.example.presentation.tasks

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.util.TimeFormatter
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone

@Composable
fun ScheduledTaskCard(
    task: ScheduledTask,
    isRunningNow: Boolean,
    onRunNow: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onOpenAgentRun: (() -> Unit)? = null
) {
    val tone = when (task.status) {
        ScheduledTaskStatus.SCHEDULED, ScheduledTaskStatus.RUNNING -> StatusTone.ACCENT
        ScheduledTaskStatus.AWAITING_APPROVAL,
        ScheduledTaskStatus.PAUSED,
        ScheduledTaskStatus.NEEDS_RECOVERY -> StatusTone.WARNING
        ScheduledTaskStatus.COMPLETED -> StatusTone.SUCCESS
        ScheduledTaskStatus.FAILED -> StatusTone.ERROR
        ScheduledTaskStatus.CANCELLED -> StatusTone.NEUTRAL
    }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("schedule_card_${task.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(label = task.status.label, tone = tone)
                StatusPill(label = task.triggerType.label, tone = StatusTone.NEUTRAL, showDot = false)
            }
            Text(
                text = "Runs: ${task.runCount}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = task.title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = task.goalOrCommand,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))
        val intervalNote = if (task.triggerType == ScheduledTriggerType.ONE_TIME) {
            "Delay: ${task.initialDelayMinutes}m"
        } else {
            "Every ${task.intervalMinutes}m"
        }
        val gateNote = if (task.requiresApprovalBeforeExecution) "Approval-gated" else "Auto low-risk"
        Text(
            text = "$intervalNote • ${task.constraints.summary()} • $gateNote",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
        task.nextRunAt?.let { next ->
            Text(
                text = "Next window: ${TimeFormatter.formatShortDateTime(next)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!task.lastRunSummary.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = task.lastRunSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (!task.lastError.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = task.lastError,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!task.status.isTerminal && task.status != ScheduledTaskStatus.RUNNING && !isRunningNow) {
                Button(
                    onClick = onRunNow,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("schedule_run_now_${task.id}")
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Run Now")
                }
            }
            if (task.status == ScheduledTaskStatus.SCHEDULED) {
                OutlinedButton(
                    onClick = onPause,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("schedule_pause_${task.id}")
                ) {
                    Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Pause")
                }
            } else if (
                task.status == ScheduledTaskStatus.PAUSED ||
                task.status == ScheduledTaskStatus.NEEDS_RECOVERY ||
                task.status == ScheduledTaskStatus.FAILED
            ) {
                OutlinedButton(
                    onClick = onResume,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("schedule_resume_${task.id}")
                ) {
                    Text("Resume")
                }
            }
            if (task.status == ScheduledTaskStatus.AWAITING_APPROVAL && onOpenAgentRun != null) {
                OutlinedButton(
                    onClick = onOpenAgentRun,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("schedule_review_agent_${task.id}")
                ) {
                    Text("Approve Run")
                }
            }
            if (!task.status.isTerminal) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("schedule_cancel_${task.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Cancel,
                        contentDescription = "Cancel schedule",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("schedule_delete_${task.id}")
            ) {
                Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = "Delete schedule",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
fun ScheduledExecutionHistoryCard(record: ScheduledTaskExecutionRecord) {
    val tone = when (record.status) {
        ScheduledExecutionStatus.SUCCEEDED -> StatusTone.SUCCESS
        ScheduledExecutionStatus.AWAITING_APPROVAL,
        ScheduledExecutionStatus.PAUSED -> StatusTone.WARNING
        ScheduledExecutionStatus.FAILED -> StatusTone.ERROR
        ScheduledExecutionStatus.CANCELLED,
        ScheduledExecutionStatus.SKIPPED_DUPLICATE,
        ScheduledExecutionStatus.SKIPPED_CONSTRAINT -> StatusTone.NEUTRAL
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("schedule_execution_${record.id}")
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = record.scheduledTaskTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(label = record.status.label, tone = tone, showDot = false)
            }
            Text(
                text = record.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!record.errorMessage.isNullOrBlank()) {
                Text(
                    text = record.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Text(
                text = TimeFormatter.formatShortDateTime(record.finishedAt) +
                    if (record.notificationPosted) " • Notification posted" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

@Composable
fun CreateScheduleDialog(
    onDismiss: () -> Unit,
    onCreate: (
        title: String,
        goal: String,
        triggerType: ScheduledTriggerType,
        intervalMinutes: Long,
        initialDelayMinutes: Long,
        requiresUnmeteredNetwork: Boolean,
        requiresCharging: Boolean,
        requiresBatteryNotLow: Boolean,
        requiresApprovalBeforeExecution: Boolean
    ) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var goal by remember { mutableStateOf("") }
    var triggerType by remember { mutableStateOf(ScheduledTriggerType.PERIODIC) }
    var intervalMinutes by remember { mutableLongStateOf(60L) }
    var requiresWifi by remember { mutableStateOf(false) }
    var requiresCharging by remember { mutableStateOf(false) }
    var requiresBatteryNotLow by remember { mutableStateOf(true) }
    var requiresApproval by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = { Icon(Icons.Outlined.Schedule, contentDescription = null) },
        title = { Text("Schedule Background Task") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title (optional)") },
                    placeholder = { Text("Daily Diagnostics Check") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_dialog_title")
                )
                OutlinedTextField(
                    value = goal,
                    onValueChange = { goal = it },
                    label = { Text("Goal or command") },
                    placeholder = { Text("Check battery, storage, and connectivity status") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("schedule_dialog_goal")
                )
                Text("Trigger Mode", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ScheduledTriggerType.entries.forEach { mode ->
                        FilterChip(
                            selected = triggerType == mode,
                            onClick = { triggerType = mode },
                            label = { Text(mode.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                if (triggerType != ScheduledTriggerType.ONE_TIME) {
                    Text("Interval", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(15L, 60L, 360L, 1440L).forEach { mins ->
                            val label = if (mins < 60L) "${mins}m" else "${mins / 60L}h"
                            FilterChip(
                                selected = intervalMinutes == mins,
                                onClick = { intervalMinutes = mins },
                                label = { Text(label) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            )
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Constraints", style = MaterialTheme.typography.labelMedium)
                ConstraintRow("Unmetered Wi-Fi only", requiresWifi) { requiresWifi = it }
                ConstraintRow("Device charging only", requiresCharging) { requiresCharging = it }
                ConstraintRow("Battery not low", requiresBatteryNotLow) { requiresBatteryNotLow = it }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Require user approval before running",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = requiresApproval,
                        onCheckedChange = { requiresApproval = it },
                        modifier = Modifier.testTag("schedule_dialog_approval_switch")
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onCreate(
                        title,
                        goal,
                        triggerType,
                        intervalMinutes,
                        1L,
                        requiresWifi,
                        requiresCharging,
                        requiresBatteryNotLow,
                        requiresApproval
                    )
                },
                enabled = goal.isNotBlank(),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("schedule_dialog_submit")
            ) {
                Text("Schedule")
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

@Composable
private fun ConstraintRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(text = label, style = MaterialTheme.typography.bodySmall)
    }
}
