package com.example.ai

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class OpenAiMessageDto(
    @Json(name = "role") val role: String,
    @Json(name = "content") val content: String
)

@JsonClass(generateAdapter = true)
data class OpenAiStreamOptionsDto(
    @Json(name = "include_usage") val includeUsage: Boolean = true
)

@JsonClass(generateAdapter = true)
data class OpenAiChatRequestDto(
    @Json(name = "model") val model: String,
    @Json(name = "messages") val messages: List<OpenAiMessageDto>,
    @Json(name = "stream") val stream: Boolean = true,
    @Json(name = "max_tokens") val maxTokens: Int? = null,
    @Json(name = "max_completion_tokens") val maxCompletionTokens: Int? = null,
    @Json(name = "stream_options") val streamOptions: OpenAiStreamOptionsDto? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiUsageDto(
    @Json(name = "prompt_tokens") val promptTokens: Int? = null,
    @Json(name = "completion_tokens") val completionTokens: Int? = null,
    @Json(name = "total_tokens") val totalTokens: Int? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiChatResponseDto(
    @Json(name = "id") val id: String? = null,
    @Json(name = "model") val model: String? = null,
    @Json(name = "choices") val choices: List<OpenAiChoiceDto> = emptyList(),
    @Json(name = "usage") val usage: OpenAiUsageDto? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiChoiceDto(
    @Json(name = "index") val index: Int = 0,
    @Json(name = "message") val message: OpenAiMessageDto? = null,
    @Json(name = "delta") val delta: OpenAiDeltaDto? = null,
    @Json(name = "finish_reason") val finishReason: String? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiDeltaDto(
    @Json(name = "role") val role: String? = null,
    @Json(name = "content") val content: String? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiErrorEnvelopeDto(
    @Json(name = "error") val error: OpenAiErrorDetailDto? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiErrorDetailDto(
    @Json(name = "message") val message: String? = null,
    @Json(name = "type") val type: String? = null,
    @Json(name = "code") val code: String? = null
)

@JsonClass(generateAdapter = true)
data class OpenAiModelsResponseDto(
    @Json(name = "data") val data: List<OpenAiModelInfoDto> = emptyList()
)

@JsonClass(generateAdapter = true)
data class OpenAiModelInfoDto(
    @Json(name = "id") val id: String,
    @Json(name = "owned_by") val ownedBy: String? = null
)
