package com.example.ai

import com.example.domain.model.AiChatError
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.model.ToolCallProposal
import com.example.domain.model.ToolDefinition
import com.example.domain.model.UsageMetadata
import com.example.security.SecretRedactor
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ParsedChatOutput(
    val text: String,
    val modelId: String? = null,
    val finishReason: String? = null,
    val usage: UsageMetadata? = null,
    val toolCalls: List<ToolCallProposal> = emptyList(),
    val detectedFormat: String = "unknown"
)

sealed interface ParsedSseEvent {
    data class Delta(val text: String) : ParsedSseEvent
    data class Done(val finishReason: String? = null, val usage: UsageMetadata? = null) : ParsedSseEvent
    data class UsageOnly(val usage: UsageMetadata) : ParsedSseEvent
    data class ToolDelta(val calls: List<ToolCallProposal>) : ParsedSseEvent
    data class ErrorEvent(val message: String) : ParsedSseEvent
    data object Ignored : ParsedSseEvent
}

data class CustomChatRequestOptions(
    val modelId: String,
    val messages: List<ChatMessage>,
    val systemPrompt: String?,
    val streaming: Boolean,
    val maxOutputTokens: Int,
    val temperature: Double? = null,
    val tools: List<ToolDefinition> = emptyList(),
    val jsonMode: Boolean = false
)

/**
 * Modular protocol adapter contract so new API wire formats can be added cleanly
 * without modifying ViewModels, Chat, or Agent orchestrators.
 */
interface CustomProtocolAdapter {
    val protocol: CustomApiProtocol

    fun candidateDiscoveryUrls(provider: CustomProviderConfig, baseUrl: HttpUrl): List<HttpUrl>
    fun buildDiscoveryRequest(provider: CustomProviderConfig, url: HttpUrl, apiKey: String?): Result<Request>
    fun parseDiscoveryResponse(provider: CustomProviderConfig, body: String): Result<List<CustomModelEntry>>

    fun buildChatRequest(
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        apiKey: String?,
        options: CustomChatRequestOptions
    ): Result<Request>

    fun parseChatResponse(body: String, fallbackModelId: String): Result<ParsedChatOutput>
    fun parseSsePayload(data: String): ParsedSseEvent

    fun mapHttpError(
        provider: CustomProviderConfig,
        code: Int,
        body: String?,
        modelId: String,
        apiKey: String?
    ): AiChatError {
        val rawMessage = AiHttpSupport.extractFallbackErrorMessage(body)
        val secrets = CustomEndpointSecurityValidator.collectSecretsForRedaction(provider, apiKey)
        val sensitiveHeaders = CustomEndpointSecurityValidator.collectSensitiveHeaderNames(provider)
        val redacted = SecretRedactor.redactAll(
            input = rawMessage ?: "Unexpected HTTP $code response.",
            explicitSecrets = secrets,
            customHeaderNames = sensitiveHeaders
        )
        return when (code) {
            301, 302, 303, 307, 308 -> AiChatError.InvalidRequest(
                "Server attempted an HTTP $code redirect. Update the base URL directly; credentials are not forwarded across redirects."
            )
            else -> AiHttpSupport.mapHttpError(
                providerName = provider.displayName,
                code = code,
                rawMessage = redacted,
                modelId = modelId,
                apiKeyUsed = apiKey
            )
        }
    }
}

object CustomProtocolAdapterRegistry {
    private val adapters = linkedMapOf<CustomApiProtocol, CustomProtocolAdapter>(
        CustomApiProtocol.OPENAI_COMPATIBLE to OpenAiCompatibleAdapter(),
        CustomApiProtocol.GEMINI_COMPATIBLE to GeminiCompatibleAdapter(),
        CustomApiProtocol.ANTHROPIC_COMPATIBLE to AnthropicCompatibleAdapter(),
        CustomApiProtocol.CUSTOM_REST_ADAPTER to GenericRestAdapter()
    )

    fun register(adapter: CustomProtocolAdapter) {
        adapters[adapter.protocol] = adapter
    }

    fun get(protocol: CustomApiProtocol): CustomProtocolAdapter {
        return adapters[protocol] ?: adapters.getValue(CustomApiProtocol.OPENAI_COMPATIBLE)
    }

