package com.example.domain.model

enum class AiProviderType(
    val displayName: String,
    val shortName: String,
    val supportsDirectApiKey: Boolean,
    val supportsModelDiscovery: Boolean,
    val defaultBaseUrl: String,
    val defaultModelId: String,
    val keyHintExample: String
) {
    OPENAI(
        displayName = "OpenAI",
        shortName = "OpenAI",
        supportsDirectApiKey = true,
        supportsModelDiscovery = true,
        defaultBaseUrl = "https://api.openai.com/",
        defaultModelId = "gpt-4o-mini",
        keyHintExample = "sk-…"
    ),
    GEMINI(
        displayName = "Google Gemini",
        shortName = "Gemini",
        supportsDirectApiKey = true,
        supportsModelDiscovery = true,
        defaultBaseUrl = "https://generativelanguage.googleapis.com/",
        defaultModelId = "gemini-2.5-flash",
        keyHintExample = "AIza…"
    ),
    ANTHROPIC(
        displayName = "Anthropic Claude",
        shortName = "Claude",
        supportsDirectApiKey = true,
        supportsModelDiscovery = true,
        defaultBaseUrl = "https://api.anthropic.com/",
        defaultModelId = "claude-3-5-sonnet-latest",
        keyHintExample = "sk-ant-…"
    ),
    FUTURE_LOCAL_LLM(
        displayName = "On-Device LLM (Planned)",
        shortName = "Local",
        supportsDirectApiKey = false,
        supportsModelDiscovery = false,
        defaultBaseUrl = "",
        defaultModelId = "local-planned",
        keyHintExample = ""
    );

    companion object {
        fun fromStorageName(raw: String?): AiProviderType {
            return when (raw) {
                "OPENAI" -> OPENAI
                "GEMINI", "FUTURE_GEMINI" -> GEMINI
                "ANTHROPIC", "FUTURE_ANTHROPIC" -> ANTHROPIC
                "FUTURE_LOCAL_LLM" -> FUTURE_LOCAL_LLM
                else -> OPENAI
            }
        }
    }
}

enum class ConnectionStatus(val label: String) {
    NOT_CONFIGURED("Not Configured"),
    NO_API_KEY("No API Key"),
    NOT_TESTED("Not Tested"),
    READY("Key Configured"),
    TESTING("Testing…"),
    CONNECTED("Connected"),
    AUTH_FAILURE("Auth Failed"),
    RATE_LIMITED("Rate Limited"),
    MODEL_UNAVAILABLE("Model Unavailable"),
    PROVIDER_UNAVAILABLE("Provider Unavailable"),
    NETWORK_ERROR("Network Error"),
    ERROR("Connection Error");

    val isFailure: Boolean
        get() = this in setOf(AUTH_FAILURE, RATE_LIMITED, MODEL_UNAVAILABLE, PROVIDER_UNAVAILABLE, NETWORK_ERROR, ERROR)

    companion object {
        fun fromStorageName(raw: String?): ConnectionStatus =
            entries.find { it.name == raw } ?: NOT_TESTED

        fun fromError(error: AiChatError): ConnectionStatus = when (error) {
            is AiChatError.MissingCredentials -> NO_API_KEY
            is AiChatError.InvalidCredentials,
            is AiChatError.Unauthorized,
            is AiChatError.Forbidden -> AUTH_FAILURE
            is AiChatError.RateLimited,
            is AiChatError.BillingQuotaExceeded -> RATE_LIMITED
            is AiChatError.ModelNotFound -> MODEL_UNAVAILABLE
            is AiChatError.ServerError,
            is AiChatError.UnsupportedProvider -> PROVIDER_UNAVAILABLE
            is AiChatError.NetworkUnavailable,
            is AiChatError.DnsFailure,
            is AiChatError.Timeout,
            is AiChatError.RequestTimeout,
            is AiChatError.TlsFailure,
            is AiChatError.NetworkError,
            is AiChatError.StreamingInterrupted -> NETWORK_ERROR
            is AiChatError.Cancelled -> NOT_TESTED
            is AiChatError.InvalidRequest,
            is AiChatError.MalformedResponse,
            is AiChatError.EmptyStream,
            is AiChatError.InsecureEndpoint,
            is AiChatError.ProviderSpecificError -> ERROR
        }
    }
}

data class ProviderEndpointSettings(
    val modelId: String,
    val baseUrl: String,
    val maxOutputTokens: Int = 1024
)

