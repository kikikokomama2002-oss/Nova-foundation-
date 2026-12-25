package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import com.example.data.local.NovaDatabase
import com.example.data.preferences.AppPreferencesDataStore
import com.example.data.preferences.novaPreferencesDataStore
import com.example.data.repository.DataStorePreferencesRepository
import com.example.data.repository.RoomActivityRepository
import com.example.data.repository.RoomConversationRepository
import com.example.data.repository.RoomMemoryRepository
import com.example.data.repository.RoomUsageRepository
import com.example.domain.ai.AiProvider
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.RejectedMemorySignature
import com.example.domain.repository.CredentialRepository
import com.example.memory.LongTermMemoryManager
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.memory.MemoryFilterTab
import com.example.presentation.memory.MemoryScreenContent
import com.example.presentation.memory.MemoryUiState
import com.example.presentation.settings.SettingsScreen
import com.example.presentation.settings.SettingsViewModel
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class Phase5PersistenceAndUiRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun roomMigration1To5_preservesAllLegacyTablesAndExtendsMemories() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_mig_1_5_${System.nanoTime()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastMessagePreview` TEXT NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `deliveryState` TEXT NOT NULL, `errorMessage` TEXT, `modelUsed` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON DELETE CASCADE)")
                        db.execSQL("CREATE INDEX `index_messages_conversationId` ON `messages` (`conversationId`)")
                        db.execSQL("CREATE INDEX `index_messages_timestamp` ON `messages` (`timestamp`)")
                        db.execSQL("CREATE TABLE `tasks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, `errorDetail` TEXT, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE `memories` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE `activity_logs` (`id` TEXT NOT NULL, `action` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `taskId` TEXT, `errorDetail` TEXT, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE INDEX `index_activity_logs_timestamp` ON `activity_logs` (`timestamp`)")
                        db.execSQL("INSERT INTO `memories` VALUES ('legacy_mem', 'Legacy Pref', 'Use dark theme', 'PREFERENCE', 100, 200, 1, 0)")
                        db.execSQL("INSERT INTO `memories` VALUES ('legacy_demo', 'Demo Mem', 'Demo text', 'DEVICE', 100, 200, 0, 1)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()

        val upgraded = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomMemoryRepository(upgraded.memoryDao())
            val all = repo.getAllMemoriesSnapshot()
            assertEquals(2, all.size)

            val legacyPref = all.first { it.id == "legacy_mem" }
            assertEquals(MemoryProvenance.EXPLICIT_USER_STATEMENT, legacyPref.provenance)
            assertEquals(MemoryConfirmationStatus.CONFIRMED, legacyPref.confirmationStatus)
            assertTrue(legacyPref.isPinned)

            val legacyDemo = all.first { it.id == "legacy_demo" }
            assertEquals(MemoryProvenance.DEMO_SEED, legacyDemo.provenance)

            // Verify rejected_memories table works cleanly
            repo.saveRejectedSignature(
                RejectedMemorySignature("hash_1", "bad suggestion", MemoryCategory.PREFERENCE, "No thanks", 500L)
            )
            assertEquals(1, repo.getRejectedSignatures().size)
        } finally {
            upgraded.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun chatViewModel_injectsRelevantMemoryIntoPrompt_andLearnsExplicitPreferences() {
        runBlocking {
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
                .allowMainThreadQueries()
                .build()
            val capturedSystemPrompts = mutableListOf<String>()

            try {
                val prefsStore = AppPreferencesDataStore(ctx.novaPreferencesDataStore)
                val prefsRepo = DataStorePreferencesRepository(prefsStore)
                prefsRepo.updateAiConfig(AiProviderConfig(providerType = AiProviderType.OPENAI))
                prefsRepo.updateAutoExtractMemories(true)

                val memRepo = RoomMemoryRepository(db.memoryDao())
                val manager = LongTermMemoryManager(memRepo, prefsRepo)

                // Pre-save a confirmed preference
                memRepo.upsertMemory(
                    MemoryRecord(
                        id = "pref_style",
                        title = "Answer Format",
                        content = "Respond using concise Kotlin bullet points.",
                        category = MemoryCategory.PREFERENCE,
                        createdAt = 100L,
                        updatedAt = 200L,
                        isPinned = true,
                        provenance = MemoryProvenance.EXPLICIT_USER_STATEMENT,
                        confirmationStatus = MemoryConfirmationStatus.CONFIRMED
                    )
                )

                val fakeProvider = object : AiProvider {
                    override val providerType = AiProviderType.OPENAI
                    override suspend fun discoverModels(config: AiProviderConfig, apiKey: String?) = ModelDiscoveryResult(true, emptyList())
                    override suspend fun completeChat(config: AiProviderConfig, apiKey: String?, messages: List<ChatMessage>) =
                        AiStreamEvent.Completed("Done", config.modelId)
                    override fun streamChatCompletion(config: AiProviderConfig, apiKey: String?, messages: List<ChatMessage>) = flow {
                        capturedSystemPrompts.add(config.systemPrompt)
                        emit(AiStreamEvent.Completed("Here is your Kotlin summary.", config.modelId))
                    }
                    override suspend fun testConnection(config: AiProviderConfig, apiKey: String?) = ConnectionTestResult(true, "ok")
                }

                val creds = object : CredentialRepository {
                    override fun hasApiKey(providerType: AiProviderType) = providerType == AiProviderType.OPENAI
                    override fun getApiKey(providerType: AiProviderType) = if (providerType == AiProviderType.OPENAI) "sk-test-key-123456" else null
                    override fun saveApiKey(providerType: AiProviderType, apiKey: String) = true
                    override fun clearApiKey(providerType: AiProviderType) {}
                    override fun getMaskedHint(providerType: AiProviderType) = "sk-••••"
                    override fun getKeyStorageStatus() = "Test"
                }

                val vm = ChatViewModel(
                    conversationRepository = RoomConversationRepository(db.conversationDao(), db.messageDao()),
                    preferencesRepository = prefsRepo,
                    credentialRepository = creds,
                    activityRepository = RoomActivityRepository(db.activityLogDao()),
                    usageRepository = RoomUsageRepository(db.usageDao()),
                    providerFactory = AiProviderFactory(openAiProvider = fakeProvider),
                    longTermMemoryManager = manager
                )

                vm.sendMessage("Remember that for project NovaPhase5 we use Room database migrations.")
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline &&
                    memRepo.getAllMemoriesSnapshot().none { it.projectId == "NovaPhase5" }
                ) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    delay(40)
                }

                assertTrue(capturedSystemPrompts.isNotEmpty())
                assertTrue(capturedSystemPrompts.first().contains("concise Kotlin bullet points"))
                assertTrue(memRepo.getAllMemoriesSnapshot().any { it.projectId == "NovaPhase5" })

                // Also verify all Phase 5 memory privacy toggles persist via DataStore
                prefsRepo.updateAutoExtractMemories(false)
                prefsRepo.updateRetainTaskExperiences(false)
                prefsRepo.updateMemoryConsolidationEnabled(false)
                val updatedPrefs = prefsRepo.preferencesFlow.first()
                assertFalse(updatedPrefs.autoExtractMemories)
                assertFalse(updatedPrefs.retainTaskExperiences)
                assertFalse(updatedPrefs.memoryConsolidationEnabled)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun memoryScreen_displaysProvenanceTabsSearchConfirmRejectAndConflictActions() {
        val suggested = MemoryRecord(
            id = "m_sugg",
            title = "AI Suggestion",
            content = "Prefer bulleted checklists.",
            category = MemoryCategory.PREFERENCE,
            createdAt = 100L,
            updatedAt = 200L,
            provenance = MemoryProvenance.AI_SUGGESTED_UNCONFIRMED,
            confirmationStatus = MemoryConfirmationStatus.SUGGESTED,
            confidence = 0.70f
        )
        val conflictA = MemoryRecord(
            id = "m_ca",
            title = "Style A",
            content = "Keep responses concise",
            category = MemoryCategory.PREFERENCE,
            createdAt = 100L,
            updatedAt = 200L,
            conflictGroupId = "cg1",
            conflictingMemoryIds = listOf("m_cb"),
            privacyLevel = MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY
        )
        val conflictB = MemoryRecord(
            id = "m_cb",
            title = "Style B",
            content = "Provide detailed responses",
            category = MemoryCategory.PREFERENCE,
            createdAt = 100L,
            updatedAt = 200L,
            conflictGroupId = "cg1",
            conflictingMemoryIds = listOf("m_ca")
        )

        var confirmedId: String? = null
        var rejectedId: String? = null
        var resolvedPair: Pair<String, String>? = null
        var searchEntered = ""

        composeRule.setContent {
            NovaTheme {
                MemoryScreenContent(
                    state = MemoryUiState(
                        selectedTab = MemoryFilterTab.ALL,
                        allMemories = listOf(suggested, conflictA, conflictB),
                        filteredMemories = listOf(suggested, conflictA, conflictB),
                        pendingSuggestionsCount = 1,
                        conflictCount = 2
                    ),
                    onBack = {},
                    onSearchQueryChange = { searchEntered = it },
                    onConfirmMemory = { confirmedId = it },
                    onRejectMemory = { rejectedId = it },
                    onResolveConflictKeep = { keep, discard -> resolvedPair = keep to discard }
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("memory_search_input").performTextInput("concise")
        assertEquals("concise", searchEntered)

        composeRule.onNodeWithTag("memory_confirm_m_sugg").performClick()
        composeRule.onNodeWithTag("memory_reject_m_sugg").performClick()
        assertEquals("m_sugg", confirmedId)
        assertEquals("m_sugg", rejectedId)

        composeRule.onNodeWithTag("memory_list").performScrollToNode(hasTestTag("memory_resolve_keep_m_ca"))
        composeRule.onNodeWithTag("memory_resolve_keep_m_ca").performClick()
        assertEquals("m_ca" to "m_cb", resolvedPair)
    }

    @Test
    fun settingsScreen_togglesMemoryPrivacyAndClearsLongTermMemories() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val prefsState = kotlinx.coroutines.flow.MutableStateFlow(
                com.example.domain.model.AppPreferences(autoExtractMemories = true)
            )
            val prefsRepo = object : com.example.domain.repository.PreferencesRepository {
                override val preferencesFlow = prefsState
                override suspend fun updateThemeMode(mode: com.example.domain.model.AppThemeMode) {}
                override suspend fun updateLanguage(language: com.example.domain.model.AppLanguage) {}
                override suspend fun updateNotificationsEnabled(enabled: Boolean) {}
                override suspend fun updateSaveConversationHistory(enabled: Boolean) {}
                override suspend fun updatePrivacyRedactLogs(enabled: Boolean) {}
                override suspend fun updateAutoExtractMemories(enabled: Boolean) {
                    prefsState.value = prefsState.value.copy(autoExtractMemories = enabled)
                }
                override suspend fun updateRetainTaskExperiences(enabled: Boolean) {
                    prefsState.value = prefsState.value.copy(retainTaskExperiences = enabled)
                }
                override suspend fun updateMemoryConsolidationEnabled(enabled: Boolean) {
                    prefsState.value = prefsState.value.copy(memoryConsolidationEnabled = enabled)
                }
                override suspend fun updateAiConfig(config: AiProviderConfig) {}
                override suspend fun updateVoiceSettings(settings: com.example.domain.model.VoiceSettings) {}
            }
            val memRepo = RoomMemoryRepository(db.memoryDao())
            val manager = LongTermMemoryManager(memRepo, prefsRepo)

            runBlocking {
                memRepo.upsertMemory(
                    MemoryRecord("m_user", "User Pref", "Always use dark mode", MemoryCategory.PREFERENCE, 10L, 20L)
                )
            }

            val vm = SettingsViewModel(
                preferencesRepository = prefsRepo,
                conversationRepository = RoomConversationRepository(db.conversationDao(), db.messageDao()),
                memoryRepository = memRepo,
                activityRepository = RoomActivityRepository(db.activityLogDao()),
                credentialRepository = object : CredentialRepository {
                    override fun hasApiKey(providerType: AiProviderType) = false
                    override fun getApiKey(providerType: AiProviderType): String? = null
                    override fun saveApiKey(providerType: AiProviderType, apiKey: String) = false
                    override fun clearApiKey(providerType: AiProviderType) {}
                    override fun getMaskedHint(providerType: AiProviderType): String? = null
                    override fun getKeyStorageStatus() = "Test"
                },
                usageRepository = RoomUsageRepository(db.usageDao()),
                longTermMemoryManager = manager
            )

            composeRule.setContent {
                NovaTheme {
                    SettingsScreen(viewModel = vm, onBack = {})
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("settings_toggle_auto_extract_memory"))
            composeRule.onNodeWithTag("settings_toggle_auto_extract_memory").performClick()
            composeRule.waitUntil(3_000L) { !prefsState.value.autoExtractMemories }
            assertFalse(prefsState.value.autoExtractMemories)

            composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("settings_clear_memories_button"))
            composeRule.onNodeWithTag("settings_clear_memories_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_clear_memories_confirm").performClick()
            composeRule.waitUntil(5_000L) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                vm.uiState.value.feedbackMessage?.contains("cleared", ignoreCase = true) == true
            }
            assertTrue(runBlocking { memRepo.getAllMemoriesSnapshot() }.isEmpty())

            composeRule.onNodeWithTag("settings_list").performScrollToNode(hasText("NOVA • AI Phone Operator"))
            composeRule.onNodeWithText("NOVA • AI Phone Operator").assertIsDisplayed()
        } finally {
            db.close()
        }
    }
}