    fun supportedProtocols(): List<CustomApiProtocol> = adapters.keys.toList()
}

/**
 * OpenAI-compatible wire adapter supporting `/v1/models`, `/models` fallback,
 * `/v1/chat/completions`, SSE streaming, function/tool calling, and JSON mode.
 */
class OpenAiCompatibleAdapter : CustomProtocolAdapter {
    override val protocol: CustomApiProtocol = CustomApiProtocol.OPENAI_COMPATIBLE

    override fun candidateDiscoveryUrls(provider: CustomProviderConfig, baseUrl: HttpUrl): List<HttpUrl> {
        val override = provider.discoveryEndpointOverride.trim()
        if (override.isNotEmpty()) {
            return CustomEndpointSecurityValidator.resolveEndpointUrl(
                baseUrl, override, stripDuplicateSegments = listOf("v1")
            ).getOrNull()?.let { listOf(it) }.orEmpty()
        }
        val candidates = linkedSetOf<HttpUrl>()
        CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl, "v1/models", stripDuplicateSegments = listOf("v1")
        ).getOrNull()?.let { candidates.add(it) }
        CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl, "models", stripDuplicateSegments = emptyList()
        ).getOrNull()?.let { candidates.add(it) }
        return candidates.toList()
    }

    override fun buildDiscoveryRequest(provider: CustomProviderConfig, url: HttpUrl, apiKey: String?): Result<Request> {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
        val err = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (err != null) return Result.failure(IllegalArgumentException(err))
        return Result.success(builder.build())
    }

    override fun parseDiscoveryResponse(provider: CustomProviderConfig, body: String): Result<List<CustomModelEntry>> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalStateException("Model discovery returned an empty body."))
        }
        return runCatching {
            val now = System.currentTimeMillis()
            val array = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("data")
                        ?: obj.optJSONArray("models")
                        ?: obj.optJSONArray("items")
                        ?: throw IllegalStateException("Response JSON did not contain a 'data' or 'models' array.")
                }
                else -> throw IllegalStateException("Model discovery response was not JSON.")
            }
            val models = mutableListOf<CustomModelEntry>()
            val seen = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val item = array.opt(i) ?: continue
                val (id, name, contextWindow, maxOut) = when (item) {
                    is String -> DiscoveredMeta(item.trim(), item.trim(), null, null)
                    is JSONObject -> {
                        val rawId = item.optString("id").ifBlank { item.optString("name") }.trim()
                        val display = item.optString("display_name")
                            .ifBlank { item.optString("displayName") }
                            .ifBlank { item.optString("name") }
                            .ifBlank { rawId }
                        val ctx = item.optPositiveInt("context_length", "context_window", "max_context_length", "input_token_limit")
                        val out = item.optPositiveInt("max_output_tokens", "output_token_limit", "max_completion_tokens")
                        DiscoveredMeta(rawId, display, ctx, out)
                    }
                    else -> continue
                }
                if (id.isEmpty() || !seen.add(id)) continue
                models.add(
                    CustomModelEntry(
                        id = "${provider.id}::$id",
                        providerId = provider.id,
                        modelId = id,
                        displayName = name,
                        contextWindow = contextWindow,
                        maxOutputTokens = maxOut,
                        supportsTextGeneration = null,
                        supportsStreaming = null,
                        supportsToolCalling = null,
                        supportsJsonOutput = null,
                        supportsSystemPrompt = null,
                        compatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
                        discoverySource = ModelDiscoverySource.PROVIDER_API,
                        isUserAdded = false,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
            models.sortedBy { it.modelId.lowercase() }
        }
    }

    override fun buildChatRequest(
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        apiKey: String?,
        options: CustomChatRequestOptions
    ): Result<Request> {
        val override = if (options.streaming && provider.streamingEndpointOverride.isNotBlank()) {
            provider.streamingEndpointOverride
        } else {
            provider.chatEndpointOverride
        }
        val endpointPath = override.ifBlank { "v1/chat/completions" }
        val url = CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl = baseUrl,
            pathOrOverride = endpointPath,
            stripDuplicateSegments = listOf("v1")
        ).getOrElse { return Result.failure(it) }

        val json = JSONObject()
        json.put("model", options.modelId)
        json.put("stream", options.streaming)

        val messagesJson = JSONArray()
        if (!options.systemPrompt.isNullOrBlank()) {
            messagesJson.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", options.systemPrompt.trim())
            )
        }
        options.messages.forEach { msg ->
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "assistant"
                ChatRole.SYSTEM -> if (msg.content.startsWith("Tool result [")) "user" else "system"
            }
            if (msg.content.isNotBlank()) {
                messagesJson.put(
                    JSONObject()
                        .put("role", role)
                        .put("content", msg.content)
                )
            }
        }
        json.put("messages", messagesJson)

        val isReasoning = AiHttpSupport.isOpenAiReasoningModel(options.modelId)
        if (options.maxOutputTokens > 0) {
            if (isReasoning) {
                json.put("max_completion_tokens", options.maxOutputTokens)
            } else {
                json.put("max_tokens", options.maxOutputTokens)
            }
        }
        if (!isReasoning && options.temperature != null) {
            json.put("temperature", options.temperature)
        }
        if (options.jsonMode) {
            json.put("response_format", JSONObject().put("type", "json_object"))
        }
        if (options.tools.isNotEmpty()) {
            val toolsArr = JSONArray()
            options.tools.forEach { tool ->
                val params = JSONObject().put("type", "object").put("properties", JSONObject())
                val props = params.getJSONObject("properties")
                val required = JSONArray()
                tool.parameters.forEach { p ->
                    val propObj = JSONObject()
                        .put("type", p.type.jsonType.ifBlank { "string" })
                        .put("description", p.description)
                    if (p.enumValues.isNotEmpty()) {
                        propObj.put("enum", JSONArray(p.enumValues))
                    }
                    props.put(p.name, propObj)
                    if (p.required) required.put(p.name)
                }
                if (required.length() > 0) params.put("required", required)
                toolsArr.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tool.id)
                                .put("description", tool.description)
                                .put("parameters", params)
                        )
                )
            }
            json.put("tools", toolsArr)
            json.put("tool_choice", "auto")
        }

        val builder = Request.Builder()
            .url(url)
            .header("Accept", if (options.streaming) "text/event-stream" else "application/json")
            .post(json.toString().toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
        val authErr = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (authErr != null) return Result.failure(IllegalArgumentException(authErr))
        return Result.success(builder.build())
    }

    override fun parseChatResponse(body: String, fallbackModelId: String): Result<ParsedChatOutput> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalStateException("Empty response body."))
        return runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            if (errObj != null) {
                throw IllegalStateException(errObj.optString("message", "Provider returned an error object."))
            }
            val model = obj.optString("model").takeIf { it.isNotBlank() } ?: fallbackModelId
            val usageObj = obj.optJSONObject("usage")
            val usage = usageObj?.let {
                UsageMetadata(
                    inputTokens = it.optNullableInt("prompt_tokens"),
                    outputTokens = it.optNullableInt("completion_tokens"),
                    totalTokens = it.optNullableInt("total_tokens")
                )
            }

            val choices = obj.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val first = choices.getJSONObject(0)
                val finishReason = first.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }
                val message = first.optJSONObject("message")
                val text = when {
                    message != null -> extractOpenAiContent(message.opt("content"))
                    first.has("text") -> first.optString("text", "")
                    else -> ""
                }
                val toolCalls = mutableListOf<ToolCallProposal>()
                val rawCalls = message?.optJSONArray("tool_calls")
                if (rawCalls != null) {
                    for (i in 0 until rawCalls.length()) {
                        val callObj = rawCalls.optJSONObject(i) ?: continue
                        val fn = callObj.optJSONObject("function") ?: continue
                        val name = fn.optString("name").trim()
                        val argsStr = fn.optString("arguments").ifBlank { "{}" }
                        if (name.isNotEmpty()) {
                            toolCalls.add(
                                ToolCallProposal(
                                    callId = callObj.optString("id").ifBlank { UUID.randomUUID().toString() },
                                    toolId = name,
                                    arguments = parseArgsMap(argsStr)
                                )
                            )
                        }
                    }
                }
                return@runCatching ParsedChatOutput(
                    text = text,
                    modelId = model,
                    finishReason = finishReason,
                    usage = usage,
                    toolCalls = toolCalls,
                    detectedFormat = "openai_chat_completions"
                )
            }

            // Tolerant fallback for slightly deviated OpenAI-like gateways.
            val fallbackText = GenericRestAdapter.extractGenericText(obj)
            if (fallbackText != null) {
                return@runCatching ParsedChatOutput(
                    text = fallbackText,
                    modelId = model,
                    usage = usage,
                    detectedFormat = "generic_json_fallback"
                )
            }
            throw IllegalStateException("Unrecognized response format: missing 'choices' array or readable text field.")
        }
    }

    override fun parseSsePayload(data: String): ParsedSseEvent {
        val trimmed = data.trim()
        if (trimmed.isEmpty()) return ParsedSseEvent.Ignored
        if (trimmed == "[DONE]") return ParsedSseEvent.Done()
        return runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            if (errObj != null) {
                return ParsedSseEvent.ErrorEvent(errObj.optString("message", "Stream error."))
            }
            val usageObj = obj.optJSONObject("usage")
            val usage = usageObj?.let {
                UsageMetadata(
                    inputTokens = it.optNullableInt("prompt_tokens"),
                    outputTokens = it.optNullableInt("completion_tokens"),
                    totalTokens = it.optNullableInt("total_tokens")
                )
            }
            val choices = obj.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                return if (usage != null) ParsedSseEvent.UsageOnly(usage) else ParsedSseEvent.Ignored
            }
            val first = choices.getJSONObject(0)
            val delta = first.optJSONObject("delta")
            val content = when {
                delta != null -> extractOpenAiContent(delta.opt("content"))
                first.has("text") -> first.optString("text", "")
                else -> ""
            }
            val finish = first.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }
            if (content.isNotEmpty()) {
                ParsedSseEvent.Delta(content)
            } else if (finish != null) {
                ParsedSseEvent.Done(finishReason = finish, usage = usage)
            } else if (usage != null) {
                ParsedSseEvent.UsageOnly(usage)
            } else {
                ParsedSseEvent.Ignored
            }
        }.getOrDefault(ParsedSseEvent.Ignored)
    }

    private fun extractOpenAiContent(raw: Any?): String {
        return when (raw) {
            is String -> raw
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i) ?: continue
                    val txt = part.optString("text")
                    if (txt.isNotEmpty()) append(txt)
                }
            }
            else -> ""
        }
    }

    private data class DiscoveredMeta(
        val id: String,
        val displayName: String,
        val contextWindow: Int?,
        val maxOutputTokens: Int?
    )
}

