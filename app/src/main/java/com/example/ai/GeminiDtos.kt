package com.example.ai

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class GeminiPartDto(
    @Json(name = "text") val text: String? = null
)

@JsonClass(generateAdapter = true)
data class GeminiContentDto(
    @Json(name = "role") val role: String? = null,
    @Json(name = "parts") val parts: List<GeminiPartDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class GeminiGenerationConfigDto(
    @Json(name = "maxOutputTokens") val maxOutputTokens: Int? = null
)

@JsonClass(generateAdapter = true)
data class GeminiGenerateRequestDto(
    @Json(name = "contents") val contents: List<GeminiContentDto>,
    @Json(name = "system_instruction") val systemInstruction: GeminiContentDto? = null,
    @Json(name = "generationConfig") val generationConfig: GeminiGenerationConfigDto? = null
)

@JsonClass(generateAdapter = true)
data class GeminiCandidateDto(
    @Json(name = "content") val content: GeminiContentDto? = null,
    @Json(name = "finishReason") val finishReason: String? = null,
    @Json(name = "index") val index: Int = 0
)

@JsonClass(generateAdapter = true)
data class GeminiUsageMetadataDto(
    @Json(name = "promptTokenCount") val promptTokenCount: Int? = null,
    @Json(name = "candidatesTokenCount") val candidatesTokenCount: Int? = null,
    @Json(name = "totalTokenCount") val totalTokenCount: Int? = null
)

@JsonClass(generateAdapter = true)
data class GeminiGenerateResponseDto(
    @Json(name = "candidates") val candidates: List<GeminiCandidateDto> = emptyList(),
    @Json(name = "usageMetadata") val usageMetadata: GeminiUsageMetadataDto? = null,
    @Json(name = "modelVersion") val modelVersion: String? = null,
    @Json(name = "error") val error: GeminiErrorDetailDto? = null
)

@JsonClass(generateAdapter = true)
data class GeminiErrorEnvelopeDto(
    @Json(name = "error") val error: GeminiErrorDetailDto? = null
)

@JsonClass(generateAdapter = true)
data class GeminiErrorDetailDto(
    @Json(name = "code") val code: Int? = null,
    @Json(name = "message") val message: String? = null,
    @Json(name = "status") val status: String? = null
)

@JsonClass(generateAdapter = true)
data class GeminiModelsResponseDto(
    @Json(name = "models") val models: List<GeminiModelInfoDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class GeminiModelInfoDto(
    @Json(name = "name") val name: String,
    @Json(name = "displayName") val displayName: String? = null,
    @Json(name = "inputTokenLimit") val inputTokenLimit: Int? = null,
    @Json(name = "outputTokenLimit") val outputTokenLimit: Int? = null,
    @Json(name = "supportedGenerationMethods") val supportedGenerationMethods: List<String>? = null
)
