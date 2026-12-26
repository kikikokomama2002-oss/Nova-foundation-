package com.example.presentation.home

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.ConnectionStatus
import com.example.navigation.NovaDestination
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    snackbarHostState: SnackbarHostState,
    onNavigate: (NovaDestination) -> Unit,
    onSubmitCommand: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        viewModel.refreshStatus()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                NovaBrandHeader(
                    connectionStatus = state.connectionStatus,
                    onModelsClick = { onNavigate(NovaDestination.AI_MODELS) }
                )
            }

            item {
                NovaHeroCard(
                    state = state,
                    onOpenChat = { onNavigate(NovaDestination.CHAT) },
                    onConfigureAi = { onNavigate(NovaDestination.AI_MODELS) }
                )
            }

            item {
                CommandInputBar(
                    draft = state.commandDraft,
                    onDraftChange = viewModel::updateDraft,
                    onSend = {
                        val command = viewModel.consumeDraft()
                        onSubmitCommand(command)
                    },
                    onMicPlaceholder = {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                "Voice capture is planned for a future phase. Configure preferences in Voice."
                            )
                        }
                    }
                )
            }

            item {
                PhaseNoticeBanner(
                    text = stringResource(R.string.phase1_banner_automation),
                    tone = StatusTone.ACCENT
                )
            }

            item {
                SectionHeader(title = "Current Task Status")
                Spacer(modifier = Modifier.height(8.dp))
                CurrentTaskCard(
                    state = state,
                    onClick = { onNavigate(NovaDestination.TASKS) }
                )
            }

            if (state.proactiveSuggestions.isNotEmpty() || !state.suggestionFeedback.isNullOrBlank()) {
                item {
                    SectionHeader(
                        title = "Proactive Suggestions",
                        trailing = {
                            Text(
                                text = "${state.activeScheduleCount} SCHEDULED",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    if (!state.suggestionFeedback.isNullOrBlank()) {
                        PhaseNoticeBanner(
                            text = state.suggestionFeedback.orEmpty(),
                            tone = StatusTone.SUCCESS
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.proactiveSuggestions.forEach { suggestion ->
                            NovaSurfaceCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("home_suggestion_${suggestion.id}")
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = suggestion.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                    StatusPill(
                                        label = suggestion.categoryTag,
                                        tone = StatusTone.ACCENT,
                                        showDot = false
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = suggestion.rationale,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (suggestion.relatedAgentRunId != null) {
                                        androidx.compose.material3.OutlinedButton(
                                            onClick = { onNavigate(NovaDestination.TASKS) },
                                            modifier = Modifier.testTag("home_suggestion_review_${suggestion.id}")
                                        ) {
                                            Text("Review")
                                        }
                                    } else {
                                        androidx.compose.material3.Button(
                                            onClick = { viewModel.scheduleSuggestion(suggestion) },
                                            modifier = Modifier.testTag("home_suggestion_schedule_${suggestion.id}")
                                        ) {
                                            Text("Schedule")
                                        }
                                    }
                                    androidx.compose.material3.TextButton(
                                        onClick = { viewModel.dismissSuggestion(suggestion.id) },
                                        modifier = Modifier.testTag("home_suggestion_dismiss_${suggestion.id}")
                                    ) {
                                        Text("Dismiss")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                SectionHeader(title = "Quick Actions")
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickActionTile(
                        title = "New Chat",
                        icon = Icons.Outlined.ChatBubbleOutline,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_action_chat"),
                        onClick = { onNavigate(NovaDestination.CHAT) }
                    )
                    QuickActionTile(
                        title = "AI Models",
                        icon = Icons.Outlined.Psychology,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_action_models"),
                        onClick = { onNavigate(NovaDestination.AI_MODELS) }
                    )
                    QuickActionTile(
                        title = "Permissions",
                        icon = Icons.Outlined.Security,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_action_permissions"),
                        onClick = { onNavigate(NovaDestination.PERMISSIONS) }
                    )
                    QuickActionTile(
                        title = "Voice",
                        icon = Icons.Outlined.GraphicEq,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("quick_action_voice"),
                        onClick = { onNavigate(NovaDestination.VOICE) }
                    )
                }
            }

            item {
                SectionHeader(
                    title = "System Modules",
                    trailing = {
                        Text(
                            text = "9 SECTIONS",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                )
                Spacer(modifier = Modifier.height(10.dp))
                val modules = NovaDestination.nineMainSections.filter { it != NovaDestination.HOME }
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    modules.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            pair.forEach { dest ->
                                ModuleNavCard(
                                    destination = dest,
                                    badgeText = when (dest) {
                                        NovaDestination.TASKS -> {
                                            val totalAwaiting = state.awaitingApprovalCount + state.awaitingAgentApprovalCount
                                            val totalActive = state.activeTaskCount + state.activeAgentCount
                                            if (totalAwaiting > 0) "$totalAwaiting approval" else "$totalActive active"
                                        }
                                        NovaDestination.PERMISSIONS ->
                                            "${state.grantedPermissionsCount}/${state.totalPermissionsCount} granted"
                                        NovaDestination.AI_MODELS ->
                                            if (state.hasApiKey) "Key saved" else "Setup"
                                        NovaDestination.TOOLS -> if (state.totalToolsCount > 0) {
                                            "${state.operationalToolsCount} live"
                                        } else {
                                            "Registry"
                                        }
                                        NovaDestination.SETTINGS -> state.reliabilityScore?.let { "$it/100" }
                                        NovaDestination.VOICE -> "Planned"
                                        else -> null
                                    },
                                    onClick = { onNavigate(dest) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("module_card_${dest.route}")
                                )
                            }
                            if (pair.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun NovaBrandHeader(
    connectionStatus: ConnectionStatus,
    onModelsClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_nova_launcher),
                contentDescription = "NOVA emblem",
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .border(
                        1.dp,
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                        RoundedCornerShape(10.dp)
                    ),
                contentScale = ContentScale.Crop
            )
            Column {
                Text(
                    text = "NOVA",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = "NOVA OS • v1.0",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }

        val (pillLabel, tone) = when (connectionStatus) {
            ConnectionStatus.READY -> "API Key Ready" to StatusTone.SUCCESS
            ConnectionStatus.CONNECTED -> "Connected" to StatusTone.SUCCESS
            ConnectionStatus.NOT_TESTED -> "Not Tested" to StatusTone.NEUTRAL
            ConnectionStatus.TESTING -> "Testing" to StatusTone.ACCENT
            ConnectionStatus.AUTH_FAILURE,
            ConnectionStatus.RATE_LIMITED,
            ConnectionStatus.MODEL_UNAVAILABLE,
            ConnectionStatus.PROVIDER_UNAVAILABLE,
            ConnectionStatus.NETWORK_ERROR,
            ConnectionStatus.ERROR -> connectionStatus.label to StatusTone.ERROR
            ConnectionStatus.NO_API_KEY,
            ConnectionStatus.NOT_CONFIGURED -> "Setup Needed" to StatusTone.WARNING
        }
        Surface(
            onClick = onModelsClick,
            shape = RoundedCornerShape(10.dp),
            color = Color.Transparent,
            modifier = Modifier.testTag("home_status_pill")
        ) {
            StatusPill(label = pillLabel, tone = tone)
        }
    }
}

@Composable
private fun NovaHeroCard(
    state: HomeUiState,
    onOpenChat: () -> Unit,
    onConfigureAi: () -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(
                1.dp,
                MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                shape
            )
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_nova_core),
            contentDescription = stringResource(R.string.cd_nova_core_banner),
            modifier = Modifier.matchParentSize(),
            contentScale = ContentScale.Crop
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            Color(0xE6090D12),
                            Color(0xB3090D12),
                            Color(0x33090D12)
                        )
                    )
                )
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp)
        ) {
            StatusPill(
                label = "Phase 9 • Command Center",
                tone = StatusTone.ACCENT
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Welcome back",
                style = MaterialTheme.typography.headlineLarge,
                color = Color(0xFFF4F7FA)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (state.hasApiKey) {
                    "${state.providerName} (${state.modelId}) configured locally via Android Keystore."
                } else {
                    "Connect your ${state.providerName} API key (or choose OpenAI, Gemini, or Claude) to unlock live streaming chat."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFB3C3D0)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    onClick = if (state.hasApiKey) onOpenChat else onConfigureAi,
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("hero_primary_cta")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (state.hasApiKey) "Open AI Chat" else "Configure API",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                if (!state.hasApiKey) {
                    Surface(
                        onClick = onOpenChat,
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xCC17232B),
                        modifier = Modifier
                            .border(1.dp, Color(0xFF283A47), RoundedCornerShape(12.dp))
                            .testTag("hero_secondary_chat")
                    ) {
                        Text(
                            text = "Open Chat",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFFF4F7FA),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommandInputBar(
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onMicPlaceholder: () -> Unit
) {
    NovaSurfaceCard(
        containerColor = MaterialTheme.colorScheme.surface,
        borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
    ) {
        Text(
            text = "COMMAND INPUT",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier
                    .weight(1f)
                    .testTag("home_command_input"),
                placeholder = {
                    Text(
                        text = stringResource(R.string.command_input_hint),
                        style = MaterialTheme.typography.bodyMedium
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
                keyboardActions = KeyboardActions(onSend = { onSend() })
            )
            IconButton(
                onClick = onMicPlaceholder,
                modifier = Modifier.testTag("home_mic_placeholder_button")
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Mic,
                        contentDescription = stringResource(R.string.cd_voice_placeholder),
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            IconButton(
                onClick = onSend,
                modifier = Modifier.testTag("home_send_command_button")
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.cd_send_command),
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CurrentTaskCard(
    state: HomeUiState,
    onClick: () -> Unit
) {
    NovaSurfaceCard(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("home_current_task_card")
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
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.TaskAlt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    val agent = state.latestAgentRun
                    val titleText = when {
                        agent != null && !agent.state.isTerminal -> "Agent: ${agent.goal}"
                        state.activeTask != null -> state.activeTask.title
                        agent != null -> "Agent: ${agent.goal}"
                        else -> "No active operator tasks"
                    }
                    val totalActive = state.activeTaskCount + state.activeAgentCount
                    val totalAwaiting = state.awaitingApprovalCount + state.awaitingAgentApprovalCount
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$totalActive active • $totalAwaiting awaiting • ${state.conversationCount} chats",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            val agent = state.latestAgentRun
            when {
                agent != null && !agent.state.isTerminal -> StatusPill(
                    label = agent.state.label,
                    tone = when (agent.state) {
                        com.example.domain.model.AgentTaskState.WAITING_FOR_APPROVAL,
                        com.example.domain.model.AgentTaskState.WAITING_FOR_USER_INTERACTION,
                        com.example.domain.model.AgentTaskState.PAUSED -> StatusTone.WARNING
                        else -> StatusTone.ACCENT
                    },
                    showDot = true
                )
                state.activeTask?.isDemoData == true -> StatusPill(
                    label = "Demo",
                    tone = StatusTone.WARNING,
                    showDot = false
                )
            }
        }
    }
}

@Composable
private fun QuickActionTile(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ModuleNavCard(
    destination: NovaDestination,
    badgeText: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    NovaSurfaceCard(
        onClick = onClick,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = destination.unselectedIcon,
                    contentDescription = destination.label,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            if (badgeText != null) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = destination.label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = destination.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
