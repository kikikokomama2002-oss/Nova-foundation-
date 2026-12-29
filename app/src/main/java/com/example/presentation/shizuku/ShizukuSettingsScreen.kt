package com.example.presentation.shizuku

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.util.TimeFormatter
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop
import com.example.shizuku.CapabilityAvailability
import com.example.shizuku.DeviceCapabilitySpec
import com.example.shizuku.SetupGuideStep
import com.example.shizuku.ShizukuConnectionState

@Composable
fun ShizukuSettingsScreen(
    viewModel: ShizukuViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAll()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val openShizukuApp: () -> Unit = {
        val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) {
            runCatching { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        } else {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(web) }
        }
    }

    val openDevOptions: () -> Unit = {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Shizuku & Capabilities",
            subtitle = state.snapshot.accessMode.label,
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                IconButton(
                    onClick = { viewModel.checkConnectionAndRefresh() },
                    modifier = Modifier.testTag("shizuku_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh Shizuku status",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        )

        val snap = state.snapshot
        val stateTone = when (snap.connectionState) {
            ShizukuConnectionState.AUTHORIZED_ADB,
            ShizukuConnectionState.AUTHORIZED_ROOT -> StatusTone.SUCCESS
            ShizukuConnectionState.RUNNING_UNAUTHORIZED -> StatusTone.WARNING
            ShizukuConnectionState.SERVICE_INTERRUPTED,
            ShizukuConnectionState.RUNNING_PRE_V11 -> StatusTone.ERROR
            ShizukuConnectionState.INSTALLED_NOT_RUNNING,
            ShizukuConnectionState.NOT_INSTALLED -> StatusTone.NEUTRAL
        }

        val availableNow = state.capabilities.filter { it.availability.isUsableNow }
        val needsShizuku = state.capabilities.filter {
            it.availability in setOf(
                CapabilityAvailability.REQUIRES_SHIZUKU_INSTALL,
                CapabilityAvailability.REQUIRES_SHIZUKU_START,
                CapabilityAvailability.REQUIRES_SHIZUKU_AUTH
            )
        }
        val needsPermission = state.capabilities.filter {
            it.availability == CapabilityAvailability.REQUIRES_PERMISSION ||
                it.availability == CapabilityAvailability.AWAITING_CONNECTION
        }
        val restricted = state.capabilities.filter {
            it.availability in setOf(
                CapabilityAvailability.RESTRICTED_BY_POLICY,
                CapabilityAvailability.UNSUPPORTED
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("shizuku_settings_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                PhaseNoticeBanner(
                    text = "Shizuku Enhanced Mode is completely optional. NOVA works in Standard Mode without Shizuku, and arbitrary shell or code execution remains permanently blocked.",
                    tone = StatusTone.ACCENT
                )
            }

            item {
                NovaSurfaceCard(modifier = Modifier.testTag("shizuku_status_card")) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Security,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Shizuku Binder Status",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        StatusPill(
                            label = snap.connectionState.label,
                            tone = stateTone
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = snap.statusDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    StatusMetaRow("Access Mode", snap.accessMode.label)
                    StatusMetaRow("Package Installed", if (snap.isInstalled) "Yes" else "No")
                    StatusMetaRow("Binder Alive", if (snap.isBinderAlive) "Connected" else "Stopped")
                    StatusMetaRow("Authorization", if (snap.isAuthorized) "Granted" else "Not granted")
                    snap.shizukuVersion?.let { StatusMetaRow("Shizuku Version", "v$it") }
                    snap.serverUid?.let { uid ->
                        val role = if (uid == 0) "Root" else if (uid == 2000) "ADB Shell" else "UID"
                        StatusMetaRow("Server UID", "$uid ($role)")
                    }
                    snap.seLinuxContext?.let { StatusMetaRow("SELinux Context", it) }
                    if (snap.lastCheckedAt > 0L) {
                        StatusMetaRow("Last Checked", TimeFormatter.formatClock(snap.lastCheckedAt))
                    }
                    if (!state.feedbackMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = state.feedbackMessage.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.testTag("shizuku_feedback_text")
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { viewModel.checkConnectionAndRefresh() },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("shizuku_check_status_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Check Status")
                        }
                        if (snap.connectionState == ShizukuConnectionState.RUNNING_UNAUTHORIZED) {
                            Button(
                                onClick = { viewModel.requestPermission() },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("shizuku_request_permission_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.VerifiedUser,
                                    contentDescription = null
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Authorize")
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = openShizukuApp,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("shizuku_open_app_button")
                        ) {
                            Icon(imageVector = Icons.Outlined.OpenInNew, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (snap.isInstalled) "Open Shizuku" else "Get Shizuku")
                        }
                        OutlinedButton(
                            onClick = openDevOptions,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("shizuku_dev_options_button")
                        ) {
                            Icon(imageVector = Icons.Outlined.DeveloperMode, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Dev Options")
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard(modifier = Modifier.testTag("shizuku_capability_summary_card")) {
                    SectionHeader(title = "Capability Dashboard")
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        SummaryChip("Ready", state.summary.availableNow.toString(), StatusTone.SUCCESS)
                        SummaryChip("Shizuku", state.summary.needsShizukuSetup.toString(), StatusTone.ACCENT)
                        SummaryChip("Permission", state.summary.needsPermission.toString(), StatusTone.WARNING)
                        SummaryChip("Restricted", state.summary.restrictedOrUnsupported.toString(), StatusTone.NEUTRAL)
                    }
                }
            }

            if (availableNow.isNotEmpty()) {
                item { SectionHeader(title = "Available Now (${availableNow.size})") }
                items(availableNow, key = { it.id }) { spec ->
                    CapabilitySpecCard(spec = spec, tone = StatusTone.SUCCESS)
                }
            }

            if (needsShizuku.isNotEmpty()) {
                item { SectionHeader(title = "Requires Shizuku Authorization (${needsShizuku.size})") }
                items(needsShizuku, key = { it.id }) { spec ->
                    CapabilitySpecCard(spec = spec, tone = StatusTone.ACCENT)
                }
            }

            if (needsPermission.isNotEmpty()) {
                item { SectionHeader(title = "Needs Android Permission (${needsPermission.size})") }
                items(needsPermission, key = { it.id }) { spec ->
                    CapabilitySpecCard(spec = spec, tone = StatusTone.WARNING)
                }
            }

            if (restricted.isNotEmpty()) {
                item { SectionHeader(title = "Restricted or Unsupported (${restricted.size})") }
                items(restricted, key = { it.id }) { spec ->
                    CapabilitySpecCard(spec = spec, tone = StatusTone.ERROR)
                }
            }

            item {
                GuideCard(
                    title = "Android 13+ Wireless Debugging Setup",
                    steps = state.wirelessGuideSteps,
                    footer = state.postRebootNote,
                    testTag = "shizuku_wireless_guide_card"
                )
            }

            item {
                GuideCard(
                    title = "Root-Based Setup (Optional)",
                    steps = state.rootGuideSteps,
                    footer = null,
                    testTag = "shizuku_root_guide_card"
                )
            }

            if (state.diagnostics.isNotEmpty()) {
                item {
                    NovaSurfaceCard(modifier = Modifier.testTag("shizuku_diagnostics_card")) {
                        SectionHeader(title = "Read-Only Diagnostic Snapshot")
                        Spacer(modifier = Modifier.height(6.dp))
                        state.diagnostics.entries.take(16).forEach { (k, v) ->
                            StatusMetaRow(k, v)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusMetaRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun SummaryChip(label: String, count: String, tone: StatusTone) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = count,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface
        )
        StatusPill(label = label, tone = tone, showDot = false)
    }
}

@Composable
private fun CapabilitySpecCard(spec: DeviceCapabilitySpec, tone: StatusTone) {
    NovaSurfaceCard(modifier = Modifier.testTag("capability_card_${spec.id}")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = spec.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${spec.category} • ${spec.verificationMethod.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            StatusPill(label = spec.availability.label, tone = tone, showDot = false)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = spec.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = spec.availabilityReason,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun GuideCard(
    title: String,
    steps: List<SetupGuideStep>,
    footer: String?,
    testTag: String
) {
    NovaSurfaceCard(modifier = Modifier.testTag(testTag)) {
        SectionHeader(title = title)
        Spacer(modifier = Modifier.height(8.dp))
        steps.forEachIndexed { idx, step ->
            if (idx > 0) HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                text = "${step.number}. ${step.title}",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = step.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!footer.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = footer,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
