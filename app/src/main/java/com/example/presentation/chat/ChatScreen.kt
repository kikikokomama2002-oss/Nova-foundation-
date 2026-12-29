package com.example.presentation.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.util.TimeFormatter
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.MessageDeliveryState
import com.example.presentation.components.EmptyStatePanel
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    initialDraft: String?,
    snackbarHostState: SnackbarHostState,
    onOpenAiModels: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val copiedLabel = stringResource(R.string.message_copied)
    var showHistorySheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refreshCredentials()
        viewModel.applyInitialDraftIfNew(initialDraft)
    }

    val isNearBottom by remember {
        androidx.compose.runtime.derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val total = layoutInfo.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= total - 2
            }
        }
    }

    LaunchedEffect(state.activeConversationId) {
        if (state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.lastIndex)
        }
    }

    LaunchedEffect(state.messages.size, state.messages.lastOrNull()?.content?.length) {
        if (state.messages.isNotEmpty() && isNearBottom && !listState.isScrollInProgress) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = state.activeConversationTitle,
            subtitle = "${state.activeProviderDisplayName} • ${state.activeModelId}",
            modifier = Modifier.widthIn(max = 760.dp),
            actions = {
                IconButton(
                    onClick = { showHistorySheet = true },
                    modifier = Modifier.testTag("chat_history_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.History,
                        contentDescription = stringResource(R.string.cd_chat_history),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                IconButton(
                    onClick = { viewModel.startNewConversation() },
                    modifier = Modifier.testTag("chat_new_conversation_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AddComment,
                        contentDescription = stringResource(R.string.cd_new_chat),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        )

        // Active provider, tools toggle & streaming strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 760.dp)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusPill(
                label = "${state.activeProviderShortName} • ${state.activeModelId}",
                tone = if (state.hasApiKey) StatusTone.ACCENT else StatusTone.WARNING,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .minimumInteractiveComponentSize()
                    .clickable { onOpenAiModels() }
                    .testTag("chat_active_provider_pill")
            )
            if (state.toolsAvailable) {
                FilterChip(
                    selected = state.toolsEnabled,
                    onClick = { viewModel.toggleToolsEnabled() },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Build,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text(if (state.toolsEnabled) "Tools On" else "Tools Off") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("chat_tools_toggle")
                )
            }
            if (state.agentModeAvailable) {
                FilterChip(
                    selected = state.agentModeEnabled,
                    onClick = { viewModel.toggleAgentMode() },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text(if (state.agentModeEnabled) "Agent On" else "Agent") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.testTag("chat_agent_mode_toggle")
                )
            }
            if (state.isStreaming) {
                StatusPill(label = "Streaming", tone = StatusTone.SUCCESS)
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .widthIn(max = 760.dp)
        ) {
            AnimatedVisibility(visible = !state.hasApiKey) {
                MissingCredentialsCard(
                    providerName = state.activeProviderDisplayName,
                    onOpenAiModels = onOpenAiModels,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }

            AnimatedVisibility(visible = state.errorBanner != null && state.hasApiKey) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("chat_error_banner"),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.errorBanner.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            if (!state.errorDiagnosticCode.isNullOrBlank()) {
                                Text(
                                    text = "CODE: ${state.errorDiagnosticCode}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        if (state.canRetryLast) {
                            TextButton(
                                onClick = { viewModel.retryLastPrompt() },
                                modifier = Modifier.testTag("chat_retry_button")
                            ) {
                                Text("Retry", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            if (state.messages.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    EmptyStatePanel(
                        icon = Icons.Outlined.Psychology,
                        title = "NOVA AI Console",
                        message = if (state.hasApiKey) {
                            "Send a message to start a locally persisted conversation with ${state.activeProviderDisplayName} (${state.activeModelId})."
                        } else {
                            "Conversations persist locally with Room. Add your API key for ${state.activeProviderDisplayName} in AI Models to enable real AI replies."
                        },
                        action = {
                            if (!state.hasApiKey) {
                                Button(
                                    onClick = onOpenAiModels,
                                    modifier = Modifier.testTag("chat_empty_configure_button")
                                ) {
                                    Text(stringResource(R.string.open_ai_models))
                                }
                            }
                        }
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("chat_message_list"),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(state.messages, key = { it.id }) { message ->
                            val copyableText = remember(message.content, message.errorMessage, message.role) {
                                if (message.role == ChatRole.ASSISTANT) buildCopyableMessageText(message) else ""
                            }
                            ChatMessageBubble(
                                message = message,
                                canEdit = message.role == ChatRole.USER && !state.isStreaming,
                                canRetry = state.canRetryLast && message.deliveryState == MessageDeliveryState.ERROR,
                                canCopy = message.role == ChatRole.ASSISTANT &&
                                    copyableText.isNotBlank() &&
                                    message.deliveryState != MessageDeliveryState.STREAMING,
                                onEdit = { viewModel.beginEditMessage(message) },
                                onRetry = { viewModel.retryLastPrompt() },
                                onCopy = {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    clipboard?.setPrimaryClip(ClipData.newPlainText("NOVA message", copyableText))
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(copiedLabel)
                                    }
                                }
                            )
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = !isNearBottom && state.messages.isNotEmpty(),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 12.dp)
                    ) {
                        SmallFloatingActionButton(
                            onClick = {
                                scope.launch {
                                    listState.animateScrollToItem(state.messages.lastIndex)
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("chat_jump_to_bottom_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.KeyboardArrowDown,
                                contentDescription = "Jump to latest message"
                            )
                        }
                    }
                }
            }

            if (state.toolActions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    state.toolActions.forEach { action ->
                        ChatToolActionCard(
                            action = action,
                            onApprove = { viewModel.approveToolAction(action.callId) },
                            onDeny = { viewModel.denyToolAction(action.callId) }
                        )
                    }
                }
            }

            val activeAgent = state.activeAgentRun
            if (activeAgent != null) {
                ChatAgentRunCard(
                    run = activeAgent,
                    steps = state.activeAgentSteps,
                    onApproveStep = viewModel::approveActiveAgentStep,
                    onDenyStep = viewModel::denyActiveAgentStep,
                    onPause = viewModel::pauseActiveAgentRun,
                    onResume = viewModel::resumeActiveAgentRun,
                    onCancel = viewModel::cancelActiveAgentRun,
                    onDismiss = viewModel::dismissActiveAgentCard,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            ChatComposer(
                draft = state.inputDraft,
                isStreaming = state.isStreaming,
                onDraftChange = viewModel::updateDraft,
                onSend = { viewModel.sendMessage() },
                onCancel = { viewModel.cancelGeneration() },
                onMicClick = {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            "Microphone capture is scheduled for a future phase."
                        )
                    }
                }
            )
        }
    }

    val editing = state.editingMessage
    if (editing != null) {
        EditMessageDialog(
            initialText = editing.content,
            onDismiss = { viewModel.cancelEditMessage() },
            onSubmit = { updated -> viewModel.submitEditedMessage(editing, updated) }
        )
    }

    if (showHistorySheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showHistorySheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 28.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Conversation History",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    TextButton(
                        onClick = {
                            viewModel.startNewConversation()
                            showHistorySheet = false
                        }
                    ) {
                        Text("+ New")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (state.conversations.isEmpty()) {
                    Text(
                        text = "No saved conversations yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp)
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(state.conversations, key = { it.id }) { conv ->
                            val isSelected = conv.id == state.activeConversationId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .clickable {
                                        viewModel.selectConversation(conv.id)
                                        showHistorySheet = false
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = conv.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = conv.lastMessagePreview.ifBlank { "No messages yet" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${conv.providerType.shortName} • ${conv.modelId} • ${TimeFormatter.formatRelative(conv.updatedAt)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                                IconButton(onClick = { viewModel.deleteConversation(conv.id) }) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = "Delete conversation",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditMessageDialog(
    initialText: String,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var draft by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("Edit & Resubmit") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("chat_edit_message_input")
            )
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(draft) },
                enabled = draft.isNotBlank(),
                modifier = Modifier.testTag("chat_edit_submit_button")
            ) {
                Text("Resubmit")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun MissingCredentialsCard(
    providerName: String,
    onOpenAiModels: () -> Unit,
    modifier: Modifier = Modifier
) {
    NovaSurfaceCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_missing_key_card"),
        borderColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Key,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "$providerName not configured",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Add your $providerName API key in AI Models to enable live chat responses. Credentials are encrypted with Android Keystore and stored locally.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(10.dp))
        Button(
            onClick = onOpenAiModels,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier.testTag("chat_open_models_button")
        ) {
            Text(stringResource(R.string.open_ai_models))
        }
    }
}

@Composable
fun ChatToolActionCard(
    action: ChatToolActionUi,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val tone = when (action.state) {
        ChatToolActionState.AWAITING_APPROVAL,
        ChatToolActionState.NEEDS_USER_ACTION -> StatusTone.WARNING
        ChatToolActionState.RUNNING -> StatusTone.ACCENT
        ChatToolActionState.SUCCEEDED -> StatusTone.SUCCESS
        ChatToolActionState.FAILED -> StatusTone.ERROR
        ChatToolActionState.DENIED -> StatusTone.NEUTRAL
    }
    val statusLabel = when (action.state) {
        ChatToolActionState.AWAITING_APPROVAL -> "Approval Needed"
        ChatToolActionState.NEEDS_USER_ACTION -> "Action Needed"
        ChatToolActionState.RUNNING -> "Running"
        ChatToolActionState.SUCCEEDED -> "Completed"
        ChatToolActionState.FAILED -> "Failed"
        ChatToolActionState.DENIED -> "Denied"
    }
    val argsPreview = if (action.arguments.isEmpty()) {
        "No arguments"
    } else {
        action.arguments.entries.joinToString(", ") { "${it.key}=${it.value.take(40)}" }
    }

    NovaSurfaceCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(
                if (action.state == ChatToolActionState.AWAITING_APPROVAL) "chat_tool_approval_card"
                else "chat_tool_result_card"
            ),
        borderColor = when (action.state) {
            ChatToolActionState.AWAITING_APPROVAL,
            ChatToolActionState.NEEDS_USER_ACTION -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
            ChatToolActionState.FAILED -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        }
    ) {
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
                    imageVector = Icons.Outlined.Build,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = action.toolName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            StatusPill(label = statusLabel, tone = tone)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "${action.riskLevel.label} • $argsPreview",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
        if (!action.summary.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = action.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        if (!action.detail.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = action.detail,
                style = MaterialTheme.typography.labelSmall,
                color = if (action.state == ChatToolActionState.FAILED) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (action.state == ChatToolActionState.AWAITING_APPROVAL) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onDeny,
                    modifier = Modifier.testTag("chat_tool_deny_${action.callId}")
                ) {
                    Text("Deny")
                }
                Spacer(modifier = Modifier.width(6.dp))
                Button(
                    onClick = onApprove,
                    modifier = Modifier.testTag("chat_tool_approve_${action.callId}")
                ) {
                    Text("Approve & Run")
                }
            }
        }
    }
}

private val HIDDEN_REASONING_BLOCK_REGEX = Regex(
    """(?is)<(thought|reasoning|internal_reasoning)>.*?</\1>"""
)

private val INTERNAL_METADATA_LINE_REGEX = Regex(
    """(?i)^\s*(?:[•\-]\s*)?(?:cp_(?:observation|dispatch|backend|verification|action_kind)[a-z_]*|_approved_fingerprint|\[internal_debug\]|\[internal_meta\]|execution_source\s*:).*$"""
)

/**
 * Produces the exact user-facing text to copy for an Agent message.
 * Preserves full length and formatting while excluding hidden reasoning blocks
 * and internal execution/tool metadata.
 */
fun buildCopyableMessageText(message: ChatMessage): String {
    val cleanContent = stripInternalMessageMetadata(message.content)
    val cleanError = message.errorMessage?.let(::stripInternalMessageMetadata).orEmpty()
    return when {
        cleanContent.isNotBlank() && cleanError.isNotBlank() &&
            !cleanContent.contains(cleanError, ignoreCase = true) ->
            "$cleanContent\n\n$cleanError"
        cleanContent.isNotBlank() -> cleanContent
        else -> cleanError
    }
}

private fun stripInternalMessageMetadata(raw: String): String {
    if (raw.isEmpty()) return ""
    val withoutBlocks = HIDDEN_REASONING_BLOCK_REGEX.replace(raw, "")
    val filteredLines = withoutBlocks
        .lines()
        .filterNot { INTERNAL_METADATA_LINE_REGEX.matches(it) }
    return filteredLines.joinToString("\n").trim()
}

@Composable
private fun ChatMessageBubble(
    message: ChatMessage,
    canEdit: Boolean,
    canRetry: Boolean,
    canCopy: Boolean,
    onEdit: () -> Unit,
    onRetry: () -> Unit,
    onCopy: () -> Unit
) {
    val isUser = message.role == ChatRole.USER
    val isSystem = message.role == ChatRole.SYSTEM
    val isError = message.deliveryState == MessageDeliveryState.ERROR
    val isCancelled = message.deliveryState == MessageDeliveryState.CANCELLED
    var justCopied by remember(message.id) { mutableStateOf(false) }

    LaunchedEffect(justCopied) {
        if (justCopied) {
            delay(2_000L)
            justCopied = false
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            Text(
                text = when {
                    isUser -> "YOU"
                    isSystem -> "TOOL"
                    else -> message.providerUsed?.shortName?.uppercase() ?: "NOVA"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (isUser) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
            )
            Text(
                text = TimeFormatter.formatClock(message.timestamp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!isUser && !message.modelUsed.isNullOrBlank()) {
                Text(
                    text = "• ${message.modelUsed}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        val bubbleShape = RoundedCornerShape(
            topStart = 16.dp,
            topEnd = 16.dp,
            bottomStart = if (isUser) 16.dp else 4.dp,
            bottomEnd = if (isUser) 4.dp else 16.dp
        )
        val containerColor = when {
            isError -> MaterialTheme.colorScheme.errorContainer
            isCancelled -> MaterialTheme.colorScheme.surfaceVariant
            isUser -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surface
        }
        val borderColor = when {
            isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
            isCancelled -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)
            isUser -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }

        Box(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .clip(bubbleShape)
                .background(containerColor)
                .border(1.dp, borderColor, bubbleShape)
                .padding(horizontal = 14.dp, vertical = 11.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (message.deliveryState == MessageDeliveryState.STREAMING && message.content.isEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Thinking…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else if (message.content.isNotBlank()) {
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSurface
                    )
                }

                if (message.deliveryState == MessageDeliveryState.STREAMING && message.content.isNotEmpty()) {
                    StatusPill(label = "Streaming", tone = StatusTone.ACCENT)
                }

                if (isCancelled) {
                    StatusPill(label = "Cancelled", tone = StatusTone.WARNING)
                }

                if (isError && !message.errorMessage.isNullOrBlank()) {
                    Text(
                        text = message.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    if (canRetry) {
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Retry request", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        if (canEdit || canCopy) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canCopy) {
                    TextButton(
                        onClick = {
                            onCopy()
                            justCopied = true
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_copy_message_${message.id}")
                    ) {
                        Icon(
                            imageVector = if (justCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                            contentDescription = stringResource(
                                if (justCopied) R.string.cd_message_copied else R.string.cd_copy_message
                            ),
                            tint = if (justCopied) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(
                                if (justCopied) R.string.message_copied else R.string.copy_message
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (justCopied) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                if (canEdit) {
                    TextButton(
                        onClick = onEdit,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_edit_message_${message.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Edit message",
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Edit",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    draft: String,
    isStreaming: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit,
    onMicClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_message_input"),
                placeholder = {
                    Text(
                        text = "Message NOVA…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                },
                maxLines = 4,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (!isStreaming) onSend() })
            )
            IconButton(
                onClick = onMicClick,
                modifier = Modifier.testTag("chat_mic_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Mic,
                    contentDescription = stringResource(R.string.cd_voice_placeholder),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
            if (isStreaming) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.testTag("chat_cancel_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Stop,
                            contentDescription = "Cancel generation",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            } else {
                IconButton(
                    onClick = onSend,
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.testTag("chat_send_button")
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(
                                if (draft.isNotBlank()) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.cd_send_command),
                            tint = if (draft.isNotBlank()) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
