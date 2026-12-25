package com.example.ai

import com.example.domain.model.AiChatError
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.CustomDiscoveryReport
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelProbeReport
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolRiskLevel
import com.example.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

/**
 * Safely discovers models from custom providers and probes unknown model IDs
 * to detect actual response format, streaming support, tool calling, and JSON mode.
 *
 * Never claims a model does not exist just because automatic discovery failed,
 * and never invents context windows or capabilities from a model's name.
 */
class CustomModelDiscoveryEngine(
    private val baseClient: OkHttpClient = AiHttpSupport.defaultClient()
) {

    suspend fun discoverModels(
        provider: CustomProviderConfig,
        apiKey: String?
    ): CustomDiscoveryReport = withContext(Dispatchers.IO) {
        val validation = CustomEndpointSecurityValidator.validateBaseUrl(
            provider.baseUrl,
            provider.allowInsecureLocalHttp
        )
        val baseUrl = when (validation) {
            is EndpointValidationResult.Invalid -> {
                val err = if (validation.isSecurityBlock) {
                    AiChatError.InsecureEndpoint(validation.reason)
                } else {
                    AiChatError.InvalidRequest(validation.reason)
                }
                return@withContext CustomDiscoveryReport(
                    providerId = provider.id,
                    success = false,
                    message = validation.reason,
                    failureReason = validation.reason,
                    error = err,
                    manualEntryRecommended = true
                )
            }
            is EndpointValidationResult.Valid -> validation.normalizedBaseUrl
        }

        val adapter = CustomProtocolAdapterRegistry.get(provider.protocol)
        val candidates = adapter.candidateDiscoveryUrls(provider, baseUrl)
        if (candidates.isEmpty()) {
            val msg = "Automatic model discovery is not configured for ${provider.protocol.displayName}. You can add model IDs manually and test them directly."
            return@withContext CustomDiscoveryReport(
                providerId = provider.id,
                success = false,
                message = msg,
                failureReason = "No discovery endpoint available for this protocol.",
                manualEntryRecommended = true
            )
        }

        val client = CustomEndpointSecurityValidator.createSafeClient(baseClient, provider.timeoutSeconds)
        var lastUrlTried: String? = null
        var lastFailureReason = "Discovery endpoint did not return a model list."
        var lastError: AiChatError? = null

        for (url in candidates) {
            lastUrlTried = url.toString()
            val request = adapter.buildDiscoveryRequest(provider, url, apiKey).getOrElse { ex ->
                val safeMsg = redact(ex.message ?: "Could not build discovery request.", provider, apiKey)
                return@withContext CustomDiscoveryReport(
                    providerId = provider.id,
                    success = false,
                    endpointTried = lastUrlTried,
                    message = safeMsg,
                    failureReason = safeMsg,
                    error = AiChatError.InvalidRequest(safeMsg),
                    manualEntryRecommended = true
                )
            }

            try {
                client.newCall(request).execute().use { response ->
                    val body = runCatching { response.body?.string() }.getOrNull().orEmpty()
                    if (response.isSuccessful) {
                        val parsed = adapter.parseDiscoveryResponse(provider, body)
                        if (parsed.isSuccess) {
                            val models = parsed.getOrDefault(emptyList())
                            val msg = if (models.isEmpty()) {
                                "Discovery succeeded at $lastUrlTried, but returned 0 models. You can still add a model ID manually."
                            } else {
                                "Discovered ${models.size} model(s) from $lastUrlTried."
                            }
                            return@withContext CustomDiscoveryReport(
                                providerId = provider.id,
                                success = true,
                                discoveredModels = models,
                                endpointTried = lastUrlTried,
                                message = msg,
                                manualEntryRecommended = models.isEmpty()
                            )
                        } else {
                            lastFailureReason = redact(
                                parsed.exceptionOrNull()?.message ?: "Unrecognized model list format.",
                                provider,
                                apiKey
                            )
                            lastError = AiChatError.MalformedResponse(lastFailureReason)
                        }
                    } else {
                        val mapped = adapter.mapHttpError(provider, response.code, body, "", apiKey)
                        lastError = mapped
                        lastFailureReason = when (response.code) {
                            404 -> "This provider did not expose a model list at $lastUrlTried (HTTP 404). This does not mean your model is invalid — add the model ID manually."
                            401 -> "Authentication failed (HTTP 401) while listing models. Check your API key or auth header."
                            403 -> "Access denied (HTTP 403) while listing models. Some keys only allow chat requests — try adding your model ID manually."
                            else -> redact(mapped.userMessage, provider, apiKey)
                        }
                        // Auth/billing/redirect errors won't succeed on an alternate path.
                        if (response.code in setOf(301, 302, 303, 307, 308, 401, 402, 403)) {
                            return@withContext CustomDiscoveryReport(
                                providerId = provider.id,
                                success = false,
                                endpointTried = lastUrlTried,
                                message = lastFailureReason,
                                failureReason = lastFailureReason,
                                error = lastError,
                                manualEntryRecommended = true
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val mapped = AiHttpSupport.mapThrowable(t, baseUrl.host, apiKey, isStreaming = false)
                lastError = mapped
                lastFailureReason = redact(mapped.userMessage, provider, apiKey)
            }
        }

        CustomDiscoveryReport(
            providerId = provider.id,
            success = false,
            endpointTried = lastUrlTried,
            message = "$lastFailureReason Automatic discovery failing does not mean the model doesn't exist.",
            failureReason = lastFailureReason,
            error = lastError,
            manualEntryRecommended = true
        )
    }

    suspend fun probeModel(
        provider: CustomProviderConfig,
        rawModelId: String,
        apiKey: String?
    ): ModelProbeReport = withContext(Dispatchers.IO) {
        val modelId = AiHttpSupport.validateModelId(rawModelId)
            ?: return@withContext ModelProbeReport(
                providerId = provider.id,
                modelId = rawModelId,
                compatibilityStatus = ModelCompatibilityStatus.INCOMPATIBLE,
                reachabilityOk = false,
                authOk = null,
                textGenerationOk = false,
                streamingSupported = null,
                toolCallingSupported = null,
                jsonOutputSupported = null,
                systemPromptSupported = null,
                detectedResponseFormat = null,
                summary = "Model ID is empty or contains invalid characters.",
                error = AiChatError.InvalidRequest("Model ID is empty or contains invalid characters.")
            )

        val validation = CustomEndpointSecurityValidator.validateBaseUrl(
            provider.baseUrl,
            provider.allowInsecureLocalHttp
        )
        val baseUrl = when (validation) {
            is EndpointValidationResult.Invalid -> {
                return@withContext ModelProbeReport(
                    providerId = provider.id,
                    modelId = modelId,
                    compatibilityStatus = ModelCompatibilityStatus.INCOMPATIBLE,
                    reachabilityOk = false,
                    authOk = null,
                    textGenerationOk = false,
                    streamingSupported = null,
                    toolCallingSupported = null,
                    jsonOutputSupported = null,
                    systemPromptSupported = null,
                    detectedResponseFormat = null,
                    summary = validation.reason,
                    error = if (validation.isSecurityBlock) AiChatError.InsecureEndpoint(validation.reason)
                    else AiChatError.InvalidRequest(validation.reason)
                )
            }
            is EndpointValidationResult.Valid -> validation.normalizedBaseUrl
        }

        val adapter = CustomProtocolAdapterRegistry.get(provider.protocol)
        val client = CustomEndpointSecurityValidator.createSafeClient(baseClient, provider.timeoutSeconds)
        val diagnostics = mutableListOf<String>()
        validation.warning?.let { diagnostics.add(it) }

        // Step 1: Minimal harmless non-streaming chat completion probe.
        val startedAt = System.currentTimeMillis()
        val basicOutcome = runBasicChatProbe(
            adapter = adapter,
            client = client,
            provider = provider,
            baseUrl = baseUrl,
            modelId = modelId,
            apiKey = apiKey,
            includeSystemPrompt = true
        )
        val latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)

        var systemPromptSupported: Boolean? = null
        val effectiveBasic = if (basicOutcome.success) {
            systemPromptSupported = true
            diagnostics.add("Basic chat succeeded (${latencyMs}ms, format: ${basicOutcome.detectedFormat}).")
            basicOutcome
        } else if (basicOutcome.httpCode == 400 && basicOutcome.detail?.contains("system", ignoreCase = true) == true) {
            // Retry once without a system prompt to detect system-role restriction cleanly.
            val retryNoSys = runBasicChatProbe(
                adapter = adapter,
                client = client,
                provider = provider,
                baseUrl = baseUrl,
                modelId = modelId,
                apiKey = apiKey,
                includeSystemPrompt = false
            )
            if (retryNoSys.success) {
                systemPromptSupported = false
                diagnostics.add("Chat works without system role messages; system prompts disabled for this model.")
            }
            retryNoSys
        } else {
            basicOutcome
        }

        if (!effectiveBasic.success) {
            val isTimeoutOrTransient = effectiveBasic.error is AiChatError.Timeout ||
                effectiveBasic.error is AiChatError.RequestTimeout ||
                effectiveBasic.error is AiChatError.NetworkUnavailable ||
                effectiveBasic.error is AiChatError.DnsFailure ||
                effectiveBasic.error is AiChatError.ServerError
            val authOk = when (effectiveBasic.httpCode) {
                401, 403 -> false
                400, 404, 422 -> true
                else -> null
            }
            val status = if (isTimeoutOrTransient) {
                ModelCompatibilityStatus.UNKNOWN
            } else {
                ModelCompatibilityStatus.INCOMPATIBLE
            }
            val reason = effectiveBasic.detail ?: effectiveBasic.error?.userMessage ?: "Model probe failed."
            diagnostics.add(redact(reason, provider, apiKey))
            return@withContext ModelProbeReport(
                providerId = provider.id,
                modelId = modelId,
                compatibilityStatus = status,
                reachabilityOk = effectiveBasic.reachedServer,
                authOk = authOk,
                textGenerationOk = false,
                streamingSupported = null,
                toolCallingSupported = null,
                jsonOutputSupported = null,
                systemPromptSupported = systemPromptSupported,
                detectedResponseFormat = effectiveBasic.detectedFormat,
                latencyMs = latencyMs,
                summary = redact(reason, provider, apiKey),
                diagnostics = diagnostics,
                error = effectiveBasic.error
            )
        }

        // Step 2: Controlled streaming probe (only if protocol supports streaming).
        val streamingSupported: Boolean? = if (!provider.protocol.supportsStreamingDefault) {
            diagnostics.add("Streaming is not applicable for ${provider.protocol.shortLabel}.")
            false
        } else {
            val streamResult = runStreamingProbe(adapter, client, provider, baseUrl, modelId, apiKey)
            diagnostics.add(streamResult.note)
            streamResult.supported
        }

        // Step 3: Explicit tool-calling probe (only if protocol supports native tool schemas).
        val toolCallingSupported: Boolean? = if (!provider.protocol.supportsNativeToolCalling) {
            false
        } else {
            val toolResult = runToolCallingProbe(adapter, client, provider, baseUrl, modelId, apiKey, systemPromptSupported != false)
            diagnostics.add(toolResult.note)
            toolResult.supported
        }

        // Step 4: JSON-output probe (only if protocol supports JSON mode).
        val jsonOutputSupported: Boolean? = if (!provider.protocol.supportsJsonMode) {
            false
        } else {
            val jsonResult = runJsonOutputProbe(adapter, client, provider, baseUrl, modelId, apiKey, systemPromptSupported != false)
            diagnostics.add(jsonResult.note)
            jsonResult.supported
        }

        val hasUnsupportedOptional = (provider.protocol.supportsStreamingDefault && streamingSupported == false) ||
            (provider.protocol.supportsNativeToolCalling && toolCallingSupported == false) ||
            (provider.protocol.supportsJsonMode && jsonOutputSupported == false) ||
            systemPromptSupported == false

        val status = if (hasUnsupportedOptional) {
            ModelCompatibilityStatus.PARTIAL
        } else {
            ModelCompatibilityStatus.VERIFIED
        }

        val summary = buildString {
            append(if (status == ModelCompatibilityStatus.VERIFIED) "Verified" else "Partially compatible")
            append(" (${latencyMs}ms)")
            val caps = mutableListOf<String>()
            if (streamingSupported == true) caps.add("stream")
            if (toolCallingSupported == true) caps.add("tools")
            if (jsonOutputSupported == true) caps.add("JSON")
            if (caps.isNotEmpty()) append(" • ${caps.joinToString(", ")}")
            val missing = mutableListOf<String>()
            if (provider.protocol.supportsStreamingDefault && streamingSupported == false) missing.add("no stream")
            if (provider.protocol.supportsNativeToolCalling && toolCallingSupported == false) missing.add("no tools")
            if (provider.protocol.supportsJsonMode && jsonOutputSupported == false) missing.add("no JSON mode")
            if (missing.isNotEmpty()) append(" • ${missing.joinToString(", ")}")
        }

        ModelProbeReport(
            providerId = provider.id,
            modelId = modelId,
            compatibilityStatus = status,
            reachabilityOk = true,
            authOk = true,
            textGenerationOk = true,
            streamingSupported = streamingSupported,
            toolCallingSupported = toolCallingSupported,
            jsonOutputSupported = jsonOutputSupported,
            systemPromptSupported = systemPromptSupported,
            detectedResponseFormat = effectiveBasic.detectedFormat,
            latencyMs = latencyMs,
            summary = summary,
            diagnostics = diagnostics
        )
    }

    private fun runBasicChatProbe(
        adapter: CustomProtocolAdapter,
        client: OkHttpClient,
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        modelId: String,
        apiKey: String?,
        includeSystemPrompt: Boolean
    ): BasicProbeOutcome {
        val options = CustomChatRequestOptions(
            modelId = modelId,
            messages = listOf(probeUserMessage("Reply with OK.")),
            systemPrompt = if (includeSystemPrompt) "You are a connectivity check. Reply briefly." else null,
            streaming = false,
            maxOutputTokens = 24,
            temperature = null
        )
        val req = adapter.buildChatRequest(provider, baseUrl, apiKey, options).getOrElse { ex ->
            return BasicProbeOutcome(
                success = false,
                reachedServer = false,
                error = AiChatError.InvalidRequest(redact(ex.message ?: "Invalid request.", provider, apiKey)),
                detail = ex.message
            )
        }
        return try {
            client.newCall(req).execute().use { res ->
                val body = runCatching { res.body?.string() }.getOrNull().orEmpty()
                if (!res.isSuccessful) {
                    val mapped = adapter.mapHttpError(provider, res.code, body, modelId, apiKey)
                    return BasicProbeOutcome(
                        success = false,
                        reachedServer = true,
                        httpCode = res.code,
                        error = mapped,
                        detail = mapped.userMessage
                    )
                }
                val parsed = adapter.parseChatResponse(body, modelId).getOrElse { ex ->
                    val detail = redact(ex.message ?: "Unrecognized response format.", provider, apiKey)
                    return BasicProbeOutcome(
                        success = false,
                        reachedServer = true,
                        httpCode = res.code,
                        error = AiChatError.MalformedResponse(detail),
                        detail = detail
                    )
                }
                if (parsed.text.isBlank() && parsed.toolCalls.isEmpty()) {
                    return BasicProbeOutcome(
                        success = false,
                        reachedServer = true,
                        httpCode = res.code,
                        detectedFormat = parsed.detectedFormat,
                        error = AiChatError.EmptyStream,
                        detail = "Server responded with HTTP ${res.code} but empty text content."
                    )
                }
                BasicProbeOutcome(
                    success = true,
                    reachedServer = true,
                    httpCode = res.code,
                    detectedFormat = parsed.detectedFormat
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val mapped = AiHttpSupport.mapThrowable(t, baseUrl.host, apiKey, isStreaming = false)
            BasicProbeOutcome(
                success = false,
                reachedServer = false,
                error = mapped,
                detail = mapped.userMessage
            )
        }
    }

    private fun runStreamingProbe(
        adapter: CustomProtocolAdapter,
        client: OkHttpClient,
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        modelId: String,
        apiKey: String?
    ): CapabilityProbeResult {
        val options = CustomChatRequestOptions(
            modelId = modelId,
            messages = listOf(probeUserMessage("Reply with OK.")),
            systemPrompt = null,
            streaming = true,
            maxOutputTokens = 24
        )
        val req = adapter.buildChatRequest(provider, baseUrl, apiKey, options).getOrElse {
            return CapabilityProbeResult(null, "Streaming probe skipped: could not build request.")
        }
        return try {
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return if (res.code in setOf(400, 404, 405, 422, 501)) {
                        CapabilityProbeResult(false, "Streaming unsupported (HTTP ${res.code}).")
                    } else {
                        CapabilityProbeResult(null, "Streaming check inconclusive (HTTP ${res.code}).")
                    }
                }
                val contentType = res.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("application/json") && !contentType.contains("text/event-stream")) {
                    return CapabilityProbeResult(false, "Streaming unsupported (server returned standard JSON).")
                }
                val stream = res.body?.byteStream()
                    ?: return CapabilityProbeResult(false, "Streaming returned an empty body.")
                var gotEvent = false
                BufferedReader(InputStreamReader(stream)).use { reader ->
                    var lines = 0
                    while (lines < 40) {
                        val line = reader.readLine() ?: break
                        lines++
                        if (line.startsWith("data:")) {
                            val data = line.removePrefix("data:").trim()
                            val evt = adapter.parseSsePayload(data)
                            if (evt is ParsedSseEvent.Delta || evt is ParsedSseEvent.Done) {
                                gotEvent = true
                                break
                            }
                        }
                    }
                }
                if (gotEvent) {
                    CapabilityProbeResult(true, "Streaming (SSE) verified.")
                } else {
                    CapabilityProbeResult(false, "No valid SSE streaming events detected.")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            CapabilityProbeResult(null, "Streaming check timed out or failed.")
        }
    }

    private fun runToolCallingProbe(
        adapter: CustomProtocolAdapter,
        client: OkHttpClient,
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        modelId: String,
        apiKey: String?,
        includeSystemPrompt: Boolean
    ): CapabilityProbeResult {
        val pingTool = ToolDefinition(
            id = "nova_ping",
            name = "nova_ping",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Returns a short confirmation token for compatibility testing.",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            riskLevel = ToolRiskLevel.LOW,
            requiresUserConfirmation = false,
            parameters = listOf(
                ToolParameter(
                    name = "token",
                    type = ToolParameterType.STRING,
                    description = "Short confirmation token such as ok.",
                    required = true
                )
            )
        )
        val options = CustomChatRequestOptions(
            modelId = modelId,
            messages = listOf(probeUserMessage("Call the nova_ping tool with token=\"ok\".")),
            systemPrompt = if (includeSystemPrompt) "Use the provided tool when asked." else null,
            streaming = false,
            maxOutputTokens = 64,
            tools = listOf(pingTool)
        )
        val req = adapter.buildChatRequest(provider, baseUrl, apiKey, options).getOrElse {
            return CapabilityProbeResult(null, "Tool-calling probe skipped.")
        }
        return try {
            client.newCall(req).execute().use { res ->
                val body = runCatching { res.body?.string() }.getOrNull().orEmpty()
                if (!res.isSuccessful) {
                    return if (res.code in setOf(400, 404, 422, 501)) {
                        CapabilityProbeResult(false, "Tool calling unsupported (HTTP ${res.code}); tool schemas will be omitted.")
                    } else {
                        CapabilityProbeResult(null, "Tool-calling check inconclusive (HTTP ${res.code}).")
                    }
                }
                val parsed = adapter.parseChatResponse(body, modelId).getOrNull()
                    ?: return CapabilityProbeResult(null, "Tool-calling check returned unreadable output.")
                if (parsed.toolCalls.isNotEmpty()) {
                    CapabilityProbeResult(true, "Tool calling verified (structured tool call returned).")
                } else {
                    CapabilityProbeResult(false, "Model accepted tool schema but did not emit a structured tool call.")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            CapabilityProbeResult(null, "Tool-calling check timed out or failed.")
        }
    }

    private fun runJsonOutputProbe(
        adapter: CustomProtocolAdapter,
        client: OkHttpClient,
        provider: CustomProviderConfig,
        baseUrl: HttpUrl,
        modelId: String,
        apiKey: String?,
        includeSystemPrompt: Boolean
    ): CapabilityProbeResult {
        val options = CustomChatRequestOptions(
            modelId = modelId,
            messages = listOf(probeUserMessage("Return strictly valid JSON: {\"ok\": true}")),
            systemPrompt = if (includeSystemPrompt) "Respond only with JSON." else null,
            streaming = false,
            maxOutputTokens = 48,
            jsonMode = true
        )
        val req = adapter.buildChatRequest(provider, baseUrl, apiKey, options).getOrElse {
            return CapabilityProbeResult(null, "JSON-mode probe skipped.")
        }
        return try {
            client.newCall(req).execute().use { res ->
                val body = runCatching { res.body?.string() }.getOrNull().orEmpty()
                if (!res.isSuccessful) {
                    return if (res.code in setOf(400, 404, 422, 501)) {
                        CapabilityProbeResult(false, "JSON mode unsupported (HTTP ${res.code}).")
                    } else {
                        CapabilityProbeResult(null, "JSON-mode check inconclusive (HTTP ${res.code}).")
                    }
                }
                val parsed = adapter.parseChatResponse(body, modelId).getOrNull()
                    ?: return CapabilityProbeResult(null, "JSON-mode check returned unreadable output.")
                val candidate = parsed.text.trim()
                val validJson = candidate.startsWith("{") && runCatching { JSONObject(candidate) }.isSuccess
                if (validJson) {
                    CapabilityProbeResult(true, "JSON output mode verified.")
                } else {
                    CapabilityProbeResult(false, "JSON mode returned non-JSON text.")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            CapabilityProbeResult(null, "JSON-mode check timed out or failed.")
        }
    }

    private fun probeUserMessage(text: String) = ChatMessage(
        id = UUID.randomUUID().toString(),
        conversationId = "probe",
        role = ChatRole.USER,
        content = text,
        timestamp = System.currentTimeMillis()
    )

    private fun redact(input: String, provider: CustomProviderConfig, apiKey: String?): String {
        return SecretRedactor.redactAll(
            input = input,
            explicitSecrets = CustomEndpointSecurityValidator.collectSecretsForRedaction(provider, apiKey),
            customHeaderNames = CustomEndpointSecurityValidator.collectSensitiveHeaderNames(provider)
        )
    }

    private data class BasicProbeOutcome(
        val success: Boolean,
        val reachedServer: Boolean,
        val httpCode: Int? = null,
        val detectedFormat: String? = null,
        val error: AiChatError? = null,
        val detail: String? = null
    )

    private data class CapabilityProbeResult(
        val supported: Boolean?,
        val note: String
    )
}
