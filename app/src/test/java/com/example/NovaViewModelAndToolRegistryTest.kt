package com.example

import com.example.ai.AiProviderFactory
import com.example.data.repository.ToolRegistryRepository
import com.example.domain.ai.AiProvider
import com.example.domain.ai.ContextWindowTrimmer
import com.example.domain.model.ActivityLog
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.Conversation
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MessageDeliveryState
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.NovaTask
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.UsageMetadata
import com.example.domain.model.UsageRecord
import com.example.domain.model.UsageSummary
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.UsageRepository
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.memory.MemoryViewModel
import com.example.presentation.tasks.TasksViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class NovaViewModelAndToolRegistryTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `tool registry denies unknown tools and marks Phase 2 tools as not implemented`() = runTest {
        val registry = ToolRegistryRepository()
        val unknownResult = registry.execute(
            ToolExecutionRequest("exec_shell_cmd", mapOf("cmd" to "rm -rf /"), null)
        )
        assertTrue(unknownResult is ToolExecutionResult.Denied)

        val appControlResult = registry.execute(
            ToolExecutionRequest("app_control", mapOf("package" to "com.android.settings"), null)
        )
        assertTrue(appControlResult is ToolExecutionResult.NotImplemented)
    }

    @Test
    fun `provider factory dispatches OpenAI, Gemini, Anthropic, and planned local stub`() {
        val openAi = StubAiProvider(AiProviderType.OPENAI)
        val gemini = StubAiProvider(AiProviderType.GEMINI)
        val anthropic = StubAiProvider(AiProviderType.ANTHROPIC)
        val factory = AiProviderFactory(openAi, gemini, anthropic)

        assertEquals(openAi, factory.getProvider(AiProviderType.OPENAI))
        assertEquals(gemini, factory.getProvider(AiProviderType.GEMINI))
        assertEquals(anthropic, factory.getProvider(AiProviderType.ANTHROPIC))
        assertEquals(AiProviderType.FUTURE_LOCAL_LLM, factory.getProvider(AiProviderType.FUTURE_LOCAL_LLM).providerType)
    }

    @Test
    fun `context window trimmer keeps chronological SENT user-assistant turns and starts with user`() {
        val raw = listOf(
            ChatMessage("1", "c", ChatRole.ASSISTANT, "orphan assistant", 10L),
            ChatMessage("2", "c", ChatRole.USER, "first user", 20L),
            ChatMessage("3", "c", ChatRole.ASSISTANT, "first answer", 30L),
            ChatMessage("4", "c", ChatRole.SYSTEM, "internal", 35L),
            ChatMessage("5", "c", ChatRole.ASSISTANT, "broken", 40L, MessageDeliveryState.ERROR, "boom"),
            ChatMessage("6", "c", ChatRole.USER, "   ", 45L),
            ChatMessage("7", "c", ChatRole.USER, "second user", 50L),
            ChatMessage("8", "c", ChatRole.ASSISTANT, "second answer", 60L),
            ChatMessage("9", "c", ChatRole.USER, "third user", 70L)
        )

        val full = ContextWindowTrimmer.prepareMessagesForProvider(raw, maxMessages = 20)
        assertEquals(listOf("2", "3", "7", "8", "9"), full.map { it.id })

        val trimmed = ContextWindowTrimmer.prepareMessagesForProvider(raw, maxMessages = 2)
        // Taking last 2 gives [8 (assistant), 9 (user)]; leading assistant is dropped so first is user
        assertEquals(listOf("9"), trimmed.map { it.id })
    }

    @Test
    fun `chat viewmodel blocks missing key cleanly and records failed usage`() = runTest {
        val convRepo = FakeConversationRepository()
        val prefsRepo = FakePreferencesRepository()
        val credRepo = FakeCredentialRepository()
        val activityRepo = FakeActivityRepository()
        val usageRepo = FakeUsageRepository()
        val vm = ChatViewModel(convRepo, prefsRepo, credRepo, activityRepo, usageRepo, AiProviderFactory())

        vm.sendMessage("Check my battery")
        advanceUntilIdle()

        val savedMessages = convRepo.allMessages()
        assertEquals(2, savedMessages.size)
        assertEquals(MessageDeliveryState.ERROR, savedMessages.last().deliveryState)
        assertTrue(activityRepo.entries.any { it.action == "AI Request Blocked" })
        assertEquals(1, usageRepo.records.value.size)
        assertFalse(usageRepo.records.value.first().success)
    }

    @Test
    fun `chat viewmodel streams delta chunks, completes message, and records reported usage`() = runTest {
        val convRepo = FakeConversationRepository()
        val prefsRepo = FakePreferencesRepository()
        val credRepo = FakeCredentialRepository(mapOf(AiProviderType.OPENAI to "sk-validtestkey12345"))
        val activityRepo = FakeActivityRepository()
        val usageRepo = FakeUsageRepository()
        val fakeProvider = StubAiProvider(
            providerType = AiProviderType.OPENAI,
            streamFactory = { _, _, _ ->
                flowOf(
                    AiStreamEvent.Delta("Hello "),
                    AiStreamEvent.Delta("from NOVA"),
                    AiStreamEvent.Completed(
                        fullText = "Hello from NOVA",
                        modelId = "gpt-4o-mini",
                        finishReason = "stop",
                        usage = UsageMetadata(inputTokens = 10, outputTokens = 3, totalTokens = 13)
                    )
                )
            }
        )

        val vm = ChatViewModel(
            convRepo,
            prefsRepo,
            credRepo,
            activityRepo,
            usageRepo,
            AiProviderFactory(openAiProvider = fakeProvider)
        )
        vm.sendMessage("Hi NOVA")
        advanceUntilIdle()

        val assistant = convRepo.allMessages().last()
        assertEquals("Hello from NOVA", assistant.content)
        assertEquals(MessageDeliveryState.SENT, assistant.deliveryState)
        assertEquals(AiProviderType.OPENAI, assistant.providerUsed)
        assertEquals(1, usageRepo.records.value.size)
        val usage = usageRepo.records.value.first()
        assertTrue(usage.success)
        assertEquals(13, usage.totalTokens)
    }

    @Test
    fun `chat viewmodel cancellation preserves partial response with CANCELLED state`() = runTest {
        val convRepo = FakeConversationRepository()
        val prefsRepo = FakePreferencesRepository()
        val credRepo = FakeCredentialRepository(mapOf(AiProviderType.GEMINI to "AIzaValidTestKey12345"))
        val activityRepo = FakeActivityRepository()
        val usageRepo = FakeUsageRepository()
        prefsRepo.updateAiConfig(AiProviderConfig().switchedTo(AiProviderType.GEMINI))

        val hangingProvider = StubAiProvider(
            providerType = AiProviderType.GEMINI,
            streamFactory = { _, _, _ ->
                flow {
                    emit(AiStreamEvent.Delta("Partial "))
                    emit(AiStreamEvent.Delta("output"))
                    awaitCancellation()
                }
            }
        )

        val vm = ChatViewModel(
            convRepo,
            prefsRepo,
            credRepo,
            activityRepo,
            usageRepo,
            AiProviderFactory(geminiProvider = hangingProvider)
        )
        vm.sendMessage("Explain coroutines")
        runCurrent()

        vm.cancelGeneration()
        advanceUntilIdle()

        val assistant = convRepo.allMessages().last()
        assertEquals("Partial output", assistant.content)
        assertEquals(MessageDeliveryState.CANCELLED, assistant.deliveryState)
        assertEquals(AiProviderType.GEMINI, assistant.providerUsed)
        assertTrue(activityRepo.entries.any { it.action == "Generation Cancelled" })
    }

    @Test
    fun `chat viewmodel enables retry for retryable errors and disables retry for invalid credentials`() = runTest {
        val convRepo = FakeConversationRepository()
        val prefsRepo = FakePreferencesRepository()
        val credRepo = FakeCredentialRepository(mapOf(AiProviderType.ANTHROPIC to "sk-ant-testkey12345"))
        val activityRepo = FakeActivityRepository()
        val usageRepo = FakeUsageRepository()
        prefsRepo.updateAiConfig(AiProviderConfig().switchedTo(AiProviderType.ANTHROPIC))

        var attempt = 0
        val provider = StubAiProvider(
            providerType = AiProviderType.ANTHROPIC,
            streamFactory = { _, _, _ ->
                attempt += 1
                when (attempt) {
                    1 -> flowOf(AiStreamEvent.Failed(AiChatError.RateLimited()))
                    2 -> flowOf(AiStreamEvent.Completed("Recovered reply", "claude-3-5-sonnet-latest"))
                    else -> flowOf(AiStreamEvent.Failed(AiChatError.InvalidCredentials("Anthropic Claude")))
                }
            }
        )

        val vm = ChatViewModel(
            convRepo,
            prefsRepo,
            credRepo,
            activityRepo,
            usageRepo,
            AiProviderFactory(anthropicProvider = provider)
        )
        val collectJob = backgroundScope.launch { vm.uiState.collect {} }

        vm.sendMessage("First prompt")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.canRetryLast)
        assertEquals("HTTP_429_RATE_LIMITED", vm.uiState.value.errorDiagnosticCode)

        vm.retryLastPrompt()
        advanceUntilIdle()
        assertEquals("Recovered reply", convRepo.allMessages().last().content)
        assertFalse(vm.uiState.value.canRetryLast)

        vm.sendMessage("Second prompt")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.canRetryLast)
        assertEquals("HTTP_401_INVALID_KEY", vm.uiState.value.errorDiagnosticCode)
        collectJob.cancel()
    }

    @Test
    fun `chat viewmodel edit and resubmit removes trailing turns and switches provider safely`() = runTest {
        val convRepo = FakeConversationRepository()
        val prefsRepo = FakePreferencesRepository()
        val credRepo = FakeCredentialRepository(
            mapOf(
                AiProviderType.OPENAI to "sk-openai123456",
                AiProviderType.GEMINI to "AIzaGemini123456"
            )
        )
        val activityRepo = FakeActivityRepository()
        val usageRepo = FakeUsageRepository()

        val openAi = StubAiProvider(AiProviderType.OPENAI) { _, _, msgs ->
            flowOf(AiStreamEvent.Completed("OpenAI: ${msgs.last().content}", "gpt-4o-mini"))
        }
        val gemini = StubAiProvider(AiProviderType.GEMINI) { _, _, msgs ->
            flowOf(AiStreamEvent.Completed("Gemini: ${msgs.last().content}", "gemini-2.5-flash"))
        }

        val vm = ChatViewModel(
            convRepo,
            prefsRepo,
            credRepo,
            activityRepo,
            usageRepo,
            AiProviderFactory(openAiProvider = openAi, geminiProvider = gemini)
        )
        vm.sendMessage("Original question")
        advanceUntilIdle()
        val userMsg = convRepo.allMessages().first { it.role == ChatRole.USER }
        assertEquals("OpenAI: Original question", convRepo.allMessages().last().content)

        // Switch provider without losing the existing conversation
        prefsRepo.updateAiConfig(AiProviderConfig().switchedTo(AiProviderType.GEMINI))
        vm.submitEditedMessage(userMsg, "Edited question")
        advanceUntilIdle()

        val finalMessages = convRepo.allMessages()
        assertEquals(2, finalMessages.size)
        assertEquals("Edited question", finalMessages[0].content)
        assertEquals("Gemini: Edited question", finalMessages[1].content)
        assertEquals(AiProviderType.GEMINI, finalMessages[1].providerUsed)
        assertEquals(1, convRepo.conversationList().size)
    }

    @Test
    fun `tasks and memory viewmodels filter and mutate state`() = runTest {
        val now = 1_000L
        val taskRepo = FakeTaskRepository(
            listOf(
                NovaTask("1", "A", "Desc", TaskStatus.ACTIVE, "Core", now, now),
                NovaTask("2", "B", "Desc", TaskStatus.FAILED, "Core", now, now)
            )
        )
        val tasksVm = TasksViewModel(taskRepo)
        val collectJob = backgroundScope.launch { tasksVm.uiState.collect {} }
        tasksVm.selectStatus(TaskStatus.FAILED)
        advanceUntilIdle()
        assertEquals(TaskStatus.FAILED, tasksVm.uiState.value.selectedStatus)
        assertEquals(1, tasksVm.uiState.value.filteredTasks.size)
        collectJob.cancel()

        val memRepo = FakeMemoryRepository()
        val memVm = MemoryViewModel(memRepo)
        memVm.saveMemory(null, "Device", "Galaxy S20 FE", MemoryCategory.DEVICE, true)
        advanceUntilIdle()
        assertEquals(1, memRepo.items.value.size)
        val savedId = memRepo.items.value.first().id
        memVm.deleteMemory(savedId)
        advanceUntilIdle()
        assertTrue(memRepo.items.value.isEmpty())
    }

    private class StubAiProvider(
        override val providerType: AiProviderType,
        private val streamFactory: (AiProviderConfig, String?, List<ChatMessage>) -> Flow<AiStreamEvent> = { _, _, _ ->
            flowOf(AiStreamEvent.Completed("OK", providerType.defaultModelId))
        }
    ) : AiProvider {
        override suspend fun discoverModels(config: AiProviderConfig, apiKey: String?): ModelDiscoveryResult =
            ModelDiscoveryResult(success = true, models = emptyList(), message = "OK")

        override suspend fun completeChat(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): AiStreamEvent = AiStreamEvent.Completed("OK", config.modelId)

        override fun streamChatCompletion(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): Flow<AiStreamEvent> = streamFactory(config, apiKey, messages)

        override suspend fun testConnection(config: AiProviderConfig, apiKey: String?): ConnectionTestResult =
            ConnectionTestResult(true, "OK")
    }

    private class FakeConversationRepository : ConversationRepository {
        private val conversations = MutableStateFlow<List<Conversation>>(emptyList())
        private val messages = MutableStateFlow<List<ChatMessage>>(emptyList())

        fun allMessages(): List<ChatMessage> = messages.value.sortedBy { it.timestamp }
        fun conversationList(): List<Conversation> = conversations.value

        override fun observeConversations(): Flow<List<Conversation>> = conversations
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> =
            messages.map { list -> list.filter { it.conversationId == conversationId }.sortedBy { it.timestamp } }

        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> =
            messages.value.filter { it.conversationId == conversationId }.sortedBy { it.timestamp }

        override suspend fun createConversation(
            title: String,
            providerType: AiProviderType,
            modelId: String
        ): Conversation {
            val conv = Conversation(UUID.randomUUID().toString(), title, providerType, modelId, 0L, 0L)
            conversations.value = conversations.value + conv
            return conv
        }

        override suspend fun updateConversationTitle(conversationId: String, title: String) {
            conversations.value = conversations.value.map {
                if (it.id == conversationId) it.copy(title = title) else it
            }
        }

        override suspend fun updateConversationProvider(
            conversationId: String,
            providerType: AiProviderType,
            modelId: String
        ) {
            conversations.value = conversations.value.map {
                if (it.id == conversationId) it.copy(providerType = providerType, modelId = modelId) else it
            }
        }

        override suspend fun upsertMessage(message: ChatMessage) {
            val filtered = messages.value.filterNot { it.id == message.id }
            messages.value = filtered + message
        }

        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {
            messages.value = messages.value.filterNot {
                it.conversationId == conversationId && it.timestamp > timestampExclusive
            }
        }

        override suspend fun deleteConversation(conversationId: String) {
            conversations.value = conversations.value.filterNot { it.id == conversationId }
            messages.value = messages.value.filterNot { it.conversationId == conversationId }
        }

        override suspend fun deleteAllConversations() {
            conversations.value = emptyList()
            messages.value = emptyList()
        }
    }

    private class FakeUsageRepository : UsageRepository {
        val records = MutableStateFlow<List<UsageRecord>>(emptyList())
        override fun observeUsageRecords(): Flow<List<UsageRecord>> = records
        override fun observeUsageSummary(): Flow<UsageSummary> = records.map { list ->
            UsageSummary(
                totalRequests = list.size,
                successfulRequests = list.count { it.success },
                failedRequests = list.count { !it.success },
                reportedInputTokens = list.sumOf { it.inputTokens ?: 0 },
                reportedOutputTokens = list.sumOf { it.outputTokens ?: 0 },
                reportedTotalTokens = list.sumOf { it.totalTokens ?: 0 },
                requestsWithReportedUsage = list.count {
                    it.inputTokens != null || it.outputTokens != null || it.totalTokens != null
                }
            )
        }

        override suspend fun recordUsage(record: UsageRecord) {
            records.value = records.value + record
        }

        override suspend fun clearAll() {
            records.value = emptyList()
        }
    }

    private class FakePreferencesRepository : PreferencesRepository {
        private val state = MutableStateFlow(AppPreferences())
        override val preferencesFlow: Flow<AppPreferences> = state
        override suspend fun updateThemeMode(mode: AppThemeMode) {}
        override suspend fun updateLanguage(language: AppLanguage) {}
        override suspend fun updateNotificationsEnabled(enabled: Boolean) {}
        override suspend fun updateSaveConversationHistory(enabled: Boolean) {}
        override suspend fun updatePrivacyRedactLogs(enabled: Boolean) {}
        override suspend fun updateAiConfig(config: AiProviderConfig) {
            state.value = state.value.copy(aiConfig = config)
        }
        override suspend fun updateVoiceSettings(settings: VoiceSettings) {}
    }

    private class FakeCredentialRepository(
        initial: Map<AiProviderType, String> = emptyMap()
    ) : CredentialRepository {
        private val store = initial.toMutableMap()
        override fun hasApiKey(providerType: AiProviderType): Boolean = !store[providerType].isNullOrBlank()
        override fun getApiKey(providerType: AiProviderType): String? = store[providerType]
        override fun saveApiKey(providerType: AiProviderType, apiKey: String): Boolean {
            store[providerType] = apiKey
            return true
        }
        override fun clearApiKey(providerType: AiProviderType) {
            store.remove(providerType)
        }
        override fun getMaskedHint(providerType: AiProviderType): String? = store[providerType]?.let { "••••" }
        override fun getKeyStorageStatus(): String = "Test Store"
    }

    private class FakeActivityRepository : ActivityRepository {
        val entries = mutableListOf<ActivityLog>()
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(entries)
        override suspend fun log(entry: ActivityLog) { entries.add(entry) }
        override suspend fun clearAll() { entries.clear() }
    }

    private class FakeTaskRepository(initial: List<NovaTask>) : TaskRepository {
        private val tasks = MutableStateFlow(initial)
        override fun observeTasks(): Flow<List<NovaTask>> = tasks
        override suspend fun upsertTask(task: NovaTask) { tasks.value = tasks.value + task }
        override suspend fun updateTaskStatus(taskId: String, status: TaskStatus, errorDetail: String?) {}
        override suspend fun deleteTask(taskId: String) { tasks.value = tasks.value.filterNot { it.id == taskId } }
    }

    private class FakeMemoryRepository : MemoryRepository {
        val items = MutableStateFlow<List<MemoryRecord>>(emptyList())
        override fun observeMemories(): Flow<List<MemoryRecord>> = items
        override suspend fun upsertMemory(record: MemoryRecord) {
            items.value = items.value.filterNot { it.id == record.id } + record
        }
        override suspend fun deleteMemory(id: String) {
            items.value = items.value.filterNot { it.id == id }
        }
        override suspend fun deleteAllMemories() { items.value = emptyList() }
    }
}
