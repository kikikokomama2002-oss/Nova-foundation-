package com.example.presentation.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.PermissionStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolCompatibilityReport
import com.example.domain.model.ToolCompatibilityStatus
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.tools.intelligence.ToolCapabilityIndex
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.WorkingFolderCard
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun ToolsScreen(
    viewModel: ToolsViewModel,
    onBack: () -> Unit,
    onOpenPermissions: () -> Unit = {},
    onOpenShizuku: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    ToolsScreenContent(
        state = state,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onSelectCategory = viewModel::selectCategory,
        onOpenRunDialog = viewModel::openRunDialog,
        onDismissDialog = viewModel::dismissDialog,
        onUpdateArg = viewModel::updateArg,
        onExecuteTool = viewModel::executeActiveTool,
        onOpenPermissions = onOpenPermissions,
        onOpenShizuku = onOpenShizuku,
        onSafTreeSelected = viewModel::persistSafTreeUri,
        onSafRevoke = viewModel::revokeSafTreeUri,
        modifier = modifier
    )
}

@Composable
fun ToolsScreenContent(
    state: ToolsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit = {},
    onSelectCategory: (ToolCategory?) -> Unit = {},
    onOpenRunDialog: (ToolDefinition) -> Unit = {},
    onDismissDialog: () -> Unit = {},
    onUpdateArg: (String, String) -> Unit = { _, _ -> },
    onExecuteTool: (Boolean) -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    onOpenShizuku: () -> Unit = {},
    onSafTreeSelected: (String) -> Unit = {},
    onSafRevoke: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Tools",
            subtitle = "${state.operationalCount} operational • ${state.tools.size} registered",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("tools_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh tools",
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
            item {
                PhaseNoticeBanner(
                    text = "Every tool call passes through registry allowlist, schema validation, permission checks, confirmation gates, timeout, and redacted audit logging. Arbitrary shell/code execution is permanently blocked.",
                    tone = StatusTone.ACCENT
                )
            }

            item {
                WorkingFolderCard(
                    folderLabel = state.safFolderLabel,
                    statusSummary = state.safStatusSummary,
                    activeTreeUri = state.safActiveTreeUri,
                    feedbackMessage = state.safFeedback,
                    onTreeSelected = onSafTreeSelected,
                    onRevoke = onSafRevoke,
                    testTagPrefix = "tools_saf_folder"
                )
            }

            item {
                NovaSurfaceCard(modifier = Modifier.testTag("tools_capability_tiers_card")) {
                    Text(
                        text = "Android Capability Tiers",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "• Tier 1 (Built-in): Diagnostics, app discovery (flags=0), safe Intents (alarms, timers, calendar, maps, dialer, email/SMS/WhatsApp compose, camera, share, notes), Settings, media.\n" +
                            "• Tier 2 (Permission-gated): Scoped SAF Working Folder & local notifications.\n" +
                            "• Tier 3 (Optional Shizuku Enhanced Mode): Official Shizuku binder integration (ADB/Root) for live binder/SELinux metadata, package inspection, and read-only system settings diagnostics.\n" +
                            "• Tier 4 (User-enabled / Restricted): Optional NovaAccessibilityService (personal sideloaded UI automation; must be enabled in Android Settings → Accessibility). NotificationListener and arbitrary shell/code execution remain omitted.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenShizuku,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("tools_open_shizuku_button")
                    ) {
                        Text("Open Shizuku & Capability Dashboard")
                    }
                }
            }

            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FilterChip(
                            selected = state.selectedCategory == null,
                            onClick = { onSelectCategory(null) },
                            label = { Text("All (${state.tools.size})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("tools_filter_all")
                        )
                    }
                    val presentCategories = state.tools.map { it.category }.distinct()
                    items(presentCategories) { cat ->
                        FilterChip(
                            selected = state.selectedCategory == cat,
                            onClick = { onSelectCategory(cat) },
                            label = { Text(cat.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("tools_filter_${cat.name.lowercase()}")
                        )
                    }
                }
            }

            items(state.filteredTools, key = { it.id }) { tool ->
                val missingPerms = tool.requiredPermissionIds.filter { id ->
                    id != "package_visibility" && state.permissionStatuses[id] != PermissionStatus.GRANTED
                }
                ToolCatalogueCard(
                    tool = tool,
                    missingPermissions = missingPerms,
                    compatibility = state.compatibilityReports[tool.id],
                    health = state.healthByTool[tool.id],
                    onRunClick = { onOpenRunDialog(tool) },
                    onPermissionsClick = onOpenPermissions
                )
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }

    val activeTool = state.activeDialogTool
    if (activeTool != null) {
        ToolTestDialog(
            tool = activeTool,
            draftArgs = state.draftArgs,
            isRunning = state.isRunning,
            lastResult = state.lastResult,
            pendingConfirmation = state.pendingConfirmation,
            onArgChange = onUpdateArg,
            onDismiss = onDismissDialog,
            onRun = { confirmed -> onExecuteTool(confirmed) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolCatalogueCard(
    tool: ToolDefinition,
    missingPermissions: List<String>,
    compatibility: ToolCompatibilityReport? = null,
    health: ToolHealthRecord? = null,
    onRunClick: () -> Unit,
    onPermissionsClick: () -> Unit
) {
    val icon = when (tool.category) {
        ToolCategory.APPLICATION_CONTROL -> Icons.Outlined.Apps
        ToolCategory.FILE_MANAGEMENT -> Icons.Outlined.Folder
        ToolCategory.BROWSER_CONTROL -> Icons.Outlined.Language
        ToolCategory.NOTIFICATIONS -> Icons.Outlined.Notifications
        ToolCategory.MEDIA_CONTROL -> Icons.Outlined.MusicNote
        ToolCategory.DEVICE_INFORMATION -> Icons.Outlined.PhoneAndroid
        ToolCategory.SYSTEM_SETTINGS -> Icons.Outlined.Tune
        ToolCategory.CLIPBOARD -> Icons.Outlined.ContentPaste
        ToolCategory.ACCESSIBILITY -> Icons.Outlined.AccessibilityNew
        ToolCategory.SHIZUKU -> Icons.Outlined.Terminal
    }

    val statusTone = when (tool.status) {
        ToolImplementationStatus.OPERATIONAL -> StatusTone.SUCCESS
        ToolImplementationStatus.REQUIRES_SETUP -> StatusTone.WARNING
        ToolImplementationStatus.RESTRICTED_BY_POLICY -> StatusTone.WARNING
        ToolImplementationStatus.ARCHITECTURE_READY -> StatusTone.ACCENT
        ToolImplementationStatus.PLANNED_PHASE_2 -> StatusTone.WARNING
        ToolImplementationStatus.PLANNED_PHASE_3 -> StatusTone.NEUTRAL
        ToolImplementationStatus.NOT_IMPLEMENTED -> StatusTone.ERROR
    }

    val riskTone = when (tool.riskLevel) {
        ToolRiskLevel.LOW -> StatusTone.SUCCESS
        ToolRiskLevel.MODERATE -> StatusTone.ACCENT
        ToolRiskLevel.HIGH -> StatusTone.WARNING
        ToolRiskLevel.CRITICAL -> StatusTone.ERROR
    }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("tool_card_${tool.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = tool.name,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = tool.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = tool.category.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
            StatusPill(label = tool.status.label, tone = statusTone)
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = tool.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!tool.limitationNote.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Note: ${tool.limitationNote}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusPill(label = tool.riskLevel.label, tone = riskTone, showDot = false)
            if (tool.requiresUserConfirmation) {
                StatusPill(label = "Approval Required", tone = StatusTone.WARNING, showDot = false)
            }
            if (compatibility != null) {
                val compatTone = when (compatibility.status) {
                    ToolCompatibilityStatus.READY -> StatusTone.SUCCESS
                    ToolCompatibilityStatus.REQUIRES_CONFIRMATION -> StatusTone.ACCENT
                    ToolCompatibilityStatus.REQUIRES_PERMISSION,
                    ToolCompatibilityStatus.REQUIRES_SYSTEM_SUPPORT,
                    ToolCompatibilityStatus.RESTRICTED_BY_POLICY -> StatusTone.WARNING
                    ToolCompatibilityStatus.UNAVAILABLE -> StatusTone.ERROR
                }
                StatusPill(label = compatibility.status.label, tone = compatTone, showDot = false)
            }
            if (health != null && health.totalAttempts > 0) {
                val relTone = when {
                    health.reliabilityScore >= 80 -> StatusTone.SUCCESS
                    health.reliabilityScore >= 55 -> StatusTone.WARNING
                    else -> StatusTone.ERROR
                }
                StatusPill(
                    label = "Rel ${health.reliabilityScore}% (${health.successCount}/${health.totalAttempts})",
                    tone = relTone,
                    showDot = false
                )
            }
        }

        val capabilityMeta = ToolCapabilityIndex.metadataFor(tool)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Effects: ${capabilityMeta.sideEffectsSummary}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )

        Spacer(modifier = Modifier.height(6.dp))
        val permsText = if (tool.requiredPermissionIds.isEmpty()) {
            "No special permissions"
        } else {
            "Requires: ${tool.requiredPermissionIds.joinToString(", ")}"
        }
        Text(
            text = permsText,
            style = MaterialTheme.typography.labelSmall,
            color = if (missingPermissions.isNotEmpty() && tool.status == ToolImplementationStatus.REQUIRES_SETUP) {
                MaterialTheme.colorScheme.tertiary
            } else {
                MaterialTheme.colorScheme.secondary
            }
        )

        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (missingPermissions.isNotEmpty() && tool.id != "ui_automation" && tool.id != "shizuku_status") {
                OutlinedButton(
                    onClick = onPermissionsClick,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("tool_perms_${tool.id}")
                ) {
                    Text("Setup")
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            Button(
                onClick = onRunClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("tool_run_${tool.id}")
            ) {
                Icon(
                    imageVector = Icons.Outlined.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Test Tool")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolTestDialog(
    tool: ToolDefinition,
    draftArgs: Map<String, String>,
    isRunning: Boolean,
    lastResult: ToolExecutionResult?,
    pendingConfirmation: ToolExecutionResult.NeedsConfirmation?,
    onArgChange: (String, String) -> Unit,
    onDismiss: () -> Unit,
    onRun: (Boolean) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Column {
                Text(tool.name)
                Text(
                    text = "${tool.id} • ${tool.riskLevel.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = tool.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (tool.parameters.isEmpty()) {
                    Text(
                        text = "No parameters required. Tap Execute to run real Android check.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                } else {
                    tool.parameters.forEach { param ->
                        val currentValue = draftArgs[param.name].orEmpty()
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "${param.name}${if (param.required) " *" else ""} (${param.type.jsonType})",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = param.description,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (param.enumValues.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    param.enumValues.forEach { option ->
                                        FilterChip(
                                            selected = currentValue.equals(option, ignoreCase = true),
                                            onClick = { onArgChange(param.name, option) },
                                            label = { Text(option) },
                                            modifier = Modifier.heightIn(min = 48.dp)
                                        )
                                    }
                                }
                            } else {
                                OutlinedTextField(
                                    value = currentValue,
                                    onValueChange = { onArgChange(param.name, it) },
                                    singleLine = param.name != "content" && param.name != "body",
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("tool_arg_${param.name}")
                                )
                            }
                        }
                    }
                }

                if (isRunning) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Executing…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                if (pendingConfirmation != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "Confirmation Required",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Text(
                                text = pendingConfirmation.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }

                if (lastResult != null && lastResult !is ToolExecutionResult.NeedsConfirmation) {
                    ToolExecutionResultCard(result = lastResult)
                }
            }
        },
        confirmButton = {
            if (pendingConfirmation != null) {
                Button(
                    onClick = { onRun(true) },
                    enabled = !isRunning,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiary,
                        contentColor = MaterialTheme.colorScheme.onTertiary
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("tool_dialog_confirm_button")
                ) {
                    Text("Approve & Execute")
                }
            } else {
                Button(
                    onClick = { onRun(false) },
                    enabled = !isRunning,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("tool_dialog_execute_button")
                ) {
                    Text("Execute")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Close")
            }
        }
    )
}

@Composable
private fun ToolExecutionResultCard(result: ToolExecutionResult) {
    val (title, body, isError) = when (result) {
        is ToolExecutionResult.Succeeded -> {
            val details = result.output
                .filterKeys { !it.startsWith("_") }
                .entries
                .take(10)
                .joinToString("\n") { (k, v) -> "• $k: $v" }
            Triple(
                "Succeeded",
                if (details.isNotEmpty()) "${result.summary}\n$details" else result.summary,
                false
            )
        }
        is ToolExecutionResult.MissingPermission -> Triple(
            "Permission Required",
            result.detail,
            true
        )
        is ToolExecutionResult.Denied -> Triple("Denied", result.reason, true)
        is ToolExecutionResult.TimedOut -> Triple(
            "Timed Out",
            "Exceeded ${result.timeoutMs} ms timeout.",
            true
        )
        is ToolExecutionResult.Cancelled -> Triple("Cancelled", result.reason, true)
        is ToolExecutionResult.NotImplemented -> Triple(
            "Unavailable",
            "Scheduled for ${result.targetPhase}.",
            true
        )
        is ToolExecutionResult.Failed -> Triple(
            "Failed (${result.errorType.code})",
            result.error,
            true
        )
        is ToolExecutionResult.NeedsConfirmation -> Triple("Confirmation", result.reason, false)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isError) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.primaryContainer,
        border = BorderStroke(
            1.dp,
            if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
            else MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("tool_dialog_result_card")
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}
