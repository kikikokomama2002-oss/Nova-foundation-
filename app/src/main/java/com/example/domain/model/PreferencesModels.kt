package com.example.domain.model

enum class AppThemeMode(val label: String, val subtitle: String) {
    OBSIDIAN_DARK("Obsidian Dark", "NOVA signature ultra-dark surface"),
    MIDNIGHT_SLATE("Midnight Slate", "Deep cool blue-slate dark palette"),
    SYSTEM("System Default", "Follow Android system appearance"),
    LIGHT("Daylight Clean", "High-contrast light surface")
}

enum class AppLanguage(val code: String, val displayName: String) {
    ENGLISH("en", "English"),
    ARABIC("ar", "العربية (Planned)"),
    FRENCH("fr", "Français (Planned)"),
    SPANISH("es", "Español (Planned)")
}

enum class VoiceInputEngine(val label: String) {
    ANDROID_SPEECH("Android Speech Recognizer (Phase 2)"),
    WHISPER_API("OpenAI Whisper API (Phase 2)"),
    DISABLED("Disabled")
}

data class VoiceSettings(
    val speechInputEngine: VoiceInputEngine = VoiceInputEngine.ANDROID_SPEECH,
    val ttsEnabled: Boolean = false,
    val ttsSpeechRate: Float = 1.0f,
    val wakeWordEnabled: Boolean = false,
    val autoReadResponses: Boolean = false,
    val languageCode: String = "en-US"
)

data class AppPreferences(
    val themeMode: AppThemeMode = AppThemeMode.OBSIDIAN_DARK,
    val language: AppLanguage = AppLanguage.ENGLISH,
    val notificationsEnabled: Boolean = false,
    val saveConversationHistory: Boolean = true,
    val privacyRedactLogs: Boolean = true,
    val autoExtractMemories: Boolean = true,
    val retainTaskExperiences: Boolean = true,
    val memoryConsolidationEnabled: Boolean = true,
    val backgroundExecutionEnabled: Boolean = true,
    val proactiveSuggestionsEnabled: Boolean = true,
    val showDemoDataBadges: Boolean = true,
    val aiConfig: AiProviderConfig = AiProviderConfig(),
    val voiceSettings: VoiceSettings = VoiceSettings()
)