data class AiProviderConfig(
    val providerType: AiProviderType = AiProviderType.OPENAI,
    val modelId: String = DEFAULT_OPENAI_MODEL,
    val baseUrl: String = DEFAULT_OPENAI_BASE_URL,
    val streamingEnabled: Boolean = true,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val maxContextMessages: Int = DEFAULT_MAX_CONTEXT_MESSAGES,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val perProviderSettings: Map<AiProviderType, ProviderEndpointSettings> = defaultProviderSettings(),
    val activeCustomProviderId: String? = null,
    val activeCustomModelId: String? = null,
    val agentCustomProviderId: String? = null,
    val agentCustomModelId: String? = null
) {
    val isUsingCustomChatProvider: Boolean
        get() = !activeCustomProviderId.isNullOrBlank() && !activeCustomModelId.isNullOrBlank()

    val isUsingCustomAgentProvider: Boolean
        get() = !agentCustomProviderId.isNullOrBlank() && !agentCustomModelId.isNullOrBlank()

    fun settingsFor(type: AiProviderType): ProviderEndpointSettings {
        if (type == providerType) {
            return ProviderEndpointSettings(
                modelId = modelId.ifBlank { type.defaultModelId },
                baseUrl = baseUrl.ifBlank { type.defaultBaseUrl },
                maxOutputTokens = maxOutputTokens
            )
        }
        return perProviderSettings[type] ?: ProviderEndpointSettings(
            modelId = type.defaultModelId,
            baseUrl = type.defaultBaseUrl,
            maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS
        )
    }

    fun switchedTo(type: AiProviderType): AiProviderConfig {
        val currentMap = perProviderSettings.toMutableMap()
        currentMap[providerType] = ProviderEndpointSettings(
            modelId = modelId.ifBlank { providerType.defaultModelId },
            baseUrl = baseUrl.ifBlank { providerType.defaultBaseUrl },
            maxOutputTokens = maxOutputTokens
        )
        val target = currentMap[type] ?: ProviderEndpointSettings(
            modelId = type.defaultModelId,
            baseUrl = type.defaultBaseUrl,
            maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS
        )
        return copy(
            providerType = type,
            modelId = target.modelId,
            baseUrl = target.baseUrl,
            maxOutputTokens = target.maxOutputTokens,
            perProviderSettings = currentMap,
            activeCustomProviderId = null,
            activeCustomModelId = null
        )
    }

    fun withUpdatedActiveEndpoint(
        modelId: String,
        baseUrl: String,
        maxOutputTokens: Int = this.maxOutputTokens
    ): AiProviderConfig {
        val safeModel = modelId.trim().ifEmpty { providerType.defaultModelId }
        val safeUrl = baseUrl.trim().ifEmpty { providerType.defaultBaseUrl }
        val updated = ProviderEndpointSettings(safeModel, safeUrl, maxOutputTokens)
        return copy(
            modelId = safeModel,
            baseUrl = safeUrl,
            maxOutputTokens = maxOutputTokens,
            perProviderSettings = perProviderSettings + (providerType to updated)
        )
    }

    companion object {
        const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
        const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        const val DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/"
        const val DEFAULT_ANTHROPIC_MODEL = "claude-3-5-sonnet-latest"
        const val DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com/"
        const val DEFAULT_MAX_OUTPUT_TOKENS = 1024
        const val DEFAULT_MAX_CONTEXT_MESSAGES = 24
        const val DEFAULT_SYSTEM_PROMPT =
            "You are NOVA, a calm, concise AI phone operator assistant. " +
                "Follow exact formatting, length, sentence-count, language, and output-only instructions strictly (for example, return only the number when asked for a number). " +
                "Do not wrap answers in generic execution reports unless requested. " +
                "Only invoke registered tools when genuinely needed for device/file/app actions, and never claim you executed a phone action unless a tool returned verified execution evidence."

        val SUGGESTED_OPENAI_MODELS = listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4.1-mini",
            "gpt-4.1"
        )

        val SUGGESTED_GEMINI_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-pro",
            "gemini-2.0-flash"
        )

        val SUGGESTED_ANTHROPIC_MODELS = listOf(
            "claude-3-5-sonnet-latest",
            "claude-3-5-haiku-latest",
            "claude-3-7-sonnet-20250219"
        )

        fun defaultProviderSettings(): Map<AiProviderType, ProviderEndpointSettings> = mapOf(
            AiProviderType.OPENAI to ProviderEndpointSettings(
                modelId = DEFAULT_OPENAI_MODEL,
                baseUrl = DEFAULT_OPENAI_BASE_URL
            ),
            AiProviderType.GEMINI to ProviderEndpointSettings(
                modelId = DEFAULT_GEMINI_MODEL,
                baseUrl = DEFAULT_GEMINI_BASE_URL
            ),
            AiProviderType.ANTHROPIC to ProviderEndpointSettings(
                modelId = DEFAULT_ANTHROPIC_MODEL,
                baseUrl = DEFAULT_ANTHROPIC_BASE_URL
            )
        )

        fun suggestedModelsFor(type: AiProviderType): List<String> = when (type) {
            AiProviderType.OPENAI -> SUGGESTED_OPENAI_MODELS
            AiProviderType.GEMINI -> SUGGESTED_GEMINI_MODELS
            AiProviderType.ANTHROPIC -> SUGGESTED_ANTHROPIC_MODELS
            AiProviderType.FUTURE_LOCAL_LLM -> emptyList()
        }
    }
}

