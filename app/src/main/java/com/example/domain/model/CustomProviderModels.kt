package com.example.domain.model

/**
 * Wire protocol adapters supported by NOVA's Universal Custom Provider system.
 * Only protocols with implemented request/response adapters are offered here.
 */
enum class CustomApiProtocol(
    val displayName: String,
    val shortLabel: String,
    val defaultDiscoveryPath: String,
    val defaultChatPath: String,
    val supportsNativeToolCalling: Boolean,
    val supportsJsonMode: Boolean,
    val supportsStreamingDefault: Boolean,
    val notes: String
) {
    OPENAI_COMPATIBLE(
        displayName = "OpenAI-Compatible (REST / SSE)",
        shortLabel = "OpenAI-compat",
        defaultDiscoveryPath = "v1/models",
        defaultChatPath = "v1/chat/completions",
        supportsNativeToolCalling = true,
        supportsJsonMode = true,
        supportsStreamingDefault = true,
        notes = "Works with OpenAI, Groq, Together, Fireworks, DeepSeek, Mistral, OpenRouter, vLLM, Ollama, LM Studio, and compatible endpoints."
    ),
    GEMINI_COMPATIBLE(
        displayName = "Gemini-Compatible (generateContent)",
        shortLabel = "Gemini-compat",
        defaultDiscoveryPath = "v1beta/models",
        defaultChatPath = "v1beta/models/{model}:generateContent",
        supportsNativeToolCalling = true,
        supportsJsonMode = true,
        supportsStreamingDefault = true,
        notes = "Works with Google Gemini API and compatible generateContent proxies."
    ),
    ANTHROPIC_COMPATIBLE(
        displayName = "Anthropic-Compatible (Messages API)",
        shortLabel = "Anthropic-compat",
        defaultDiscoveryPath = "v1/models",
        defaultChatPath = "v1/messages",
        supportsNativeToolCalling = true,
        supportsJsonMode = false,
        supportsStreamingDefault = true,
        notes = "Works with Anthropic Messages API and compatible endpoints."
    ),
    CUSTOM_REST_ADAPTER(
        displayName = "Custom JSON REST (Generic Text)",
        shortLabel = "Custom REST",
        defaultDiscoveryPath = "",
        defaultChatPath = "chat",
        supportsNativeToolCalling = false,
        supportsJsonMode = false,
        supportsStreamingDefault = false,
        notes = "Generic JSON adapter that sends a prompt/messages payload and inspects common text response fields."
    );

    companion object {
        fun fromStorage(raw: String?): CustomApiProtocol {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: OPENAI_COMPATIBLE
        }
    }
}

enum class CustomAuthType(
    val displayName: String,
    val defaultHeaderName: String
) {
    BEARER_TOKEN("Bearer Token (Authorization)", "Authorization"),
    X_API_KEY("x-api-key Header", "x-api-key"),
    X_GOOG_API_KEY("x-goog-api-key Header", "x-goog-api-key"),
    CUSTOM_HEADER("Custom Header Name", ""),
    NONE("No Authentication (Local/Public)", "");

    companion object {
        fun fromStorage(raw: String?): CustomAuthType {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: BEARER_TOKEN
        }
    }
}

enum class ModelCompatibilityStatus(val label: String) {
    VERIFIED("Verified"),
    PARTIAL("Partial"),
    UNKNOWN("Unknown"),
    INCOMPATIBLE("Incompatible");

    companion object {
        fun fromStorage(raw: String?): ModelCompatibilityStatus {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: UNKNOWN
        }
    }
}

enum class ProviderConnectionState(val label: String) {
    NOT_TESTED("Not Tested"),
    CONNECTED("Connected"),
    FAILED("Failed")
}

data class CustomProviderConfig(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val protocol: CustomApiProtocol = CustomApiProtocol.OPENAI_COMPATIBLE,
    val authType: CustomAuthType = CustomAuthType.BEARER_TOKEN,
    val customAuthHeaderName: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val discoveryEndpointOverride: String = "",
    val chatEndpointOverride: String = "",
    val streamingEndpointOverride: String = "",
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val allowInsecureLocalHttp: Boolean = false,
    val defaultTemperature: Double? = null,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val defaultModelId: String = "",
    val isEnabled: Boolean = true,
    val lastTestedAt: Long? = null,
    val lastTestStatus: ModelCompatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
    val lastTestError: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val connectionState: ProviderConnectionState
        get() = when {
            lastTestStatus == ModelCompatibilityStatus.VERIFIED || lastTestStatus == ModelCompatibilityStatus.PARTIAL ->
                ProviderConnectionState.CONNECTED
            lastTestStatus == ModelCompatibilityStatus.INCOMPATIBLE || !lastTestError.isNullOrBlank() ->
                ProviderConnectionState.FAILED
            else -> ProviderConnectionState.NOT_TESTED
        }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 45
        const val MIN_TIMEOUT_SECONDS = 5
        const val MAX_TIMEOUT_SECONDS = 180
        const val DEFAULT_MAX_OUTPUT_TOKENS = 1024
    }
}

data class CustomModelEntry(
    val id: String,
    val providerId: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val supportsTextGeneration: Boolean? = null,
    val supportsStreaming: Boolean? = null,
    val supportsToolCalling: Boolean? = null,
    val supportsJsonOutput: Boolean? = null,
    val supportsSystemPrompt: Boolean? = null,
    val compatibilityStatus: ModelCompatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
    val discoverySource: ModelDiscoverySource = ModelDiscoverySource.MANUAL_ENTRY,
    val lastTestedAt: Long? = null,
    val lastTestSummary: String? = null,
    val detectedResponseFormat: String? = null,
    val customParametersJson: String = "",
    val isUserAdded: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toModelInfo(fallbackProviderType: AiProviderType = AiProviderType.OPENAI): ModelInfo {
        return ModelInfo(
            providerType = fallbackProviderType,
            modelId = modelId,
            displayName = displayName.ifBlank { modelId },
            supportsTextGeneration = supportsTextGeneration,
            supportsStreaming = supportsStreaming,
            contextWindow = contextWindow,
            maxOutputTokens = maxOutputTokens,
            discoverySource = discoverySource,
            availabilityStatus = when (compatibilityStatus) {
                ModelCompatibilityStatus.VERIFIED,
                ModelCompatibilityStatus.PARTIAL -> ModelAvailabilityStatus.AVAILABLE
                ModelCompatibilityStatus.UNKNOWN,
                ModelCompatibilityStatus.INCOMPATIBLE -> ModelAvailabilityStatus.UNKNOWN
            }
        )
    }
}

data class CustomDiscoveryReport(
    val providerId: String,
    val success: Boolean,
    val discoveredModels: List<CustomModelEntry> = emptyList(),
    val endpointTried: String? = null,
    val message: String,
    val failureReason: String? = null,
    val error: AiChatError? = null,
    val manualEntryRecommended: Boolean = !success,
    val timestamp: Long = System.currentTimeMillis()
)

data class ModelProbeReport(
    val providerId: String,
    val modelId: String,
    val compatibilityStatus: ModelCompatibilityStatus,
    val reachabilityOk: Boolean,
    val authOk: Boolean?,
    val textGenerationOk: Boolean?,
    val streamingSupported: Boolean?,
    val toolCallingSupported: Boolean?,
    val jsonOutputSupported: Boolean?,
    val systemPromptSupported: Boolean?,
    val detectedResponseFormat: String?,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val latencyMs: Long? = null,
    val summary: String,
    val diagnostics: List<String> = emptyList(),
    val error: AiChatError? = null,
    val testedAt: Long = System.currentTimeMillis()
)
