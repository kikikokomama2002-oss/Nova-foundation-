package com.example.domain.ai

import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import kotlinx.coroutines.flow.Flow

/**
 * Provider-independent abstraction for conversational AI engines.
 * Implementations must:
 * - Use HTTPS endpoints only.
 * - Authenticate via headers (never query-string API keys).
 * - Never log or leak API keys in exceptions or error messages.
 * - Respect coroutine cancellation and close underlying HTTP calls cleanly.
 */
interface AiProvider {
    val providerType: AiProviderType

    suspend fun discoverModels(
        config: AiProviderConfig,
        apiKey: String?
    ): ModelDiscoveryResult

    suspend fun completeChat(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): AiStreamEvent

    fun streamChatCompletion(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): Flow<AiStreamEvent>

    fun streamChatWithTools(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): Flow<AiStreamEvent> = streamChatCompletion(config, apiKey, messages)

    suspend fun testConnection(
        config: AiProviderConfig,
        apiKey: String?
    ): ConnectionTestResult
}

/**
 * Contract for future Android tool execution.
 * Tools must be explicitly registered and permission-gated.
 * Arbitrary shell or code execution is intentionally disallowed by design.
 */
interface ToolExecutorRegistry {
    fun listRegisteredTools(): List<ToolDefinition>
    fun findTool(toolId: String): ToolDefinition?
    suspend fun execute(request: ToolExecutionRequest): ToolExecutionResult
}
