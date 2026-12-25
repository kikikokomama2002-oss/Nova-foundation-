package com.example.ai

import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderType
import com.example.domain.model.ModelAvailabilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.model.ModelInfo
import com.example.domain.model.UsageMetadata
import com.example.security.SecretRedactor
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

data class AnthropicParsedSseEvent(
    val eventType: String,
    val deltaText: String? = null,
    val modelId: String? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val stopReason: String? = null,
    val isMessageStop: Boolean = false,
    val error: AiChatError? = null
)

/**
 * Pure parser for Anthropic Messages API requests, responses, SSE event streams, model discovery, and errors.
 */
class AnthropicResponseParser(
    private val moshi: Moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
) {
    private val requestAdapter = moshi.adapter(AnthropicMessagesRequestDto::class.java)
    private val responseAdapter = moshi.adapter(AnthropicMessagesResponseDto::class.java)
    private val streamEventAdapter = moshi.adapter(AnthropicStreamEventDto::class.java)
    private val errorAdapter = moshi.adapter(AnthropicErrorEnvelopeDto::class.java)
    private val modelsAdapter = moshi.adapter(AnthropicModelsResponseDto::class.java)

    fun encodeRequest(request: AnthropicMessagesRequestDto): String = requestAdapter.toJson(request)

    fun parseMessagesResponse(json: String): Result<ParsedChatResult> {
        return try {
            val parsed = responseAdapter.fromJson(json)
                ?: return Result.failure(IllegalStateException("Empty Anthropic response body"))
            val text = parsed.content
                .filter { it.type == "text" && !it.text.isNullOrEmpty() }
                .joinToString("") { it.text.orEmpty() }
            if (text.isEmpty()) {
                Result.failure(IllegalStateException("Anthropic response contained no text content block"))
            } else {
                val input = parsed.usage?.inputTokens
                val output = parsed.usage?.outputTokens
                val total = if (input != null && output != null) input + output else null
                Result.success(
                    ParsedChatResult(
                        content = text,
                        modelId = parsed.model,
                        finishReason = parsed.stopReason,
                        usage = if (input != null || output != null) {
                            UsageMetadata(
                                inputTokens = input,
                                outputTokens = output,
                                totalTokens = total,
                                isEstimated = false
                            )
                        } else null
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseSseData(
        eventName: String?,
        rawJson: String,
        apiKeyUsed: String? = null
    ): Result<AnthropicParsedSseEvent?> {
        val payload = rawJson.trim()
        if (payload.isEmpty()) return Result.success(null)
        return try {
            val parsed = streamEventAdapter.fromJson(payload) ?: return Result.success(null)
            val resolvedType = parsed.type ?: eventName.orEmpty()
            when (resolvedType) {
                "message_start" -> Result.success(
                    AnthropicParsedSseEvent(
                        eventType = resolvedType,
                        modelId = parsed.message?.model,
                        inputTokens = parsed.message?.usage?.inputTokens,
                        outputTokens = parsed.message?.usage?.outputTokens
                    )
                )

                "content_block_delta" -> {
                    val text = if (parsed.delta?.type == "text_delta") {
                        parsed.delta.text
                    } else null
                    Result.success(
                        AnthropicParsedSseEvent(
                            eventType = resolvedType,
                            deltaText = text
                        )
                    )
                }

                "message_delta" -> Result.success(
                    AnthropicParsedSseEvent(
                        eventType = resolvedType,
                        stopReason = parsed.delta?.stopReason,
                        outputTokens = parsed.usage?.outputTokens
                    )
                )

                "message_stop" -> Result.success(
                    AnthropicParsedSseEvent(
                        eventType = resolvedType,
                        isMessageStop = true
                    )
                )

                "error" -> {
                    val detail = SecretRedactor.redact(
                        parsed.error?.message ?: "Stream error from Anthropic.",
                        explicitSecret = apiKeyUsed
                    )
                    val retryable = parsed.error?.type == "overloaded_error" ||
                        parsed.error?.type == "rate_limit_error"
                    val mapped = if (AiHttpSupport.isBillingOrQuotaMessage(detail)) {
                        AiChatError.BillingQuotaExceeded(detail)
                    } else if (parsed.error?.type == "rate_limit_error") {
                        AiChatError.RateLimited(detail)
                    } else {
                        AiChatError.ProviderSpecificError(
                            providerName = AiProviderType.ANTHROPIC.displayName,
                            detail = detail,
                            retryable = retryable
                        )
                    }
                    Result.success(AnthropicParsedSseEvent(eventType = resolvedType, error = mapped))
                }

                // Safely ignore ping, content_block_start, content_block_stop, etc.
                else -> Result.success(AnthropicParsedSseEvent(eventType = resolvedType))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseModelsList(json: String): Result<List<ModelInfo>> {
        return try {
            val parsed = modelsAdapter.fromJson(json)
                ?: return Result.failure(IllegalStateException("Empty Anthropic models response"))
            val models = parsed.data
                .map { dto ->
                    ModelInfo(
                        providerType = AiProviderType.ANTHROPIC,
                        modelId = dto.id,
                        displayName = dto.displayName?.takeIf { it.isNotBlank() } ?: dto.id,
                        // Anthropic /v1/models does not include token limits in this baseline schema.
                        supportsTextGeneration = null,
                        supportsStreaming = null,
                        contextWindow = null,
                        maxOutputTokens = null,
                        inputModalities = null,
                        outputModalities = null,
                        discoverySource = ModelDiscoverySource.PROVIDER_API,
                        availabilityStatus = ModelAvailabilityStatus.AVAILABLE
                    )
                }
                .sortedBy { it.modelId }
            Result.success(models)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun mapHttpError(
        code: Int,
        body: String?,
        modelId: String,
        apiKeyUsed: String?
    ): AiChatError {
        val rawMessage = body?.let {
            runCatching { errorAdapter.fromJson(it)?.error?.message }.getOrNull()
                ?.takeIf { msg -> msg.isNotBlank() }
                ?: AiHttpSupport.extractFallbackErrorMessage(it)
        }
        return AiHttpSupport.mapHttpError(
            providerName = AiProviderType.ANTHROPIC.displayName,
            code = code,
            rawMessage = rawMessage,
            modelId = modelId,
            apiKeyUsed = apiKeyUsed
        )
    }
}
