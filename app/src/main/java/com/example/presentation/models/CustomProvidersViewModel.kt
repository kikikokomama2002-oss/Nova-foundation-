package com.example.presentation.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.CustomEndpointSecurityValidator
import com.example.ai.CustomModelDiscoveryEngine
import com.example.ai.EndpointValidationResult
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomDiscoveryReport
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.model.ModelProbeReport
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.CustomProviderRepository
import com.example.domain.repository.PreferencesRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class ProviderEditorDraft(
    val existingId: String? = null,
    val displayName: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val hasExistingKey: Boolean = false,
    val existingKeyHint: String? = null,
    val protocol: CustomApiProtocol = CustomApiProtocol.OPENAI_COMPATIBLE,
    val authType: CustomAuthType = CustomAuthType.BEARER_TOKEN,
    val customAuthHeaderName: String = "",
    val customHeadersText: String = "",
    val discoveryEndpointOverride: String = "",
    val chatEndpointOverride: String = "",
    val streamingEndpointOverride: String = "",
    val timeoutSeconds: String = CustomProviderConfig.DEFAULT_TIMEOUT_SECONDS.toString(),
    val maxOutputTokens: String = CustomProviderConfig.DEFAULT_MAX_OUTPUT_TOKENS.toString(),
    val allowInsecureLocalHttp: Boolean = false,
    val validationError: String? = null
)

data class CustomProvidersUiState(
    val providers: List<CustomProviderConfig> = emptyList(),
    val modelsByProvider: Map<String, List<CustomModelEntry>> = emptyMap(),
    val discoveredCandidatesByProvider: Map<String, List<CustomModelEntry>> = emptyMap(),
    val keyHintsByProvider: Map<String, String> = emptyMap(),
    val activeChatProviderId: String? = null,
    val activeChatModelId: String? = null,
    val activeAgentProviderId: String? = null,
    val activeAgentModelId: String? = null,
    val expandedProviderId: String? = null,
    val busyProviderIds: Set<String> = emptySet(),
    val busyModelKeys: Set<String> = emptySet(),
    val discoveryReports: Map<String, CustomDiscoveryReport> = emptyMap(),
    val latestProbeReports: Map<String, ModelProbeReport> = emptyMap(),
    val feedbackMessage: String? = null,
    val editorDraft: ProviderEditorDraft? = null,
    val manualModelTargetProviderId: String? = null,
    val deleteProviderTarget: CustomProviderConfig? = null,
    val deleteModelTarget: CustomModelEntry? = null
)

