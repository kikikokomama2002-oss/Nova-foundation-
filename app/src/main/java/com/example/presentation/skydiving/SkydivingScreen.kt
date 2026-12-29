package com.example.presentation.skydiving

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.core.app.ActivityCompat
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop
import com.example.skydiving.SkydivingFloatingIndicator
import com.example.skydiving.SkydivingMarkVisualState
import com.example.skydiving.SkydivingObservationStatus
import com.example.skydiving.SkydivingOverlayState
import com.example.skydiving.SkydivingSessionState
import com.example.skydiving.SkydivingTurnRecord
import com.example.skydiving.SkydivingVerificationStatus

@Composable
fun SkydivingScreen(
    viewModel: SkydivingViewModel,
    onBack: () -> Unit,
    onOpenPermissions: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var commandDraft by remember { mutableStateOf("") }
    var previewMode by remember { mutableStateOf<SkydivingMarkVisualState?>(null) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshCapabilities()
        if (granted) {
            viewModel.startSession()
        } else {
            val activity = context.findActivity()
            val permanentlyDenied = activity != null &&
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
            viewModel.reportMicPermissionDenied(permanentlyDenied = permanentlyDenied)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshCapabilities()
    }

    LaunchedEffect(Unit) {
        viewModel.refreshCapabilities()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshCapabilities()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val previewOverlayState = remember(state, previewMode) {
        val live = state.toOverlayState()
        if (previewMode != null && !state.sessionState.isRunning) {
            val mode = previewMode!!
            SkydivingOverlayState(
                isOverlayShowing = true,
                isResponseDismissed = false,
                isResponseExpanded = false,
                markState = mode,
                sessionState = when (mode) {
                    SkydivingMarkVisualState.ACTIVE -> SkydivingSessionState.ACTIVE
                    SkydivingMarkVisualState.LISTENING -> SkydivingSessionState.LISTENING
                    SkydivingMarkVisualState.PROCESSING -> SkydivingSessionState.PROCESSING
                    SkydivingMarkVisualState.PAUSED -> SkydivingSessionState.PAUSED
                    SkydivingMarkVisualState.STOPPED -> SkydivingSessionState.STOPPED
                },
                statusLine = when (mode) {
                    SkydivingMarkVisualState.ACTIVE -> "Action verified."
                    SkydivingMarkVisualState.LISTENING -> "Listening…"
                    SkydivingMarkVisualState.PROCESSING -> "Observing screen…"
                    SkydivingMarkVisualState.PAUSED -> "Paused"
                    SkydivingMarkVisualState.STOPPED -> "Stopped"
                },
                responseText = when (mode) {
                    SkydivingMarkVisualState.ACTIVE -> "Opened Settings and verified Battery screen."
                    SkydivingMarkVisualState.LISTENING -> ""
                    SkydivingMarkVisualState.PROCESSING -> "Understanding command and matching visible controls."
                    SkydivingMarkVisualState.PAUSED -> "SKYDIVING is paused. Tap Resume when ready."
                    SkydivingMarkVisualState.STOPPED -> "SKYDIVING is off. Tap Start to begin voice control."
                },
                partialTranscript = if (mode == SkydivingMarkVisualState.LISTENING) "scroll down to battery" else "",
                verificationStatus = if (mode == SkydivingMarkVisualState.ACTIVE) {
                    SkydivingVerificationStatus.VERIFIED
                } else {
                    SkydivingVerificationStatus.NOT_APPLICABLE
                },
                micActive = mode == SkydivingMarkVisualState.LISTENING
            )
        } else {
            live
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = stringResource(R.string.skydiving_title),
            subtitle = stringResource(R.string.skydiving_subtitle),
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                StatusPill(
                    label = state.sessionState.label,
                    tone = when (state.sessionState) {
                        SkydivingSessionState.LISTENING,
                        SkydivingSessionState.ACTIVE,
                        SkydivingSessionState.SPEAKING -> StatusTone.ACCENT
                        SkydivingSessionState.PROCESSING,
                        SkydivingSessionState.EXECUTING,
                        SkydivingSessionState.STARTING -> StatusTone.SUCCESS
                        SkydivingSessionState.PAUSED,
                        SkydivingSessionState.AWAITING_AUTHORIZATION -> StatusTone.WARNING
                        SkydivingSessionState.BLOCKED -> StatusTone.ERROR
                        SkydivingSessionState.STOPPED -> StatusTone.NEUTRAL
                    }
                )
                IconButton(
                    onClick = { viewModel.refreshCapabilities() },
                    modifier = Modifier.testTag("skydiving_refresh_caps_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = stringResource(R.string.cd_refresh_permissions),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Live Floating Overlay Preview & State Showcase
            item {
                NovaSurfaceCard(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
                ) {
                    SectionHeader(
                        title = "Floating Indicator",
                        trailing = {
                            Text(
                                text = if (state.isOverlayShowing) "LIVE OVER APPS" else "PREVIEW",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.isOverlayShowing) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color(0xFF070B10),
                                        Color(0xFF0E1720)
                                    )
                                )
                            )
                            .border(1.dp, com.example.ui.theme.NovaThemeExtras.colors.outlineSubtle, RoundedCornerShape(16.dp))
                            .padding(vertical = 18.dp, horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        SkydivingFloatingIndicator(
                            state = previewOverlayState,
                            onToggleResponse = {
                                if (previewMode == null || state.sessionState.isRunning) {
                                    viewModel.toggleResponseVisibility()
                                }
                            },
                            onToggleExpanded = { viewModel.toggleResponseExpanded() },
                            onDismissResponse = {
                                if (previewMode == null || state.sessionState.isRunning) {
                                    viewModel.dismissResponseArea()
                                }
                            },
                            onToggleMicOrInterrupt = { viewModel.toggleListening() },
                            onTogglePauseResume = {
                                if (state.sessionState == SkydivingSessionState.PAUSED) {
                                    viewModel.resumeSession()
                                } else {
                                    viewModel.pauseSession()
                                }
                            },
                            onStopSession = {
                                previewMode = null
                                viewModel.stopSession()
                            },
                            onApproveAuth = { viewModel.approvePendingAuthorization() },
                            onDenyAuth = { viewModel.denyPendingAuthorization() },
                            centerAligned = true
                        )
                    }

                    if (!state.sessionState.isRunning) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Preview marker states",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(SkydivingMarkVisualState.entries) { mode ->
                                FilterChip(
                                    selected = (previewMode ?: state.sessionState.toMarkVisualState()) == mode,
                                    onClick = { previewMode = if (previewMode == mode) null else mode },
                                    label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = Modifier.testTag("skydiving_preview_${mode.name.lowercase()}")
                                )
                            }
                        }
                    }
                }
            }

            // Blocker banner with direct recovery actions when something genuine is unavailable
            if (!state.blockerMessage.isNullOrBlank()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PhaseNoticeBanner(
                            text = state.blockerMessage.orEmpty(),
                            tone = StatusTone.WARNING
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (!state.capabilities.recordAudioGranted) {
                                OutlinedButton(
                                    onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skydiving_blocker_grant_mic_button")
                                ) {
                                    Text("Grant Mic", style = MaterialTheme.typography.labelSmall)
                                }
                            } else if (!state.capabilities.canObserveAndInteract && state.capabilities.accessibilityDeclared) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skydiving_blocker_open_a11y_button")
                                ) {
                                    Text("Accessibility", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (!state.capabilities.recordAudioGranted ||
                                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    state.capabilities.accessibilityDeclared &&
                                    !state.capabilities.canObserveAndInteract)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.parse("package:${context.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("skydiving_blocker_app_info_button")
                                ) {
                                    Text("App Info", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    viewModel.refreshCapabilities()
                                    viewModel.refreshObservation()
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("skydiving_blocker_refresh_button")
                            ) {
                                Text("Refresh", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // Session Controls Card
            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Voice Control Session")
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!state.sessionState.isRunning) {
                            Button(
                                onClick = {
                                    previewMode = null
                                    if (!state.capabilities.recordAudioGranted) {
                                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    } else {
                                        viewModel.startSession()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("skydiving_start_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Mic,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Start SKYDIVING")
                            }
                        } else {
                            Button(
                                onClick = { viewModel.toggleListening() },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("skydiving_listen_button")
                            ) {
                                Icon(
                                    imageVector = if (state.sessionState.isMicActive) Icons.Filled.GraphicEq else Icons.Filled.Mic,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    when (state.sessionState) {
                                        SkydivingSessionState.SPEAKING -> "Interrupt"
                                        SkydivingSessionState.LISTENING -> "Listening"
                                        else -> "Listen"
                                    }
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    if (state.sessionState == SkydivingSessionState.PAUSED) {
                                        viewModel.resumeSession()
                                    } else {
                                        viewModel.pauseSession()
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.testTag("skydiving_pause_resume_button")
                            ) {
                                Icon(
                                    imageVector = if (state.sessionState == SkydivingSessionState.PAUSED) {
                                        Icons.Filled.PlayArrow
                                    } else {
                                        Icons.Filled.Pause
                                    },
                                    contentDescription = stringResource(
                                        if (state.sessionState == SkydivingSessionState.PAUSED) {
                                            R.string.skydiving_cd_resume
                                        } else {
                                            R.string.skydiving_cd_pause
                                        }
                                    ),
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            OutlinedButton(
                                onClick = { viewModel.stopSession() },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.testTag("skydiving_stop_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Stop,
                                    contentDescription = stringResource(R.string.skydiving_cd_stop),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Session-based continuous listening", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Auto-listens briefly after each response; pauses on silence so mic never stays stuck on.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.continuousListening,
                            onCheckedChange = viewModel::setContinuousListening,
                            modifier = Modifier.testTag("skydiving_continuous_toggle")
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Spoken voice feedback (TTS)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Speak short results aloud. Tap mic or say \"be quiet\" anytime to interrupt.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = state.voiceFeedbackEnabled,
                            onCheckedChange = viewModel::setVoiceFeedbackEnabled,
                            modifier = Modifier.testTag("skydiving_tts_toggle")
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = commandDraft,
                            onValueChange = { commandDraft = it },
                            placeholder = {
                                Text(
                                    "Test command (e.g. \"scroll down\", \"read screen\")",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = {
                                val cmd = commandDraft
                                commandDraft = ""
                                viewModel.submitTextCommand(cmd)
                            }),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("skydiving_command_input")
                        )
                        IconButton(
                            onClick = {
                                val cmd = commandDraft
                                commandDraft = ""
                                viewModel.submitTextCommand(cmd)
                            },
                            modifier = Modifier.testTag("skydiving_command_send")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = stringResource(R.string.cd_send_command),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Live Screen Observation Card
            item {
                val screen = state.currentScreen
                val obsTone = when (state.observationStatus) {
                    SkydivingObservationStatus.OBSERVED -> StatusTone.SUCCESS
                    SkydivingObservationStatus.PARTIAL,
                    SkydivingObservationStatus.TRANSITIONING -> StatusTone.ACCENT
                    SkydivingObservationStatus.STALE -> StatusTone.WARNING
                    SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE,
                    SkydivingObservationStatus.FAILED -> StatusTone.ERROR
                }
                NovaSurfaceCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("skydiving_observation_card")
                ) {
                    SectionHeader(
                        title = "Live Screen Observation",
                        trailing = {
                            StatusPill(
                                label = state.observationStatus.label,
                                tone = obsTone,
                                showDot = state.observationStatus == SkydivingObservationStatus.OBSERVED
                            )
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Visibility,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            val title = if (screen != null) {
                                listOfNotNull(
                                    screen.windowTitle?.takeIf { it.isNotBlank() },
                                    screen.packageName.ifBlank { null }
                                ).joinToString(" • ").ifBlank { "Active window" }
                            } else {
                                "No active screen snapshot"
                            }
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val detail = if (screen != null) {
                                val pct = (screen.completeness * 100).toInt().coerceIn(0, 100)
                                val flags = buildList {
                                    if (screen.isStale) add("stale")
                                    if (screen.isPermissionPrompt) add("permission prompt")
                                    if (screen.isDialogOverlay) add("dialog")
                                    if (screen.isLoading) add("loading")
                                    if (screen.isEmpty) add("empty")
                                    if (screen.isError) add("error cue")
                                    if (screen.isSensitive) add("sensitive redacted")
                                    if (screen.isTruncated) add("truncated")
                                }
                                val base = "${screen.elements.size} elements of ${screen.totalVisibleNodes} nodes • ${pct}% coverage"
                                if (flags.isEmpty()) base else "$base (${flags.joinToString(", ")})"
                            } else {
                                state.observationMessage
                            }
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("skydiving_observation_detail")
                            )
                            if (screen != null && state.observationMessage.isNotBlank() && state.observationStatus != SkydivingObservationStatus.OBSERVED) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = state.observationMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(
                            onClick = { viewModel.refreshObservation() },
                            modifier = Modifier.testTag("skydiving_refresh_observation_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = stringResource(R.string.skydiving_cd_refresh_observation),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            // Capabilities & Permissions Card
            item {
                val caps = state.capabilities
                NovaSurfaceCard {
                    SectionHeader(title = "Capabilities & Permissions")
                    Spacer(modifier = Modifier.height(10.dp))

                    CapabilityRow(
                        icon = Icons.Outlined.Mic,
                        title = "Microphone",
                        detail = if (caps.recordAudioGranted) {
                            "Granted for active SKYDIVING sessions"
                        } else {
                            "Needed to hear your voice commands"
                        },
                        statusLabel = if (caps.recordAudioGranted) "Granted" else "Needed",
                        tone = if (caps.recordAudioGranted) StatusTone.SUCCESS else StatusTone.WARNING,
                        actionLabel = if (!caps.recordAudioGranted) "Grant" else null,
                        onAction = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    CapabilityRow(
                        icon = Icons.Outlined.Layers,
                        title = "Floating Overlay",
                        detail = if (caps.overlayPermissionGranted) {
                            "Allowed over other apps"
                        } else {
                            "Lets the SKYDIVING mark appear above other apps"
                        },
                        statusLabel = if (caps.overlayPermissionGranted) "Granted" else "Optional",
                        tone = if (caps.overlayPermissionGranted) StatusTone.SUCCESS else StatusTone.WARNING,
                        actionLabel = if (!caps.overlayPermissionGranted) "Allow" else null,
                        onAction = {
                            runCatching {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            }
                        }
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    val (a11yLabel, a11yTone, a11yDetail) = when {
                        caps.canObserveAndInteract -> Triple(
                            "Connected",
                            StatusTone.SUCCESS,
                            "Observing active UI hierarchy and dispatching semantic actions"
                        )
                        caps.accessibilityEnabledInSettings -> Triple(
                            "Disconnected",
                            StatusTone.ERROR,
                            "Enabled in Settings, but binder is disconnected. Toggle off/on in Accessibility."
                        )
                        caps.accessibilityDeclared -> Triple(
                            "Disabled",
                            StatusTone.WARNING,
                            "Enable \"NOVA UI Automation\" in Accessibility Settings"
                        )
                        else -> Triple(
                            "Missing",
                            StatusTone.ERROR,
                            "AccessibilityService is not declared in this build"
                        )
                    }
                    CapabilityRow(
                        icon = Icons.Outlined.AccessibilityNew,
                        title = "Screen Control",
                        detail = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            caps.accessibilityDeclared &&
                            !caps.canObserveAndInteract
                        ) {
                            "$a11yDetail On Android 13+, if the toggle is restricted, open App Info → ⋮ → Allow restricted settings."
                        } else {
                            a11yDetail
                        },
                        statusLabel = a11yLabel,
                        tone = a11yTone,
                        actionLabel = if (!caps.canObserveAndInteract) "Open" else null,
                        onAction = onOpenPermissions
                    )

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !caps.notificationsGranted) {
                        Spacer(modifier = Modifier.height(12.dp))
                        CapabilityRow(
                            icon = Icons.Outlined.Notifications,
                            title = "Session Notification",
                            detail = "Shows Pause and Stop controls while SKYDIVING runs",
                            statusLabel = "Optional",
                            tone = StatusTone.NEUTRAL,
                            actionLabel = "Allow",
                            onAction = {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    val ttsStatusText = when {
                        caps.ttsReady -> "Ready"
                        !caps.ttsError.isNullOrBlank() -> "Unavailable"
                        else -> "Initializing"
                    }
                    CapabilityRow(
                        icon = Icons.Outlined.RecordVoiceOver,
                        title = "Speech & TTS",
                        detail = buildString {
                            append("STT: ")
                            append(if (caps.speechRecognizerAvailable) "Available" else "Unavailable")
                            append(" • TTS: ")
                            append(ttsStatusText)
                            if (!caps.ttsError.isNullOrBlank()) {
                                append(" (${caps.ttsError})")
                            }
                        },
                        statusLabel = if (caps.speechRecognizerAvailable) "Ready" else "Missing",
                        tone = if (caps.speechRecognizerAvailable) StatusTone.SUCCESS else StatusTone.ERROR
                    )

                    Spacer(modifier = Modifier.height(12.dp))
                    CapabilityRow(
                        icon = Icons.Outlined.Psychology,
                        title = "Command Brain",
                        detail = if (caps.aiProviderConfigured) {
                            "Local rules + ${caps.aiProviderLabel} fallback"
                        } else {
                            "Fast local command parsing (add an API key in AI Models for freeform AI)"
                        },
                        statusLabel = if (caps.aiProviderConfigured) "AI Active" else "Local",
                        tone = if (caps.aiProviderConfigured) StatusTone.ACCENT else StatusTone.NEUTRAL
                    )
                }
            }

            // Recent Session Transcript
            if (state.turns.isNotEmpty()) {
                item {
                    SectionHeader(title = "Recent Voice Actions")
                }
                items(state.turns.reversed(), key = { it.id }) { turn ->
                    TurnHistoryCard(turn = turn)
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun CapabilityRow(
    icon: ImageVector,
    title: String,
    detail: String,
    statusLabel: String,
    tone: StatusTone,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                StatusPill(label = statusLabel, tone = tone, showDot = false)
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (actionLabel != null && onAction != null) {
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(actionLabel, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun TurnHistoryCard(turn: SkydivingTurnRecord) {
    val tone = when (turn.verificationStatus) {
        SkydivingVerificationStatus.VERIFIED -> StatusTone.SUCCESS
        SkydivingVerificationStatus.COMPLETED -> StatusTone.ACCENT
        SkydivingVerificationStatus.ATTEMPTED -> StatusTone.WARNING
        SkydivingVerificationStatus.BLOCKED,
        SkydivingVerificationStatus.FAILED -> StatusTone.ERROR
        SkydivingVerificationStatus.CANCELLED,
        SkydivingVerificationStatus.NOT_APPLICABLE -> StatusTone.NEUTRAL
    }
    NovaSurfaceCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "“${turn.userUtterance}”",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            StatusPill(label = turn.verificationStatus.label, tone = tone, showDot = false)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = turn.novaResponse,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
