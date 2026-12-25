package com.example.presentation.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.automation.AccessibilitySelfTestReport
import com.example.automation.AccessibilityServiceStatus
import com.example.automation.SelfTestStepStatus
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppThemeMode
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import androidx.compose.runtime.LaunchedEffect
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.WorkingFolderCard
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenAiModels: (() -> Unit)? = null,
    onOpenShizuku: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showWipeConfirm by remember { mutableStateOf(false) }
    var showClearMemoriesConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshSafStatus()
        viewModel.refreshAccessibilityStatus()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAccessibilityStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Settings",
            subtitle = "Appearance, Privacy & App Info",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp)
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("settings_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                WorkingFolderCard(
                    folderLabel = state.safFolderLabel,
                    statusSummary = state.safStatusSummary,
                    activeTreeUri = state.safActiveTreeUri,
                    feedbackMessage = state.safFeedback,
                    onTreeSelected = viewModel::persistSafTreeUri,
                    onRevoke = viewModel::revokeSafTreeUri,
                    testTagPrefix = "settings_saf_folder"
                )
            }

            if (onOpenAiModels != null) {
                item {
                    NovaSurfaceCard {
                        SectionHeader(title = "Custom Providers & Model Discovery")
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Add custom OpenAI-, Gemini-, or Anthropic-compatible endpoints, discover models, and run compatibility probes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onOpenAiModels,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_open_custom_providers")
                        ) {
                            Text("Manage Providers & Models")
                        }
                    }
                }
            }

            if (onOpenShizuku != null) {
                item {
                    NovaSurfaceCard {
                        SectionHeader(title = "Shizuku & Enhanced Capabilities")
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Optional official Shizuku binder integration (ADB or Root), live capability dashboard, diagnostics, and Android 13 Wireless Debugging setup guide.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onOpenShizuku,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("settings_open_shizuku")
                        ) {
                            Text("Open Shizuku Settings")
                        }
                    }
                }
            }

            state.accessibilityStatus?.let { a11y ->
                item {
                    AccessibilityUiAutomationCard(
                        status = a11y,
                        selfTestRunning = state.accessibilitySelfTestRunning,
                        selfTestReport = state.accessibilitySelfTestReport,
                        onOpenAccessibilitySettings = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        onRefresh = viewModel::refreshAccessibilityStatus,
                        onRunSelfTest = viewModel::runAccessibilitySelfTest,
                        onCancelSelfTest = viewModel::cancelAccessibilitySelfTest
                    )
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Appearance & Theme")
                    Spacer(modifier = Modifier.height(8.dp))
                    AppThemeMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.setThemeMode(mode) }
                                .padding(vertical = 6.dp)
                                .testTag("theme_option_${mode.name.lowercase()}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = state.preferences.themeMode == mode,
                                onClick = { viewModel.setThemeMode(mode) }
                            )
                            Column {
                                Text(mode.label, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    mode.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Language")
                    Spacer(modifier = Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(AppLanguage.entries) { lang ->
                            FilterChip(
                                selected = state.preferences.language == lang,
                                onClick = { viewModel.setLanguage(lang) },
                                label = { Text(lang.displayName) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                )
                            )
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Notifications & Privacy")
                    Spacer(modifier = Modifier.height(8.dp))
                    SettingsToggleRow(
                        title = "Operator notifications",
                        subtitle = "Status updates for future background tasks (Phase 2)",
                        checked = state.preferences.notificationsEnabled,
                        onCheckedChange = viewModel::setNotificationsEnabled
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Persist chat history locally",
                        subtitle = "Store conversations on-device using Room",
                        checked = state.preferences.saveConversationHistory,
                        onCheckedChange = viewModel::setSaveConversationHistory
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Redact credentials in logs",
                        subtitle = "Always strip API keys and Bearer tokens from activity entries",
                        checked = state.preferences.privacyRedactLogs,
                        onCheckedChange = viewModel::setPrivacyRedactLogs
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { showWipeConfirm = true },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.testTag("settings_wipe_data_button")
                    ) {
                        Text("Clear All Local Data & Keys")
                    }
                    if (!state.feedbackMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = state.feedbackMessage.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Proactive Automation & Background")
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Scheduled jobs run through Android WorkManager. Approval-gated actions always pause and post a local notification rather than auto-running silently.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Background scheduled tasks",
                        subtitle = "Allow WorkManager to run eligible one-time and periodic schedules",
                        checked = state.preferences.backgroundExecutionEnabled,
                        onCheckedChange = viewModel::setBackgroundExecutionEnabled,
                        switchTag = "settings_toggle_background_execution"
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Proactive suggestions",
                        subtitle = "Surface dismissible workflow and recovery suggestions on Home",
                        checked = state.preferences.proactiveSuggestionsEnabled,
                        onCheckedChange = viewModel::setProactiveSuggestionsEnabled,
                        switchTag = "settings_toggle_proactive_suggestions"
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Note: Android Doze mode, App Standby buckets, and OEM battery savers can defer periodic jobs (15-minute WorkManager minimum).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Intelligent Memory & Privacy")
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Memories stay strictly on-device in Room. Passwords, API keys, and Restricted Local memories are never sent to AI providers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Auto-learn preferences & context",
                        subtitle = "Extract explicit preferences, project facts, and corrections from conversations",
                        checked = state.preferences.autoExtractMemories,
                        onCheckedChange = viewModel::setAutoExtractMemories,
                        switchTag = "settings_toggle_auto_extract_memory"
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Retain task execution lessons",
                        subtitle = "Save verified agent outcomes and recovery strategies as episodic memories",
                        checked = state.preferences.retainTaskExperiences,
                        onCheckedChange = viewModel::setRetainTaskExperiences,
                        switchTag = "settings_toggle_retain_task_exp"
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingsToggleRow(
                        title = "Automatic memory consolidation",
                        subtitle = "Deduplicate, merge, flag conflicts, and summarize aging episodic records",
                        checked = state.preferences.memoryConsolidationEnabled,
                        onCheckedChange = viewModel::setMemoryConsolidationEnabled,
                        switchTag = "settings_toggle_memory_consolidation"
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { showClearMemoriesConfirm = true },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.testTag("settings_clear_memories_button")
                    ) {
                        Text("Clear Long-Term Memories")
                    }
                    if (!state.feedbackMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = state.feedbackMessage.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            item {
                ReliabilitySettingsCard(
                    state = state,
                    onAnalyzeTelemetry = viewModel::refreshReliabilityAndProposals,
                    onRunMaintenance = viewModel::runDatabaseMaintenance,
                    onApproveCandidate = viewModel::approveImprovementCandidate,
                    onRollbackCandidate = viewModel::rollbackImprovementCandidate,
                    onDismissCandidate = viewModel::dismissImprovementCandidate
                )
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Application Information")
                    Spacer(modifier = Modifier.height(8.dp))
                    InfoRow("Application", "NOVA • AI Phone Operator")
                    InfoRow("Phase", "Phase 9 — Production Release")
                    InfoRow("Version", "1.0.0")
                    InfoRow("Target Hardware", "Samsung Galaxy S20 FE")
                    InfoRow("Current Device", state.deviceSummary)
                    InfoRow("Cloud Backup", "Disabled for secrets & database")
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Clear all local data?") },
            text = {
                Text("This removes all saved chats, memory records, activity logs, and Keystore-encrypted API keys from this device.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.wipeLocalData()
                        showWipeConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Clear Data")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
    if (showClearMemoriesConfirm) {
        AlertDialog(
            onDismissRequest = { showClearMemoriesConfirm = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("Clear NOVA long-term memories?") },
            text = {
                Text("This deletes all stored user preferences, project context, episodic lessons, and knowledge memories from Room.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.clearLongTermMemories()
                        showClearMemoriesConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("settings_clear_memories_confirm")
                ) {
                    Text("Clear Memories")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearMemoriesConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    switchTag: String? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (switchTag != null) Modifier.testTag(switchTag) else Modifier
        )
    }
}

@Composable
private fun AccessibilityUiAutomationCard(
    status: AccessibilityServiceStatus,
    selfTestRunning: Boolean,
    selfTestReport: AccessibilitySelfTestReport?,
    onOpenAccessibilitySettings: () -> Unit,
    onRefresh: () -> Unit,
    onRunSelfTest: () -> Unit,
    onCancelSelfTest: () -> Unit
) {
    val pillLabel = when {
        status.isUiAutomationAvailable -> "Available"
        !status.isServiceRegistered -> "Not in APK"
        status.isPermissionEnabled -> "Awaiting Binder"
        else -> "Disabled"
    }
    val pillTone = when {
        status.isUiAutomationAvailable -> StatusTone.SUCCESS
        !status.isServiceRegistered -> StatusTone.ERROR
        status.isPermissionEnabled -> StatusTone.WARNING
        else -> StatusTone.WARNING
    }

    NovaSurfaceCard(modifier = Modifier.testTag("settings_accessibility_card")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            androidx.compose.foundation.layout.Box(modifier = Modifier.weight(1f)) {
                SectionHeader(title = "Accessibility & UI Automation")
            }
            StatusPill(label = pillLabel, tone = pillTone)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = status.detailMessage,
            style = MaterialTheme.typography.bodySmall,
            color = if (!status.isServiceRegistered) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.testTag("settings_accessibility_detail")
        )
        Spacer(modifier = Modifier.height(8.dp))
        InfoRow("Service registered", if (status.isServiceRegistered) "Yes" else "No")
        InfoRow("Accessibility permission", if (status.isPermissionEnabled) "Enabled" else "Disabled")
        InfoRow("Service connected", if (status.isServiceConnected) "Connected" else "Disconnected")
        InfoRow("UI Automation", if (status.isUiAutomationAvailable) "Available" else "Unavailable")
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("settings_refresh_accessibility_button")
            ) {
                Text("Refresh")
            }
            Button(
                onClick = onOpenAccessibilitySettings,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("settings_open_accessibility_button")
            ) {
                Text("Open Accessibility Settings")
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (selfTestRunning) {
            OutlinedButton(
                onClick = onCancelSelfTest,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("settings_cancel_accessibility_test_button")
            ) {
                Text("Cancel Self-Test (Running…)")
            }
        } else {
            OutlinedButton(
                onClick = onRunSelfTest,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("settings_run_accessibility_test_button")
            ) {
                Text("Run Settings → Battery Accessibility Test")
            }
        }
        if (selfTestReport != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Accessibility-Only Test Result",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StatusPill(
                    label = if (selfTestReport.passed) "PASS" else "FAIL",
                    tone = if (selfTestReport.passed) StatusTone.SUCCESS else StatusTone.ERROR
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = selfTestReport.summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (selfTestReport.passed) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.error
                },
                modifier = Modifier.testTag("settings_accessibility_test_summary")
            )
            Spacer(modifier = Modifier.height(6.dp))
            selfTestReport.steps.forEach { step ->
                val statusTag = when (step.status) {
                    SelfTestStepStatus.PASS -> "PASS"
                    SelfTestStepStatus.FAIL -> "FAIL"
                    SelfTestStepStatus.SKIPPED -> "SKIP"
                }
                Text(
                    text = "${step.number}. [$statusTag] ${step.name}: ${step.detail}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (step.status == SelfTestStepStatus.FAIL) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
