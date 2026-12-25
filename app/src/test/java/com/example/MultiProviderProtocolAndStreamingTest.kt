package com.example

import com.example.ai.AnthropicProvider
import com.example.ai.GeminiProvider
import com.example.ai.OpenAiProvider
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Deterministic HTTP protocol tests using OkHttp Interceptors (no live network or API keys required).
 */
class MultiProviderProtocolAndStreamingTest {

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun sseResponse(request: Request, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream; charset=utf-8")
            .body(body.toResponseBody("text/event-stream".toMediaType()))
            .build()

    private fun readRequestBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun clientWith(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun sampleHistory(): List<ChatMessage> = listOf(
        ChatMessage("m1", "c1", ChatRole.USER, "Hello", 1L),
        ChatMessage("m2", "c1", ChatRole.USER, "Follow up", 2L),
        ChatMessage("m3", "c1", ChatRole.ASSISTANT, "Hi there", 3L),
        ChatMessage("m4", "c1", ChatRole.USER, "Tell me a fact", 4L)
    )

    @Test
    fun `OpenAI streams SSE deltas with usage and retries transient 500 only`() = runTest {
        val secretKey = "sk-proj-OpenAiInterceptorSecret1234"
        val attempts = AtomicInteger(0)
        var capturedAuth: String? = null
        var capturedBody = ""

        val client = clientWith { req ->
            capturedAuth = req.header("Authorization")
            capturedBody = readRequestBody(req)
            if (attempts.incrementAndGet() == 1) {
                jsonResponse(req, 500, """{"error":{"message":"Temporary outage for $secretKey"}}""")
            } else {
                val sse = buildString {
                    appendLine("""data: {"id":"1","model":"gpt-4o-mini","choices":[{"delta":{"content":"Orbit "}}]}""")
                    appendLine("""data: {"id":"1","model":"gpt-4o-mini","choices":[{"delta":{"content":"stable"},"finish_reason":"stop"}]}""")
                    appendLine("""data: {"id":"1","model":"gpt-4o-mini","choices":[],"usage":{"prompt_tokens":12,"completion_tokens":2,"total_tokens":14}}""")
                    appendLine("""data: [DONE]""")
                }
                sseResponse(req, sse)
            }
        }

        val provider = OpenAiProvider(client = client, retryDelayMs = 1L)
        val config = AiProviderConfig(
            providerType = AiProviderType.OPENAI,
            modelId = "gpt-4o-mini",
            baseUrl = "https://api.openai.com/v1/chat/completions",
            streamingEnabled = true
        )
        val events = provider.streamChatCompletion(config, secretKey, sampleHistory()).toList()

        assertEquals(2, attempts.get())
        assertEquals("Bearer $secretKey", capturedAuth)
        assertTrue(capturedBody.contains("include_usage"))
        assertEquals(
            listOf("Orbit ", "stable"),
            events.filterIsInstance<AiStreamEvent.Delta>().map { it.textChunk }
        )
        val completed = events.last() as AiStreamEvent.Completed
        assertEquals("Orbit stable", completed.fullText)
        assertEquals("stop", completed.finishReason)
        assertEquals(14, completed.usage?.totalTokens)
    }

    @Test
    fun `OpenAI does not retry HTTP 401 or billing quota errors and redacts key`() = runTest {
        val secretKey = "sk-proj-NoRetrySecret9876"
        val authAttempts = AtomicInteger(0)
        val provider401 = OpenAiProvider(
            client = clientWith { req ->
                authAttempts.incrementAndGet()
                jsonResponse(req, 401, """{"error":{"message":"Invalid key $secretKey"}}""")
            },
            retryDelayMs = 1L
        )
        val fail401 = provider401.completeChat(AiProviderConfig(), secretKey, sampleHistory()) as AiStreamEvent.Failed
        assertEquals(1, authAttempts.get())
        assertTrue(fail401.error is AiChatError.InvalidCredentials)
        assertFalse(fail401.error.userMessage.contains(secretKey))

        val quotaAttempts = AtomicInteger(0)
        val providerQuota = OpenAiProvider(
            client = clientWith { req ->
                quotaAttempts.incrementAndGet()
                jsonResponse(req, 429, """{"error":{"message":"Insufficient quota, check billing for $secretKey"}}""")
            },
            retryDelayMs = 1L
        )
        val failQuota = providerQuota.completeChat(AiProviderConfig(), secretKey, sampleHistory()) as AiStreamEvent.Failed
        assertEquals(1, quotaAttempts.get())
        assertTrue(failQuota.error is AiChatError.BillingQuotaExceeded)
        assertFalse(failQuota.error.userMessage.contains(secretKey))
    }

    @Test
    fun `Gemini uses x-goog-api-key header, strips duplicate path, discovers models, and streams SSE`() = runTest {
        val secretKey = "AIzaSyGeminiHeaderOnlySecret123456"
        var capturedUrl = ""
        var capturedHeader: String? = null
        var capturedPayload = ""

        val client = clientWith { req ->
            capturedUrl = req.url.toString()
            capturedHeader = req.header("x-goog-api-key")
            when {
                req.url.encodedPath.endsWith("/v1beta/models") -> jsonResponse(
                    req,
                    200,
                    """
                    {
                      "models": [
                        {
                          "name": "models/gemini-2.5-flash",
                          "displayName": "Gemini 2.5 Flash",
                          "inputTokenLimit": 1048576,
                          "outputTokenLimit": 65536,
                          "supportedGenerationMethods": ["generateContent", "streamGenerateContent"]
                        },
                        {
                          "name": "models/text-embedding-004",
                          "displayName": "Embedding",
                          "supportedGenerationMethods": ["embedContent"]
                        }
                      ]
                    }
                    """.trimIndent()
                )

                req.url.encodedPath.contains(":streamGenerateContent") -> {
                    capturedPayload = readRequestBody(req)
                    val sse = buildString {
                        appendLine("""data: {"candidates":[{"content":{"parts":[{"text":"Gemini "}],"role":"model"}}],"modelVersion":"gemini-2.5-flash"}""")
                        appendLine("""data: {"candidates":[{"content":{"parts":[{"text":"active"}],"role":"model"},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":8,"candidatesTokenCount":2,"totalTokenCount":10}}""")
                    }
                    sseResponse(req, sse)
                }

                else -> jsonResponse(
                    req,
                    200,
                    """{"candidates":[{"content":{"parts":[{"text":"Non-stream ok"}],"role":"model"},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3,"totalTokenCount":8}}"""
                )
            }
        }

        val provider = GeminiProvider(client = client, retryDelayMs = 1L)
        val config = AiProviderConfig(
            providerType = AiProviderType.GEMINI,
            modelId = "models/gemini-2.5-flash",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            streamingEnabled = true
        )

        val discovery = provider.discoverModels(config, secretKey)
        assertTrue(discovery.success)
        assertEquals(1, discovery.models.size)
        assertEquals("gemini-2.5-flash", discovery.models.first().modelId)
        assertEquals(1048576, discovery.models.first().contextWindow)
        assertEquals(65536, discovery.models.first().maxOutputTokens)
        assertEquals(true, discovery.models.first().supportsStreaming)
        assertFalse(capturedUrl.contains("key="))
        assertEquals(secretKey, capturedHeader)

        val events = provider.streamChatCompletion(config, secretKey, sampleHistory()).toList()
        assertFalse(capturedUrl.contains("key="))
        assertTrue(capturedUrl.contains("v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))
        assertTrue(capturedPayload.contains("\"system_instruction\""))
        assertTrue(capturedPayload.contains("\"role\":\"model\""))
        // Consecutive user turns ("Hello", "Follow up") merged into single user turn with two parts
        assertTrue(capturedPayload.contains("\"text\":\"Hello\""))
        assertTrue(capturedPayload.contains("\"text\":\"Follow up\""))
        val completed = events.last() as AiStreamEvent.Completed
        assertEquals("Gemini active", completed.fullText)
        assertEquals("STOP", completed.finishReason)
        assertEquals(10, completed.usage?.totalTokens)

        val nonStream = provider.completeChat(config, secretKey, sampleHistory()) as AiStreamEvent.Completed
        assertEquals("Non-stream ok", nonStream.fullText)
        assertEquals(8, nonStream.usage?.totalTokens)
    }

    @Test
    fun `Gemini leaves supportsStreaming null when method not explicitly listed`() = runTest {
        val provider = GeminiProvider(
            client = clientWith { req ->
                jsonResponse(
                    req,
                    200,
                    """{"models":[{"name":"models/gemini-custom","supportedGenerationMethods":["generateContent"]}]}"""
                )
            },
            retryDelayMs = 1L
        )
        val result = provider.discoverModels(AiProviderConfig().switchedTo(AiProviderType.GEMINI), "AIzaTest123456")
        assertTrue(result.success)
        assertNull(result.models.first().supportsStreaming)
    }

    @Test
    fun `Anthropic sends required headers, top-level system, max_tokens, and parses native SSE events`() = runTest {
        val secretKey = "sk-ant-api03-AnthropicSecret12345"
        var capturedApiKey: String? = null
        var capturedVersion: String? = null
        var capturedBody = ""

        val client = clientWith { req ->
            capturedApiKey = req.header("x-api-key")
            capturedVersion = req.header("anthropic-version")
            when {
                req.url.encodedPath.endsWith("/v1/models") -> jsonResponse(
                    req,
                    200,
                    """{"data":[{"id":"claude-3-5-sonnet-latest","display_name":"Claude 3.5 Sonnet"}]}"""
                )

                else -> {
                    capturedBody = readRequestBody(req)
                    if (capturedBody.contains("\"stream\":true")) {
                        val sse = buildString {
                            appendLine("event: message_start")
                            appendLine("""data: {"type":"message_start","message":{"model":"claude-3-5-sonnet-latest","usage":{"input_tokens":15}}}""")
                            appendLine()
                            appendLine("event: content_block_delta")
                            appendLine("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude "}}""")
                            appendLine()
                            appendLine("event: content_block_delta")
                            appendLine("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"ready"}}""")
                            appendLine()
                            appendLine("event: message_delta")
                            appendLine("""data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}""")
                            appendLine()
                            appendLine("event: message_stop")
                            appendLine("""data: {"type":"message_stop"}""")
                        }
                        sseResponse(req, sse)
                    } else {
                        jsonResponse(
                            req,
                            200,
                            """
                            {
                              "id": "msg_1",
                              "model": "claude-3-5-sonnet-latest",
                              "stop_reason": "end_turn",
                              "content": [{"type": "text", "text": "Anthropic non-stream"}],
                              "usage": {"input_tokens": 9, "output_tokens": 6}
                            }
                            """.trimIndent()
                        )
                    }
                }
            }
        }

        val provider = AnthropicProvider(client = client, retryDelayMs = 1L)
        val config = AiProviderConfig(
            providerType = AiProviderType.ANTHROPIC,
            modelId = "claude-3-5-sonnet-latest",
            baseUrl = "https://api.anthropic.com/v1/messages",
            maxOutputTokens = 512,
            streamingEnabled = true
        )

        val discovery = provider.discoverModels(config, secretKey)
        assertTrue(discovery.success)
        assertEquals("claude-3-5-sonnet-latest", discovery.models.first().modelId)
        assertNull(discovery.models.first().contextWindow)
        assertEquals(secretKey, capturedApiKey)
        assertEquals(AnthropicProvider.ANTHROPIC_API_VERSION, capturedVersion)

        val streamEvents = provider.streamChatCompletion(config, secretKey, sampleHistory()).toList()
        assertTrue(capturedBody.contains("\"max_tokens\":512"))
        assertTrue(capturedBody.contains("\"system\":"))
        val completed = streamEvents.last() as AiStreamEvent.Completed
        assertEquals("Claude ready", completed.fullText)
        assertEquals("end_turn", completed.finishReason)
        assertEquals(15, completed.usage?.inputTokens)
        assertEquals(4, completed.usage?.outputTokens)
        assertEquals(19, completed.usage?.totalTokens)

        val nonStream = provider.completeChat(config, secretKey, sampleHistory()) as AiStreamEvent.Completed
        assertEquals("Anthropic non-stream", nonStream.fullText)
        assertEquals(15, nonStream.usage?.totalTokens)
    }

    @Test
    fun `Anthropic SSE error event fails cleanly with partial text preserved`() = runTest {
        val secretKey = "sk-ant-api03-StreamErrSecret99"
        val client = clientWith { req ->
            val sse = buildString {
                appendLine("event: content_block_delta")
                appendLine("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Halfway"}}""")
                appendLine()
                appendLine("event: error")
                appendLine("""data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded key $secretKey"}}""")
            }
            sseResponse(req, sse)
        }
        val provider = AnthropicProvider(client = client, retryDelayMs = 1L)
        val events = provider.streamChatCompletion(
            AiProviderConfig().switchedTo(AiProviderType.ANTHROPIC),
            secretKey,
            sampleHistory()
        ).toList()

        val failed = events.last() as AiStreamEvent.Failed
        assertEquals("Halfway", failed.partialText)
        assertFalse(failed.error.userMessage.contains(secretKey))
    }

