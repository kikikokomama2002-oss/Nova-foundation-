package com.example.ai

import com.example.domain.ai.AiProvider
import com.example.domain.ai.ContextWindowTrimmer
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.UsageMetadata
import com.example.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Official Anthropic Claude Messages API provider.
 * - Uses `x-api-key` and `anthropic-version: 2023-06-01` headers.
 * - Supports model discovery (`GET /v1/models`), non-streaming & native Anthropic SSE event streaming.
 */
class AnthropicProvider(
    private val client: OkHttpClient = AiHttpSupport.defaultClient(),
    private val parser: AnthropicResponseParser = AnthropicResponseParser(),
    private val apiVersion: String = ANTHROPIC_API_VERSION,
    private val retryDelayMs: Long = 350L
) : AiProvider {

    override val providerType: AiProviderType = AiProviderType.ANTHROPIC

    override suspend fun discoverModels(
        config: AiProviderConfig,
        apiKey: String?
    ): ModelDiscoveryResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            val err = AiChatError.MissingCredentials(providerType.displayName)
            return@withContext ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
        }
        val baseUrl = normalizeHttpsBaseUrl(config.baseUrl)
            ?: return@withContext ModelDiscoveryResult(
                success = false,
                error = AiChatError.InsecureEndpoint(config.baseUrl),
                message = AiChatError.InsecureEndpoint(config.baseUrl).userMessage
            )

        val request = Request.Builder()
            .url("${baseUrl}v1/models")
            .addHeader("x-api-key", cleanKey)
            .addHeader("anthropic-version", apiVersion)
            .get()
            .build()

        try {
            AiHttpSupport.executeWithBoundedRetry(client, request, initialDelayMs = retryDelayMs).use { response ->
                if (!response.isSuccessful) {
                    val err = parser.mapHttpError(
                        code = response.code,
                        body = response.body?.string(),
                        modelId = config.modelId,
                        apiKeyUsed = cleanKey
                    )
                    return@withContext ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
                }
                val body = response.body?.string().orEmpty()
                parser.parseModelsList(body).fold(
                    onSuccess = { models ->
                        ModelDiscoveryResult(
                            success = true,
                            models = models,
                            message = "Discovered ${models.size} Anthropic models."
                        )
                    },
                    onFailure = { error ->
                        val safe = SecretRedactor.redact(error.message ?: "Malformed models response.", cleanKey)
                        val err = AiChatError.MalformedResponse(safe)
                        ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val err = AiHttpSupport.mapThrowable(t, "api.anthropic.com", cleanKey)
            ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
        }
    }

    override suspend fun completeChat(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): AiStreamEvent = withContext(Dispatchers.IO) {
        var lastEvent: AiStreamEvent = AiStreamEvent.Failed(AiChatError.EmptyStream)
        streamChatCompletion(config.copy(streamingEnabled = false), apiKey, messages).collect { event ->
            lastEvent = event
        }
        lastEvent
    }

    override fun streamChatCompletion(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): Flow<AiStreamEvent> = flow {
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            emit(AiStreamEvent.Failed(AiChatError.MissingCredentials(providerType.displayName)))
            return@flow
        }
        val baseUrl = normalizeHttpsBaseUrl(config.baseUrl)
        if (baseUrl == null) {
            emit(AiStreamEvent.Failed(AiChatError.InsecureEndpoint(config.baseUrl)))
            return@flow
        }

        val rawModel = config.modelId.trim().ifEmpty { AiProviderConfig.DEFAULT_ANTHROPIC_MODEL }
        val modelId = AiHttpSupport.validateModelId(rawModel)
        if (modelId == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid Anthropic model ID: \"$rawModel\".")))
            return@flow
        }
        val payload = try {
            buildRequestPayload(config, modelId, messages)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid Anthropic request payload.")))
            return@flow
        }
        val request = Request.Builder()
            .url("${baseUrl}v1/messages")
            .addHeader("x-api-key", cleanKey)
            .addHeader("anthropic-version", apiVersion)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
            .build()

        val accumulated = StringBuilder()
        var detectedModel: String? = null
        var stopReason: String? = null
        var inputTokens: Int? = null
        var outputTokens: Int? = null

        fun currentUsage(): UsageMetadata? {
            if (inputTokens == null && outputTokens == null) return null
            val total = if (inputTokens != null && outputTokens != null) {
                inputTokens!! + outputTokens!!
            } else null
            return UsageMetadata(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                totalTokens = total,
                isEstimated = false
            )
        }

        val activeCallRef = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        try {
            AiHttpSupport.executeWithBoundedRetry(
                client,
                request,
                initialDelayMs = retryDelayMs,
                onActiveCall = { activeCallRef.set(it) }
            ).use { response ->
                if (!response.isSuccessful) {
                    emit(
                        AiStreamEvent.Failed(
                            parser.mapHttpError(
                                code = response.code,
                                body = response.body?.string(),
                                modelId = modelId,
                                apiKeyUsed = cleanKey
                            )
                        )
                    )
                    return@flow
                }

                val body = response.body
                if (body == null) {
                    emit(AiStreamEvent.Failed(AiChatError.MalformedResponse("Empty Anthropic response body.")))
                    return@flow
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (config.streamingEnabled && contentType.contains("text/event-stream", ignoreCase = true)) {
                    val source = body.source()
                    var currentEventName: String? = null
                    while (!source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val rawLine = source.readUtf8Line() ?: break
                        val line = rawLine.trim()
                        if (line.isEmpty() || line.startsWith(":")) {
                            if (line.isEmpty()) currentEventName = null
                            continue
                        }
                        if (line.startsWith("event:")) {
                            currentEventName = line.removePrefix("event:").trim()
                            continue
                        }
                        if (!line.startsWith("data:")) continue

                        val dataJson = line.removePrefix("data:").trim()
                        val parsed = parser.parseSseData(currentEventName, dataJson, cleanKey)
                        if (parsed.isFailure) {
                            emit(
                                AiStreamEvent.Failed(
                                    AiChatError.MalformedResponse("Malformed Anthropic streaming event."),
                                    partialText = accumulated.toString(),
                                    usage = currentUsage()
                                )
                            )
                            return@flow
                        }
                        val event = parsed.getOrNull() ?: continue
                        if (event.error != null) {
                            emit(
                                AiStreamEvent.Failed(
                                    event.error,
                                    partialText = accumulated.toString(),
                                    usage = currentUsage()
                                )
                            )
                            return@flow
                        }
                        if (event.modelId != null) detectedModel = event.modelId
                        if (event.inputTokens != null) inputTokens = event.inputTokens
                        if (event.outputTokens != null) outputTokens = event.outputTokens
                        if (event.stopReason != null) stopReason = event.stopReason
                        if (!event.deltaText.isNullOrEmpty()) {
                            accumulated.append(event.deltaText)
                            emit(AiStreamEvent.Delta(event.deltaText))
                        }
                        if (event.isMessageStop) break
                    }

                    if (accumulated.isEmpty()) {
                        emit(AiStreamEvent.Failed(AiChatError.EmptyStream, usage = currentUsage()))
                    } else {
                        emit(
                            AiStreamEvent.Completed(
                                fullText = accumulated.toString(),
                                modelId = detectedModel ?: modelId,
                                finishReason = stopReason,
                                usage = currentUsage()
                            )
                        )
                    }
                } else {
                    val rawJson = body.string()
                    parser.parseMessagesResponse(rawJson).fold(
                        onSuccess = { parsed ->
                            emit(
                                AiStreamEvent.Completed(
                                    fullText = parsed.content,
                                    modelId = parsed.modelId ?: modelId,
                                    finishReason = parsed.finishReason,
                                    usage = parsed.usage
                                )
                            )
                        },
                        onFailure = { error ->
                            val safe = SecretRedactor.redact(error.message ?: "Invalid Anthropic JSON.", cleanKey)
                            emit(AiStreamEvent.Failed(AiChatError.MalformedResponse(safe)))
                        }
                    )
                }
            }
        } catch (ce: CancellationException) {
            activeCallRef.getAndSet(null)?.cancel()
            emit(AiStreamEvent.Cancelled(accumulated.toString()))
            throw ce
        } catch (t: Throwable) {
            val err = AiHttpSupport.mapThrowable(
                throwable = t,
                fallbackHost = "api.anthropic.com",
                apiKeyUsed = cleanKey,
                isStreaming = config.streamingEnabled
            )
            emit(AiStreamEvent.Failed(err, partialText = accumulated.toString(), usage = currentUsage()))
        } finally {
            activeCallRef.getAndSet(null)?.cancel()
        }
    }.flowOn(Dispatchers.IO)

    override fun streamChatWithTools(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>,
        tools: List<com.example.domain.model.ToolDefinition>
    ): Flow<AiStreamEvent> = if (tools.isEmpty()) {
        streamChatCompletion(config, apiKey, messages)
    } else flow {
        val cleanKey = apiKey?.trim().orEmpty()
        if (cleanKey.isEmpty()) {
            emit(AiStreamEvent.Failed(AiChatError.MissingCredentials(providerType.displayName)))
            return@flow
        }
        val baseUrl = normalizeHttpsBaseUrl(config.baseUrl)
        if (baseUrl == null) {
            emit(AiStreamEvent.Failed(AiChatError.InsecureEndpoint(config.baseUrl)))
            return@flow
        }
        val rawModel = config.modelId.trim().ifEmpty { AiProviderConfig.DEFAULT_ANTHROPIC_MODEL }
        val modelId = AiHttpSupport.validateModelId(rawModel)
        if (modelId == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid Anthropic model ID: \"$rawModel\".")))
            return@flow
        }
        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(messages, config.maxContextMessages)
        val payload = try {
            ToolCallProtocolAdapter.buildAnthropicToolRequestBody(config, modelId, trimmed, tools)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid Anthropic tool request payload.")))
            return@flow
        }
        val request = Request.Builder()
            .url("${baseUrl}v1/messages")
            .addHeader("x-api-key", cleanKey)
            .addHeader("anthropic-version", apiVersion)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
            .build()
        try {
            AiHttpSupport.executeWithBoundedRetry(client, request, initialDelayMs = retryDelayMs).use { response ->
                val rawBody = response.body?.string()
                if (!response.isSuccessful) {
                    emit(AiStreamEvent.Failed(parser.mapHttpError(response.code, rawBody, modelId, cleanKey)))
                    return@flow
                }
                ToolCallProtocolAdapter.parseAnthropicResponse(rawBody.orEmpty()).fold(
                    onSuccess = { parsed ->
                        if (parsed.toolCalls.isNotEmpty()) {
                            emit(AiStreamEvent.ToolCallRequested(parsed.toolCalls, parsed.modelId ?: modelId, parsed.text))
                        } else {
                            emit(AiStreamEvent.Completed(parsed.text, parsed.modelId ?: modelId))
                        }
                    },
                    onFailure = { err ->
                        emit(AiStreamEvent.Failed(AiChatError.MalformedResponse(SecretRedactor.redact(err.message ?: "Bad Anthropic tool response", cleanKey))))
                    }
                )
            }
        } catch (ce: CancellationException) {
            emit(AiStreamEvent.Cancelled(""))
            throw ce
        } catch (t: Throwable) {
            emit(AiStreamEvent.Failed(AiHttpSupport.mapThrowable(t, "api.anthropic.com", cleanKey)))
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun testConnection(
        config: AiProviderConfig,
        apiKey: String?
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val discovery = discoverModels(config, apiKey)
        val latency = System.currentTimeMillis() - start
        if (!discovery.success) {
            return@withContext ConnectionTestResult(
                success = false,
                message = discovery.error?.userMessage ?: discovery.message ?: "Connection failed.",
                latencyMs = latency,
                error = discovery.error
            )
        }
        val targetModel = config.modelId.trim()
        val found = discovery.models.any { it.modelId == targetModel }
        val message = if (found) {
            "Connected to Anthropic (${latency}ms). ${discovery.models.size} models found; \"$targetModel\" is available."
        } else {
            "Connected to Anthropic (${latency}ms), ${discovery.models.size} models found. \"$targetModel\" was not listed."
        }
        ConnectionTestResult(
            success = true,
            message = message,
            latencyMs = latency,
            modelAvailable = found,
            discoveredModelCount = discovery.models.size
        )
    }

    internal fun buildRequestPayload(
        config: AiProviderConfig,
        modelId: String,
        messages: List<ChatMessage>
    ): String {
        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(
            rawHistory = messages,
            maxMessages = config.maxContextMessages
        )
        val merged = mutableListOf<AnthropicMessageDto>()
        trimmed.forEach { msg ->
            if (msg.content.isBlank()) return@forEach
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "assistant"
                ChatRole.SYSTEM -> return@forEach
            }
            if (merged.isEmpty() && role == "assistant") return@forEach
            val last = merged.lastOrNull()
            if (last != null && last.role == role) {
                merged[merged.lastIndex] = last.copy(content = "${last.content}\n\n${msg.content}")
            } else {
                merged.add(AnthropicMessageDto(role = role, content = msg.content))
            }
        }
        require(merged.isNotEmpty()) { "Cannot send an empty conversation to Anthropic." }
        val requestDto = AnthropicMessagesRequestDto(
            model = modelId,
            maxTokens = config.maxOutputTokens.coerceAtLeast(1),
            messages = merged,
            system = config.systemPrompt.trim().takeIf { it.isNotEmpty() },
            stream = config.streamingEnabled
        )
        return parser.encodeRequest(requestDto)
    }

    internal fun normalizeHttpsBaseUrl(raw: String): String? =
        AiHttpSupport.normalizeHttpsBaseUrl(
            raw = raw,
            defaultBaseUrl = AiProviderConfig.DEFAULT_ANTHROPIC_BASE_URL,
            stripTrailingPaths = listOf("/v1/messages", "/v1/models", "/v1")
        )

    companion object {
        const val ANTHROPIC_API_VERSION = "2023-06-01"
    }
}
