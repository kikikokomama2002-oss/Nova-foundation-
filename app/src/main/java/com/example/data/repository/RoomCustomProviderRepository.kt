package com.example.data.repository

import com.example.data.local.CustomModelDao
import com.example.data.local.CustomModelEntity
import com.example.data.local.CustomProviderDao
import com.example.data.local.CustomProviderEntity
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.repository.CustomProviderRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject

class RoomCustomProviderRepository(
    private val providerDao: CustomProviderDao,
    private val modelDao: CustomModelDao
) : CustomProviderRepository {

    override fun observeProviders(): Flow<List<CustomProviderConfig>> =
        providerDao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getProvidersSnapshot(): List<CustomProviderConfig> =
        providerDao.getAll().map { it.toDomain() }

    override suspend fun getProvider(id: String): CustomProviderConfig? =
        providerDao.getById(id)?.toDomain()

    override suspend fun upsertProvider(config: CustomProviderConfig) {
        providerDao.upsert(config.toEntity())
    }

    override suspend fun deleteProvider(id: String) {
        providerDao.deleteById(id)
    }

    override fun observeAllModels(): Flow<List<CustomModelEntry>> =
        modelDao.observeAll().map { list -> list.map { it.toDomain() } }

    override fun observeModelsForProvider(providerId: String): Flow<List<CustomModelEntry>> =
        modelDao.observeForProvider(providerId).map { list -> list.map { it.toDomain() } }

    override suspend fun getModelsForProvider(providerId: String): List<CustomModelEntry> =
        modelDao.getForProvider(providerId).map { it.toDomain() }

    override suspend fun getModel(providerId: String, modelId: String): CustomModelEntry? =
        modelDao.getByProviderAndModelId(providerId, modelId)?.toDomain()

    override suspend fun upsertModel(entry: CustomModelEntry) {
        val existing = modelDao.getByProviderAndModelId(entry.providerId, entry.modelId)
        val mergedId = existing?.id ?: entry.id
        modelDao.upsert(entry.copy(id = mergedId).toEntity())
    }

    override suspend fun upsertModels(entries: List<CustomModelEntry>) {
        if (entries.isEmpty()) return
        val entities = entries.map { entry ->
            val existing = modelDao.getByProviderAndModelId(entry.providerId, entry.modelId)
            if (existing != null) {
                entry.copy(
                    id = existing.id,
                    supportsStreaming = entry.supportsStreaming ?: existing.supportsStreaming,
                    supportsToolCalling = entry.supportsToolCalling ?: existing.supportsToolCalling,
                    supportsJsonOutput = entry.supportsJsonOutput ?: existing.supportsJsonOutput,
                    supportsSystemPrompt = entry.supportsSystemPrompt ?: existing.supportsSystemPrompt,
                    supportsTextGeneration = entry.supportsTextGeneration ?: existing.supportsTextGeneration,
                    contextWindow = entry.contextWindow ?: existing.contextWindow,
                    maxOutputTokens = entry.maxOutputTokens ?: existing.maxOutputTokens,
                    compatibilityStatus = if (existing.compatibilityStatus == ModelCompatibilityStatus.VERIFIED.name ||
                        existing.compatibilityStatus == ModelCompatibilityStatus.PARTIAL.name
                    ) {
                        ModelCompatibilityStatus.fromStorage(existing.compatibilityStatus)
                    } else {
                        entry.compatibilityStatus
                    },
                    lastTestedAt = existing.lastTestedAt ?: entry.lastTestedAt,
                    lastTestSummary = existing.lastTestSummary ?: entry.lastTestSummary,
                    detectedResponseFormat = existing.detectedResponseFormat ?: entry.detectedResponseFormat,
                    customParametersJson = existing.customParametersJson.ifBlank { entry.customParametersJson },
                    isUserAdded = existing.isUserAdded || entry.isUserAdded,
                    createdAt = existing.createdAt
                ).toEntity()
            } else {
                entry.toEntity()
            }
        }
        modelDao.upsertAll(entities)
    }

    override suspend fun deleteModel(id: String) {
        modelDao.deleteById(id)
    }

    override suspend fun clearAll() {
        modelDao.clearAll()
        providerDao.clearAll()
    }

    private fun CustomProviderEntity.toDomain(): CustomProviderConfig {
        return CustomProviderConfig(
            id = id,
            displayName = displayName,
            baseUrl = baseUrl,
            protocol = CustomApiProtocol.fromStorage(protocol),
            authType = CustomAuthType.fromStorage(authType),
            customAuthHeaderName = customAuthHeaderName,
            customHeaders = decodeHeaders(customHeadersJson),
            discoveryEndpointOverride = discoveryEndpointOverride,
            chatEndpointOverride = chatEndpointOverride,
            streamingEndpointOverride = streamingEndpointOverride,
            timeoutSeconds = timeoutSeconds.coerceIn(
                CustomProviderConfig.MIN_TIMEOUT_SECONDS,
                CustomProviderConfig.MAX_TIMEOUT_SECONDS
            ),
            allowInsecureLocalHttp = allowInsecureLocalHttp,
            defaultTemperature = defaultTemperature,
            maxOutputTokens = maxOutputTokens.coerceIn(64, 32768),
            defaultModelId = defaultModelId,
            isEnabled = isEnabled,
            lastTestedAt = lastTestedAt,
            lastTestStatus = ModelCompatibilityStatus.fromStorage(lastTestStatus),
            lastTestError = lastTestError,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun CustomProviderConfig.toEntity(): CustomProviderEntity {
        return CustomProviderEntity(
            id = id,
            displayName = displayName,
            baseUrl = baseUrl,
            protocol = protocol.name,
            authType = authType.name,
            customAuthHeaderName = customAuthHeaderName,
            customHeadersJson = encodeHeaders(customHeaders),
            discoveryEndpointOverride = discoveryEndpointOverride,
            chatEndpointOverride = chatEndpointOverride,
            streamingEndpointOverride = streamingEndpointOverride,
            timeoutSeconds = timeoutSeconds.coerceIn(
                CustomProviderConfig.MIN_TIMEOUT_SECONDS,
                CustomProviderConfig.MAX_TIMEOUT_SECONDS
            ),
            allowInsecureLocalHttp = allowInsecureLocalHttp,
            defaultTemperature = defaultTemperature,
            maxOutputTokens = maxOutputTokens.coerceIn(64, 32768),
            defaultModelId = defaultModelId,
            isEnabled = isEnabled,
            lastTestedAt = lastTestedAt,
            lastTestStatus = lastTestStatus.name,
            lastTestError = lastTestError,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun CustomModelEntity.toDomain(): CustomModelEntry {
        return CustomModelEntry(
            id = id,
            providerId = providerId,
            modelId = modelId,
            displayName = displayName,
            contextWindow = contextWindow,
            maxOutputTokens = maxOutputTokens,
            supportsTextGeneration = supportsTextGeneration,
            supportsStreaming = supportsStreaming,
            supportsToolCalling = supportsToolCalling,
            supportsJsonOutput = supportsJsonOutput,
            supportsSystemPrompt = supportsSystemPrompt,
            compatibilityStatus = ModelCompatibilityStatus.fromStorage(compatibilityStatus),
            discoverySource = runCatching { ModelDiscoverySource.valueOf(discoverySource) }
                .getOrDefault(ModelDiscoverySource.MANUAL_ENTRY),
            lastTestedAt = lastTestedAt,
            lastTestSummary = lastTestSummary,
            detectedResponseFormat = detectedResponseFormat,
            customParametersJson = customParametersJson,
            isUserAdded = isUserAdded,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun CustomModelEntry.toEntity(): CustomModelEntity {
        return CustomModelEntity(
            id = id,
            providerId = providerId,
            modelId = modelId,
            displayName = displayName,
            contextWindow = contextWindow,
            maxOutputTokens = maxOutputTokens,
            supportsTextGeneration = supportsTextGeneration,
            supportsStreaming = supportsStreaming,
            supportsToolCalling = supportsToolCalling,
            supportsJsonOutput = supportsJsonOutput,
            supportsSystemPrompt = supportsSystemPrompt,
            compatibilityStatus = compatibilityStatus.name,
            discoverySource = discoverySource.name,
            lastTestedAt = lastTestedAt,
            lastTestSummary = lastTestSummary,
            detectedResponseFormat = detectedResponseFormat,
            customParametersJson = customParametersJson,
            isUserAdded = isUserAdded,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    private fun encodeHeaders(headers: Map<String, String>): String {
        if (headers.isEmpty()) return "{}"
        val obj = JSONObject()
        headers.forEach { (k, v) ->
            if (k.isNotBlank()) obj.put(k.trim(), v)
        }
        return obj.toString()
    }

    private fun decodeHeaders(json: String): Map<String, String> {
        if (json.isBlank() || json == "{}") return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optString(key, "")
                    if (key.isNotBlank()) put(key, value)
                }
            }
        }.getOrDefault(emptyMap())
    }
}
