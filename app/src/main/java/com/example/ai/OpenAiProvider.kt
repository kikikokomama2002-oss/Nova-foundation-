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
 * Production OpenAI Chat Completions provider.
 * Uses Authorization Bearer header, HTTPS-only URLs, cancellable OkHttp calls,
 * bounded transient retries, and secret-redacted errors.
 */
class OpenAiProvider(
    private val client: OkHttpClient = AiHttpSupport.defaultClient(),
    private val parser: OpenAiResponseParser = OpenAiResponseParser(),
    private val retryDelayMs: Long = 350L
) : AiProvider {

    override val providerType: AiProviderType = AiProviderType.OPENAI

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
            .addHeader("Authorization", "Bearer $cleanKey")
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
                            message = "Discovered ${models.size} models from OpenAI."
                        )
                    },
                    onFailure = { error ->
                        val safe = SecretRedactor.redact(error.message ?: "Invalid models response.", cleanKey)
                        val err = AiChatError.MalformedResponse(safe)
                        ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val err = AiHttpSupport.mapThrowable(t, "api.openai.com", cleanKey)
            ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
        }
    }

    override suspend fun completeChat(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): AiStreamEvent = withContext(Dispatchers.IO) {
        val nonStreamConfig = config.copy(streamingEnabled = false)
        var lastEvent: AiStreamEvent = AiStreamEvent.Failed(AiChatError.EmptyStream)
        streamChatCompletion(nonStreamConfig, apiKey, messages).collect { event ->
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

        val rawModel = config.modelId.trim().ifEmpty { AiProviderConfig.DEFAULT_OPENAI_MODEL }
        val modelId = AiHttpSupport.validateModelId(rawModel)
        if (modelId == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid OpenAI model ID: \"$rawModel\".")))
            return@flow
        }
        val payload = try {
            buildRequestPayload(config, modelId, messages)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid request payload.")))
            return@flow
        }
        val request = Request.Builder()
            .url("${baseUrl}v1/chat/completions")
            .addHeader("Authorization", "Bearer $cleanKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
            .build()

        val accumulated = StringBuilder()
        var latestUsage: com.example.domain.model.UsageMetadata? = null
        var detectedModel: String? = null
        var finishReason: String? = null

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
                    emit(AiStreamEvent.Failed(AiChatError.MalformedResponse("Empty server response body.")))
                    return@flow
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (config.streamingEnabled && contentType.contains("text/event-stream", ignoreCase = true)) {
                    val source = body.source()
                    while (!source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: break
                        val parsed = parser.parseSseLine(line)
                        if (parsed.isFailure) {
                            emit(
                                AiStreamEvent.Failed(
                                    AiChatError.MalformedResponse("Malformed OpenAI streaming chunk."),
                                    partialText = accumulated.toString(),
                                    usage = latestUsage
                                )
                            )
                            return@flow
                        }
                        val chunk = parsed.getOrNull() ?: continue
                        if (chunk.modelId != null) detectedModel = chunk.modelId
                        if (chunk.finishReason != null) finishReason = chunk.finishReason
                        if (chunk.usage != null) latestUsage = chunk.usage
                        if (!chunk.deltaText.isNullOrEmpty()) {
                            accumulated.append(chunk.deltaText)
                            emit(AiStreamEvent.Delta(chunk.deltaText))
                        }
                        if (chunk.isDone) break
                    }

                    if (accumulated.isEmpty()) {
                        emit(AiStreamEvent.Failed(AiChatError.EmptyStream, usage = latestUsage))
                    } else {
                        emit(
                            AiStreamEvent.Completed(
                                fullText = accumulated.toString(),
                                modelId = detectedModel ?: modelId,
                                finishReason = finishReason,
                                usage = latestUsage
                            )
                        )
                    }
                } else {
                    val rawJson = body.string()
                    parser.parseChatResponse(rawJson).fold(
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
                            val safe = SecretRedactor.redact(error.message ?: "Invalid response JSON.", cleanKey)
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
                fallbackHost = "api.openai.com",
                apiKeyUsed = cleanKey,
                isStreaming = config.streamingEnabled
            )
            emit(AiStreamEvent.Failed(err, partialText = accumulated.toString(), usage = latestUsage))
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
        val rawModel = config.modelId.trim().ifEmpty { AiProviderConfig.DEFAULT_OPENAI_MODEL }
        val modelId = AiHttpSupport.validateModelId(rawModel)
        if (modelId == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid OpenAI model ID: \"$rawModel\".")))
            return@flow
        }
        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(messages, config.maxContextMessages)
        val payload = try {
            ToolCallProtocolAdapter.buildOpenAiToolRequestBody(config, modelId, trimmed, tools)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid tool request payload.")))
            return@flow
        }
        val request = Request.Builder()
            .url("${baseUrl}v1/chat/completions")
            .addHeader("Authorization", "Bearer $cleanKey")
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
                ToolCallProtocolAdapter.parseOpenAiResponse(rawBody.orEmpty()).fold(
                    onSuccess = { parsed ->
                        if (parsed.toolCalls.isNotEmpty()) {
                            emit(AiStreamEvent.ToolCallRequested(parsed.toolCalls, parsed.modelId ?: modelId, parsed.text))
                        } else {
                            emit(AiStreamEvent.Completed(parsed.text, parsed.modelId ?: modelId))
                        }
                    },
                    onFailure = { err ->
                        emit(AiStreamEvent.Failed(AiChatError.MalformedResponse(SecretRedactor.redact(err.message ?: "Bad tool response", cleanKey))))
                    }
                )
            }
        } catch (ce: CancellationException) {
            emit(AiStreamEvent.Cancelled(""))
            throw ce
        } catch (t: Throwable) {
            emit(AiStreamEvent.Failed(AiHttpSupport.mapThrowable(t, "api.openai.com", cleanKey)))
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
            "Connected to OpenAI (${latency}ms). ${discovery.models.size} models found; \"$targetModel\" is available."
        } else {
            "Connected to OpenAI (${latency}ms), ${discovery.models.size} models found. \"$targetModel\" was not listed for this key."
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
        val trimmedHistory = ContextWindowTrimmer.prepareMessagesForProvider(
            rawHistory = messages,
            maxMessages = config.maxContextMessages
        )
        require(trimmedHistory.any { it.role != ChatRole.SYSTEM && it.content.isNotBlank() }) {
            "Cannot send an empty conversation to OpenAI."
        }
        val requestMessages = buildList {
            if (config.systemPrompt.isNotBlank()) {
                add(OpenAiMessageDto(role = "system", content = config.systemPrompt))
            }
            trimmedHistory.forEach { msg ->
                if (msg.content.isBlank()) return@forEach
                val roleName = when (msg.role) {
                    ChatRole.USER -> "user"
                    ChatRole.ASSISTANT -> "assistant"
                    ChatRole.SYSTEM -> "system"
                }
                add(OpenAiMessageDto(role = roleName, content = msg.content))
            }
        }
        val isReasoning = AiHttpSupport.isOpenAiReasoningModel(modelId)
        val tokenLimit = config.maxOutputTokens.takeIf { it > 0 }
        return parser.encodeRequest(
            OpenAiChatRequestDto(
                model = modelId,
                messages = requestMessages,
                stream = config.streamingEnabled,
                maxTokens = if (isReasoning) null else tokenLimit,
                maxCompletionTokens = if (isReasoning) tokenLimit else null,
                streamOptions = if (config.streamingEnabled && !isReasoning) {
                    OpenAiStreamOptionsDto(includeUsage = true)
                } else null
            )
        )
    }

    internal fun normalizeHttpsBaseUrl(raw: String): String? =
        AiHttpSupport.normalizeHttpsBaseUrl(
            raw = raw,
            defaultBaseUrl = AiProviderConfig.DEFAULT_OPENAI_BASE_URL,
            stripTrailingPaths = listOf("/v1/chat/completions", "/v1/models", "/v1")
        )
}