class CustomProvidersViewModel(
    private val customProviderRepository: CustomProviderRepository,
    private val credentialRepository: CredentialRepository,
    private val preferencesRepository: PreferencesRepository,
    private val activityRepository: ActivityRepository,
    private val discoveryEngine: CustomModelDiscoveryEngine
) : ViewModel() {

    private val expandedIdFlow = MutableStateFlow<String?>(null)
    private val busyProvidersFlow = MutableStateFlow<Set<String>>(emptySet())
    private val busyModelsFlow = MutableStateFlow<Set<String>>(emptySet())
    private val discoveryReportsFlow = MutableStateFlow<Map<String, CustomDiscoveryReport>>(emptyMap())
    private val probeReportsFlow = MutableStateFlow<Map<String, ModelProbeReport>>(emptyMap())
    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val editorDraftFlow = MutableStateFlow<ProviderEditorDraft?>(null)
    private val manualModelProviderFlow = MutableStateFlow<String?>(null)
    private val deleteProviderTargetFlow = MutableStateFlow<CustomProviderConfig?>(null)
    private val deleteModelTargetFlow = MutableStateFlow<CustomModelEntry?>(null)
    private val keyTickFlow = MutableStateFlow(0)

    private val dialogSliceFlow = combine(
        editorDraftFlow,
        manualModelProviderFlow,
        deleteProviderTargetFlow,
        deleteModelTargetFlow,
        feedbackFlow
    ) { draft, manualId, delProv, delModel, feedback ->
        DialogSlice(draft, manualId, delProv, delModel, feedback)
    }

    private val statusSliceFlow = combine(
        expandedIdFlow,
        busyProvidersFlow,
        busyModelsFlow,
        discoveryReportsFlow,
        probeReportsFlow
    ) { expanded, busyProvs, busyModels, discReports, probeReports ->
        StatusSlice(expanded, busyProvs, busyModels, discReports, probeReports)
    }

    val uiState: StateFlow<CustomProvidersUiState> = combine(
        customProviderRepository.observeProviders(),
        customProviderRepository.observeAllModels(),
        preferencesRepository.preferencesFlow,
        combine(statusSliceFlow, dialogSliceFlow, keyTickFlow) { status, dialog, _ ->
            Triple(status, dialog, Unit)
        }
    ) { providers, allModels, prefs, (status, dialog, _) ->
        val modelsByProv = allModels.groupBy { it.providerId }
        val keyHints = buildMap {
            providers.forEach { p ->
                credentialRepository.getCustomMaskedHint(p.id)?.let { put(p.id, it) }
            }
        }
        val discoveredCandidates = status.discoveryReports.mapValues { (providerId, report) ->
            val savedIds = modelsByProv[providerId].orEmpty().map { it.modelId }.toSet()
            report.discoveredModels.filter { it.modelId !in savedIds }
        }
        CustomProvidersUiState(
            providers = providers,
            modelsByProvider = modelsByProv,
            discoveredCandidatesByProvider = discoveredCandidates,
            keyHintsByProvider = keyHints,
            activeChatProviderId = prefs.aiConfig.activeCustomProviderId,
            activeChatModelId = prefs.aiConfig.activeCustomModelId,
            activeAgentProviderId = prefs.aiConfig.agentCustomProviderId,
            activeAgentModelId = prefs.aiConfig.agentCustomModelId,
            expandedProviderId = status.expandedProviderId,
            busyProviderIds = status.busyProviderIds,
            busyModelKeys = status.busyModelKeys,
            discoveryReports = status.discoveryReports,
            latestProbeReports = status.probeReports,
            feedbackMessage = dialog.feedback,
            editorDraft = dialog.editorDraft,
            manualModelTargetProviderId = dialog.manualModelProviderId,
            deleteProviderTarget = dialog.deleteProviderTarget,
            deleteModelTarget = dialog.deleteModelTarget
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = CustomProvidersUiState()
    )

    fun toggleExpanded(providerId: String) {
        expandedIdFlow.value = if (expandedIdFlow.value == providerId) null else providerId
    }

    fun openAddProviderDialog() {
        editorDraftFlow.value = ProviderEditorDraft()
    }

    fun openEditProviderDialog(config: CustomProviderConfig) {
        editorDraftFlow.value = ProviderEditorDraft(
            existingId = config.id,
            displayName = config.displayName,
            baseUrl = config.baseUrl,
            apiKey = "",
            hasExistingKey = credentialRepository.hasCustomApiKey(config.id),
            existingKeyHint = credentialRepository.getCustomMaskedHint(config.id),
            protocol = config.protocol,
            authType = config.authType,
            customAuthHeaderName = config.customAuthHeaderName,
            customHeadersText = CustomEndpointSecurityValidator.formatHeadersText(config.customHeaders),
            discoveryEndpointOverride = config.discoveryEndpointOverride,
            chatEndpointOverride = config.chatEndpointOverride,
            streamingEndpointOverride = config.streamingEndpointOverride,
            timeoutSeconds = config.timeoutSeconds.toString(),
            maxOutputTokens = config.maxOutputTokens.toString(),
            allowInsecureLocalHttp = config.allowInsecureLocalHttp
        )
    }

    fun dismissEditorDialog() {
        editorDraftFlow.value = null
    }

    fun updateDraft(transform: (ProviderEditorDraft) -> ProviderEditorDraft) {
        val current = editorDraftFlow.value ?: return
        editorDraftFlow.value = transform(current).copy(validationError = null)
    }

    fun saveProviderDraft() {
        val draft = editorDraftFlow.value ?: return
        val name = draft.displayName.trim()
        if (name.isEmpty()) {
            editorDraftFlow.value = draft.copy(validationError = "Provider display name is required.")
            return
        }
        val urlValidation = CustomEndpointSecurityValidator.validateBaseUrl(
            draft.baseUrl,
            draft.allowInsecureLocalHttp
        )
        val normalizedUrl = when (urlValidation) {
            is EndpointValidationResult.Invalid -> {
                editorDraftFlow.value = draft.copy(validationError = urlValidation.reason)
                return
            }
            is EndpointValidationResult.Valid -> urlValidation.normalizedBaseUrl.toString()
        }
        if (draft.authType == CustomAuthType.CUSTOM_HEADER && draft.customAuthHeaderName.trim().isEmpty()) {
            editorDraftFlow.value = draft.copy(validationError = "Enter a header name for custom header authentication.")
            return
        }
        val (parsedHeaders, headersErr) = CustomEndpointSecurityValidator.parseHeadersText(draft.customHeadersText)
        if (headersErr != null) {
            editorDraftFlow.value = draft.copy(validationError = headersErr)
            return
        }

        val timeout = draft.timeoutSeconds.trim().toIntOrNull()
            ?.coerceIn(CustomProviderConfig.MIN_TIMEOUT_SECONDS, CustomProviderConfig.MAX_TIMEOUT_SECONDS)
            ?: CustomProviderConfig.DEFAULT_TIMEOUT_SECONDS
        val maxTokens = draft.maxOutputTokens.trim().toIntOrNull()
            ?.coerceIn(64, 32768)
            ?: CustomProviderConfig.DEFAULT_MAX_OUTPUT_TOKENS

        val id = draft.existingId ?: "custom_${UUID.randomUUID().toString().take(8)}"
        val now = System.currentTimeMillis()
        viewModelScope.launch {
            val existing = draft.existingId?.let { customProviderRepository.getProvider(it) }
            val updated = CustomProviderConfig(
                id = id,
                displayName = name,
                baseUrl = normalizedUrl,
                protocol = draft.protocol,
                authType = draft.authType,
                customAuthHeaderName = draft.customAuthHeaderName.trim(),
                customHeaders = parsedHeaders,
                discoveryEndpointOverride = draft.discoveryEndpointOverride.trim(),
                chatEndpointOverride = draft.chatEndpointOverride.trim(),
                streamingEndpointOverride = draft.streamingEndpointOverride.trim(),
                timeoutSeconds = timeout,
                allowInsecureLocalHttp = draft.allowInsecureLocalHttp,
                defaultTemperature = existing?.defaultTemperature,
                maxOutputTokens = maxTokens,
                defaultModelId = existing?.defaultModelId.orEmpty(),
                isEnabled = existing?.isEnabled ?: true,
                lastTestedAt = existing?.lastTestedAt,
                lastTestStatus = existing?.lastTestStatus ?: ModelCompatibilityStatus.UNKNOWN,
                lastTestError = existing?.lastTestError,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now
            )
            customProviderRepository.upsertProvider(updated)
            if (draft.apiKey.trim().isNotEmpty()) {
                credentialRepository.saveCustomApiKey(id, draft.apiKey.trim())
                keyTickFlow.value += 1
            } else if (draft.authType == CustomAuthType.NONE) {
                credentialRepository.clearCustomApiKey(id)
                keyTickFlow.value += 1
            }
            expandedIdFlow.value = id
            editorDraftFlow.value = null
            feedbackFlow.value = if (existing == null) {
                "Added custom provider \"$name\". Discover models or add a model ID manually."
            } else {
                "Updated \"$name\"."
            }
            activityRepository.log(
                ActivityLog(
                    id = UUID.randomUUID().toString(),
                    action = if (existing == null) "Custom Provider Added" else "Custom Provider Updated",
                    description = "Saved $name (${draft.protocol.shortLabel}) with encrypted credential storage.",
                    status = ActivityStatus.SUCCESS,
                    timestamp = now
                )
            )
        }
    }

    fun requestDeleteProvider(config: CustomProviderConfig) {
        deleteProviderTargetFlow.value = config
    }

    fun cancelDeleteProvider() {
        deleteProviderTargetFlow.value = null
    }

    fun confirmDeleteProvider() {
        val target = deleteProviderTargetFlow.value ?: return
        deleteProviderTargetFlow.value = null
        viewModelScope.launch {
            customProviderRepository.deleteProvider(target.id)
            credentialRepository.clearCustomApiKey(target.id)
            keyTickFlow.value += 1
            val prefs = preferencesRepository.preferencesFlow.first()
            val cfg = prefs.aiConfig
            if (cfg.activeCustomProviderId == target.id || cfg.agentCustomProviderId == target.id) {
                preferencesRepository.updateAiConfig(
                    cfg.copy(
                        activeCustomProviderId = if (cfg.activeCustomProviderId == target.id) null else cfg.activeCustomProviderId,
                        activeCustomModelId = if (cfg.activeCustomProviderId == target.id) null else cfg.activeCustomModelId,
                        agentCustomProviderId = if (cfg.agentCustomProviderId == target.id) null else cfg.agentCustomProviderId,
                        agentCustomModelId = if (cfg.agentCustomProviderId == target.id) null else cfg.agentCustomModelId
                    )
                )
            }
            if (expandedIdFlow.value == target.id) expandedIdFlow.value = null
            feedbackFlow.value = "Deleted \"${target.displayName}\" and cleared its saved key."
        }
    }

    fun openAddModelDialog(providerId: String) {
        manualModelProviderFlow.value = providerId
    }

    fun dismissAddModelDialog() {
        manualModelProviderFlow.value = null
    }

    fun addManualModel(providerId: String, rawModelId: String, displayName: String) {
        val cleanId = rawModelId.trim()
        if (cleanId.isEmpty()) {
            feedbackFlow.value = "Model ID cannot be blank."
            return
        }
        manualModelProviderFlow.value = null
        val now = System.currentTimeMillis()
        viewModelScope.launch {
            val entry = CustomModelEntry(
                id = "${providerId}::$cleanId",
                providerId = providerId,
                modelId = cleanId,
                displayName = displayName.trim().ifEmpty { cleanId },
                compatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
                discoverySource = ModelDiscoverySource.MANUAL_ENTRY,
                isUserAdded = true,
                createdAt = now,
                updatedAt = now
            )
            customProviderRepository.upsertModel(entry)
            expandedIdFlow.value = providerId
            feedbackFlow.value = "Added model \"$cleanId\". Tap Test Model to verify compatibility."
        }
    }

    fun requestDeleteModel(entry: CustomModelEntry) {
        deleteModelTargetFlow.value = entry
    }

    fun cancelDeleteModel() {
        deleteModelTargetFlow.value = null
    }

    fun confirmDeleteModel() {
        val target = deleteModelTargetFlow.value ?: return
        deleteModelTargetFlow.value = null
        viewModelScope.launch {
            customProviderRepository.deleteModel(target.id)
            val prefs = preferencesRepository.preferencesFlow.first()
            val cfg = prefs.aiConfig
            if ((cfg.activeCustomProviderId == target.providerId && cfg.activeCustomModelId == target.modelId) ||
                (cfg.agentCustomProviderId == target.providerId && cfg.agentCustomModelId == target.modelId)
            ) {
                preferencesRepository.updateAiConfig(
                    cfg.copy(
                        activeCustomProviderId = if (cfg.activeCustomProviderId == target.providerId && cfg.activeCustomModelId == target.modelId) null else cfg.activeCustomProviderId,
                        activeCustomModelId = if (cfg.activeCustomProviderId == target.providerId && cfg.activeCustomModelId == target.modelId) null else cfg.activeCustomModelId,
                        agentCustomProviderId = if (cfg.agentCustomProviderId == target.providerId && cfg.agentCustomModelId == target.modelId) null else cfg.agentCustomProviderId,
                        agentCustomModelId = if (cfg.agentCustomProviderId == target.providerId && cfg.agentCustomModelId == target.modelId) null else cfg.agentCustomModelId
                    )
                )
            }
            feedbackFlow.value = "Removed model \"${target.modelId}\"."
        }
    }

    fun saveDiscoveredModel(provider: CustomProviderConfig, model: CustomModelEntry) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val toSave = model.copy(
                id = "${provider.id}::${model.modelId}",
                providerId = provider.id,
                discoverySource = ModelDiscoverySource.PROVIDER_API,
                isUserAdded = true,
                updatedAt = now
            )
            customProviderRepository.upsertModel(toSave)
            feedbackFlow.value = "Saved \"${model.modelId}\" to ${provider.displayName}."
        }
    }

    fun saveAllDiscoveredModels(provider: CustomProviderConfig) {
        val candidates = discoveryReportsFlow.value[provider.id]?.discoveredModels.orEmpty()
        if (candidates.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val entries = candidates.map { m ->
                m.copy(
                    id = "${provider.id}::${m.modelId}",
                    providerId = provider.id,
                    discoverySource = ModelDiscoverySource.PROVIDER_API,
                    isUserAdded = true,
                    updatedAt = now
                )
            }
            customProviderRepository.upsertModels(entries)
            feedbackFlow.value = "Saved ${entries.size} discovered model(s) to ${provider.displayName}."
        }
    }

    fun discoverModels(provider: CustomProviderConfig) {
        if (provider.id in busyProvidersFlow.value) return
        busyProvidersFlow.value = busyProvidersFlow.value + provider.id
        expandedIdFlow.value = provider.id
        viewModelScope.launch {
            try {
                val apiKey = credentialRepository.getCustomApiKey(provider.id)
                val report = discoveryEngine.discoverModels(provider, apiKey)
                discoveryReportsFlow.value = discoveryReportsFlow.value + (provider.id to report)
                val safeMsg = SecretRedactor.redact(report.message, apiKey)
                // Do not conflate HTTP 200 on /models with chat inference verification,
                // and never wipe saved/manual models when discovery fails or returns a subset.
                val latestProvider = customProviderRepository.getProvider(provider.id) ?: provider
                customProviderRepository.upsertProvider(
                    latestProvider.copy(
                        lastTestError = if (report.success) latestProvider.lastTestError else safeMsg,
                        updatedAt = report.timestamp
                    )
                )
                feedbackFlow.value = if (report.success && report.discoveredModels.isNotEmpty()) {
                    "Discovered ${report.discoveredModels.size} model(s). Select models below to save them."
                } else {
                    safeMsg
                }
            } finally {
                busyProvidersFlow.value = busyProvidersFlow.value - provider.id
            }
        }
    }

    fun testConnection(provider: CustomProviderConfig) {
        if (provider.id in busyProvidersFlow.value) return
        val existingModels = uiState.value.modelsByProvider[provider.id].orEmpty()
        val sampleModel = provider.defaultModelId.ifBlank { existingModels.firstOrNull()?.modelId.orEmpty() }
        if (sampleModel.isNotBlank()) {
            val targetEntry = existingModels.firstOrNull { it.modelId == sampleModel }
                ?: CustomModelEntry(
                    id = "${provider.id}::$sampleModel",
                    providerId = provider.id,
                    modelId = sampleModel,
                    displayName = sampleModel
                )
            probeModel(provider, targetEntry)
        } else {
            discoverModels(provider)
        }
    }

    fun probeModel(provider: CustomProviderConfig, model: CustomModelEntry) {
        val key = "${provider.id}::${model.modelId}"
        if (key in busyModelsFlow.value) return
        busyModelsFlow.value = busyModelsFlow.value + key
        viewModelScope.launch {
            try {
                val apiKey = credentialRepository.getCustomApiKey(provider.id)
                val report = discoveryEngine.probeModel(provider, model.modelId, apiKey)
                probeReportsFlow.value = probeReportsFlow.value + (key to report)
                val updatedModel = model.copy(
                    supportsTextGeneration = report.textGenerationOk ?: model.supportsTextGeneration,
                    supportsStreaming = report.streamingSupported ?: model.supportsStreaming,
                    supportsToolCalling = report.toolCallingSupported ?: model.supportsToolCalling,
                    supportsJsonOutput = report.jsonOutputSupported ?: model.supportsJsonOutput,
                    supportsSystemPrompt = report.systemPromptSupported ?: model.supportsSystemPrompt,
                    compatibilityStatus = report.compatibilityStatus,
                    lastTestedAt = report.testedAt,
                    lastTestSummary = SecretRedactor.redact(report.summary, apiKey),
                    detectedResponseFormat = report.detectedResponseFormat ?: model.detectedResponseFormat,
                    updatedAt = report.testedAt
                )
                customProviderRepository.upsertModel(updatedModel)
                val latestProvider = customProviderRepository.getProvider(provider.id) ?: provider
                customProviderRepository.upsertProvider(
                    latestProvider.copy(
                        defaultModelId = latestProvider.defaultModelId.ifBlank {
                            if (report.textGenerationOk == true) model.modelId else ""
                        },
                        lastTestedAt = report.testedAt,
                        lastTestStatus = report.compatibilityStatus,
                        lastTestError = if (report.textGenerationOk == true) null else SecretRedactor.redact(report.summary, apiKey),
                        updatedAt = report.testedAt
                    )
                )
                feedbackFlow.value = "${model.modelId}: ${SecretRedactor.redact(report.summary, apiKey)}"
            } finally {
                busyModelsFlow.value = busyModelsFlow.value - key
            }
        }
    }

    fun setAsChatDefault(provider: CustomProviderConfig, model: CustomModelEntry) {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            preferencesRepository.updateAiConfig(
                prefs.aiConfig.copy(
                    activeCustomProviderId = provider.id,
                    activeCustomModelId = model.modelId
                )
            )
            val latestProvider = customProviderRepository.getProvider(provider.id) ?: provider
            customProviderRepository.upsertProvider(
                latestProvider.copy(defaultModelId = model.modelId, updatedAt = System.currentTimeMillis())
            )
            feedbackFlow.value = "Chat default set to ${provider.displayName} • ${model.modelId}."
        }
    }

    fun clearCustomChatDefault() {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            preferencesRepository.updateAiConfig(
                prefs.aiConfig.copy(activeCustomProviderId = null, activeCustomModelId = null)
            )
            feedbackFlow.value = "Reverted Chat default to built-in provider."
        }
    }

    fun setAsAgentDefault(provider: CustomProviderConfig, model: CustomModelEntry) {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            preferencesRepository.updateAiConfig(
                prefs.aiConfig.copy(
                    agentCustomProviderId = provider.id,
                    agentCustomModelId = model.modelId
                )
            )
            feedbackFlow.value = "Agent model set to ${provider.displayName} • ${model.modelId}."
        }
    }

    fun clearCustomAgentDefault() {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            preferencesRepository.updateAiConfig(
                prefs.aiConfig.copy(agentCustomProviderId = null, agentCustomModelId = null)
            )
            feedbackFlow.value = "Agent model will follow Chat default."
        }
    }

    fun clearFeedback() {
        feedbackFlow.value = null
    }

    private data class StatusSlice(
        val expandedProviderId: String?,
        val busyProviderIds: Set<String>,
        val busyModelKeys: Set<String>,
        val discoveryReports: Map<String, CustomDiscoveryReport>,
        val probeReports: Map<String, ModelProbeReport>
    )

    private data class DialogSlice(
        val editorDraft: ProviderEditorDraft?,
        val manualModelProviderId: String?,
        val deleteProviderTarget: CustomProviderConfig?,
        val deleteModelTarget: CustomModelEntry?,
        val feedback: String?
    )
}