enum class ModelDiscoverySource(val label: String) {
    PROVIDER_API("API Discovered"),
    MANUAL_ENTRY("Manual Entry")
}

enum class ModelAvailabilityStatus(val label: String) {
    AVAILABLE("Available"),
    UNKNOWN("Unknown")
}

/**
 * Capability metadata for a model.
 * Unknown capabilities remain null instead of being invented.
 */
data class ModelInfo(
    val providerType: AiProviderType,
    val modelId: String,
    val displayName: String,
    val supportsTextGeneration: Boolean? = null,
    val supportsStreaming: Boolean? = null,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val inputModalities: List<String>? = null,
    val outputModalities: List<String>? = null,
    val discoverySource: ModelDiscoverySource = ModelDiscoverySource.PROVIDER_API,
    val availabilityStatus: ModelAvailabilityStatus = ModelAvailabilityStatus.AVAILABLE
)

data class ModelDiscoveryResult(
    val success: Boolean,
    val models: List<ModelInfo> = emptyList(),
    val error: AiChatError? = null,
    val message: String? = null
)

data class UsageMetadata(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val totalTokens: Int? = null,
    val isEstimated: Boolean = false
) {
    val hasAnyCount: Boolean
        get() = inputTokens != null || outputTokens != null || totalTokens != null

    fun resolvedTotal(): Int? = totalTokens ?: if (inputTokens != null && outputTokens != null) {
        inputTokens + outputTokens
    } else null
}

data class UsageRecord(
    val id: String,
    val providerType: AiProviderType,
    val modelId: String,
    val timestamp: Long,
    val inputTokens: Int?,
    val outputTokens: Int?,
    val totalTokens: Int?,
    val isEstimated: Boolean,
    val success: Boolean,
    val streamingMode: Boolean,
    val estimatedCostUsd: Double? = null
)

data class UsageSummary(
    val totalRequests: Int = 0,
    val successfulRequests: Int = 0,
    val failedRequests: Int = 0,
    val reportedInputTokens: Int = 0,
    val reportedOutputTokens: Int = 0,
    val reportedTotalTokens: Int = 0,
    val requestsWithReportedUsage: Int = 0
)

enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM
}

enum class MessageDeliveryState {
    SENDING,
    STREAMING,
    SENT,
    CANCELLED,
    ERROR
}

data class Conversation(
    val id: String,
    val title: String,
    val providerType: AiProviderType,
    val modelId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastMessagePreview: String = ""
)

data class ChatMessage(
    val id: String,
    val conversationId: String,
    val role: ChatRole,
    val content: String,
    val timestamp: Long,
    val deliveryState: MessageDeliveryState = MessageDeliveryState.SENT,
    val errorMessage: String? = null,
    val modelUsed: String? = null,
    val providerUsed: AiProviderType? = null
)

sealed interface AiStreamEvent {
    data class Delta(val textChunk: String) : AiStreamEvent
    data class ToolCallRequested(
        val calls: List<ToolCallProposal>,
        val modelId: String? = null,
        val partialText: String = "",
        val usage: UsageMetadata? = null
    ) : AiStreamEvent

    data class Completed(
        val fullText: String,
        val modelId: String?,
        val finishReason: String? = null,
        val usage: UsageMetadata? = null
    ) : AiStreamEvent

    data class Cancelled(val partialText: String) : AiStreamEvent

    data class Failed(
        val error: AiChatError,
        val partialText: String = "",
        val usage: UsageMetadata? = null
    ) : AiStreamEvent
}