    @Test
    fun `maps DNS, timeout, TLS, EOF streaming interruption, and empty streams cleanly`() = runTest {
        val dnsProvider = OpenAiProvider(
            client = clientWith { throw UnknownHostException("api.openai.com") },
            retryDelayMs = 1L
        )
        val dnsErr = dnsProvider.completeChat(AiProviderConfig(), "sk-12345", sampleHistory()) as AiStreamEvent.Failed
        assertTrue(dnsErr.error is AiChatError.DnsFailure)

        val timeoutProvider = OpenAiProvider(
            client = clientWith { throw SocketTimeoutException("timed out") },
            retryDelayMs = 1L
        )
        val timeoutErr = timeoutProvider.completeChat(AiProviderConfig(), "sk-12345", sampleHistory()) as AiStreamEvent.Failed
        assertTrue(timeoutErr.error is AiChatError.Timeout)

        val tlsProvider = OpenAiProvider(
            client = clientWith { throw SSLException("handshake failed") },
            retryDelayMs = 1L
        )
        val tlsErr = tlsProvider.completeChat(AiProviderConfig(), "sk-12345", sampleHistory()) as AiStreamEvent.Failed
        assertTrue(tlsErr.error is AiChatError.TlsFailure)

        val eofProvider = GeminiProvider(
            client = clientWith { throw EOFException("stream closed") },
            retryDelayMs = 1L
        )
        val eofErr = eofProvider.streamChatCompletion(
            AiProviderConfig().switchedTo(AiProviderType.GEMINI),
            "AIza12345",
            sampleHistory()
        ).toList().last() as AiStreamEvent.Failed
        assertTrue(eofErr.error is AiChatError.StreamingInterrupted)

        val emptyProvider = OpenAiProvider(
            client = clientWith { req -> sseResponse(req, "data: [DONE]\n") },
            retryDelayMs = 1L
        )
        val emptyErr = emptyProvider.streamChatCompletion(
            AiProviderConfig(),
            "sk-12345",
            sampleHistory()
        ).toList().last() as AiStreamEvent.Failed
        assertTrue(emptyErr.error is AiChatError.EmptyStream)
    }
}
