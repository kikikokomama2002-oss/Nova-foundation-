package com.example.ai

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class AnthropicMessageDto(
    @Json(name = "role") val role: String,
    @Json(name = "content") val content: String
)

@JsonClass(generateAdapter = true)
data class AnthropicMessagesRequestDto(
    @Json(name = "model") val model: String,
    @Json(name = "max_tokens") val maxTokens: Int,
    @Json(name = "messages") val messages: List<AnthropicMessageDto>,
    @Json(name = "system") val system: String? = null,
    @Json(name = "stream") val stream: Boolean = true
)

@JsonClass(generateAdapter = true)
data class AnthropicContentBlockDto(
    @Json(name = "type") val type: String,
    @Json(name = "text") val text: String? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicUsageDto(
    @Json(name = "input_tokens") val inputTokens: Int? = null,
    @Json(name = "output_tokens") val outputTokens: Int? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicMessagesResponseDto(
    @Json(name = "id") val id: String? = null,
    @Json(name = "type") val type: String? = null,
    @Json(name = "model") val model: String? = null,
    @Json(name = "content") val content: List<AnthropicContentBlockDto> = emptyList(),
    @Json(name = "stop_reason") val stopReason: String? = null,
    @Json(name = "usage") val usage: AnthropicUsageDto? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicStreamDeltaDto(
    @Json(name = "type") val type: String? = null,
    @Json(name = "text") val text: String? = null,
    @Json(name = "stop_reason") val stopReason: String? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicStreamEventDto(
    @Json(name = "type") val type: String? = null,
    @Json(name = "message") val message: AnthropicMessagesResponseDto? = null,
    @Json(name = "delta") val delta: AnthropicStreamDeltaDto? = null,
    @Json(name = "usage") val usage: AnthropicUsageDto? = null,
    @Json(name = "error") val error: AnthropicErrorDetailDto? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicErrorEnvelopeDto(
    @Json(name = "type") val type: String? = null,
    @Json(name = "error") val error: AnthropicErrorDetailDto? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicErrorDetailDto(
    @Json(name = "type") val type: String? = null,
    @Json(name = "message") val message: String? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicModelsResponseDto(
    @Json(name = "data") val data: List<AnthropicModelInfoDto> = emptyList(),
    @Json(name = "has_more") val hasMore: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class AnthropicModelInfoDto(
    @Json(name = "id") val id: String,
    @Json(name = "display_name") val displayName: String? = null
)