sealed class AiChatError(
    val userMessage: String,
    val diagnosticCode: String,
    val isRetryable: Boolean
) {
    data class MissingCredentials(val providerName: String = "AI provider") : AiChatError(
        userMessage = "No API key is configured for $providerName. Add your key in AI Models to start chatting.",
        diagnosticCode = "MISSING_CREDENTIALS",
        isRetryable = false
    )

    data class InvalidCredentials(val providerName: String = "provider") : AiChatError(
        userMessage = "Authentication failed (HTTP 401). Verify your $providerName API key in AI Models.",
        diagnosticCode = "HTTP_401_INVALID_KEY",
        isRetryable = false
    )

    data class Unauthorized(val detail: String) : AiChatError(
        userMessage = "Unauthorized access: $detail",
        diagnosticCode = "UNAUTHORIZED",
        isRetryable = false
    )

    data class Forbidden(val detail: String = "Your API key may not have permission for this model or endpoint.") :
        AiChatError(
            userMessage = "Access denied (HTTP 403). $detail",
            diagnosticCode = "HTTP_403_FORBIDDEN",
            isRetryable = false
        )

    data class ModelNotFound(val modelId: String) : AiChatError(
        userMessage = "Model \"$modelId\" was not found or is unsupported (HTTP 404). Update the model ID in AI Models.",
        diagnosticCode = "HTTP_404_MODEL_NOT_FOUND",
        isRetryable = false
    )

    data class InvalidRequest(val detail: String) : AiChatError(
        userMessage = "Invalid request (HTTP 400): $detail",
        diagnosticCode = "HTTP_400_INVALID_REQUEST",
        isRetryable = false
    )

    data class RateLimited(val detail: String = "Please wait a moment and retry.") : AiChatError(
        userMessage = "Rate limit reached (HTTP 429). $detail",
        diagnosticCode = "HTTP_429_RATE_LIMITED",
        isRetryable = true
    )

    data class RequestTimeout(val detail: String = "The provider timed out waiting for the request.") : AiChatError(
        userMessage = "Request timed out (HTTP 408). $detail",
        diagnosticCode = "HTTP_408_REQUEST_TIMEOUT",
        isRetryable = true
    )

    data class BillingQuotaExceeded(val detail: String = "Check your provider billing or quota limits.") :
        AiChatError(
            userMessage = "Quota or billing limit exceeded. $detail",
            diagnosticCode = "BILLING_QUOTA_EXCEEDED",
            isRetryable = false
        )

    data class ServerError(val code: Int, val detail: String) : AiChatError(
        userMessage = "Provider server error (HTTP $code): $detail",
        diagnosticCode = "HTTP_${code}_SERVER_ERROR",
        isRetryable = true
    )

    data class NetworkUnavailable(val detail: String = "Check your internet connection and retry.") :
        AiChatError(
            userMessage = "Network unavailable. $detail",
            diagnosticCode = "NETWORK_UNAVAILABLE",
            isRetryable = true
        )

    data class DnsFailure(val host: String) : AiChatError(
        userMessage = "Could not resolve host \"$host\". Check your connection or base URL.",
        diagnosticCode = "DNS_FAILURE",
        isRetryable = true
    )

    data class Timeout(val detail: String = "The provider took too long to respond.") : AiChatError(
        userMessage = "Request timed out. $detail",
        diagnosticCode = "TIMEOUT",
        isRetryable = true
    )

    data class TlsFailure(val detail: String = "Secure TLS handshake failed.") : AiChatError(
        userMessage = "TLS security failure: $detail",
        diagnosticCode = "TLS_FAILURE",
        isRetryable = false
    )

    data class NetworkError(val detail: String) : AiChatError(
        userMessage = "Network error: $detail",
        diagnosticCode = "NETWORK_ERROR",
        isRetryable = true
    )

    data class MalformedResponse(val detail: String) : AiChatError(
        userMessage = "Malformed AI response: $detail",
        diagnosticCode = "MALFORMED_RESPONSE",
        isRetryable = true
    )

    data class StreamingInterrupted(val detail: String = "Connection closed before completion.") :
        AiChatError(
            userMessage = "Streaming interrupted: $detail",
            diagnosticCode = "STREAM_INTERRUPTED",
            isRetryable = true
        )

    data object EmptyStream : AiChatError(
        userMessage = "The provider returned an empty response.",
        diagnosticCode = "EMPTY_STREAM",
        isRetryable = true
    )

    data object Cancelled : AiChatError(
        userMessage = "Generation cancelled.",
        diagnosticCode = "CANCELLED",
        isRetryable = false
    )

    data class UnsupportedProvider(val providerName: String) : AiChatError(
        userMessage = "$providerName integration is planned for a future phase.",
        diagnosticCode = "UNSUPPORTED_PROVIDER",
        isRetryable = false
    )

    data class InsecureEndpoint(val url: String) : AiChatError(
        userMessage = "Insecure API endpoint blocked. Only HTTPS URLs are permitted.",
        diagnosticCode = "INSECURE_ENDPOINT",
        isRetryable = false
    )

    data class ProviderSpecificError(
        val providerName: String,
        val detail: String,
        val retryable: Boolean = false
    ) : AiChatError(
        userMessage = "$providerName error: $detail",
        diagnosticCode = "PROVIDER_ERROR",
        isRetryable = retryable
    )
}

data class ConnectionTestResult(
    val success: Boolean,
    val message: String,
    val latencyMs: Long? = null,
    val modelAvailable: Boolean? = null,
    val discoveredModelCount: Int? = null,
    val error: AiChatError? = null
)
