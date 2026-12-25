package com.example

import com.example.ai.OpenAiProvider
import com.example.ai.OpenAiResponseParser
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderType
import com.example.domain.model.ModelDiscoverySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiParserAndErrorTest {

    private val parser = OpenAiResponseParser()

    @Test
    fun `parses valid non-streaming chat completion response with usage and finish reason`() {
        val json = """
            {
              "id": "chatcmpl-123",
              "model": "gpt-4o-mini",
              "choices": [
                {
                  "index": 0,
                  "message": { "role": "assistant", "content": "NOVA systems nominal." },
                  "finish_reason": "stop"
                }
              ],
              "usage": {
                "prompt_tokens": 12,
                "completion_tokens": 4,
                "total_tokens": 16
              }
            }
        """.trimIndent()

        val result = parser.parseChatResponse(json)
        assertTrue(result.isSuccess)
        val parsed = result.getOrThrow()
        assertEquals("NOVA systems nominal.", parsed.content)
        assertEquals("gpt-4o-mini", parsed.modelId)
        assertEquals("stop", parsed.finishReason)
        assertEquals(12, parsed.usage?.inputTokens)
        assertEquals(4, parsed.usage?.outputTokens)
        assertEquals(16, parsed.usage?.totalTokens)
        assertFalse(parsed.usage?.isEstimated ?: true)
    }

    @Test
    fun `returns failure for empty choices response`() {
        val json = """{"id":"chatcmpl-empty","choices":[]}"""
        val result = parser.parseChatResponse(json)
        assertTrue(result.isFailure)
    }

    @Test
    fun `parses SSE delta chunk, usage chunk, and done marker`() {
        val deltaLine =
            """data: {"id":"1","model":"gpt-4o-mini","choices":[{"delta":{"content":"Hello "}}]}"""
        val chunk = parser.parseSseLine(deltaLine).getOrThrow()
        assertNotNull(chunk)
        assertEquals("Hello ", chunk?.deltaText)
        assertFalse(chunk?.isDone == true)

        val usageLine =
            """data: {"id":"1","model":"gpt-4o-mini","choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""
        val usageChunk = parser.parseSseLine(usageLine).getOrThrow()
        assertEquals(15, usageChunk?.usage?.totalTokens)

        val done = parser.parseSseLine("data: [DONE]").getOrThrow()
        assertTrue(done?.isDone == true)
    }

    @Test
    fun `returns failure on malformed SSE json`() {
        val bad = parser.parseSseLine("data: {not-valid-json")
        assertTrue(bad.isFailure)
    }

    @Test
    fun `parses OpenAI models list honestly leaving unknown capabilities null`() {
        val json = """
            {
              "object": "list",
              "data": [
                { "id": "gpt-4o-mini", "owned_by": "openai" },
                { "id": "gpt-4o", "owned_by": "openai" }
              ]
            }
        """.trimIndent()

        val models = parser.parseModelsList(json).getOrThrow()
        assertEquals(2, models.size)
        assertEquals("gpt-4o", models[0].modelId)
        assertEquals(AiProviderType.OPENAI, models[0].providerType)
        assertEquals(ModelDiscoverySource.PROVIDER_API, models[0].discoverySource)
        assertNull(models[0].contextWindow)
        assertNull(models[0].maxOutputTokens)
        assertNull(models[0].supportsStreaming)
        assertNull(models[0].inputModalities)
    }

    @Test
    fun `maps HTTP error codes to typed AiChatError, distinguishes billing quota, and redacts secrets`() {
        val secretKey = "sk-testSecretKey1234567890abcdef"
        assertTrue(parser.mapHttpError(400, """{"error":{"message":"Bad param"}}""", "gpt-4o-mini", secretKey) is AiChatError.InvalidRequest)
        assertTrue(parser.mapHttpError(401, null, "gpt-4o-mini", secretKey) is AiChatError.InvalidCredentials)
        assertTrue(parser.mapHttpError(403, null, "gpt-4o-mini", secretKey) is AiChatError.Forbidden)
        assertTrue(parser.mapHttpError(404, null, "missing-model", secretKey) is AiChatError.ModelNotFound)

        val rateLimitErr = parser.mapHttpError(429, """{"error":{"message":"Rate limit reached"}}""", "gpt-4o-mini", secretKey)
        assertTrue(rateLimitErr is AiChatError.RateLimited)
        assertTrue(rateLimitErr.isRetryable)

        val quotaErr = parser.mapHttpError(429, """{"error":{"message":"You exceeded your current quota, please check your billing."}}""", "gpt-4o-mini", secretKey)
        assertTrue(quotaErr is AiChatError.BillingQuotaExceeded)
        assertFalse(quotaErr.isRetryable)

        val serverErrorBody = """{"error":{"message":"Rejected key $secretKey"}}"""
        val serverErr = parser.mapHttpError(500, serverErrorBody, "gpt-4o-mini", secretKey)
        assertTrue(serverErr is AiChatError.ServerError)
        assertTrue(serverErr.isRetryable)
        assertFalse(serverErr.userMessage.contains(secretKey))
    }

    @Test
    fun `rejects non-HTTPS endpoints and strips duplicate v1 path suffixes`() {
        val provider = OpenAiProvider()
        assertNull(provider.normalizeHttpsBaseUrl("http://api.openai.com/"))
        assertEquals("https://api.openai.com/", provider.normalizeHttpsBaseUrl("https://api.openai.com"))
        assertEquals("https://api.openai.com/", provider.normalizeHttpsBaseUrl("https://api.openai.com/v1"))
        assertEquals("https://api.openai.com/", provider.normalizeHttpsBaseUrl("https://api.openai.com/v1/chat/completions"))
        assertEquals("https://api.openai.com/", provider.normalizeHttpsBaseUrl("https://api.openai.com/v1/models"))
    }
}
