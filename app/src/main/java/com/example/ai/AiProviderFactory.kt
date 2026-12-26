package com.example.ai

import com.example.domain.ai.AiProvider
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.CustomProviderRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

data class ResolvedAiTarget(
    val provider: AiProvider,
    val effectiveConfig: AiProviderConfig,
    val apiKey: String?,
    val displayProviderName: String,
    val requiresApiKey: Boolean,
    val isCustom: Boolean,
    val customProviderId: String? = null
)

/**
 * Central provider registry dispatching built-in providers (OpenAI, Gemini, Anthropic)
 * and user-configured Universal Custom Providers without exposing protocol-specific
 * details to ViewModels or Compose screens.
 */
class AiProviderFactory(
    private val openAiProvider: AiProvider = OpenAiProvider(),
    private val geminiProvider: AiProvider = GeminiProvider(),
    private val anthropicProvider: AiProvider = AnthropicProvider(),
    private val customProviderRepository: CustomProviderRepository? = null,
    private val discoveryEngine: CustomModelDiscoveryEngine = CustomModelDiscoveryEngine()
) {
    fun getProvider(type: AiProviderType): AiProvider {
        return when (type) {
            AiProviderType.OPENAI -> openAiProvider
            AiProviderType.GEMINI -> geminiProvider
            AiProviderType.ANTHROPIC -> anthropicProvider
            AiProviderType.FUTURE_LOCAL_LLM -> PlannedProviderStub(type)
        }
    }

    fun getProviderForCustom(
        providerConfig: CustomProviderConfig,
        modelProfile: CustomModelEntry? = null
    ): AiProvider {
        return UniversalCustomProvider(
            customProvider = providerConfig,
            modelProfile = modelProfile,
            discoveryEngine = discoveryEngine
        )
    }

    suspend fun resolveChatTarget(
        config: AiProviderConfig,
        credentialRepository: CredentialRepository
    ): ResolvedAiTarget {
        return resolveTarget(
            config = config,
            customProviderId = config.activeCustomProviderId,
            customModelId = config.activeCustomModelId,
            credentialRepository = credentialRepository
        )
    }

    suspend fun resolveAgentTarget(
        config: AiProviderConfig,
        credentialRepository: CredentialRepository
    ): ResolvedAiTarget {
        val useAgentCustom = !config.agentCustomProviderId.isNullOrBlank() && !config.agentCustomModelId.isNullOrBlank()
        return resolveTarget(
            config = config,
            customProviderId = if (useAgentCustom) config.agentCustomProviderId else config.activeCustomProviderId,
            customModelId = if (useAgentCustom) config.agentCustomModelId else config.activeCustomModelId,
            credentialRepository = credentialRepository
        )
    }

    suspend fun resolveCustomProviderConfig(providerId: String?): CustomProviderConfig? {
        if (providerId.isNullOrBlank()) return null
        return customProviderRepository?.getProvider(providerId)
    }

    suspend fun recordCustomProviderOutcome(
        customProviderId: String?,
        modelId: String?,
        success: Boolean,
        errorDetail: String?
    ) {
        val repo = customProviderRepository ?: return
        if (customProviderId.isNullOrBlank()) return
        val existing = repo.getProvider(customProviderId) ?: return
        val now = System.currentTimeMillis()
        repo.upsertProvider(
            existing.copy(
                lastTestedAt = now,
                lastTestStatus = if (success) {
                    com.example.domain.model.ModelCompatibilityStatus.VERIFIED
                } else {
                    com.example.domain.model.ModelCompatibilityStatus.INCOMPATIBLE
                },
                lastTestError = if (success) null else errorDetail?.take(240),
                updatedAt = now
            )
        )
        if (!modelId.isNullOrBlank()) {
            val existingModel = repo.getModel(customProviderId, modelId)
            if (existingModel != null) {
                repo.upsertModel(
                    existingModel.copy(
                        compatibilityStatus = if (success) {
                            if (existingModel.compatibilityStatus == com.example.domain.model.ModelCompatibilityStatus.PARTIAL) {
                                com.example.domain.model.ModelCompatibilityStatus.PARTIAL
                            } else {
                                com.example.domain.model.ModelCompatibilityStatus.VERIFIED
                            }
                        } else {
                            com.example.domain.model.ModelCompatibilityStatus.INCOMPATIBLE
                        },
                        supportsTextGeneration = if (success) true else existingModel.supportsTextGeneration,
                        lastTestedAt = now,
                        lastTestSummary = if (success) "Verified via live request." else errorDetail?.take(200),
                        updatedAt = now
                    )
                )
            }
        }
    }

    private suspend fun resolveTarget(
        config: AiProviderConfig,
        customProviderId: String?,
        customModelId: String?,
        credentialRepository: CredentialRepository
    ): ResolvedAiTarget {
        val repo = customProviderRepository
        if (repo != null && !customProviderId.isNullOrBlank() && !customModelId.isNullOrBlank()) {
            val custom = repo.getProvider(customProviderId)
            if (custom != null && custom.isEnabled) {
                val modelProfile = repo.getModel(custom.id, customModelId)
                val key = credentialRepository.getCustomApiKey(custom.id)
                val effective = config.copy(
                    providerType = AiProviderType.OPENAI,
                    modelId = customModelId,
                    baseUrl = custom.baseUrl,
                    maxOutputTokens = custom.maxOutputTokens,
                    activeCustomProviderId = custom.id,
                    activeCustomModelId = customModelId
                )
                return ResolvedAiTarget(
                    provider = getProviderForCustom(custom, modelProfile),
                    effectiveConfig = effective,
                    apiKey = key,
                    displayProviderName = custom.displayName,
                    requiresApiKey = custom.authType != CustomAuthType.NONE,
                    isCustom = true,
                    customProviderId = custom.id
                )
            }
        }
        return ResolvedAiTarget(
            provider = getProvider(config.providerType),
            effectiveConfig = config,
            apiKey = credentialRepository.getApiKey(config.providerType),
            displayProviderName = config.providerType.displayName,
            requiresApiKey = config.providerType.supportsDirectApiKey,
            isCustom = false
        )
    }
}

private class PlannedProviderStub(
    override val providerType: AiProviderType
) : AiProvider {
    override suspend fun discoverModels(
        config: AiProviderConfig,
        apiKey: String?
    ): ModelDiscoveryResult {
        val err = AiChatError.UnsupportedProvider(providerType.displayName)
        return ModelDiscoveryResult(success = false, error = err, message = err.userMessage)
    }

    override suspend fun completeChat(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): AiStreamEvent = AiStreamEvent.Failed(AiChatError.UnsupportedProvider(providerType.displayName))

    override fun streamChatCompletion(
        config: AiProviderConfig,
        apiKey: String?,
        messages: List<ChatMessage>
    ): Flow<AiStreamEvent> {
        return flowOf(AiStreamEvent.Failed(AiChatError.UnsupportedProvider(providerType.displayName)))
    }

    override suspend fun testConnection(
        config: AiProviderConfig,
        apiKey: String?
    ): ConnectionTestResult {
        val err = AiChatError.UnsupportedProvider(providerType.displayName)
        return ConnectionTestResult(success = false, message = err.userMessage, error = err)
    }
}
