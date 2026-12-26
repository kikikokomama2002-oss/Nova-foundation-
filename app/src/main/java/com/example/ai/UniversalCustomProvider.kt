package com.example.ai

import com.example.domain.ai.AiProvider
import com.example.domain.ai.ContextWindowTrimmer
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.ToolDefinition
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
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Runtime AiProvider implementation backed by a user-configured CustomProviderConfig
 * and its detected CustomModelEntry capability profile.
 *
 * Gracefully omits unsupported features (streaming, tool schemas, system prompts, JSON mode)
 * rather than sending incompatible parameters to unknown endpoints.
 */
class UniversalCustomProvider(
    private val customProvider: CustomProviderConfig,
    private val modelProfile: CustomModelEntry? = null,
    private val baseClient: OkHttpClient = AiHttpSupport.defaultClient(),
    private val adapter: CustomProtocolAdapter = CustomProtocolAdapterRegistry.get(customProvider.protocol),
    private val discoveryEngine: CustomModelDiscoveryEngine = CustomModelDiscoveryEngine(baseClient)
) : AiProvider {

    override val providerType: AiProviderType = AiProviderType.OPENAI

    override suspend fun discoverModels(
        config: AiProviderConfig,
        apiKey: String?
    ): ModelDiscoveryResult {
        val report = discoveryEngine.discoverModels(customProvider, apiKey)
        return ModelDiscoveryResult(
            success = report.success,
            models = report.discoveredModels.map { it.toModelInfo() },
            error = report.error,
            message = report.message
        )
    }

    override suspend fun completeChat(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): AiStreamEvent = withContext(Dispatchers.IO) {
        executeNonStreaming(config, apiKey, messages, tools = emptyList())
    }

    override fun streamChatCompletion(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): Flow<AiStreamEvent> = streamInternal(config, apiKey, messages, tools = emptyList())

    override fun streamChatWithTools(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): Flow<AiStreamEvent> = streamInternal(config, apiKey, messages, tools = tools)

    override suspend fun testConnection(
        config: AiProviderConfig,
        apiKey: String?
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val targetModel = config.modelId.ifBlank { customProvider.defaultModelId }
        if (targetModel.isNotBlank()) {
            val probe = discoveryEngine.probeModel(customProvider, targetModel, apiKey)
            return@withContext ConnectionTestResult(
                success = probe.textGenerationOk == true,
                message = probe.summary,
                latencyMs = probe.latencyMs,
                modelAvailable = probe.textGenerationOk,
                error = probe.error
            )
        }
        val report = discoveryEngine.discoverModels(customProvider, apiKey)
        ConnectionTestResult(
            success = report.success,
            message = report.message,
            discoveredModelCount = report.discoveredModels.size,
            error = report.error
        )
    }

    private fun streamInternal(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): Flow<AiStreamEvent> = flow {
        val shouldStream = config.streamingEnabled &&
            customProvider.protocol.supportsStreamingDefault &&
            modelProfile?.supportsStreaming != false &&
            tools.isEmpty()

        val allowedTools = if (customProvider.protocol.supportsNativeToolCalling &&
            modelProfile?.supportsToolCalling != false
        ) {
            tools
        } else {
            emptyList()
        }

        if (!shouldStream) {
            emit(executeNonStreaming(config, apiKey, messages, allowedTools))
            return@flow
        }

        val validation = CustomEndpointSecurityValidator.validateBaseUrl(
            customProvider.baseUrl,
            customProvider.allowInsecureLocalHttp
        )
        val baseUrl = when (validation) {
            is EndpointValidationResult.Invalid -> {
                emit(
                    AiStreamEvent.Failed(
                        if (validation.isSecurityBlock) AiChatError.InsecureEndpoint(validation.reason)
                        else AiChatError.InvalidRequest(validation.reason)
                    )
                )
                return@flow
            }
            is EndpointValidationResult.Valid -> validation.normalizedBaseUrl
        }

        val modelId = resolveModelId(config) ?: run {
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest("Model ID is empty or invalid.")))
            return@flow
        }

        val systemPrompt = if (modelProfile?.supportsSystemPrompt == false) null else config.systemPrompt
        val trimmedMessages = ContextWindowTrimmer.prepareMessagesForProvider(messages, config.maxContextMessages)
        val request = adapter.buildChatRequest(
            provider = customProvider,
            baseUrl = baseUrl,
            apiKey = apiKey,
            options = CustomChatRequestOptions(
                modelId = modelId,
                messages = trimmedMessages,
                systemPrompt = systemPrompt,
                streaming = true,
                maxOutputTokens = config.maxOutputTokens.coerceAtLeast(1),
                temperature = customProvider.defaultTemperature,
                tools = emptyList(),
                jsonMode = false
            )
        ).getOrElse { ex ->
            emit(AiStreamEvent.Failed(AiChatError.InvalidRequest(sanitize(ex.message ?: "Invalid request.", apiKey))))
            return@flow
        }

        val client = CustomEndpointSecurityValidator.createSafeClient(baseClient, customProvider.timeoutSeconds)
        val accumulated = StringBuilder()
        var finishReason: String? = null
        var usage: com.example.domain.model.UsageMetadata? = null

        val activeCallRef = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
        try {
            val response = AiHttpSupport.executeWithBoundedRetry(
                client,
                request,
                maxRetries = 1,
                onActiveCall = { activeCallRef.set(it) }
            )
            response.use { res ->
                if (!res.isSuccessful) {
                    val body = runCatching { res.body?.string() }.getOrNull()
                    emit(AiStreamEvent.Failed(adapter.mapHttpError(customProvider, res.code, body, modelId, apiKey)))
                    return@flow
                }

                val contentType = res.header("Content-Type").orEmpty().lowercase()
                val bodyStream = res.body?.byteStream() ?: run {
                    emit(AiStreamEvent.Failed(AiChatError.EmptyStream))
                    return@flow
                }

                // Some gateways return JSON even when stream=true; parse gracefully instead of failing.
                if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                    val raw = bodyStream.bufferedReader().use { it.readText() }
                    val parsed = adapter.parseChatResponse(raw, modelId).getOrElse { ex ->
                        emit(
                            AiStreamEvent.Failed(
                                AiChatError.MalformedResponse(sanitize(ex.message ?: "Unexpected JSON response.", apiKey))
                            )
                        )
                        return@flow
                    }
                    if (parsed.text.isNotEmpty()) emit(AiStreamEvent.Delta(parsed.text))
                    emit(AiStreamEvent.Completed(parsed.text, parsed.modelId, parsed.finishReason, parsed.usage))
                    return@flow
                }

                BufferedReader(InputStreamReader(bodyStream)).use { reader ->
                    var line: String?
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val payload = line.removePrefix("data:").trim()
                        if (payload.isEmpty()) continue
                        when (val evt = adapter.parseSsePayload(payload)) {
                            is ParsedSseEvent.Delta -> {
                                accumulated.append(evt.text)
                                emit(AiStreamEvent.Delta(evt.text))
                            }
                            is ParsedSseEvent.Done -> {
                                finishReason = evt.finishReason ?: finishReason
                                usage = evt.usage ?: usage
                            }
                            is ParsedSseEvent.UsageOnly -> usage = evt.usage
                            is ParsedSseEvent.ToolDelta -> Unit
                            is ParsedSseEvent.ErrorEvent -> {
                                emit(
                                    AiStreamEvent.Failed(
                                        AiChatError.ProviderSpecificError(
                                            customProvider.displayName,
                                            sanitize(evt.message, apiKey)
                                        ),
                                        partialText = accumulated.toString()
                                    )
                                )
                                return@flow
                            }
                            ParsedSseEvent.Ignored -> Unit
                        }
                    }
                }

                if (accumulated.isEmpty()) {
                    emit(AiStreamEvent.Failed(AiChatError.EmptyStream))
                } else {
                    emit(
                        AiStreamEvent.Completed(
                            fullText = accumulated.toString(),
                            modelId = modelId,
                            finishReason = finishReason,
                            usage = usage
                        )
                    )
                }
            }
        } catch (ce: CancellationException) {
            activeCallRef.getAndSet(null)?.cancel()
            emit(AiStreamEvent.Cancelled(accumulated.toString()))
            throw ce
        } catch (t: Throwable) {
            emit(
                AiStreamEvent.Failed(
                    mapSafeThrowable(t, baseUrl.host, apiKey, isStreaming = true),
                    partialText = accumulated.toString()
                )
            )
        } finally {
            activeCallRef.getAndSet(null)?.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun executeNonStreaming(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): AiStreamEvent {
        val validation = CustomEndpointSecurityValidator.validateBaseUrl(
            customProvider.baseUrl,
            customProvider.allowInsecureLocalHttp
        )
        val baseUrl = when (validation) {
            is EndpointValidationResult.Invalid -> {
                return AiStreamEvent.Failed(
                    if (validation.isSecurityBlock) AiChatError.InsecureEndpoint(validation.reason)
                    else AiChatError.InvalidRequest(validation.reason)
                )
            }
            is EndpointValidationResult.Valid -> validation.normalizedBaseUrl
        }

        val modelId = resolveModelId(config)
            ?: return AiStreamEvent.Failed(AiChatError.InvalidRequest("Model ID is empty or invalid."))

        val systemPrompt = if (modelProfile?.supportsSystemPrompt == false) null else config.systemPrompt
        val trimmedMessages = ContextWindowTrimmer.prepareMessagesForProvider(messages, config.maxContextMessages)
        val allowedTools = if (customProvider.protocol.supportsNativeToolCalling &&
            modelProfile?.supportsToolCalling != false
        ) {
            tools
        } else {
            emptyList()
        }

        val request = adapter.buildChatRequest(
            provider = customProvider,
            baseUrl = baseUrl,
            apiKey = apiKey,
            options = CustomChatRequestOptions(
                modelId = modelId,
                messages = trimmedMessages,
                systemPrompt = systemPrompt,
                streaming = false,
                maxOutputTokens = config.maxOutputTokens.coerceAtLeast(1),
                temperature = customProvider.defaultTemperature,
                tools = allowedTools,
                jsonMode = false
            )
        ).getOrElse { ex ->
            return AiStreamEvent.Failed(AiChatError.InvalidRequest(sanitize(ex.message ?: "Invalid request.", apiKey)))
        }

        val client = CustomEndpointSecurityValidator.createSafeClient(baseClient, customProvider.timeoutSeconds)
        return try {
            val response = AiHttpSupport.executeWithBoundedRetry(client, request, maxRetries = 2)
            response.use { res ->
                val rawBody = runCatching { res.body?.string() }.getOrNull().orEmpty()
                if (!res.isSuccessful) {
                    return AiStreamEvent.Failed(adapter.mapHttpError(customProvider, res.code, rawBody, modelId, apiKey))
                }
                val parsed = adapter.parseChatResponse(rawBody, modelId).getOrElse { ex ->
                    return AiStreamEvent.Failed(
                        AiChatError.MalformedResponse(sanitize(ex.message ?: "Unrecognized response format.", apiKey))
                    )
                }
                if (parsed.toolCalls.isNotEmpty()) {
                    AiStreamEvent.ToolCallRequested(
                        calls = parsed.toolCalls,
                        modelId = parsed.modelId ?: modelId,
                        partialText = parsed.text,
                        usage = parsed.usage
                    )
                } else if (parsed.text.isEmpty()) {
                    AiStreamEvent.Failed(AiChatError.EmptyStream)
                } else {
                    AiStreamEvent.Completed(
                        fullText = parsed.text,
                        modelId = parsed.modelId ?: modelId,
                        finishReason = parsed.finishReason,
                        usage = parsed.usage
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AiStreamEvent.Failed(mapSafeThrowable(t, baseUrl.host, apiKey, isStreaming = false))
        }
    }

    private fun resolveModelId(config: AiProviderConfig): String? {
        val candidate = modelProfile?.modelId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomModelId?.takeIf { it.isNotBlank() }
            ?: config.modelId.takeIf { it.isNotBlank() }
            ?: customProvider.defaultModelId
        return AiHttpSupport.validateModelId(candidate)
    }

    private fun sanitize(text: String, apiKey: String?): String {
        return SecretRedactor.redactAll(
            input = text,
            explicitSecrets = CustomEndpointSecurityValidator.collectSecretsForRedaction(customProvider, apiKey),
            customHeaderNames = CustomEndpointSecurityValidator.collectSensitiveHeaderNames(customProvider)
        )
    }

    private fun mapSafeThrowable(
        t: Throwable,
        host: String,
        apiKey: String?,
        isStreaming: Boolean
    ): AiChatError {
        val mapped = AiHttpSupport.mapThrowable(t, host, apiKey, isStreaming = isStreaming)
        return when (mapped) {
            is AiChatError.Timeout -> AiChatError.Timeout(sanitize(mapped.detail, apiKey))
            is AiChatError.TlsFailure -> AiChatError.TlsFailure(sanitize(mapped.detail, apiKey))
            is AiChatError.DnsFailure -> AiChatError.DnsFailure(sanitize(mapped.host, apiKey))
            is AiChatError.NetworkUnavailable -> AiChatError.NetworkUnavailable(sanitize(mapped.detail, apiKey))
            is AiChatError.StreamingInterrupted -> AiChatError.StreamingInterrupted(sanitize(mapped.detail, apiKey))
            is AiChatError.NetworkError -> AiChatError.NetworkError(sanitize(mapped.detail, apiKey))
            else -> AiChatError.NetworkError(sanitize(mapped.userMessage, apiKey))
        }
    }
}
