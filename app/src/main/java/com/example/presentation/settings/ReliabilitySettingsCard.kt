package com.example.presentation.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementStatus
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import kotlin.math.roundToInt

@Composable
fun ReliabilitySettingsCard(
    state: SettingsUiState,
    onAnalyzeTelemetry: () -> Unit,
    onRunMaintenance: () -> Unit,
    onApproveCandidate: (String) -> Unit,
    onRollbackCandidate: (String) -> Unit,
    onDismissCandidate: (String) -> Unit
) {
    NovaSurfaceCard(
        modifier = Modifier.testTag("settings_reliability_card")
    ) {
        val snapshot = state.latestSnapshot
        val scoreTone = when {
            snapshot == null -> StatusTone.NEUTRAL
            snapshot.overallScore >= 80 -> StatusTone.SUCCESS
            snapshot.overallScore >= 60 -> StatusTone.WARNING
            else -> StatusTone.ERROR
        }

        SectionHeader(
            title = "Reliability & Self-Improvement",
            trailing = {
                StatusPill(
                    label = snapshot?.let { "${it.overallScore}/100" } ?: "Not Measured",
                    tone = scoreTone,
                    showDot = snapshot != null
                )
            }
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = snapshot?.summary
                ?: "Analyze on-device agent runs, tool health, and scheduled jobs to measure reliability and generate bounded, approval-gated tuning proposals.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("reliability_summary_text")
        )

        if (snapshot != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Agent ${(snapshot.agentSuccessRate * 100).roundToInt()}% • Tools ${snapshot.toolHealthAverage}/100 • Schedules ${(snapshot.scheduleSuccessRate * 100).roundToInt()}% • Retry ${(snapshot.retryRate * 100).roundToInt()}%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        state.lastMaintenanceReport?.let { report ->
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = report.summary,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onAnalyzeTelemetry,
                enabled = !state.isReliabilityBusy,
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("settings_analyze_telemetry_button")
            ) {
                Text("Analyze Telemetry")
            }
            OutlinedButton(
                onClick = onRunMaintenance,
                enabled = !state.isReliabilityBusy,
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("settings_optimize_storage_button")
            ) {
                Text("Optimize Storage")
            }
        }

        if (state.improvementCandidates.isNotEmpty()) {
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "PROPOSED BOUNDED TUNING (${state.improvementCandidates.size})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.improvementCandidates.forEach { candidate ->
                    ImprovementCandidateRow(
                        candidate = candidate,
                        onApprove = { onApproveCandidate(candidate.id) },
                        onRollback = { onRollbackCandidate(candidate.id) },
                        onDismiss = { onDismissCandidate(candidate.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ImprovementCandidateRow(
    candidate: ImprovementCandidate,
    onApprove: () -> Unit,
    onRollback: () -> Unit,
    onDismiss: () -> Unit
) {
    val tone = when (candidate.status) {
        ImprovementStatus.APPROVED_APPLIED -> StatusTone.SUCCESS
        ImprovementStatus.BLOCKED_REGRESSION -> StatusTone.ERROR
        ImprovementStatus.PROPOSED -> StatusTone.ACCENT
        ImprovementStatus.ROLLED_BACK,
        ImprovementStatus.DISMISSED -> StatusTone.NEUTRAL
    }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("improvement_candidate_${candidate.id}")
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = candidate.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(
                    label = candidate.status.label,
                    tone = tone,
                    showDot = false
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = candidate.rationale,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Target: ${candidate.targetKey} → ${candidate.proposedValue} • ${candidate.expectedBenefit}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
            if (!candidate.statusNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = candidate.statusNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (candidate.status == ImprovementStatus.PROPOSED ||
                    candidate.status == ImprovementStatus.ROLLED_BACK
                ) {
                    Button(
                        onClick = onApprove,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("candidate_approve_${candidate.id}")
                    ) {
                        Text("Approve & Apply")
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("candidate_dismiss_${candidate.id}")
                    ) {
                        Text("Dismiss")
                    }
                } else if (candidate.status == ImprovementStatus.APPROVED_APPLIED) {
                    OutlinedButton(
                        onClick = onRollback,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("candidate_rollback_${candidate.id}")
                    ) {
                        Text("Rollback")
                    }
                }
            }
        }
    }
}
