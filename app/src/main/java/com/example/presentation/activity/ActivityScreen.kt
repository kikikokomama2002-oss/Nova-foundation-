package com.example.presentation.activity

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.presentation.components.EmptyStatePanel
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun ActivityScreen(
    viewModel: ActivityViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val logs by viewModel.logs.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Activity",
            subtitle = "${logs.size} recorded events",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                if (logs.isNotEmpty()) {
                    IconButton(
                        onClick = { viewModel.clearAll() },
                        modifier = Modifier.testTag("activity_clear_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteSweep,
                            contentDescription = stringResource(R.string.cd_clear_activity),
                            tint = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (logs.isEmpty()) {
                item {
                    EmptyStatePanel(
                        icon = Icons.Outlined.History,
                        title = "Activity log is empty",
                        message = "Real API tests, AI chat completions, credential updates, and errors will appear here with redacted credentials."
                    )
                }
            } else {
                items(logs, key = { it.id }) { entry ->
                    ActivityLogCard(entry)
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun ActivityLogCard(entry: ActivityLog) {
    val tone = when (entry.status) {
        ActivityStatus.SUCCESS -> StatusTone.SUCCESS
        ActivityStatus.FAILED -> StatusTone.ERROR
        ActivityStatus.PENDING -> StatusTone.WARNING
        ActivityStatus.INFO -> StatusTone.ACCENT
    }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("activity_card_${entry.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusPill(label = entry.status.label, tone = tone)
            Text(
                text = TimeFormatter.formatShortDateTime(entry.timestamp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = entry.action,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = entry.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!entry.taskId.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "TASK: ${entry.taskId}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        if (!entry.errorDetail.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Error: ${entry.errorDetail}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}
