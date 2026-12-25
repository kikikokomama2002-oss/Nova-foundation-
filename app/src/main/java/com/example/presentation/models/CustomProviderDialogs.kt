package com.example.presentation.models

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig

@Composable
fun CustomProviderEditorDialog(
    draft: ProviderEditorDraft,
    onUpdate: ((ProviderEditorDraft) -> ProviderEditorDraft) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    var revealKey by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (draft.existingId == null) "Add Custom Provider" else "Edit Custom Provider")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = draft.displayName,
                    onValueChange = { v -> onUpdate { it.copy(displayName = v) } },
                    label = { Text("Display Name") },
                    placeholder = { Text("e.g. OpenRouter, Groq, Local Ollama") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_provider_name_input")
                )

                OutlinedTextField(
                    value = draft.baseUrl,
                    onValueChange = { v -> onUpdate { it.copy(baseUrl = v) } },
                    label = { Text("API Base URL") },
                    placeholder = { Text("https://api.example.com/") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("custom_provider_url_input")
                )

                Text("Protocol Adapter", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(CustomApiProtocol.entries) { protocol ->
                        FilterChip(
                            selected = draft.protocol == protocol,
                            onClick = { onUpdate { it.copy(protocol = protocol) } },
                            label = { Text(protocol.shortLabel) },
                            modifier = Modifier.testTag("protocol_chip_${protocol.name.lowercase()}")
                        )
                    }
                }
                Text(
                    text = draft.protocol.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text("Authentication", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(CustomAuthType.entries) { auth ->
                        FilterChip(
                            selected = draft.authType == auth,
                            onClick = { onUpdate { it.copy(authType = auth) } },
                            label = { Text(auth.displayName.substringBefore(" (")) },
                            modifier = Modifier.testTag("auth_chip_${auth.name.lowercase()}")
                        )
                    }
                }

                if (draft.authType == CustomAuthType.CUSTOM_HEADER) {
                    OutlinedTextField(
                        value = draft.customAuthHeaderName,
                        onValueChange = { v -> onUpdate { it.copy(customAuthHeaderName = v) } },
                        label = { Text("Auth Header Name") },
                        placeholder = { Text("X-Custom-Api-Key") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (draft.authType != CustomAuthType.NONE) {
                    OutlinedTextField(
                        value = draft.apiKey,
                        onValueChange = { v -> onUpdate { it.copy(apiKey = v) } },
                        label = {
                            Text(
                                if (draft.hasExistingKey) "API Key (leave blank to keep ${draft.existingKeyHint ?: "saved key"})"
                                else "API Key (stored encrypted)"
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { revealKey = !revealKey }) {
                                Icon(
                                    imageVector = if (revealKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = if (revealKey) "Hide key" else "Show key"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_provider_key_input")
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Allow local HTTP", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Opt-in only for trusted localhost / LAN servers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draft.allowInsecureLocalHttp,
                        onCheckedChange = { checked -> onUpdate { it.copy(allowInsecureLocalHttp = checked) } },
                        modifier = Modifier.testTag("custom_provider_allow_http_switch")
                    )
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.testTag("custom_provider_toggle_advanced")
                ) {
                    Text(if (showAdvanced) "Hide Advanced Endpoint Settings" else "Show Advanced Endpoint Settings")
                }

                if (showAdvanced) {
                    OutlinedTextField(
                        value = draft.customHeadersText,
                        onValueChange = { v -> onUpdate { it.copy(customHeadersText = v) } },
                        label = { Text("Custom Headers (one per line)") },
                        placeholder = { Text("X-Title: NOVA") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draft.discoveryEndpointOverride,
                        onValueChange = { v -> onUpdate { it.copy(discoveryEndpointOverride = v) } },
                        label = { Text("Discovery Endpoint Override (optional)") },
                        placeholder = { Text("v1/models") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draft.chatEndpointOverride,
                        onValueChange = { v -> onUpdate { it.copy(chatEndpointOverride = v) } },
                        label = { Text("Chat Endpoint Override (optional)") },
                        placeholder = { Text("v1/chat/completions") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = draft.streamingEndpointOverride,
                        onValueChange = { v -> onUpdate { it.copy(streamingEndpointOverride = v) } },
                        label = { Text("Streaming Endpoint Override (optional)") },
                        placeholder = { Text("Leave blank to use chat endpoint") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = draft.timeoutSeconds,
                            onValueChange = { v -> onUpdate { it.copy(timeoutSeconds = v.filter(Char::isDigit)) } },
                            label = { Text("Timeout (s)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = draft.maxOutputTokens,
                            onValueChange = { v -> onUpdate { it.copy(maxOutputTokens = v.filter(Char::isDigit)) } },
                            label = { Text("Max Tokens") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                draft.validationError?.let { err ->
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onSave,
                modifier = Modifier.testTag("custom_provider_save_button")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun AddManualModelDialog(
    onAdd: (modelId: String, displayName: String) -> Unit,
    onDismiss: () -> Unit
) {
    var modelId by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Model Manually") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Enter any model ID supported by this provider. NOVA can then probe it to check response format, streaming, tools, and JSON mode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = { Text("Exact Model ID") },
                    placeholder = { Text("e.g. llama-3.3-70b-versatile") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("manual_model_id_input")
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Friendly Name (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onAdd(modelId, displayName) },
                enabled = modelId.isNotBlank(),
                modifier = Modifier.testTag("manual_model_add_confirm")
            ) {
                Text("Add Model")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun DeleteProviderConfirmDialog(
    provider: CustomProviderConfig,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete Provider?") },
        text = {
            Text("Delete \"${provider.displayName}\", all its saved models, and its encrypted API key? This cannot be undone.")
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_delete_provider_button")
            ) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun DeleteModelConfirmDialog(
    model: CustomModelEntry,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove Model?") },
        text = {
            Text("Remove \"${model.modelId}\" from this provider's catalog?")
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_delete_model_button")
            ) { Text("Remove") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
