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

/**
 * Pure parser for Google Gemini REST API requests, responses, SSE chunks, model lists, and errors.
 */
class GeminiResponseParser(
    private val moshi: Moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
) {
    private val requestAdapter = moshi.adapter(GeminiGenerateRequestDto::class.java)
    private val responseAdapter = moshi.adapter(GeminiGenerateResponseDto::class.java)
    private val errorAdapter = moshi.adapter(GeminiErrorEnvelopeDto::class.java)
    private val modelsAdapter = moshi.adapter(GeminiModelsResponseDto::class.java)

    fun encodeRequest(request: GeminiGenerateRequestDto): String = requestAdapter.toJson(request)

    fun parseGenerateResponse(json: String): Result<ParsedChatResult> {
        return try {
            val parsed = responseAdapter.fromJson(json)
                ?: return Result.failure(IllegalStateException("Empty Gemini response body"))
            val apiError = parsed.error?.message
            if (!apiError.isNullOrBlank()) {
                return Result.failure(IllegalStateException(apiError))
            }
            val candidate = parsed.candidates.firstOrNull()
            val text = candidate?.content?.parts
                ?.mapNotNull { it.text }
                ?.joinToString("")
                .orEmpty()
            if (text.isEmpty()) {
                Result.failure(IllegalStateException("Gemini response contained no text candidate"))
            } else {
                Result.success(
                    ParsedChatResult(
                        content = text,
                        modelId = parsed.modelVersion,
                        finishReason = candidate?.finishReason,
                        usage = parsed.usageMetadata?.toDomain()
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parseSseLine(rawLine: String, apiKeyUsed: String? = null): Result<ParsedStreamChunk?> {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":") || !line.startsWith("data:")) {
            return Result.success(null)
        }
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return Result.success(null)
        if (payload == "[DONE]") return Result.success(ParsedStreamChunk(isDone = true))
        return try {
            val parsed = responseAdapter.fromJson(payload) ?: return Result.success(null)
            val apiErr = parsed.error?.message
            if (!apiErr.isNullOrBlank()) {
                val redacted = SecretRedactor.redact(apiErr, apiKeyUsed)
                return Result.failure(IllegalStateException(redacted))
            }
            val candidate = parsed.candidates.firstOrNull()
            val delta = candidate?.content?.parts
                ?.mapNotNull { it.text }
                ?.joinToString("")
                ?.takeIf { it.isNotEmpty() }
            Result.success(
                ParsedStreamChunk(
                    deltaText = delta,
                    modelId = parsed.modelVersion,
                    finishReason = candidate?.finishReason,
                    usage = parsed.usageMetadata?.toDomain(),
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
                ?: return Result.failure(IllegalStateException("Empty Gemini models response"))
            val models = parsed.models
                .filter { dto ->
                    val methods = dto.supportedGenerationMethods
                    methods.isNullOrEmpty() || methods.contains("generateContent")
                }
                .map { dto ->
                    val cleanId = dto.name.removePrefix("models/").trim()
                    val methods = dto.supportedGenerationMethods
                    ModelInfo(
                        providerType = AiProviderType.GEMINI,
                        modelId = cleanId,
                        displayName = dto.displayName?.takeIf { it.isNotBlank() } ?: cleanId,
                        supportsTextGeneration = methods?.contains("generateContent"),
                        supportsStreaming = if (methods?.contains("streamGenerateContent") == true) {
                            true
                        } else {
                            null
                        },
                        contextWindow = dto.inputTokenLimit,
                        maxOutputTokens = dto.outputTokenLimit,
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
            providerName = AiProviderType.GEMINI.displayName,
            code = code,
            rawMessage = rawMessage,
            modelId = modelId,
            apiKeyUsed = apiKeyUsed
        )
    }

    private fun GeminiUsageMetadataDto.toDomain(): UsageMetadata? {
        if (promptTokenCount == null && candidatesTokenCount == null && totalTokenCount == null) {
            return null
        }
        return UsageMetadata(
            inputTokens = promptTokenCount,
            outputTokens = candidatesTokenCount,
            totalTokens = totalTokenCount,
            isEstimated = false
        )
    }
}
