package com.example.presentation.tasks

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.core.util.TimeFormatter
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.DecisionConfidenceLevel
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import java.util.Locale

@Composable
fun AgentRunCard(
    run: AgentRun,
    expanded: Boolean,
    steps: List<AgentPlanStep>,
    events: List<AgentEventRecord>,
    isActive: Boolean,
    onToggleExpand: () -> Unit,
    onApproveStep: (String) -> Unit,
    onDenyStep: (String) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onExtendBudget: () -> Unit,
    onClarify: (String) -> Unit = {},
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val stateTone = when (run.state) {
        AgentTaskState.COMPLETED -> StatusTone.SUCCESS
        AgentTaskState.PARTIALLY_COMPLETED,
        AgentTaskState.WAITING_FOR_APPROVAL,
        AgentTaskState.WAITING_FOR_USER_INTERACTION,
        AgentTaskState.PAUSED -> StatusTone.WARNING
        AgentTaskState.FAILED -> StatusTone.ERROR
        AgentTaskState.CANCELLED -> StatusTone.NEUTRAL
        else -> StatusTone.ACCENT
    }
    val verifyTone = when (run.verificationStatus) {
        AgentVerificationStatus.VERIFIED_SUCCESS -> StatusTone.SUCCESS
        AgentVerificationStatus.COMPLETED_UNVERIFIED,
        AgentVerificationStatus.PARTIAL,
        AgentVerificationStatus.WAITING_FOR_APPROVAL,
        AgentVerificationStatus.WAITING_FOR_PERMISSION,
        AgentVerificationStatus.WAITING_FOR_USER_INTERACTION -> StatusTone.WARNING
        AgentVerificationStatus.FAILED,
        AgentVerificationStatus.UNSUPPORTED -> StatusTone.ERROR
        AgentVerificationStatus.UNVERIFIED,
        AgentVerificationStatus.UNVERIFIABLE,
        AgentVerificationStatus.CANCELLED -> StatusTone.NEUTRAL
    }
    val budgetHit = run.state == AgentTaskState.PAUSED &&
        (run.stopReason?.contains("budget", ignoreCase = true) == true ||
            run.stopReason?.contains("limit", ignoreCase = true) == true)

    NovaSurfaceCard(
        onClick = onToggleExpand,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("agent_run_card_${run.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(label = run.state.label, tone = stateTone)
                StatusPill(label = "v${run.planVersion}", tone = StatusTone.NEUTRAL, showDot = false)
                run.confidenceLevel?.let { conf ->
                    val confTone = when (conf) {
                        DecisionConfidenceLevel.HIGH_CONFIDENCE -> StatusTone.SUCCESS
                        DecisionConfidenceLevel.REASONABLE_WITH_GAPS,
                        DecisionConfidenceLevel.HIGH_RISK_REQUIRES_APPROVAL,
                        DecisionConfidenceLevel.AMBIGUOUS_NEEDS_CLARIFICATION -> StatusTone.WARNING
                        DecisionConfidenceLevel.UNSUPPORTED -> StatusTone.ERROR
                    }
                    StatusPill(label = conf.label, tone = confTone, showDot = false)
                }
                if (run.recoveredAfterRestart) {
                    StatusPill(label = "Recovered", tone = StatusTone.WARNING, showDot = false)
                }
            }
            if (run.verificationStatus != AgentVerificationStatus.UNVERIFIED) {
                StatusPill(label = run.verificationStatus.label, tone = verifyTone, showDot = false)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = run.goal,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (run.planRationale.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = run.planRationale,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        val budget = run.budgetUsage
        val limits = run.budgetLimits
        val costText = String.format(Locale.US, "$%.3f", budget.estimatedCostUsd)
        Text(
            text = "Iter ${budget.iterationsUsed}/${limits.maxIterations} • Replans ${budget.replansUsed}/${limits.maxReplans} • AI ${budget.aiRequestsUsed}/${limits.maxAiRequests} • ${budget.tokensUsed} tok ($costText)",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )

        if (steps.isNotEmpty()) {
            val doneCount = steps.count { it.status == AgentStepStatus.COMPLETED }
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (doneCount.toFloat() / steps.size.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }

        if (!run.reasoningSummary.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Reasoning: ${run.reasoningSummary}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        val clarification = run.clarificationQuestion
        if (!clarification.isNullOrBlank() && run.state == AgentTaskState.PAUSED) {
            var replyDraft by remember(run.id) { mutableStateOf("") }
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("agent_clarification_box_${run.id}")
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = clarification,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    OutlinedTextField(
                        value = replyDraft,
                        onValueChange = { replyDraft = it },
                        placeholder = { Text("Type clarification to proceed") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("agent_clarify_input_${run.id}")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(
                            onClick = { onClarify(replyDraft) },
                            enabled = replyDraft.isNotBlank() && !isActive,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("agent_clarify_submit_${run.id}")
                        ) {
                            Text("Answer & Plan")
                        }
                    }
                }
            }
        }

        if (!run.stopReason.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = run.stopReason,
                style = MaterialTheme.typography.bodySmall,
                color = if (run.state == AgentTaskState.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.tertiary
            )
        }

        if (!run.finalReportSummary.isNullOrBlank() && (run.state.isTerminal || expanded)) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("agent_final_report_${run.id}")
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text(
                        text = "VERIFIED REPORT",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = run.finalReportSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                if (run.completionCriteria.isNotEmpty()) {
                    Text(
                        text = "Completion Criteria",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    run.completionCriteria.forEach { criterion ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = if (run.verificationStatus == AgentVerificationStatus.VERIFIED_SUCCESS) {
                                    Icons.Outlined.CheckCircle
                                } else {
                                    Icons.Outlined.RadioButtonUnchecked
                                },
                                contentDescription = null,
                                tint = if (run.verificationStatus == AgentVerificationStatus.VERIFIED_SUCCESS) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = criterion,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                if (steps.isNotEmpty()) {
                    Text(
                        text = "Plan Steps (${steps.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    steps.forEach { step ->
                        AgentStepDetailRow(
                            step = step,
                            onApprove = { onApproveStep(step.stepId) },
                            onDeny = { onDenyStep(step.stepId) }
                        )
                    }
                }

                val cpSteps = steps.filter {
                    it.resultEvidence.containsKey("cp_verification_state") ||
                        it.resultEvidence.containsKey("cp_observation_post")
                }
                if (cpSteps.isNotEmpty()) {
                    Text(
                        text = "Control Plane Lineage",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    cpSteps.takeLast(4).forEach { step ->
                        val disp = step.resultEvidence["cp_dispatch_state"] ?: "-"
                        val ver = step.resultEvidence["cp_verification_state"] ?: "-"
                        val backend = step.resultEvidence["cp_backend"] ?: "-"
                        val preObs = step.resultEvidence["cp_observation_pre"] ?: "-"
                        val postObs = step.resultEvidence["cp_observation_post"] ?: "-"
                        Text(
                            text = "${step.stepId}: $backend • disp=$disp • ver=$ver • obs=$preObs→$postObs",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (events.isNotEmpty()) {
                    Text(
                        text = "Agent Timeline",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    events.takeLast(10).reversed().forEach { ev ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = "[${ev.eventType}] ${ev.message}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = TimeFormatter.formatClock(ev.timestamp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isActive || run.state.isInFlight) {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("agent_pause_${run.id}")
                        ) {
                            Icon(Icons.Outlined.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Pause")
                        }
                    }
                    if (!isActive && (run.state == AgentTaskState.PAUSED || run.state == AgentTaskState.PLAN_READY || run.state == AgentTaskState.WAITING_FOR_USER_INTERACTION)) {
                        Button(
                            onClick = if (budgetHit) onExtendBudget else onResume,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag(if (budgetHit) "agent_extend_${run.id}" else "agent_resume_${run.id}")
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (budgetHit) "Extend & Resume" else "Resume")
                        }
                    }
                    if (!run.state.isTerminal) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("agent_cancel_${run.id}")
                        ) {
                            Icon(Icons.Outlined.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Cancel")
                        }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("agent_delete_${run.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete agent run",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = listOfNotNull(run.providerType?.shortName, run.modelId).joinToString(" • ")
                    .ifBlank { "LOCAL PLANNER" }
                    .uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            Text(
                text = TimeFormatter.formatShortDateTime(run.updatedAt),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AgentStepDetailRow(
    step: AgentPlanStep,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val tone = when (step.status) {
        AgentStepStatus.COMPLETED -> StatusTone.SUCCESS
        AgentStepStatus.RUNNING, AgentStepStatus.RETRYING -> StatusTone.ACCENT
        AgentStepStatus.WAITING_FOR_APPROVAL, AgentStepStatus.UNCERTAIN_AFTER_RESTART -> StatusTone.WARNING
        AgentStepStatus.FAILED -> StatusTone.ERROR
        AgentStepStatus.PENDING, AgentStepStatus.SKIPPED, AgentStepStatus.CANCELLED -> StatusTone.NEUTRAL
    }
    val awaitingApproval = step.approvalStatus == AgentApprovalStatus.PENDING ||
        step.status == AgentStepStatus.WAITING_FOR_APPROVAL

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            1.dp,
            if (awaitingApproval) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("agent_step_${step.stepId}")
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${step.orderIndex + 1}. ${step.description}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                StatusPill(label = step.status.label, tone = tone, showDot = false)
            }
            Text(
                text = buildString {
                    append(step.toolId)
                    append(" • ")
                    append(step.riskLevel.label)
                    step.actualExecutionMethod?.let { method ->
                        append(" • via ")
                        append(method)
                    }
                    if (step.dependsOn.isNotEmpty()) {
                        append(" • deps: ")
                        append(step.dependsOn.joinToString(","))
                    }
                    if (step.retryCount > 0) {
                        append(" • retries: ${step.retryCount}/${step.maxRetries}")
                    }
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            if (step.arguments.isNotEmpty()) {
                Text(
                    text = step.arguments.entries.joinToString(", ") { "${it.key}=${it.value.take(40)}" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!step.resultSummary.isNullOrBlank()) {
                Text(
                    text = step.resultSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (step.errorDetail != null) {
                Text(
                    text = listOfNotNull(step.errorCategory?.label, step.errorDetail).joinToString(": "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (awaitingApproval && step.status != AgentStepStatus.CANCELLED && step.status != AgentStepStatus.COMPLETED) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDeny,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("agent_deny_${step.stepId}")
                    ) {
                        Text("Deny")
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = onApprove,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("agent_approve_${step.stepId}")
                    ) {
                        Text("Approve")
                    }
                }
            }
        }
    }
}

@Composable
fun AgentGoalDialog(
    draft: String,
    onDraftChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        icon = {
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text("Run Autonomous Agent") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Describe a multi-step goal. NOVA will plan, validate safety & dependencies, execute permitted tools, verify evidence, and report honestly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    placeholder = { Text("Check battery, storage, and prepare a summary") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("agent_goal_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onSubmit,
                enabled = draft.isNotBlank(),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("agent_goal_submit")
            ) {
                Text("Plan & Run")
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
