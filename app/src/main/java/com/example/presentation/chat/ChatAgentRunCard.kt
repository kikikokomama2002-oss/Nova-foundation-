package com.example.presentation.chat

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
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone

@Composable
fun ChatAgentRunCard(
    run: AgentRun,
    steps: List<AgentPlanStep>,
    onApproveStep: (String) -> Unit,
    onDenyStep: (String) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tone = when (run.state) {
        AgentTaskState.COMPLETED -> StatusTone.SUCCESS
        AgentTaskState.PARTIALLY_COMPLETED,
        AgentTaskState.WAITING_FOR_APPROVAL,
        AgentTaskState.WAITING_FOR_USER_INTERACTION,
        AgentTaskState.PAUSED -> StatusTone.WARNING
        AgentTaskState.FAILED -> StatusTone.ERROR
        AgentTaskState.CANCELLED -> StatusTone.NEUTRAL
        else -> StatusTone.ACCENT
    }
    val pendingStep = steps.firstOrNull {
        (it.approvalStatus == AgentApprovalStatus.PENDING || it.status == AgentStepStatus.WAITING_FOR_APPROVAL) &&
            it.status != AgentStepStatus.CANCELLED && it.status != AgentStepStatus.COMPLETED
    }

    NovaSurfaceCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_agent_run_card"),
        borderColor = when (run.state) {
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.WAITING_FOR_USER_INTERACTION -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
            AgentTaskState.FAILED -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = run.goal,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
            }
            StatusPill(label = run.state.label, tone = tone)
            if (run.state.isTerminal) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("chat_agent_dismiss")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Dismiss agent status",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (steps.isNotEmpty()) {
            val done = steps.count { it.status == AgentStepStatus.COMPLETED }
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (done.toFloat() / steps.size.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Steps: $done/${steps.size} • Iter ${run.budgetUsage.iterationsUsed}/${run.budgetLimits.maxIterations} • Replans ${run.budgetUsage.replansUsed}/${run.budgetLimits.maxReplans}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        if (!run.stopReason.isNullOrBlank() && !run.state.isTerminal) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = run.stopReason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }

        if (pendingStep != null && !run.state.isTerminal) {
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text(
                        text = "Approval needed: ${pendingStep.description}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${pendingStep.toolId} (${pendingStep.riskLevel.label})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = { onDenyStep(pendingStep.stepId) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("chat_agent_deny_${pendingStep.stepId}")
                        ) {
                            Text("Deny")
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Button(
                            onClick = { onApproveStep(pendingStep.stepId) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("chat_agent_approve_${pendingStep.stepId}")
                        ) {
                            Text("Approve")
                        }
                    }
                }
            }
        } else if (!run.state.isTerminal) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (run.state.isInFlight) {
                    OutlinedButton(
                        onClick = onPause,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("chat_agent_pause")
                    ) {
                        Text("Pause")
                    }
                } else if (run.state == AgentTaskState.PAUSED || run.state == AgentTaskState.WAITING_FOR_USER_INTERACTION) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("chat_agent_resume")
                    ) {
                        Text("Resume")
                    }
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("chat_agent_cancel")
                ) {
                    Text("Stop")
                }
            }
        }
    }
}
