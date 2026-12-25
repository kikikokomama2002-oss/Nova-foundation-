package com.example.presentation.models

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ConnectionStatus
import com.example.domain.model.ModelInfo
import com.example.presentation.components.NovaSurfaceCard
import com.example.presentation.components.NovaTopBar
import com.example.presentation.components.PhaseNoticeBanner
import com.example.presentation.components.SectionHeader
import com.example.presentation.components.StatusPill
import com.example.presentation.components.StatusTone
import com.example.presentation.components.novaAmbientBackdrop

@Composable
fun AiModelsScreen(
    viewModel: AiModelsViewModel,
    customProvidersViewModel: CustomProvidersViewModel? = null,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var keyInput by remember(state.config.providerType) { mutableStateOf("") }
    var revealInput by remember(state.config.providerType) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .novaAmbientBackdrop(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NovaTopBar(
            title = "AI Models",
            subtitle = "${state.config.providerType.displayName} • ${state.config.modelId}",
            onBack = onBack,
            modifier = Modifier.widthIn(max = 760.dp)
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .testTag("models_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                val (label, tone) = when (state.connectionStatus) {
                    ConnectionStatus.CONNECTED -> state.connectionStatus.label to StatusTone.SUCCESS
                    ConnectionStatus.READY -> state.connectionStatus.label to StatusTone.ACCENT
                    ConnectionStatus.NOT_TESTED -> state.connectionStatus.label to StatusTone.NEUTRAL
                    ConnectionStatus.TESTING -> state.connectionStatus.label to StatusTone.ACCENT
                    ConnectionStatus.AUTH_FAILURE,
                    ConnectionStatus.RATE_LIMITED,
                    ConnectionStatus.MODEL_UNAVAILABLE,
                    ConnectionStatus.PROVIDER_UNAVAILABLE,
                    ConnectionStatus.NETWORK_ERROR,
                    ConnectionStatus.ERROR -> state.connectionStatus.label to StatusTone.ERROR
                    ConnectionStatus.NO_API_KEY,
                    ConnectionStatus.NOT_CONFIGURED -> state.connectionStatus.label to StatusTone.WARNING
                }
                NovaSurfaceCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Active: ${state.config.providerType.displayName}",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = state.keyStorageBackend,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        StatusPill(label = label, tone = tone)
                    }
                    if (!state.testMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = state.testMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.connectionStatus.isFailure) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.testTag("models_test_result")
                        )
                    }
                    if (!state.statusFeedback.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = state.statusFeedback.orEmpty(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            item {
                NovaSurfaceCard {
                    SectionHeader(title = "Provider Selection")
                    Spacer(modifier = Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(AiProviderType.entries) { provider ->
                            val isConfigured = state.configuredProviders.contains(provider)
                            FilterChip(
                                selected = state.config.providerType == provider,
                                onClick = { viewModel.selectProvider(provider) },
                                label = {
                                    Text(
                                        if (isConfigured) "${provider.shortName} • Ready"
                                        else provider.shortName
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier.testTag("provider_chip_${provider.name.lowercase()}")
                            )
                        }
                    }
                    if (!state.config.providerType.supportsDirectApiKey) {
                        Spacer(modifier = Modifier.height(10.dp))
                        PhaseNoticeBanner(
                            text = "${state.config.providerType.displayName} is reserved for a future on-device runtime. Select OpenAI, Google Gemini, or Anthropic Claude for live API connectivity.",
                            tone = StatusTone.WARNING
                        )
                    } else {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Each provider keeps its own encrypted API key, model ID, and HTTPS base URL.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (state.config.providerType == AiProviderType.GEMINI) {
                            Spacer(modifier = Modifier.height(8.dp))
                            PhaseNoticeBanner(
                                text = "Billing note: A Google AI Pro/One subscription does NOT include Gemini Developer API credits. Create an API key in Google AI Studio — Free Tier keys work with rate/quota limits (HTTP 429 means rate/quota reached, not an app bug).",
                                tone = StatusTone.ACCENT
                            )
                        }
                    }
                }
            }

            if (state.config.providerType.supportsDirectApiKey) {
                item {
                    NovaSurfaceCard {
                        SectionHeader(title = "${state.config.providerType.shortName} API Key (Encrypted)")
                        Spacer(modifier = Modifier.height(8.dp))
                        if (state.hasStoredKey) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Key,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "Saved: ${state.maskedKeyHint ?: "••••"}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.testTag("models_saved_key_hint")
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.clearApiKey() },
                                    modifier = Modifier.testTag("models_clear_key_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.DeleteOutline,
                                        contentDescription = "Remove stored API key",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        OutlinedTextField(
                            value = keyInput,
                            onValueChange = { keyInput = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("models_api_key_input"),
                            label = {
                                Text(
                                    if (state.hasStoredKey) {
                                        "Replace ${state.config.providerType.shortName} Key"
                                    } else {
                                        "${state.config.providerType.displayName} Key (${state.config.providerType.keyHintExample})"
                                    }
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (revealInput) VisualTransformation.None
                            else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { revealInput = !revealInput }) {
                                    Icon(
                                        imageVector = if (revealInput) Icons.Outlined.VisibilityOff
                                        else Icons.Outlined.Visibility,
                                        contentDescription = stringResource(R.string.cd_toggle_key_visibility)
                                    )
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    if (viewModel.saveApiKey(keyInput)) {
                                        keyInput = ""
                                        revealInput = false
                                    }
                                },
                                enabled = keyInput.isNotBlank(),
                                modifier = Modifier.testTag("models_save_key_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Save,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Encrypt & Save")
                            }
                            OutlinedButton(
                                onClick = { viewModel.testConnection() },
                                enabled = state.connectionStatus != ConnectionStatus.TESTING,
                                modifier = Modifier.testTag("models_test_connection_button")
                            ) {
                                if (state.connectionStatus == ConnectionStatus.TESTING) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.NetworkCheck,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Test")
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Keys are encrypted via Android Keystore, passed in HTTP headers only (never URLs), and excluded from backups and logs.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                item {
                    NovaSurfaceCard {
                        SectionHeader(
                            title = "Model Discovery & Capabilities",
                            trailing = {
                                OutlinedButton(
                                    onClick = { viewModel.discoverModels() },
                                    enabled = !state.isDiscoveringModels,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("models_fetch_button")
                                ) {
                                    if (state.isDiscoveringModels) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Outlined.CloudDownload,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (state.discoveredModels.isEmpty()) "Fetch Models" else "Refresh")
                                }
                            }
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (!state.modelDiscoveryMessage.isNullOrBlank()) {
                            Text(
                                text = state.modelDiscoveryMessage.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                        if (!state.modelDiscoveryError.isNullOrBlank()) {
                            Text(
                                text = state.modelDiscoveryError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.testTag("models_discovery_error")
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }

                        if (state.discoveredModels.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                state.discoveredModels.take(12).forEach { info ->
                                    DiscoveredModelRow(
                                        info = info,
                                        selected = state.config.modelId == info.modelId,
                                        onSelect = { viewModel.selectModel(info.modelId) }
                                    )
                                }
                                if (state.discoveredModels.size > 12) {
                                    Text(
                                        text = "Showing first 12 of ${state.discoveredModels.size} discovered models. You can enter any model ID manually below.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                        }

                        Text(
                            text = "COMMON MODEL IDS",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        val suggestions = AiProviderConfig.suggestedModelsFor(state.config.providerType)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(suggestions) { preset ->
                                FilterChip(
                                    selected = state.modelIdDraft == preset,
                                    onClick = { viewModel.updateModelIdDraft(preset) },
                                    label = { Text(preset) }
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = state.modelIdDraft,
                            onValueChange = viewModel::updateModelIdDraft,
                            label = { Text("Model ID (manual entry supported)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("models_model_id_input")
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedTextField(
                            value = state.baseUrlDraft,
                            onValueChange = viewModel::updateBaseUrlDraft,
                            label = { Text("HTTPS Base URL") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("models_base_url_input")
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedTextField(
                            value = state.maxTokensDraft,
                            onValueChange = viewModel::updateMaxTokensDraft,
                            label = { Text("Max Output Tokens") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Streaming responses (SSE)", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "Display assistant tokens incrementally as they arrive",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = state.config.streamingEnabled,
                                onCheckedChange = viewModel::setStreamingEnabled
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { viewModel.saveConfiguration() },
                            modifier = Modifier.testTag("models_save_config_button")
                        ) {
                            Text("Save ${state.config.providerType.shortName} Settings")
                        }
                    }
                }
            }

            item {
                NovaSurfaceCard(modifier = Modifier.testTag("models_usage_card")) {
                    SectionHeader(
                        title = "API Usage Tracking",
                        trailing = {
                            if (state.usageSummary.totalRequests > 0) {
                                TextButton(onClick = { viewModel.clearUsageHistory() }) {
                                    Text("Clear")
                                }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val u = state.usageSummary
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        UsageMetric("Requests", "${u.totalRequests}")
                        UsageMetric("Succeeded", "${u.successfulRequests}")
                        UsageMetric("Failed", "${u.failedRequests}")
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = if (u.requestsWithReportedUsage > 0) {
                            "Provider-reported tokens: ${u.reportedInputTokens} in • ${u.reportedOutputTokens} out • ${u.reportedTotalTokens} total"
                        } else {
                            "No provider-reported token counts recorded yet."
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Exact cost is omitted because live provider pricing tables are not bundled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.lastLatencyMs != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Last connection test latency: ${state.lastLatencyMs} ms",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }

            if (customProvidersViewModel != null) {
                item {
                    CustomProvidersSection(viewModel = customProvidersViewModel)
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun DiscoveredModelRow(
    info: ModelInfo,
    selected: Boolean,
    onSelect: () -> Unit
) {
    val contextLabel = info.contextWindow?.let { "ctx $it" } ?: "ctx unknown"
    val outLabel = info.maxOutputTokens?.let { "out $it" } ?: "out unknown"
    val streamLabel = when (info.supportsStreaming) {
        true -> "stream yes"
        false -> "stream no"
        null -> "stream unknown"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.outlineVariant
                ),
                RoundedCornerShape(12.dp)
            )
            .heightIn(min = 48.dp)
            .clickable { onSelect() }
            .padding(10.dp)
            .testTag("discovered_model_${info.modelId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = info.displayName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${info.modelId} • $contextLabel • $outLabel • $streamLabel",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            StatusPill(label = "Active", tone = StatusTone.ACCENT, showDot = false)
        }
    }
}

@Composable
private fun UsageMetric(label: String, value: String) {
    Column {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}
