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
 * Official Google Gemini REST API provider.
 * - Authenticates strictly via the `x-goog-api-key` header (never query-string `?key=`).
 * - Supports model discovery (`GET /v1beta/models`), non-streaming (`:generateContent`),
 *   and SSE streaming (`:streamGenerateContent?alt=sse`).
 */
class GeminiProvider(
    private val client: OkHttpClient = AiHttpSupport.defaultClient(),
    private val parser: GeminiResponseParser = GeminiResponseParser(),
    private val retryDelayMs: Long = 350L
) : AiProvider {

    override val providerType: AiProviderType = AiProviderType.GEMINI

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
            .url("${baseUrl}v1beta/models")
            .addHeader("x-goog-api-key", cleanKey)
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
                val json = response.body?.string().orEmpty()
                parser.parseModelsList(json).fold(
                    onSuccess = { models ->
                        ModelDiscoveryResult(
                            success = true,
                            models = models,
                            message = "Discovered ${models.size} Gemini models."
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
            val err = AiHttpSupport.mapThrowable(t, "generativelanguage.googleapis.com", cleanKey)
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

        val rawModel = config.modelId.trim().removePrefix("models/").ifEmpty { AiProviderConfig.DEFAULT_GEMINI_MODEL }
        val cleanModel = AiHttpSupport.validateModelId(rawModel)
        if (cleanModel == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid Gemini model ID: \"$rawModel\".")))
            return@flow
        }
        val payload = try {
            buildRequestPayload(config, messages)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid Gemini request payload.")))
            return@flow
        }
        val url = if (config.streamingEnabled) {
            "${baseUrl}v1beta/models/$cleanModel:streamGenerateContent?alt=sse"
        } else {
            "${baseUrl}v1beta/models/$cleanModel:generateContent"
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", cleanKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
            .build()

        val accumulated = StringBuilder()
        var latestUsage: UsageMetadata? = null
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
                                modelId = cleanModel,
                                apiKeyUsed = cleanKey
                            )
                        )
                    )
                    return@flow
                }

                val body = response.body
                if (body == null) {
                    emit(AiStreamEvent.Failed(AiChatError.MalformedResponse("Empty Gemini response body.")))
                    return@flow
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (config.streamingEnabled && contentType.contains("text/event-stream", ignoreCase = true)) {
                    val source = body.source()
                    while (!source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: break
                        val parsed = parser.parseSseLine(line, apiKeyUsed = cleanKey)
                        if (parsed.isFailure) {
                            val detail = SecretRedactor.redact(
                                parsed.exceptionOrNull()?.message ?: "Malformed Gemini SSE chunk.",
                                cleanKey
                            )
                            emit(
                                AiStreamEvent.Failed(
                                    AiChatError.MalformedResponse(detail),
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
                                modelId = detectedModel ?: cleanModel,
                                finishReason = finishReason,
                                usage = latestUsage
                            )
                        )
                    }
                } else {
                    val rawJson = body.string()
                    parser.parseGenerateResponse(rawJson).fold(
                        onSuccess = { parsed ->
                            emit(
                                AiStreamEvent.Completed(
                                    fullText = parsed.content,
                                    modelId = parsed.modelId ?: cleanModel,
                                    finishReason = parsed.finishReason,
                                    usage = parsed.usage
                                )
                            )
                        },
                        onFailure = { error ->
                            val safe = SecretRedactor.redact(error.message ?: "Invalid Gemini JSON.", cleanKey)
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
                fallbackHost = "generativelanguage.googleapis.com",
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
        val rawModel = config.modelId.trim().removePrefix("models/").ifEmpty { AiProviderConfig.DEFAULT_GEMINI_MODEL }
        val cleanModel = AiHttpSupport.validateModelId(rawModel)
        if (cleanModel == null) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Invalid Gemini model ID: \"$rawModel\".")))
            return@flow
        }
        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(messages, config.maxContextMessages)
        val payload = try {
            ToolCallProtocolAdapter.buildGeminiToolRequestBody(config, trimmed, tools)
        } catch (e: IllegalArgumentException) {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(e.message ?: "Invalid Gemini tool request payload.")))
            return@flow
        }
        val request = Request.Builder()
            .url("${baseUrl}v1beta/models/$cleanModel:generateContent")
            .addHeader("x-goog-api-key", cleanKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(AiHttpSupport.JSON_MEDIA_TYPE))
            .build()
        try {
            AiHttpSupport.executeWithBoundedRetry(client, request, initialDelayMs = retryDelayMs).use { response ->
                val rawBody = response.body?.string()
                if (!response.isSuccessful) {
                    emit(AiStreamEvent.Failed(parser.mapHttpError(response.code, rawBody, cleanModel, cleanKey)))
                    return@flow
                }
                ToolCallProtocolAdapter.parseGeminiResponse(rawBody.orEmpty()).fold(
                    onSuccess = { parsed ->
                        if (parsed.toolCalls.isNotEmpty()) {
                            emit(AiStreamEvent.ToolCallRequested(parsed.toolCalls, parsed.modelId ?: cleanModel, parsed.text))
                        } else {
                            emit(AiStreamEvent.Completed(parsed.text, parsed.modelId ?: cleanModel))
                        }
                    },
                    onFailure = { err ->
                        emit(AiStreamEvent.Failed(AiChatError.MalformedResponse(SecretRedactor.redact(err.message ?: "Bad Gemini tool response", cleanKey))))
                    }
                )
            }
        } catch (ce: CancellationException) {
            emit(AiStreamEvent.Cancelled(""))
            throw ce
        } catch (t: Throwable) {
            emit(AiStreamEvent.Failed(AiHttpSupport.mapThrowable(t, "generativelanguage.googleapis.com", cleanKey)))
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
        val targetModel = normalizeModelId(config.modelId)
        val found = discovery.models.any { it.modelId == targetModel }
        val message = if (found) {
            "Connected to Gemini (${latency}ms). ${discovery.models.size} models found; \"$targetModel\" is available."
        } else {
            "Connected to Gemini (${latency}ms), ${discovery.models.size} models found. \"$targetModel\" was not listed."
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
        messages: List<ChatMessage>
    ): String {
        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(
            rawHistory = messages,
            maxMessages = config.maxContextMessages
        )
        val mergedContents = mutableListOf<GeminiContentDto>()
        trimmed.forEach { msg ->
            if (msg.content.isBlank()) return@forEach
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "model"
                ChatRole.SYSTEM -> return@forEach
            }
            if (mergedContents.isEmpty() && role == "model") return@forEach
            val last = mergedContents.lastOrNull()
            if (last != null && last.role == role) {
                val combinedParts = last.parts + GeminiPartDto(text = msg.content)
                mergedContents[mergedContents.lastIndex] = last.copy(parts = combinedParts)
            } else {
                mergedContents.add(GeminiContentDto(role = role, parts = listOf(GeminiPartDto(text = msg.content))))
            }
        }
        require(mergedContents.isNotEmpty()) { "Cannot send an empty conversation to Gemini." }
        val systemInstruction = config.systemPrompt.trim().takeIf { it.isNotEmpty() }?.let {
            GeminiContentDto(parts = listOf(GeminiPartDto(text = it)))
        }
        val requestDto = GeminiGenerateRequestDto(
            contents = mergedContents,
            systemInstruction = systemInstruction,
            generationConfig = config.maxOutputTokens.takeIf { it > 0 }?.let {
                GeminiGenerationConfigDto(maxOutputTokens = it)
            }
        )
        return parser.encodeRequest(requestDto)
    }

    internal fun normalizeModelId(raw: String): String {
        val stripped = raw.trim().removePrefix("models/").ifEmpty { AiProviderConfig.DEFAULT_GEMINI_MODEL }
        return AiHttpSupport.validateModelId(stripped) ?: AiProviderConfig.DEFAULT_GEMINI_MODEL
    }

    internal fun normalizeHttpsBaseUrl(raw: String): String? =
        AiHttpSupport.normalizeHttpsBaseUrl(
            raw = raw,
            defaultBaseUrl = AiProviderConfig.DEFAULT_GEMINI_BASE_URL,
            stripTrailingPaths = listOf("/v1beta/models", "/v1beta", "/v1/models", "/v1")
        )
}
