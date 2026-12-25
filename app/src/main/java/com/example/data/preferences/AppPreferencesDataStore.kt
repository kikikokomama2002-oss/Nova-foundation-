package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ProviderEndpointSettings
import com.example.domain.model.VoiceInputEngine
import com.example.domain.model.VoiceSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

val Context.novaPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "nova_app_preferences"
)

class AppPreferencesDataStore(
    private val dataStore: DataStore<Preferences>
) {
    val preferencesFlow: Flow<AppPreferences> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(androidx.datastore.preferences.core.emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            val themeMode = prefs[KEY_THEME_MODE]
                ?.let { name -> AppThemeMode.entries.find { it.name == name } }
                ?: AppThemeMode.OBSIDIAN_DARK

            val language = prefs[KEY_LANGUAGE]
                ?.let { code -> AppLanguage.entries.find { it.code == code } }
                ?: AppLanguage.ENGLISH

            val activeProvider = AiProviderType.fromStorageName(prefs[KEY_AI_PROVIDER])

            val perProvider = buildMap {
                listOf(
                    AiProviderType.OPENAI,
                    AiProviderType.GEMINI,
                    AiProviderType.ANTHROPIC
                ).forEach { type ->
                    val legacyModel = if (type == AiProviderType.OPENAI) prefs[KEY_AI_MODEL_ID] else null
                    val legacyUrl = if (type == AiProviderType.OPENAI) prefs[KEY_AI_BASE_URL] else null
                    val model = prefs[modelKeyFor(type)] ?: legacyModel ?: type.defaultModelId
                    val url = prefs[baseUrlKeyFor(type)] ?: legacyUrl ?: type.defaultBaseUrl
                    val maxTokens = prefs[maxTokensKeyFor(type)]
                        ?: AiProviderConfig.DEFAULT_MAX_OUTPUT_TOKENS
                    put(type, ProviderEndpointSettings(model, url, maxTokens))
                }
            }

            val activeEndpoint = perProvider[activeProvider] ?: ProviderEndpointSettings(
                modelId = prefs[KEY_AI_MODEL_ID] ?: activeProvider.defaultModelId,
                baseUrl = prefs[KEY_AI_BASE_URL] ?: activeProvider.defaultBaseUrl,
                maxOutputTokens = AiProviderConfig.DEFAULT_MAX_OUTPUT_TOKENS
            )

            val voiceEngine = prefs[KEY_VOICE_ENGINE]
                ?.let { name -> VoiceInputEngine.entries.find { it.name == name } }
                ?: VoiceInputEngine.ANDROID_SPEECH

            AppPreferences(
                themeMode = themeMode,
                language = language,
                notificationsEnabled = prefs[KEY_NOTIFICATIONS_ENABLED] ?: false,
                saveConversationHistory = prefs[KEY_SAVE_HISTORY] ?: true,
                privacyRedactLogs = prefs[KEY_REDACT_LOGS] ?: true,
                autoExtractMemories = prefs[KEY_AUTO_EXTRACT_MEMORIES] ?: true,
                retainTaskExperiences = prefs[KEY_RETAIN_TASK_EXPERIENCES] ?: true,
                memoryConsolidationEnabled = prefs[KEY_MEMORY_CONSOLIDATION_ENABLED] ?: true,
                backgroundExecutionEnabled = prefs[KEY_BACKGROUND_EXECUTION_ENABLED] ?: true,
                proactiveSuggestionsEnabled = prefs[KEY_PROACTIVE_SUGGESTIONS_ENABLED] ?: true,
                aiConfig = AiProviderConfig(
                    providerType = activeProvider,
                    modelId = activeEndpoint.modelId,
                    baseUrl = activeEndpoint.baseUrl,
                    streamingEnabled = prefs[KEY_AI_STREAMING] ?: true,
                    maxOutputTokens = activeEndpoint.maxOutputTokens,
                    maxContextMessages = prefs[KEY_AI_MAX_CONTEXT]
                        ?: AiProviderConfig.DEFAULT_MAX_CONTEXT_MESSAGES,
                    systemPrompt = prefs[KEY_AI_SYSTEM_PROMPT] ?: AiProviderConfig.DEFAULT_SYSTEM_PROMPT,
                    perProviderSettings = perProvider,
                    activeCustomProviderId = prefs[KEY_CUSTOM_CHAT_PROVIDER_ID]?.takeIf { it.isNotBlank() },
                    activeCustomModelId = prefs[KEY_CUSTOM_CHAT_MODEL_ID]?.takeIf { it.isNotBlank() },
                    agentCustomProviderId = prefs[KEY_CUSTOM_AGENT_PROVIDER_ID]?.takeIf { it.isNotBlank() },
                    agentCustomModelId = prefs[KEY_CUSTOM_AGENT_MODEL_ID]?.takeIf { it.isNotBlank() }
                ),
                voiceSettings = VoiceSettings(
                    speechInputEngine = voiceEngine,
                    ttsEnabled = prefs[KEY_TTS_ENABLED] ?: false,
                    ttsSpeechRate = prefs[KEY_TTS_RATE] ?: 1.0f,
                    wakeWordEnabled = prefs[KEY_WAKE_WORD] ?: false,
                    autoReadResponses = prefs[KEY_AUTO_READ] ?: false,
                    languageCode = prefs[KEY_VOICE_LANGUAGE] ?: "en-US"
                )
            )
        }

    suspend fun setThemeMode(mode: AppThemeMode) {
        dataStore.edit { it[KEY_THEME_MODE] = mode.name }
    }

    suspend fun setLanguage(language: AppLanguage) {
        dataStore.edit { it[KEY_LANGUAGE] = language.code }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_NOTIFICATIONS_ENABLED] = enabled }
    }

    suspend fun setSaveConversationHistory(enabled: Boolean) {
        dataStore.edit { it[KEY_SAVE_HISTORY] = enabled }
    }

    suspend fun setPrivacyRedactLogs(enabled: Boolean) {
        dataStore.edit { it[KEY_REDACT_LOGS] = enabled }
    }

    suspend fun setAutoExtractMemories(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_EXTRACT_MEMORIES] = enabled }
    }

    suspend fun setRetainTaskExperiences(enabled: Boolean) {
        dataStore.edit { it[KEY_RETAIN_TASK_EXPERIENCES] = enabled }
    }

    suspend fun setMemoryConsolidationEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_MEMORY_CONSOLIDATION_ENABLED] = enabled }
    }

    suspend fun setBackgroundExecutionEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_BACKGROUND_EXECUTION_ENABLED] = enabled }
    }

    suspend fun setProactiveSuggestionsEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_PROACTIVE_SUGGESTIONS_ENABLED] = enabled }
    }

    suspend fun setAiConfig(config: AiProviderConfig) {
        dataStore.edit {
            it[KEY_AI_PROVIDER] = config.providerType.name
            it[KEY_AI_STREAMING] = config.streamingEnabled
            it[KEY_AI_MAX_CONTEXT] = config.maxContextMessages
            it[KEY_AI_SYSTEM_PROMPT] = config.systemPrompt

            // Save legacy keys synced for active provider and isolated keys per provider
            it[KEY_AI_MODEL_ID] = config.modelId.trim()
            it[KEY_AI_BASE_URL] = config.baseUrl.trim()

            val merged = config.perProviderSettings.toMutableMap()
            if (config.providerType.supportsDirectApiKey) {
                merged[config.providerType] = ProviderEndpointSettings(
                    modelId = config.modelId.trim().ifEmpty { config.providerType.defaultModelId },
                    baseUrl = config.baseUrl.trim().ifEmpty { config.providerType.defaultBaseUrl },
                    maxOutputTokens = config.maxOutputTokens
                )
            }
            merged.forEach { (type, endpoint) ->
                if (type.supportsDirectApiKey) {
                    it[modelKeyFor(type)] = endpoint.modelId.trim().ifEmpty { type.defaultModelId }
                    it[baseUrlKeyFor(type)] = endpoint.baseUrl.trim().ifEmpty { type.defaultBaseUrl }
                    it[maxTokensKeyFor(type)] = endpoint.maxOutputTokens
                }
            }

            if (config.activeCustomProviderId.isNullOrBlank()) {
                it.remove(KEY_CUSTOM_CHAT_PROVIDER_ID)
            } else {
                it[KEY_CUSTOM_CHAT_PROVIDER_ID] = config.activeCustomProviderId
            }
            if (config.activeCustomModelId.isNullOrBlank()) {
                it.remove(KEY_CUSTOM_CHAT_MODEL_ID)
            } else {
                it[KEY_CUSTOM_CHAT_MODEL_ID] = config.activeCustomModelId
            }
            if (config.agentCustomProviderId.isNullOrBlank()) {
                it.remove(KEY_CUSTOM_AGENT_PROVIDER_ID)
            } else {
                it[KEY_CUSTOM_AGENT_PROVIDER_ID] = config.agentCustomProviderId
            }
            if (config.agentCustomModelId.isNullOrBlank()) {
                it.remove(KEY_CUSTOM_AGENT_MODEL_ID)
            } else {
                it[KEY_CUSTOM_AGENT_MODEL_ID] = config.agentCustomModelId
            }
        }
    }

    suspend fun setVoiceSettings(settings: VoiceSettings) {
        dataStore.edit {
            it[KEY_VOICE_ENGINE] = settings.speechInputEngine.name
            it[KEY_TTS_ENABLED] = settings.ttsEnabled
            it[KEY_TTS_RATE] = settings.ttsSpeechRate
            it[KEY_WAKE_WORD] = settings.wakeWordEnabled
            it[KEY_AUTO_READ] = settings.autoReadResponses
            it[KEY_VOICE_LANGUAGE] = settings.languageCode
        }
    }

    companion object {
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_LANGUAGE = stringPreferencesKey("language")
        private val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        private val KEY_SAVE_HISTORY = booleanPreferencesKey("save_history")
        private val KEY_REDACT_LOGS = booleanPreferencesKey("redact_logs")
        private val KEY_AUTO_EXTRACT_MEMORIES = booleanPreferencesKey("auto_extract_memories")
        private val KEY_RETAIN_TASK_EXPERIENCES = booleanPreferencesKey("retain_task_experiences")
        private val KEY_MEMORY_CONSOLIDATION_ENABLED = booleanPreferencesKey("memory_consolidation_enabled")
        private val KEY_BACKGROUND_EXECUTION_ENABLED = booleanPreferencesKey("background_execution_enabled")
        private val KEY_PROACTIVE_SUGGESTIONS_ENABLED = booleanPreferencesKey("proactive_suggestions_enabled")
        private val KEY_AI_PROVIDER = stringPreferencesKey("ai_provider")
        private val KEY_AI_MODEL_ID = stringPreferencesKey("ai_model_id")
        private val KEY_AI_BASE_URL = stringPreferencesKey("ai_base_url")
        private val KEY_AI_STREAMING = booleanPreferencesKey("ai_streaming")
        private val KEY_AI_MAX_CONTEXT = intPreferencesKey("ai_max_context")
        private val KEY_AI_SYSTEM_PROMPT = stringPreferencesKey("ai_system_prompt")
        private val KEY_CUSTOM_CHAT_PROVIDER_ID = stringPreferencesKey("custom_chat_provider_id")
        private val KEY_CUSTOM_CHAT_MODEL_ID = stringPreferencesKey("custom_chat_model_id")
        private val KEY_CUSTOM_AGENT_PROVIDER_ID = stringPreferencesKey("custom_agent_provider_id")
        private val KEY_CUSTOM_AGENT_MODEL_ID = stringPreferencesKey("custom_agent_model_id")
        private val KEY_VOICE_ENGINE = stringPreferencesKey("voice_engine")
        private val KEY_TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        private val KEY_TTS_RATE = floatPreferencesKey("tts_rate")
        private val KEY_WAKE_WORD = booleanPreferencesKey("wake_word")
        private val KEY_AUTO_READ = booleanPreferencesKey("auto_read")
        private val KEY_VOICE_LANGUAGE = stringPreferencesKey("voice_language")

        private fun modelKeyFor(type: AiProviderType) =
            stringPreferencesKey("ai_model_${type.name.lowercase()}")

        private fun baseUrlKeyFor(type: AiProviderType) =
            stringPreferencesKey("ai_base_url_${type.name.lowercase()}")

        private fun maxTokensKeyFor(type: AiProviderType) =
            intPreferencesKey("ai_max_tokens_${type.name.lowercase()}")
    }
}
