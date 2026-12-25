package com.example

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiProviderFactory
import com.example.app.NovaAppContainer
import com.example.data.local.NovaDatabase
import com.example.data.preferences.AppPreferencesDataStore
import com.example.data.preferences.novaPreferencesDataStore
import com.example.data.repository.RoomUsageRepository
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.UsageRecord
import com.example.presentation.chat.ChatScreen
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.models.AiModelsScreen
import com.example.presentation.models.AiModelsViewModel
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class Phase2PersistenceAndUiRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `room MIGRATION_1_2 preserves Phase 1 rows and enables usage_records`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_phase2.db"
        context.deleteDatabase(dbName)

        // Create authentic v1 schema and seed Phase 1 rows
        val helperConfig = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, providerType TEXT NOT NULL, modelId TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, lastMessagePreview TEXT NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE TABLE messages (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, role TEXT NOT NULL, content TEXT NOT NULL, timestamp INTEGER NOT NULL, deliveryState TEXT NOT NULL, errorMessage TEXT, modelUsed TEXT, FOREIGN KEY(conversationId) REFERENCES conversations(id) ON DELETE CASCADE)"
                    )
                    db.execSQL("CREATE INDEX index_messages_conversationId ON messages (conversationId)")
                    db.execSQL("CREATE INDEX index_messages_timestamp ON messages (timestamp)")
                    db.execSQL(
                        "CREATE TABLE tasks (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL, status TEXT NOT NULL, category TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, isDemoData INTEGER NOT NULL, errorDetail TEXT)"
                    )
                    db.execSQL(
                        "CREATE TABLE memories (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL, category TEXT NOT NULL, createdAt INTEGER NOT NULL, updatedAt INTEGER NOT NULL, isPinned INTEGER NOT NULL, isDemoData INTEGER NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE TABLE activity_logs (id TEXT NOT NULL PRIMARY KEY, action TEXT NOT NULL, description TEXT NOT NULL, status TEXT NOT NULL, timestamp INTEGER NOT NULL, taskId TEXT, errorDetail TEXT)"
                    )
                    db.execSQL("CREATE INDEX index_activity_logs_timestamp ON activity_logs (timestamp)")
                    db.execSQL(
                        "INSERT INTO conversations VALUES ('c1', 'Legacy Chat', 'FUTURE_GEMINI', 'gemini-2.5-flash', 100, 200, 'Saved')"
                    )
                    db.execSQL(
                        "INSERT INTO messages VALUES ('m1', 'c1', 'USER', 'Keep me safe', 150, 'SENT', NULL, NULL)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(helperConfig)
        helper.writableDatabase.close()

        val upgradedDb = Room.databaseBuilder(context, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val convs = upgradedDb.conversationDao().observeConversations().first()
            assertEquals(1, convs.size)
            assertEquals("Legacy Chat", convs.first().title)
            assertEquals(AiProviderType.GEMINI, AiProviderType.fromStorageName(convs.first().providerType))

            val msgs = upgradedDb.messageDao().getMessagesSnapshot("c1")
            assertEquals(1, msgs.size)
            assertEquals("Keep me safe", msgs.first().content)

            val usageRepo = RoomUsageRepository(upgradedDb.usageDao())
            usageRepo.recordUsage(
                UsageRecord("u1", AiProviderType.GEMINI, "gemini-2.5-flash", 300L, 12, 8, 20, false, true, true)
            )
            usageRepo.recordUsage(
                UsageRecord("u2", AiProviderType.ANTHROPIC, "claude-3-5-sonnet-latest", 400L, null, null, null, false, false, true)
            )
            val summary = usageRepo.observeUsageSummary().first()
            assertEquals(2, summary.totalRequests)
            assertEquals(1, summary.successfulRequests)
            assertEquals(1, summary.failedRequests)
            assertEquals(12, summary.reportedInputTokens)
            assertEquals(8, summary.reportedOutputTokens)
            assertEquals(20, summary.reportedTotalTokens)
            assertEquals(1, summary.requestsWithReportedUsage)
        } finally {
            upgradedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun `preferences datastore persists per-provider models and maps legacy names`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = AppPreferencesDataStore(context.novaPreferencesDataStore)

        val initial = AiProviderConfig()
            .withUpdatedActiveEndpoint("gpt-4.1-mini", "https://api.openai.com/", 900)
        prefs.setAiConfig(initial)

        val switchedGemini = initial.switchedTo(AiProviderType.GEMINI)
            .withUpdatedActiveEndpoint("gemini-2.5-pro", "https://generativelanguage.googleapis.com/", 2048)
        prefs.setAiConfig(switchedGemini)

        val loaded = prefs.preferencesFlow.first().aiConfig
        assertEquals(AiProviderType.GEMINI, loaded.providerType)
        assertEquals("gemini-2.5-pro", loaded.modelId)
        assertEquals("gpt-4.1-mini", loaded.settingsFor(AiProviderType.OPENAI).modelId)
        assertEquals(900, loaded.settingsFor(AiProviderType.OPENAI).maxOutputTokens)

        assertEquals(AiProviderType.GEMINI, AiProviderType.fromStorageName("FUTURE_GEMINI"))
        assertEquals(AiProviderType.ANTHROPIC, AiProviderType.fromStorageName("FUTURE_ANTHROPIC"))
    }

    @Test
    fun `AI Models screen switches providers and displays encrypted key hint and usage card`() {
        val prefsState = kotlinx.coroutines.flow.MutableStateFlow(com.example.domain.model.AppPreferences())
        val inMemoryPrefs = object : com.example.domain.repository.PreferencesRepository {
            override val preferencesFlow = prefsState
            override suspend fun updateThemeMode(mode: com.example.domain.model.AppThemeMode) {}
            override suspend fun updateLanguage(language: com.example.domain.model.AppLanguage) {}
            override suspend fun updateNotificationsEnabled(enabled: Boolean) {}
            override suspend fun updateSaveConversationHistory(enabled: Boolean) {}
            override suspend fun updatePrivacyRedactLogs(enabled: Boolean) {}
            override suspend fun updateAiConfig(config: AiProviderConfig) {
                prefsState.value = prefsState.value.copy(aiConfig = config)
            }
            override suspend fun updateVoiceSettings(settings: com.example.domain.model.VoiceSettings) {}
        }
        val keys = mutableMapOf(AiProviderType.GEMINI to "AIzaStoredDemoKey4321")
        val inMemoryCreds = object : com.example.domain.repository.CredentialRepository {
            override fun hasApiKey(providerType: AiProviderType): Boolean = !keys[providerType].isNullOrBlank()
            override fun getApiKey(providerType: AiProviderType): String? = keys[providerType]
            override fun saveApiKey(providerType: AiProviderType, apiKey: String): Boolean {
                keys[providerType] = apiKey
                return true
            }
            override fun clearApiKey(providerType: AiProviderType) { keys.remove(providerType) }
            override fun getMaskedHint(providerType: AiProviderType): String? =
                keys[providerType]?.let { com.example.security.SecretRedactor.maskForDisplay(it) }
            override fun getKeyStorageStatus(): String = "Test Keystore"
        }
        val inMemoryUsage = object : com.example.domain.repository.UsageRepository {
            override fun observeUsageRecords() = kotlinx.coroutines.flow.flowOf(emptyList<UsageRecord>())
            override fun observeUsageSummary() = kotlinx.coroutines.flow.flowOf(
                com.example.domain.model.UsageSummary(totalRequests = 3, successfulRequests = 2, failedRequests = 1)
            )
            override suspend fun recordUsage(record: UsageRecord) {}
            override suspend fun clearAll() {}
        }
        val inMemoryActivity = object : com.example.domain.repository.ActivityRepository {
            override fun observeActivityLogs() = kotlinx.coroutines.flow.flowOf(emptyList<com.example.domain.model.ActivityLog>())
            override suspend fun log(entry: com.example.domain.model.ActivityLog) {}
            override suspend fun clearAll() {}
        }

        val vm = AiModelsViewModel(
            preferencesRepository = inMemoryPrefs,
            credentialRepository = inMemoryCreds,
            usageRepository = inMemoryUsage,
            activityRepository = inMemoryActivity,
            providerFactory = AiProviderFactory()
        )

        composeTestRule.setContent {
            NovaTheme {
                AiModelsScreen(viewModel = vm, onBack = {})
            }
        }
        composeTestRule.waitForIdle()

        // Switch to Gemini and confirm encrypted masked key hint displays
        composeTestRule.onNodeWithTag("provider_chip_gemini").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            vm.uiState.value.config.providerType == AiProviderType.GEMINI
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Active: Google Gemini").assertIsDisplayed()
        composeTestRule.onNodeWithTag("models_saved_key_hint").assertIsDisplayed()

        // Switch to Anthropic and confirm key input, fetch models button, and usage card render
        composeTestRule.onNodeWithTag("provider_chip_anthropic").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            vm.uiState.value.config.providerType == AiProviderType.ANTHROPIC
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Active: Anthropic Claude").assertIsDisplayed()

        composeTestRule.onNodeWithTag("models_list").performScrollToNode(hasTestTag("models_api_key_input"))
        composeTestRule.onNodeWithTag("models_api_key_input")
            .performTextInput("sk-ant-api03-DemoUiTestKey1234")
        composeTestRule.onNodeWithTag("models_list").performScrollToNode(hasTestTag("models_fetch_button"))
        composeTestRule.onNodeWithTag("models_fetch_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("models_list").performScrollToNode(hasTestTag("models_usage_card"))
        composeTestRule.onNodeWithTag("models_usage_card").assertIsDisplayed()
    }

    @Test
    fun `Chat screen displays active provider pill and missing config state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = NovaAppContainer(context)
        val vm = ChatViewModel(
            conversationRepository = container.conversationRepository,
            preferencesRepository = container.preferencesRepository,
            credentialRepository = container.credentialRepository,
            activityRepository = container.activityRepository,
            usageRepository = container.usageRepository,
            providerFactory = AiProviderFactory()
        )
        var openedModels = false

        composeTestRule.setContent {
            NovaTheme {
                ChatScreen(
                    viewModel = vm,
                    initialDraft = null,
                    snackbarHostState = SnackbarHostState(),
                    onOpenAiModels = { openedModels = true }
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("chat_active_provider_pill").assertIsDisplayed().performClick()
        assertTrue(openedModels)
        composeTestRule.onNodeWithTag("chat_missing_key_card").assertIsDisplayed()
    }
}