/**
 * Gemini-compatible wire adapter supporting generateContent, streamGenerateContent SSE,
 * and v1beta/models discovery on custom proxies or gateways.
 */
class GeminiCompatibleAdapter(
    private val parser: GeminiResponseParser = GeminiResponseParser()
) : CustomProtocolAdapter {
    override val protocol: CustomApiProtocol = CustomApiProtocol.GEMINI_COMPATIBLE

    override fun candidateDiscoveryUrls(provider: CustomProviderConfig, baseUrl: HttpUrl): List<HttpUrl> {
        val override = provider.discoveryEndpointOverride.trim()
        val path = override.ifBlank { "v1beta/models" }
        return CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl, path, stripDuplicateSegments = listOf("v1beta")
        ).getOrNull()?.let { listOf(it) }.orEmpty()
    }

    override fun buildDiscoveryRequest(provider: CustomProviderConfig, url: HttpUrl, apiKey: String?): Result<Request> {
        val builder = Request.Builder().url(url).get().header("Accept", "application/json")
        val err = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (err != null) return Result.failure(IllegalArgumentException(err))
        return Result.success(builder.build())
    }

    override fun parseDiscoveryResponse(provider: CustomProviderConfig, body: String): Result<List<CustomModelEntry>> {
        val parsed = parser.parseModelsList(body)
        return parsed.map { list ->
            val now = System.currentTimeMillis()
            list.map { m ->
                CustomModelEntry(
                    id = "${provider.id}::${m.modelId}",
                    providerId = provider.id,
                    modelId = m.modelId,
                    displayName = m.displayName.ifBlank { m.modelId },
                    contextWindow = m.contextWindow,
                    maxOutputTokens = m.maxOutputTokens,
                    supportsTextGeneration = m.supportsTextGeneration,
                    supportsStreaming = m.supportsStreaming,
                    compatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
                    discoverySource = ModelDiscoverySource.PROVIDER_API,
                    isUserAdded = false,
                    createdAt = now,
                    updatedAt = now
                )
            }
        }
    }

    override fun buildChatRequest(
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        apiKey: String?,
        options: CustomChatRequestOptions
    ): Result<Request> {
        val override = if (options.streaming && provider.streamingEndpointOverride.isNotBlank()) {
            provider.streamingEndpointOverride
        } else {
            provider.chatEndpointOverride
        }
        val path = if (override.isNotBlank()) {
            override.replace("{model}", options.modelId)
        } else if (options.streaming) {
            "v1beta/models/${options.modelId}:streamGenerateContent?alt=sse"
        } else {
            "v1beta/models/${options.modelId}:generateContent"
        }
        val url = CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl = baseUrl,
            pathOrOverride = path,
            stripDuplicateSegments = listOf("v1beta")
        ).getOrElse { return Result.failure(it) }

        val payload = JSONObject()
        if (!options.systemPrompt.isNullOrBlank()) {
            payload.put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", options.systemPrompt.trim())))
            )
        }
        val contents = JSONArray()
        options.messages.filter { it.content.isNotBlank() }.forEach { msg ->
            val role = if (msg.role == ChatRole.ASSISTANT) "model" else "user"
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", msg.content)))
            )
        }
        payload.put("contents", contents)
        val genConfig = JSONObject()
        if (options.maxOutputTokens > 0) genConfig.put("maxOutputTokens", options.maxOutputTokens)
        if (options.temperature != null) genConfig.put("temperature", options.temperature)
        if (options.jsonMode) genConfig.put("responseMimeType", "application/json")
        if (genConfig.length() > 0) payload.put("generationConfig", genConfig)

        if (options.tools.isNotEmpty()) {
            val decls = JSONArray()
            options.tools.forEach { tool ->
                val d = JSONObject().put("name", tool.id).put("description", tool.description)
                if (tool.parameters.isNotEmpty()) {
                    val props = JSONObject()
                    val required = JSONArray()
                    tool.parameters.forEach { p ->
                        val pObj = JSONObject()
                            .put("type", p.type.jsonType.uppercase().ifBlank { "STRING" })
                            .put("description", p.description)
                        props.put(p.name, pObj)
                        if (p.required) required.put(p.name)
                    }
                    val params = JSONObject().put("type", "OBJECT").put("properties", props)
                    if (required.length() > 0) params.put("required", required)
                    d.put("parameters", params)
                }
                decls.put(d)
            }
            payload.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }

        val builder = Request.Builder()
            .url(url)
            .header("Accept", if (options.streaming) "text/event-stream" else "application/json")
            .post(payload.toString().toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
        val authErr = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (authErr != null) return Result.failure(IllegalArgumentException(authErr))
        return Result.success(builder.build())
    }

    override fun parseChatResponse(body: String, fallbackModelId: String): Result<ParsedChatOutput> {
        val toolCalls = parseGeminiToolCalls(body)
        val parsed = parser.parseGenerateResponse(body)
        return if (parsed.isSuccess) {
            val chunk = parsed.getOrThrow()
            Result.success(
                ParsedChatOutput(
                    text = chunk.content,
                    modelId = chunk.modelId ?: fallbackModelId,
                    finishReason = chunk.finishReason,
                    usage = chunk.usage,
                    toolCalls = toolCalls,
                    detectedFormat = "gemini_generate_content"
                )
            )
        } else if (toolCalls.isNotEmpty()) {
            Result.success(
                ParsedChatOutput(
                    text = "",
                    modelId = fallbackModelId,
                    toolCalls = toolCalls,
                    detectedFormat = "gemini_generate_content"
                )
            )
        } else {
            Result.failure(parsed.exceptionOrNull() ?: IllegalStateException("Unrecognized Gemini response."))
        }
    }

    override fun parseSsePayload(data: String): ParsedSseEvent {
        val chunk = parser.parseSseLine("data: $data").getOrNull() ?: return ParsedSseEvent.Ignored
        return when {
            !chunk.deltaText.isNullOrEmpty() -> ParsedSseEvent.Delta(chunk.deltaText)
            chunk.isDone || chunk.finishReason != null -> ParsedSseEvent.Done(chunk.finishReason, chunk.usage)
            chunk.usage != null -> ParsedSseEvent.UsageOnly(chunk.usage)
            else -> ParsedSseEvent.Ignored
        }
    }

    private fun parseGeminiToolCalls(body: String): List<ToolCallProposal> {
        return runCatching {
            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates") ?: return@runCatching emptyList()
            val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until parts.length()) {
                    val fc = parts.optJSONObject(i)?.optJSONObject("functionCall") ?: continue
                    val name = fc.optString("name").trim()
                    if (name.isNotEmpty()) {
                        val argsObj = fc.optJSONObject("args")?.toString().orEmpty()
                        add(
                            ToolCallProposal(
                                callId = UUID.randomUUID().toString(),
                                toolId = name,
                                arguments = parseArgsMap(argsObj)
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Anthropic-compatible wire adapter supporting `/v1/models` and `/v1/messages`.
 */
class AnthropicCompatibleAdapter(
    private val parser: AnthropicResponseParser = AnthropicResponseParser()
) : CustomProtocolAdapter {
    override val protocol: CustomApiProtocol = CustomApiProtocol.ANTHROPIC_COMPATIBLE

    override fun candidateDiscoveryUrls(provider: CustomProviderConfig, baseUrl: HttpUrl): List<HttpUrl> {
        val override = provider.discoveryEndpointOverride.trim()
        val path = override.ifBlank { "v1/models" }
        return CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl, path, stripDuplicateSegments = listOf("v1")
        ).getOrNull()?.let { listOf(it) }.orEmpty()
    }

    override fun buildDiscoveryRequest(provider: CustomProviderConfig, url: HttpUrl, apiKey: String?): Result<Request> {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("anthropic-version", "2023-06-01")
        val err = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (err != null) return Result.failure(IllegalArgumentException(err))
        return Result.success(builder.build())
    }

    override fun parseDiscoveryResponse(provider: CustomProviderConfig, body: String): Result<List<CustomModelEntry>> {
        val parsed = parser.parseModelsList(body)
        return parsed.map { list ->
            val now = System.currentTimeMillis()
            list.map { m ->
                CustomModelEntry(
                    id = "${provider.id}::${m.modelId}",
                    providerId = provider.id,
                    modelId = m.modelId,
                    displayName = m.displayName.ifBlank { m.modelId },
                    contextWindow = m.contextWindow,
                    maxOutputTokens = m.maxOutputTokens,
                    compatibilityStatus = ModelCompatibilityStatus.UNKNOWN,
                    discoverySource = ModelDiscoverySource.PROVIDER_API,
                    isUserAdded = false,
                    createdAt = now,
                    updatedAt = now
                )
            }
        }
    }

    override fun buildChatRequest(
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        apiKey: String?,
        options: CustomChatRequestOptions
    ): Result<Request> {
        val override = if (options.streaming && provider.streamingEndpointOverride.isNotBlank()) {
            provider.streamingEndpointOverride
        } else {
            provider.chatEndpointOverride
        }
        val path = override.ifBlank { "v1/messages" }
        val url = CustomEndpointSecurityValidator.resolveEndpointUrl(
            baseUrl, path, stripDuplicateSegments = listOf("v1")
        ).getOrElse { return Result.failure(it) }

        val json = JSONObject()
        json.put("model", options.modelId)
        json.put("max_tokens", options.maxOutputTokens.coerceAtLeast(1))
        json.put("stream", options.streaming)
        if (!options.systemPrompt.isNullOrBlank()) {
            json.put("system", options.systemPrompt.trim())
        }
        if (options.temperature != null) {
            json.put("temperature", options.temperature)
        }
        val msgs = JSONArray()
        options.messages.filter { it.content.isNotBlank() }.forEach { msg ->
            val role = if (msg.role == ChatRole.ASSISTANT) "assistant" else "user"
            msgs.put(JSONObject().put("role", role).put("content", msg.content))
        }
        json.put("messages", msgs)

        if (options.tools.isNotEmpty()) {
            val arr = JSONArray()
            options.tools.forEach { tool ->
                val props = JSONObject()
                val req = JSONArray()
                tool.parameters.forEach { p ->
                    props.put(
                        p.name,
                        JSONObject().put("type", p.type.jsonType.ifBlank { "string" }).put("description", p.description)
                    )
                    if (p.required) req.put(p.name)
                }
                val schema = JSONObject().put("type", "object").put("properties", props)
                if (req.length() > 0) schema.put("required", req)
                arr.put(
                    JSONObject()
                        .put("name", tool.id)
                        .put("description", tool.description)
                        .put("input_schema", schema)
                )
            }
            json.put("tools", arr)
        }

        val builder = Request.Builder()
            .url(url)
            .header("Accept", if (options.streaming) "text/event-stream" else "application/json")
            .header("anthropic-version", "2023-06-01")
            .post(json.toString().toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
        val authErr = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (authErr != null) return Result.failure(IllegalArgumentException(authErr))
        return Result.success(builder.build())
    }

    override fun parseChatResponse(body: String, fallbackModelId: String): Result<ParsedChatOutput> {
        val toolCalls = parseAnthropicToolCalls(body)
        val parsed = parser.parseMessagesResponse(body)
        return if (parsed.isSuccess) {
            val res = parsed.getOrThrow()
            Result.success(
                ParsedChatOutput(
                    text = res.content,
                    modelId = res.modelId ?: fallbackModelId,
                    finishReason = res.finishReason,
                    usage = res.usage,
                    toolCalls = toolCalls,
                    detectedFormat = "anthropic_messages"
                )
            )
        } else if (toolCalls.isNotEmpty()) {
            Result.success(
                ParsedChatOutput(
                    text = "",
                    modelId = fallbackModelId,
                    toolCalls = toolCalls,
                    detectedFormat = "anthropic_messages"
                )
            )
        } else {
            Result.failure(parsed.exceptionOrNull() ?: IllegalStateException("Unrecognized Anthropic response."))
        }
    }

    override fun parseSsePayload(data: String): ParsedSseEvent {
        val evt = parser.parseSseData(null, data).getOrNull() ?: return ParsedSseEvent.Ignored
        return when {
            evt.error != null -> ParsedSseEvent.ErrorEvent(evt.error.userMessage)
            !evt.deltaText.isNullOrEmpty() -> ParsedSseEvent.Delta(evt.deltaText)
            evt.isMessageStop || evt.stopReason != null -> {
                val usage = if (evt.inputTokens != null || evt.outputTokens != null) {
                    UsageMetadata(inputTokens = evt.inputTokens, outputTokens = evt.outputTokens)
                } else null
                ParsedSseEvent.Done(evt.stopReason, usage)
            }
            evt.inputTokens != null || evt.outputTokens != null -> ParsedSseEvent.UsageOnly(
                UsageMetadata(inputTokens = evt.inputTokens, outputTokens = evt.outputTokens)
            )
            else -> ParsedSseEvent.Ignored
        }
    }

    private fun parseAnthropicToolCalls(body: String): List<ToolCallProposal> {
        return runCatching {
            val root = JSONObject(body)
            val content = root.optJSONArray("content") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until content.length()) {
                    val block = content.optJSONObject(i) ?: continue
                    if (block.optString("type") == "tool_use") {
                        val name = block.optString("name").trim()
                        if (name.isNotEmpty()) {
                            val input = block.optJSONObject("input")?.toString().orEmpty()
                            add(
                                ToolCallProposal(
                                    callId = block.optString("id").ifBlank { UUID.randomUUID().toString() },
                                    toolId = name,
                                    arguments = parseArgsMap(input)
                                )
                            )
                        }
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Generic JSON REST adapter for simple custom endpoints (non-streaming text generation).
 */
class GenericRestAdapter : CustomProtocolAdapter {
    override val protocol: CustomApiProtocol = CustomApiProtocol.CUSTOM_REST_ADAPTER

    override fun candidateDiscoveryUrls(provider: CustomProviderConfig, baseUrl: HttpUrl): List<HttpUrl> {
        val override = provider.discoveryEndpointOverride.trim()
        if (override.isEmpty()) return emptyList()
        return CustomEndpointSecurityValidator.resolveEndpointUrl(baseUrl, override)
            .getOrNull()?.let { listOf(it) }.orEmpty()
    }

    override fun buildDiscoveryRequest(provider: CustomProviderConfig, url: HttpUrl, apiKey: String?): Result<Request> {
        val builder = Request.Builder().url(url).get().header("Accept", "application/json")
        val err = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (err != null) return Result.failure(IllegalArgumentException(err))
        return Result.success(builder.build())
    }

    override fun parseDiscoveryResponse(provider: CustomProviderConfig, body: String): Result<List<CustomModelEntry>> {
        return OpenAiCompatibleAdapter().parseDiscoveryResponse(provider, body)
    }

    override fun buildChatRequest(
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        apiKey: String?,
        options: CustomChatRequestOptions
    ): Result<Request> {
        val path = provider.chatEndpointOverride.ifBlank { "chat" }
        val url = CustomEndpointSecurityValidator.resolveEndpointUrl(baseUrl, path)
            .getOrElse { return Result.failure(it) }

        val lastPrompt = options.messages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val json = JSONObject()
        json.put("model", options.modelId)
        json.put("prompt", lastPrompt)
        if (!options.systemPrompt.isNullOrBlank()) json.put("system", options.systemPrompt.trim())
        if (options.maxOutputTokens > 0) json.put("max_tokens", options.maxOutputTokens)
        if (options.temperature != null) json.put("temperature", options.temperature)
        val arr = JSONArray()
        options.messages.forEach { m ->
            arr.put(JSONObject().put("role", m.role.name.lowercase()).put("content", m.content))
        }
        json.put("messages", arr)

        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(json.toString().toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
        val authErr = CustomEndpointSecurityValidator.applyAuthAndHeaders(builder, provider, apiKey)
        if (authErr != null) return Result.failure(IllegalArgumentException(authErr))
        return Result.success(builder.build())
    }

    override fun parseChatResponse(body: String, fallbackModelId: String): Result<ParsedChatOutput> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalStateException("Empty response body."))
        return runCatching {
            if (!trimmed.startsWith("{")) {
                return@runCatching ParsedChatOutput(
                    text = trimmed,
                    modelId = fallbackModelId,
                    detectedFormat = "plain_text"
                )
            }
            val obj = JSONObject(trimmed)
            val text = extractGenericText(obj)
                ?: throw IllegalStateException("Could not find a text field in the JSON response.")
            ParsedChatOutput(
                text = text,
                modelId = obj.optString("model").takeIf { it.isNotBlank() } ?: fallbackModelId,
                detectedFormat = "generic_json"
            )
        }
    }

    override fun parseSsePayload(data: String): ParsedSseEvent = ParsedSseEvent.Ignored

    companion object {
        fun extractGenericText(obj: JSONObject): String? {
            listOf("output_text", "text", "response", "output", "completion", "answer", "reply", "result")
                .forEach { key ->
                    val v = obj.opt(key)
                    if (v is String && v.isNotBlank()) return v
                }
            val msgObj = obj.optJSONObject("message")
            if (msgObj != null) {
                val c = msgObj.optString("content")
                if (c.isNotBlank()) return c
            }
            val content = obj.opt("content")
            if (content is String && content.isNotBlank()) return content
            if (content is JSONArray && content.length() > 0) {
                val first = content.optJSONObject(0)
                val t = first?.optString("text")
                if (!t.isNullOrBlank()) return t
            }
            val choices = obj.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val first = choices.optJSONObject(0)
                val txt = first?.optJSONObject("message")?.optString("content")
                    ?.takeIf { it.isNotBlank() }
                    ?: first?.optString("text")?.takeIf { it.isNotBlank() }
                if (txt != null) return txt
            }
            val candidates = obj.optJSONArray("candidates")
            if (candidates != null && candidates.length() > 0) {
                val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                val txt = parts?.optJSONObject(0)?.optString("text")
                if (!txt.isNullOrBlank()) return txt
            }
            return null
        }
    }
}

private fun JSONObject.optNullableInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = optInt(key, -1)
    return if (value >= 0) value else null
}

private fun JSONObject.optPositiveInt(vararg keys: String): Int? {
    for (key in keys) {
        if (has(key) && !isNull(key)) {
            val v = optInt(key, -1)
            if (v > 0) return v
        }
    }
    return null
}

private fun parseArgsMap(rawJson: String): Map<String, String> {
    if (rawJson.isBlank()) return emptyMap()
    return runCatching {
        val obj = JSONObject(rawJson)
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                put(k, obj.opt(k)?.toString().orEmpty())
            }
        }
    }.getOrDefault(emptyMap())
}
