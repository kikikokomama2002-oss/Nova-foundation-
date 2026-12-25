package com.example.presentation.models

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ProviderConnectionState
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CustomProvidersSection(
    viewModel: CustomProvidersViewModel,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        NovaSurfaceCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    SectionHeader(title = "Custom Providers & Model Discovery")
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Connect OpenAI-, Gemini-, or Anthropic-compatible endpoints (plus generic JSON REST). Unknown models can be added manually and probed for compatibility.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))

            if (state.activeChatProviderId != null && state.activeChatModelId != null) {
                val pName = state.providers.firstOrNull { it.id == state.activeChatProviderId }?.displayName
                    ?: "Custom Provider"
                PhaseNoticeBanner(
                    text = "Active Chat default: $pName • ${state.activeChatModelId}",
                    tone = StatusTone.ACCENT
                )
                TextButton(
                    onClick = viewModel::clearCustomChatDefault,
                    modifier = Modifier.testTag("clear_custom_chat_default")
                ) {
                    Text("Switch Chat back to built-in provider")
                }
            }

            if (state.activeAgentProviderId != null && state.activeAgentModelId != null) {
                val pName = state.providers.firstOrNull { it.id == state.activeAgentProviderId }?.displayName
                    ?: "Custom Provider"
                Spacer(modifier = Modifier.height(4.dp))
                PhaseNoticeBanner(
                    text = "Active Agent model: $pName • ${state.activeAgentModelId}",
                    tone = StatusTone.SUCCESS
                )
                TextButton(
                    onClick = viewModel::clearCustomAgentDefault,
                    modifier = Modifier.testTag("clear_custom_agent_default")
                ) {
                    Text("Have Agent follow Chat default")
                }
            }

            state.feedbackMessage?.let { msg ->
                Spacer(modifier = Modifier.height(6.dp))
                PhaseNoticeBanner(
                    text = msg,
                    tone = StatusTone.ACCENT
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = viewModel::openAddProviderDialog,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("add_custom_provider_button")
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Add Provider")
            }
        }

        if (state.providers.isEmpty()) {
            NovaSurfaceCard {
                Text(
                    text = "No custom providers added yet.",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Add any supported provider (such as OpenRouter, Groq, DeepSeek, Mistral, Together, or a local Ollama/LM Studio server) to discover or test models.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            state.providers.forEach { provider ->
                CustomProviderCard(
                    provider = provider,
                    models = state.modelsByProvider[provider.id].orEmpty(),
                    discoveredCandidates = state.discoveredCandidatesByProvider[provider.id].orEmpty(),
                    keyHint = state.keyHintsByProvider[provider.id],
                    isExpanded = state.expandedProviderId == provider.id,
                    isBusy = provider.id in state.busyProviderIds,
                    busyModelKeys = state.busyModelKeys,
                    activeChatProviderId = state.activeChatProviderId,
                    activeChatModelId = state.activeChatModelId,
                    activeAgentProviderId = state.activeAgentProviderId,
                    activeAgentModelId = state.activeAgentModelId,
                    discoveryNote = state.discoveryReports[provider.id]?.message,
                    onToggleExpand = { viewModel.toggleExpanded(provider.id) },
                    onEdit = { viewModel.openEditProviderDialog(provider) },
                    onDelete = { viewModel.requestDeleteProvider(provider) },
                    onDiscover = { viewModel.discoverModels(provider) },
                    onTestConnection = { viewModel.testConnection(provider) },
                    onAddManualModel = { viewModel.openAddModelDialog(provider.id) },
                    onSaveDiscoveredModel = { model -> viewModel.saveDiscoveredModel(provider, model) },
                    onSaveAllDiscovered = { viewModel.saveAllDiscoveredModels(provider) },
                    onProbeModel = { model -> viewModel.probeModel(provider, model) },
                    onSetChatDefault = { model -> viewModel.setAsChatDefault(provider, model) },
                    onSetAgentDefault = { model -> viewModel.setAsAgentDefault(provider, model) },
                    onDeleteModel = viewModel::requestDeleteModel
                )
            }
        }
    }

    state.editorDraft?.let { draft ->
        CustomProviderEditorDialog(
            draft = draft,
            onUpdate = viewModel::updateDraft,
            onSave = viewModel::saveProviderDraft,
            onDismiss = viewModel::dismissEditorDialog
        )
    }

    state.manualModelTargetProviderId?.let { targetProviderId ->
        AddManualModelDialog(
            onAdd = { modelId, displayName ->
                viewModel.addManualModel(targetProviderId, modelId, displayName)
            },
            onDismiss = viewModel::dismissAddModelDialog
        )
    }

    state.deleteProviderTarget?.let { target ->
        DeleteProviderConfirmDialog(
            provider = target,
            onConfirm = viewModel::confirmDeleteProvider,
            onDismiss = viewModel::cancelDeleteProvider
        )
    }

    state.deleteModelTarget?.let { target ->
        DeleteModelConfirmDialog(
            model = target,
            onConfirm = viewModel::confirmDeleteModel,
            onDismiss = viewModel::cancelDeleteModel
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomProviderCard(
    provider: CustomProviderConfig,
    models: List<CustomModelEntry>,
    discoveredCandidates: List<CustomModelEntry>,
    keyHint: String?,
    isExpanded: Boolean,
    isBusy: Boolean,
    busyModelKeys: Set<String>,
    activeChatProviderId: String?,
    activeChatModelId: String?,
    activeAgentProviderId: String?,
    activeAgentModelId: String?,
    discoveryNote: String?,
    onToggleExpand: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDiscover: () -> Unit,
    onTestConnection: () -> Unit,
    onAddManualModel: () -> Unit,
    onSaveDiscoveredModel: (CustomModelEntry) -> Unit,
    onSaveAllDiscovered: () -> Unit,
    onProbeModel: (CustomModelEntry) -> Unit,
    onSetChatDefault: (CustomModelEntry) -> Unit,
    onSetAgentDefault: (CustomModelEntry) -> Unit,
    onDeleteModel: (CustomModelEntry) -> Unit
) {
    NovaSurfaceCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { onToggleExpand() }
                .testTag("custom_provider_card_${provider.id}"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = provider.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${provider.protocol.shortLabel} • ${models.size} model(s) • ${keyHint ?: provider.authType.name.lowercase()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            val connState = provider.connectionState
            StatusPill(
                label = connState.label,
                tone = when (connState) {
                    ProviderConnectionState.CONNECTED -> StatusTone.SUCCESS
                    ProviderConnectionState.FAILED -> StatusTone.ERROR
                    ProviderConnectionState.NOT_TESTED -> StatusTone.ACCENT
                },
                showDot = false
            )
            IconButton(onClick = onToggleExpand) {
                Icon(
                    imageVector = if (isExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse provider" else "Expand provider"
                )
            }
        }

        AnimatedVisibility(visible = isExpanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = provider.baseUrl,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                provider.lastTestedAt?.let { ts ->
                    Text(
                        text = "Last tested: ${formatTimestamp(ts)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onDiscover,
                        enabled = !isBusy,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("discover_models_${provider.id}")
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Discover / Refresh")
                    }
                    OutlinedButton(
                        onClick = onTestConnection,
                        enabled = !isBusy,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("test_connection_${provider.id}")
                    ) {
                        Icon(Icons.Outlined.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Test")
                    }
                    OutlinedButton(
                        onClick = onAddManualModel,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("add_manual_model_${provider.id}")
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Add Model")
                    }
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier.testTag("edit_provider_${provider.id}")
                    ) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Edit provider")
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("delete_provider_${provider.id}")
                    ) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete provider",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }

                discoveryNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (discoveredCandidates.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                            .border(
                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                RoundedCornerShape(12.dp)
                            )
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Discovered Models (${discoveredCandidates.size})",
                                style = MaterialTheme.typography.titleSmall
                            )
                            TextButton(
                                onClick = onSaveAllDiscovered,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("save_all_discovered_${provider.id}")
                            ) {
                                Text("Save All")
                            }
                        }
                        discoveredCandidates.forEach { candidate ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = candidate.modelId,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    candidate.contextWindow?.let { ctx ->
                                        Text(
                                            text = "ctx $ctx",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { onSaveDiscoveredModel(candidate) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("save_discovered_${candidate.modelId}")
                                ) {
                                    Text("Save")
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "Saved Models (${models.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (models.isEmpty()) {
                    Text(
                        text = "No models saved yet. Run Discover / Refresh to select discovered models, or tap Add Model to enter a model ID manually.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    models.forEach { model ->
                        val modelBusy = "${provider.id}::${model.modelId}" in busyModelKeys
                        val isChatDefault = activeChatProviderId == provider.id && activeChatModelId == model.modelId
                        val isAgentDefault = activeAgentProviderId == provider.id && activeAgentModelId == model.modelId
                        CustomModelRow(
                            model = model,
                            isBusy = modelBusy,
                            isChatDefault = isChatDefault,
                            isAgentDefault = isAgentDefault,
                            onProbe = { onProbeModel(model) },
                            onSetChat = { onSetChatDefault(model) },
                            onSetAgent = { onSetAgentDefault(model) },
                            onDelete = { onDeleteModel(model) }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomModelRow(
    model: CustomModelEntry,
    isBusy: Boolean,
    isChatDefault: Boolean,
    isAgentDefault: Boolean,
    onProbe: () -> Unit,
    onSetChat: () -> Unit,
    onSetAgent: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (isChatDefault || isAgentDefault) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (isChatDefault || isAgentDefault) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.outlineVariant
                ),
                RoundedCornerShape(12.dp)
            )
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = model.displayName.ifBlank { model.modelId },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = model.modelId,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            StatusPill(
                label = model.compatibilityStatus.label,
                tone = compatibilityTone(model.compatibilityStatus),
                showDot = false
            )
        }

        val capSummary = buildList {
            model.contextWindow?.let { add("ctx $it") }
            add("stream: ${triStateLabel(model.supportsStreaming)}")
            add("tools: ${triStateLabel(model.supportsToolCalling)}")
            add("JSON: ${triStateLabel(model.supportsJsonOutput)}")
        }.joinToString(" • ")
        Text(
            text = capSummary,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        model.lastTestSummary?.let { summary ->
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            OutlinedButton(
                onClick = onProbe,
                enabled = !isBusy,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("probe_model_${model.modelId}")
            ) {
                if (isBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                }
                Spacer(modifier = Modifier.width(4.dp))
                Text("Test Model")
            }
            TextButton(
                onClick = onSetChat,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("set_chat_model_${model.modelId}")
            ) {
                Text(if (isChatDefault) "Chat Default" else "Use for Chat")
            }
            TextButton(
                onClick = onSetAgent,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("set_agent_model_${model.modelId}")
            ) {
                Text(if (isAgentDefault) "Agent Default" else "Use for Agent")
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("delete_model_${model.modelId}")
            ) {
                Icon(
                    Icons.Outlined.DeleteOutline,
                    contentDescription = "Remove model",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

private fun compatibilityTone(status: ModelCompatibilityStatus): StatusTone = when (status) {
    ModelCompatibilityStatus.VERIFIED -> StatusTone.SUCCESS
    ModelCompatibilityStatus.PARTIAL -> StatusTone.WARNING
    ModelCompatibilityStatus.INCOMPATIBLE -> StatusTone.ERROR
    ModelCompatibilityStatus.UNKNOWN -> StatusTone.ACCENT
}

private fun triStateLabel(value: Boolean?): String = when (value) {
    true -> "yes"
    false -> "no"
    null -> "?"
}

private fun formatTimestamp(epochMs: Long): String {
    return runCatching {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(epochMs))
    }.getOrDefault("recently")
}
