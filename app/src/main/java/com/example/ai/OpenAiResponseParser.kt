package com.example.ai

import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderType
import com.example.domain.model.ModelAvailabilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.model.ModelInfo
import com.example.domain.model.UsageMetadata
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

data class ParsedChatResult(
    val content: String,
    val modelId: String?,
    val finishReason: String? = null,
    val usage: UsageMetadata? = null
)

data class ParsedStreamChunk(
    val deltaText: String? = null,
    val modelId: String? = null,
    val finishReason: String? = null,
    val usage: UsageMetadata? = null,
    val isDone: Boolean = false
)

/**
 * Pure parser for OpenAI JSON payloads, SSE chunks, model discovery, and error envelopes.
 */
class OpenAiResponseParser(
    private val moshi: Moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
) {
    private val requestAdapter = moshi.adapter(OpenAiChatRequestDto::class.java)
    private val responseAdapter = moshi.adapter(OpenAiChatResponseDto::class.java)
    private val errorAdapter = moshi.adapter(OpenAiErrorEnvelopeDto::class.java)
    private val modelsAdapter = moshi.adapter(OpenAiModelsResponseDto::class.java)

    fun encodeRequest(request: OpenAiChatRequestDto): String = requestAdapter.toJson(request)

    fun parseChatResponse(json: String): Result<ParsedChatResult> {
        return try {
            val parsed = responseAdapter.fromJson(json)
                ?: return Result.failure(IllegalStateException("Empty response body"))
            val choice = parsed.choices.firstOrNull()
            val content = choice?.message?.content
            if (content.isNullOrEmpty()) {
                Result.failure(IllegalStateException("Response contained no assistant message"))
            } else {
                Result.success(
                    ParsedChatResult(
                        content = content,
                        modelId = parsed.model,
                        finishReason = choice.finishReason,
                        usage = parsed.usage?.toDomain()
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseSseLine(rawLine: String): Result<ParsedStreamChunk?> {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":") || !line.startsWith("data:")) {
            return Result.success(null)
        }
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") {
            return Result.success(ParsedStreamChunk(isDone = true))
        }
        return try {
            val parsed = responseAdapter.fromJson(payload) ?: return Result.success(null)
            val choice = parsed.choices.firstOrNull()
            Result.success(
                ParsedStreamChunk(
                    deltaText = choice?.delta?.content,
                    modelId = parsed.model,
                    finishReason = choice?.finishReason,
                    usage = parsed.usage?.toDomain(),
                    isDone = false
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseModelsList(json: String): Result<List<ModelInfo>> {
        return try {
            val parsed = modelsAdapter.fromJson(json)
                ?: return Result.failure(IllegalStateException("Empty models response"))
            val models = parsed.data
                .map { dto ->
                    val nonChat = AiHttpSupport.isOpenAiNonChatModel(dto.id)
                    ModelInfo(
                        providerType = AiProviderType.OPENAI,
                        modelId = dto.id,
                        displayName = dto.id,
                        // OpenAI /v1/models does not return capabilities or context windows.
                        supportsTextGeneration = if (nonChat) false else null,
                        supportsStreaming = null,
                        contextWindow = null,
                        maxOutputTokens = null,
                        inputModalities = null,
                        outputModalities = null,
                        discoverySource = ModelDiscoverySource.PROVIDER_API,
                        availabilityStatus = if (nonChat) {
                            ModelAvailabilityStatus.UNKNOWN
                        } else {
                            ModelAvailabilityStatus.AVAILABLE
                        }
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
            providerName = AiProviderType.OPENAI.displayName,
            code = code,
            rawMessage = rawMessage,
            modelId = modelId,
            apiKeyUsed = apiKeyUsed
        )
    }

    private fun OpenAiUsageDto.toDomain(): UsageMetadata? {
        if (promptTokens == null && completionTokens == null && totalTokens == null) return null
        return UsageMetadata(
            inputTokens = promptTokens,
            outputTokens = completionTokens,
            totalTokens = totalTokens,
            isEstimated = false
        )
    }
}
