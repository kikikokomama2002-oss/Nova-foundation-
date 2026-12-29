package com.example.presentation.permissions

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.util.TimeFormatter
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun PermissionsScreen(
    viewModel: PermissionsViewModel,
    onBack: () -> Unit,
    onOpenShizuku: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val safPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                context.contentResolver.takePersistableUriPermission(uri, flags)
            }
            viewModel.onSafTreeGranted(uri.toString())
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onNotificationPermissionResult(granted)
    }

    val openSettingsFor: (PermissionType) -> Unit = { type ->
        val intent = when (type) {
            PermissionType.FILE_ACCESS -> null
            PermissionType.POST_NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    }
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                }
            }
            PermissionType.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            PermissionType.NOTIFICATION_ACCESS -> Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            PermissionType.PACKAGE_VISIBILITY -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            )
            PermissionType.SHIZUKU -> context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        }
        if (type == PermissionType.SHIZUKU && onOpenShizuku != null) {
            onOpenShizuku()
        } else if (type == PermissionType.FILE_ACCESS) {
            safPickerLauncher.launch(null)
        } else if (type == PermissionType.POST_NOTIFICATIONS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (intent != null) {
            runCatching {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    PermissionsScreenContent(
        state = state,
        onBack = onBack,
        onRefresh = { viewModel.refresh() },
        onAction = openSettingsFor,
        onGrantSafFolder = { safPickerLauncher.launch(null) },
        onRevokeSafFolder = viewModel::revokeSafTree,
        modifier = modifier
    )
}

@Composable
fun PermissionsScreenContent(
    state: PermissionsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit = {},
    onAction: (PermissionType) -> Unit = {},
    onGrantSafFolder: () -> Unit = {},
    onRevokeSafFolder: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "Permissions",
            subtitle = "Live check • ${TimeFormatter.formatClock(state.lastCheckedMillis)}",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("permissions_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.cd_refresh_permissions),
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
                val a11yState = state.permissions.firstOrNull { it.type == PermissionType.ACCESSIBILITY }
                val bannerText = when (a11yState?.status) {
                    PermissionStatus.GRANTED ->
                        "Personal sideloaded build: NovaAccessibilityService is enabled and live-connected. NotificationListenerService, QUERY_ALL_PACKAGES, and MANAGE_EXTERNAL_STORAGE remain omitted. All statuses below reflect live Android system checks."
                    PermissionStatus.NOT_CONFIGURED ->
                        "Personal sideloaded build: NovaAccessibilityService is already enabled in Settings, awaiting live binder connection (not a missing permission). NotificationListenerService, QUERY_ALL_PACKAGES, and MANAGE_EXTERNAL_STORAGE remain omitted."
                    PermissionStatus.RESTRICTED_BY_POLICY, null ->
                        "AccessibilityService is not registered in this installed APK. NotificationListenerService, QUERY_ALL_PACKAGES, and MANAGE_EXTERNAL_STORAGE are also omitted. All statuses below reflect live Android system checks."
                    else ->
                        "Personal sideloaded build: NovaAccessibilityService is registered (disabled until enabled in Android Accessibility Settings). NotificationListenerService, QUERY_ALL_PACKAGES, and MANAGE_EXTERNAL_STORAGE remain omitted. All statuses below reflect live Android system checks."
                }
                PhaseNoticeBanner(
                    text = bannerText,
                    tone = when (a11yState?.status) {
                        PermissionStatus.GRANTED -> StatusTone.SUCCESS
                        PermissionStatus.NOT_CONFIGURED -> StatusTone.WARNING
                        else -> StatusTone.ACCENT
                    }
                )
            }

            if (!state.feedbackMessage.isNullOrBlank()) {
                item {
                    PhaseNoticeBanner(text = state.feedbackMessage, tone = StatusTone.SUCCESS)
                }
            }

            items(state.permissions, key = { it.type.id }) { item ->
                PermissionStatusCard(
                    item = item,
                    safGrantedUris = if (item.type == PermissionType.FILE_ACCESS) state.safGrantedUris else emptyList(),
                    onActionClick = { onAction(item.type) },
                    onGrantSafFolder = onGrantSafFolder,
                    onRevokeSafFolder = onRevokeSafFolder
                )
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun PermissionStatusCard(
    item: SystemPermissionState,
    safGrantedUris: List<String>,
    onActionClick: () -> Unit,
    onGrantSafFolder: () -> Unit,
    onRevokeSafFolder: (String) -> Unit
) {
    val tone = when (item.status) {
        PermissionStatus.GRANTED -> StatusTone.SUCCESS
        PermissionStatus.NOT_GRANTED -> StatusTone.ERROR
        PermissionStatus.NOT_CONFIGURED -> StatusTone.WARNING
        PermissionStatus.NOT_AVAILABLE -> StatusTone.NEUTRAL
        PermissionStatus.RESTRICTED_BY_POLICY -> StatusTone.WARNING
        PermissionStatus.DEFERRED_PHASE_2 -> StatusTone.WARNING
    }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("permission_card_${item.type.id}")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            StatusPill(label = item.status.label, tone = tone)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = item.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = item.statusDetail,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
        if (!item.limitationNote.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = item.limitationNote,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }
        if (item.dependentToolIds.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Tools: ${item.dependentToolIds.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Rationale: ${item.rationale}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (item.type == PermissionType.FILE_ACCESS && safGrantedUris.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            safGrantedUris.forEach { uri ->
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = Uri.decode(uri).substringAfterLast(':').ifBlank { uri },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { onRevokeSafFolder(uri) },
                            modifier = Modifier.testTag("permission_revoke_saf_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Revoke folder access",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }

        val actionLabel = item.settingsActionLabel ?: when (item.type) {
            PermissionType.FILE_ACCESS -> "Grant Folder (SAF)"
            PermissionType.POST_NOTIFICATIONS -> if (item.status == PermissionStatus.GRANTED) "Notification Settings" else "Allow Alerts"
            PermissionType.ACCESSIBILITY -> "Open Settings"
            PermissionType.NOTIFICATION_ACCESS -> "Open Settings"
            PermissionType.PACKAGE_VISIBILITY -> "App Info"
            PermissionType.SHIZUKU -> if (item.status == PermissionStatus.NOT_AVAILABLE) null else "Open Shizuku"
        }

        if (actionLabel != null && (item.settingsActionAvailable || item.type == PermissionType.FILE_ACCESS || item.type == PermissionType.POST_NOTIFICATIONS)) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                if (item.type == PermissionType.FILE_ACCESS) {
                    Button(
                        onClick = onGrantSafFolder,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("permission_action_${item.type.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.widthIn(min = 6.dp))
                        Text(actionLabel)
                    }
                } else {
                    OutlinedButton(
                        onClick = onActionClick,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("permission_action_${item.type.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.OpenInNew,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.widthIn(min = 6.dp))
                        Text(actionLabel)
                    }
                }
            }
        }
    }
}
