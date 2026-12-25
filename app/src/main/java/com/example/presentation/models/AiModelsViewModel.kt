package com.example.presentation.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiProviderFactory
import com.example.ai.ProviderConnectionTracker
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ConnectionStatus
import com.example.domain.model.ModelInfo
import com.example.domain.model.UsageSummary
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.UsageRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class AiModelsUiState(
    val config: AiProviderConfig = AiProviderConfig(),
    val modelIdDraft: String = AiProviderConfig.DEFAULT_OPENAI_MODEL,
    val baseUrlDraft: String = AiProviderConfig.DEFAULT_OPENAI_BASE_URL,
    val maxTokensDraft: String = AiProviderConfig.DEFAULT_MAX_OUTPUT_TOKENS.toString(),
    val hasStoredKey: Boolean = false,
    val configuredProviders: Set<AiProviderType> = emptySet(),
    val maskedKeyHint: String? = null,
    val keyStorageBackend: String = "Android Keystore (AES-256-GCM)",
    val connectionStatus: ConnectionStatus = ConnectionStatus.NOT_CONFIGURED,
    val testMessage: String? = null,
    val lastLatencyMs: Long? = null,
    val statusFeedback: String? = null,
    val isDiscoveringModels: Boolean = false,
    val discoveredModels: List<ModelInfo> = emptyList(),
    val modelDiscoveryError: String? = null,
    val modelDiscoveryMessage: String? = null,
    val usageSummary: UsageSummary = UsageSummary()
)

class AiModelsViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val credentialRepository: CredentialRepository,
    private val activityRepository: ActivityRepository,
    private val usageRepository: UsageRepository,
    private val providerFactory: AiProviderFactory,
    private val providerConnectionTracker: ProviderConnectionTracker? = null
) : ViewModel() {

    private val modelIdDraftFlow = MutableStateFlow<String?>(null)
    private val baseUrlDraftFlow = MutableStateFlow<String?>(null)
    private val maxTokensDraftFlow = MutableStateFlow<String?>(null)
    private val statusByProviderFlow = MutableStateFlow<Map<AiProviderType, ConnectionStatus>>(emptyMap())
    private val testMessageByProviderFlow = MutableStateFlow<Map<AiProviderType, String>>(emptyMap())
    private val latencyByProviderFlow = MutableStateFlow<Map<AiProviderType, Long>>(emptyMap())
    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val isDiscoveringFlow = MutableStateFlow(false)
    private val discoveredModelsMapFlow = MutableStateFlow<Map<AiProviderType, List<ModelInfo>>>(emptyMap())
    private val discoveryErrorByProviderFlow = MutableStateFlow<Map<AiProviderType, String>>(emptyMap())
    private val discoveryMessageByProviderFlow = MutableStateFlow<Map<AiProviderType, String>>(emptyMap())
    private val keyRefreshTick = MutableStateFlow(0)

    val uiState: StateFlow<AiModelsUiState> = combine(
        preferencesRepository.preferencesFlow,
        usageRepository.observeUsageSummary(),
        combine(modelIdDraftFlow, baseUrlDraftFlow, maxTokensDraftFlow) { m, b, t -> Triple(m, b, t) },
        combine(
            statusByProviderFlow,
            testMessageByProviderFlow,
            latencyByProviderFlow,
            feedbackFlow,
            keyRefreshTick
        ) { statusMap, testMsgMap, latencyMap, feedback, tick ->
            TestState(statusMap, testMsgMap, latencyMap, feedback, tick)
        },
        combine(
            isDiscoveringFlow,
            discoveredModelsMapFlow,
            discoveryErrorByProviderFlow,
            discoveryMessageByProviderFlow
        ) { loading, map, errMap, msgMap ->
            DiscoveryState(loading, map, errMap, msgMap)
        }
    ) { prefs, usage, drafts, test, discovery ->
        val config = prefs.aiConfig
        val hasKey = config.providerType.supportsDirectApiKey &&
            credentialRepository.hasApiKey(config.providerType)
        val configured = AiProviderType.entries
            .filter { it.supportsDirectApiKey && credentialRepository.hasApiKey(it) }
            .toSet()

        val trackerRecord = providerConnectionTracker?.recordFor(config.providerType)
        val trackedStatus = test.statusMap[config.providerType] ?: trackerRecord?.status
        val effectiveStatus = when {
            trackedStatus == ConnectionStatus.TESTING -> ConnectionStatus.TESTING
            !hasKey -> ConnectionStatus.NO_API_KEY
            trackedStatus != null && trackedStatus != ConnectionStatus.NOT_CONFIGURED -> trackedStatus
            else -> ConnectionStatus.NOT_TESTED
        }

        AiModelsUiState(
            config = config,
            modelIdDraft = drafts.first ?: config.modelId,
            baseUrlDraft = drafts.second ?: config.baseUrl,
            maxTokensDraft = drafts.third ?: config.maxOutputTokens.toString(),
            hasStoredKey = hasKey,
            configuredProviders = configured,
            maskedKeyHint = credentialRepository.getMaskedHint(config.providerType),
            keyStorageBackend = credentialRepository.getKeyStorageStatus(),
            connectionStatus = effectiveStatus,
            testMessage = test.messageMap[config.providerType] ?: trackerRecord?.detail,
            lastLatencyMs = test.latencyMap[config.providerType] ?: trackerRecord?.latencyMs,
            statusFeedback = test.feedback,
            isDiscoveringModels = discovery.isLoading,
            discoveredModels = discovery.modelsByProvider[config.providerType].orEmpty(),
            modelDiscoveryError = discovery.errorMap[config.providerType],
            modelDiscoveryMessage = discovery.messageMap[config.providerType],
            usageSummary = usage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AiModelsUiState()
    )

    fun selectProvider(providerType: AiProviderType) {
        viewModelScope.launch {
            val current = preferencesRepository.preferencesFlow.first().aiConfig
            val switched = current.switchedTo(providerType)
            preferencesRepository.updateAiConfig(switched)
            modelIdDraftFlow.value = null
            baseUrlDraftFlow.value = null
            maxTokensDraftFlow.value = null
            feedbackFlow.value = null
            keyRefreshTick.value += 1
        }
    }

    fun updateModelIdDraft(text: String) {
        modelIdDraftFlow.value = text
    }

    fun selectModel(modelId: String) {
        modelIdDraftFlow.value = modelId
        saveConfiguration()
    }

    fun updateBaseUrlDraft(text: String) {
        baseUrlDraftFlow.value = text
    }

    fun updateMaxTokensDraft(text: String) {
        maxTokensDraftFlow.value = text
    }

    fun setStreamingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val current = preferencesRepository.preferencesFlow.first().aiConfig
            preferencesRepository.updateAiConfig(current.copy(streamingEnabled = enabled))
        }
    }

    fun saveConfiguration() {
        viewModelScope.launch {
            val current = preferencesRepository.preferencesFlow.first().aiConfig
            val model = (modelIdDraftFlow.value ?: current.modelId)
                .trim()
                .ifEmpty { current.providerType.defaultModelId }
            val url = (baseUrlDraftFlow.value ?: current.baseUrl)
                .trim()
                .ifEmpty { current.providerType.defaultBaseUrl }
            val maxTokens = (maxTokensDraftFlow.value ?: current.maxOutputTokens.toString())
                .trim()
                .toIntOrNull()
                ?.coerceIn(64, 65536)
                ?: current.maxOutputTokens

            if (current.providerType.supportsDirectApiKey && !url.startsWith("https://", ignoreCase = true)) {
                feedbackFlow.value = "Blocked: API endpoint must use HTTPS."
                return@launch
            }

            preferencesRepository.updateAiConfig(
                current.withUpdatedActiveEndpoint(
                    modelId = model,
                    baseUrl = url,
                    maxOutputTokens = maxTokens
                )
            )
            modelIdDraftFlow.value = null
            baseUrlDraftFlow.value = null
            maxTokensDraftFlow.value = null
            feedbackFlow.value = "${current.providerType.shortName} configuration saved."
        }
    }

    fun saveApiKey(rawKey: String): Boolean {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            feedbackFlow.value = "Enter a valid API key before saving."
            return false
        }
        val provider = uiState.value.config.providerType
        if (!provider.supportsDirectApiKey) {
            feedbackFlow.value = "${provider.displayName} does not accept API keys yet."
            return false
        }
        val saved = credentialRepository.saveApiKey(provider, trimmed)
        keyRefreshTick.value += 1
        if (saved) {
            statusByProviderFlow.value = statusByProviderFlow.value + (provider to ConnectionStatus.NOT_TESTED)
            providerConnectionTracker?.markReadyUntested(provider)
            testMessageByProviderFlow.value = testMessageByProviderFlow.value - provider
            feedbackFlow.value = "${provider.shortName} key encrypted and stored locally."
            viewModelScope.launch {
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Credential Updated",
                        description = "Saved encrypted ${provider.displayName} key (${SecretRedactor.maskForDisplay(trimmed)}).",
                        status = ActivityStatus.INFO,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        } else {
            feedbackFlow.value = "Failed to encrypt API key in Android Keystore."
        }
        return saved
    }

    fun clearApiKey() {
        val provider = uiState.value.config.providerType
        credentialRepository.clearApiKey(provider)
        keyRefreshTick.value += 1
        statusByProviderFlow.value = statusByProviderFlow.value - provider
        providerConnectionTracker?.markCleared(provider)
        testMessageByProviderFlow.value = testMessageByProviderFlow.value - provider
        latencyByProviderFlow.value = latencyByProviderFlow.value - provider
        discoveredModelsMapFlow.value = discoveredModelsMapFlow.value - provider
        discoveryMessageByProviderFlow.value = discoveryMessageByProviderFlow.value - provider
        discoveryErrorByProviderFlow.value = discoveryErrorByProviderFlow.value - provider
        feedbackFlow.value = "Stored ${provider.shortName} API key removed."
        viewModelScope.launch {
            activityRepository.log(
                ActivityLog(
                    id = UUID.randomUUID().toString(),
                    action = "Credential Removed",
                    description = "Cleared stored ${provider.displayName} API key from Keystore storage.",
                    status = ActivityStatus.INFO,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    fun discoverModels() {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val config = currentEffectiveConfig(prefs.aiConfig)
            val apiKey = credentialRepository.getApiKey(config.providerType)

            isDiscoveringFlow.value = true
            discoveryErrorByProviderFlow.value = discoveryErrorByProviderFlow.value - config.providerType
            discoveryMessageByProviderFlow.value = discoveryMessageByProviderFlow.value +
                (config.providerType to "Fetching models from ${config.providerType.displayName}…")

            val provider = providerFactory.getProvider(config.providerType)
            val result = provider.discoverModels(config, apiKey)
            isDiscoveringFlow.value = false

            if (result.success) {
                discoveredModelsMapFlow.value =
                    discoveredModelsMapFlow.value + (config.providerType to result.models)
                discoveryMessageByProviderFlow.value = discoveryMessageByProviderFlow.value +
                    (config.providerType to (result.message ?: "Loaded ${result.models.size} models."))
                discoveryErrorByProviderFlow.value = discoveryErrorByProviderFlow.value - config.providerType
            } else {
                val baseMsg = result.error?.userMessage ?: result.message ?: "Failed to fetch models."
                val codePrefix = result.error?.diagnosticCode?.let { "[$it] " }.orEmpty()
                val safeMsg = SecretRedactor.redact("$codePrefix$baseMsg", apiKey)
                discoveryErrorByProviderFlow.value = discoveryErrorByProviderFlow.value +
                    (config.providerType to safeMsg)
                discoveryMessageByProviderFlow.value = discoveryMessageByProviderFlow.value - config.providerType
            }
        }
    }

    fun testConnection() {
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val config = currentEffectiveConfig(prefs.aiConfig)
            val apiKey = credentialRepository.getApiKey(config.providerType)
            statusByProviderFlow.value = statusByProviderFlow.value + (config.providerType to ConnectionStatus.TESTING)
            testMessageByProviderFlow.value = testMessageByProviderFlow.value +
                (config.providerType to "Contacting ${config.providerType.displayName}…")

            val provider = providerFactory.getProvider(config.providerType)
            val result = provider.testConnection(config, apiKey)
            val codePrefix = if (!result.success) result.error?.diagnosticCode?.let { "[$it] " }.orEmpty() else ""
            val safeMessage = SecretRedactor.redact("$codePrefix${result.message}", apiKey)

            val mappedStatus = when {
                result.success -> ConnectionStatus.CONNECTED
                result.error != null -> ConnectionStatus.fromError(result.error)
                else -> ConnectionStatus.ERROR
            }
            if (result.success) {
                providerConnectionTracker?.markSuccess(config.providerType, result.latencyMs, safeMessage)
            } else if (result.error != null) {
                providerConnectionTracker?.markFailure(config.providerType, result.error, result.latencyMs)
            }
            statusByProviderFlow.value = statusByProviderFlow.value + (config.providerType to mappedStatus)
            testMessageByProviderFlow.value = testMessageByProviderFlow.value + (config.providerType to safeMessage)
            result.latencyMs?.let { ms ->
                latencyByProviderFlow.value = latencyByProviderFlow.value + (config.providerType to ms)
            }

            activityRepository.log(
                ActivityLog(
                    id = UUID.randomUUID().toString(),
                    action = "Connection Test",
                    description = "${config.providerType.displayName} (${config.modelId}): $safeMessage",
                    status = if (result.success) ActivityStatus.SUCCESS else ActivityStatus.FAILED,
                    timestamp = System.currentTimeMillis(),
                    errorDetail = if (result.success) null else safeMessage
                )
            )
        }
    }

    fun clearUsageHistory() {
        viewModelScope.launch {
            usageRepository.clearAll()
            feedbackFlow.value = "Usage history cleared."
        }
    }

    private fun currentEffectiveConfig(saved: AiProviderConfig): AiProviderConfig {
        return saved.withUpdatedActiveEndpoint(
            modelId = modelIdDraftFlow.value ?: saved.modelId,
            baseUrl = baseUrlDraftFlow.value ?: saved.baseUrl,
            maxOutputTokens = (maxTokensDraftFlow.value ?: saved.maxOutputTokens.toString())
                .trim()
                .toIntOrNull()
                ?.coerceIn(64, 65536)
                ?: saved.maxOutputTokens
        )
    }

    private data class TestState(
        val statusMap: Map<AiProviderType, ConnectionStatus>,
        val messageMap: Map<AiProviderType, String>,
        val latencyMap: Map<AiProviderType, Long>,
        val feedback: String?,
        val refreshTick: Int
    )

    private data class DiscoveryState(
        val isLoading: Boolean,
        val modelsByProvider: Map<AiProviderType, List<ModelInfo>>,
        val errorMap: Map<AiProviderType, String>,
        val messageMap: Map<AiProviderType, String>
    )
}
