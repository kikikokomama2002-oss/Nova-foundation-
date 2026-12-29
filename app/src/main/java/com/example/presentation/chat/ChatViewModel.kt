package com.example.presentation.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.agent.AgentOrchestrator
import com.example.ai.AiProviderFactory
import com.example.ai.ProviderConnectionTracker
import com.example.domain.model.ActivityLog
import com.example.domain.model.CustomAuthType
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.Conversation
import com.example.domain.model.MessageDeliveryState
import com.example.domain.model.ToolCallProposal
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.UsageMetadata
import com.example.domain.model.UsageRecord
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolExecutionRepository
import com.example.domain.repository.UsageRepository
import com.example.security.SecretRedactor
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class ChatToolActionState {
    AWAITING_APPROVAL,
    RUNNING,
    SUCCEEDED,
    NEEDS_USER_ACTION,
    FAILED,
    DENIED
}

data class ChatToolActionUi(
    val callId: String,
    val toolId: String,
    val toolName: String,
    val riskLevel: ToolRiskLevel,
    val arguments: Map<String, String>,
    val state: ChatToolActionState,
    val summary: String? = null,
    val detail: String? = null
)

data class ChatUiState(
    val conversations: List<Conversation> = emptyList(),
    val activeConversationId: String? = null,
    val activeConversationTitle: String = "New Session",
    val messages: List<ChatMessage> = emptyList(),
    val inputDraft: String = "",
    val isStreaming: Boolean = false,
    val hasApiKey: Boolean = false,
    val aiConfig: AiProviderConfig = AiProviderConfig(),
    val activeProviderDisplayName: String = AiProviderConfig().providerType.displayName,
    val activeProviderShortName: String = AiProviderConfig().providerType.shortName,
    val activeModelId: String = AiProviderConfig().modelId,
    val errorBanner: String? = null,
    val errorDiagnosticCode: String? = null,
    val canRetryLast: Boolean = false,
    val editingMessage: ChatMessage? = null,
    val toolsAvailable: Boolean = false,
    val toolsEnabled: Boolean = true,
    val toolActions: List<ChatToolActionUi> = emptyList(),
    val agentModeAvailable: Boolean = false,
    val agentModeEnabled: Boolean = false,
    val activeAgentRun: AgentRun? = null,
    val activeAgentSteps: List<AgentPlanStep> = emptyList(),
    val appliedMemoryCount: Int = 0
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val conversationRepository: ConversationRepository,
    private val preferencesRepository: PreferencesRepository,
    private val credentialRepository: CredentialRepository,
    private val activityRepository: ActivityRepository,
    private val usageRepository: UsageRepository,
    private val providerFactory: AiProviderFactory,
    private val toolExecutionEngine: ToolExecutionEngine? = null,
    private val commandPlanner: CommandPlanner? = null,
    private val taskRepository: TaskRepository? = null,
    private val toolExecutionRepository: ToolExecutionRepository? = null,
    private val agentOrchestrator: AgentOrchestrator? = null,
    private val longTermMemoryManager: com.example.memory.LongTermMemoryManager? = null,
    private val providerConnectionTracker: ProviderConnectionTracker? = null,
    private val dispatchGateway: com.example.agent.control.ExecutionDispatchGateway? = null
) : ViewModel() {

    private val activeConversationIdFlow = MutableStateFlow<String?>(null)
    private val draftFlow = MutableStateFlow("")
    private val isStreamingFlow = MutableStateFlow(false)
    private val errorBannerFlow = MutableStateFlow<String?>(null)
    private val errorCodeFlow = MutableStateFlow<String?>(null)
    private val failedUserPromptFlow = MutableStateFlow<String?>(null)
    private val editingMessageFlow = MutableStateFlow<ChatMessage?>(null)
    private val credentialRefreshTick = MutableStateFlow(0)
    private val toolsEnabledFlow = MutableStateFlow(toolExecutionEngine != null)
    private val toolActionsFlow = MutableStateFlow<List<ChatToolActionUi>>(emptyList())
    private val agentModeEnabledFlow = MutableStateFlow(false)
    private val activeAgentRunIdFlow = MutableStateFlow<String?>(null)
    private val appliedMemoryCountFlow = MutableStateFlow(0)

    private var activeStreamJob: Job? = null
    private var activeAgentJob: Job? = null
    private val activeRequestToken = AtomicLong(0L)
    private var reportedTerminalAgentRunIds = mutableSetOf<String>()
    private var reportedAgentOutcomeKeys = mutableSetOf<String>()
    private var activeAssistantId: String? = null
    private var activeAssistantTimestamp: Long = 0L
    private var activeConversationForStream: String? = null
    private var activeConfigForStream: AiProviderConfig? = null
    private var activePartialBuffer = StringBuilder()
    private var handledInitialDraft: String? = null

    private val activeMessagesFlow = activeConversationIdFlow.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else conversationRepository.observeMessages(id)
    }

    private val activeAgentRunFlow = activeAgentRunIdFlow.flatMapLatest { runId ->
        if (runId == null || agentOrchestrator == null) flowOf(null)
        else agentOrchestrator.observeRuns().let { runsFlow ->
            combine(runsFlow, flowOf(runId)) { runs, id -> runs.find { it.id == id } }
        }
    }

    private val activeAgentStepsFlow = activeAgentRunIdFlow.flatMapLatest { runId ->
        if (runId == null || agentOrchestrator == null) flowOf(emptyList())
        else agentOrchestrator.observeSteps(runId)
    }

    private val agentSliceFlow = combine(
        agentModeEnabledFlow,
        activeAgentRunFlow,
        activeAgentStepsFlow,
        appliedMemoryCountFlow
    ) { enabled, run, steps, memCount -> AgentChatSlice(enabled, run, steps, memCount) }

    val uiState: StateFlow<ChatUiState> = combine(
        conversationRepository.observeConversations(),
        activeConversationIdFlow,
        activeMessagesFlow,
        preferencesRepository.preferencesFlow,
        combine(
            draftFlow,
            isStreamingFlow,
            errorBannerFlow,
            errorCodeFlow,
            combine(
                failedUserPromptFlow,
                editingMessageFlow,
                credentialRefreshTick,
                toolsEnabledFlow,
                combine(toolActionsFlow, agentSliceFlow) { actions, agent -> actions to agent }
            ) { failed, editing, tick, toolsEnabled, (actions, agent) ->
                ExtraChatSlice(failed, editing, tick, toolsEnabled, actions, agent)
            }
        ) { draft, streaming, error, errCode, extra ->
            TransientChatState(
                draft = draft,
                streaming = streaming,
                error = error,
                errorCode = errCode,
                failedPrompt = extra.failedPrompt,
                editingMessage = extra.editingMessage,
                refreshTick = extra.refreshTick,
                toolsEnabled = extra.toolsEnabled,
                toolActions = extra.toolActions,
                agentSlice = extra.agentSlice
            )
        }
    ) { conversations, selectedId, messages, prefs, transient ->
        val resolvedId = selectedId ?: conversations.firstOrNull()?.id
        val activeConv = conversations.find { it.id == resolvedId }
        val customCfg = if (prefs.aiConfig.isUsingCustomChatProvider) {
            providerFactory.resolveCustomProviderConfig(prefs.aiConfig.activeCustomProviderId.orEmpty())
        } else {
            null
        }
        val hasKey = if (prefs.aiConfig.isUsingCustomChatProvider) {
            val cid = prefs.aiConfig.activeCustomProviderId.orEmpty()
            when {
                customCfg == null -> credentialRepository.hasCustomApiKey(cid)
                customCfg.authType == CustomAuthType.NONE -> true
                else -> credentialRepository.hasCustomApiKey(cid)
            }
        } else {
            prefs.aiConfig.providerType.supportsDirectApiKey &&
                credentialRepository.hasApiKey(prefs.aiConfig.providerType)
        }
        val activeProviderDisplayName = if (prefs.aiConfig.isUsingCustomChatProvider) {
            customCfg?.displayName?.takeIf { it.isNotBlank() } ?: "Custom Provider"
        } else {
            prefs.aiConfig.providerType.displayName
        }
        val activeProviderShortName = if (prefs.aiConfig.isUsingCustomChatProvider) {
            customCfg?.displayName?.takeIf { it.isNotBlank() } ?: "Custom"
        } else {
            prefs.aiConfig.providerType.shortName
        }
        val activeModelId = if (prefs.aiConfig.isUsingCustomChatProvider) {
            prefs.aiConfig.activeCustomModelId?.takeIf { it.isNotBlank() } ?: prefs.aiConfig.modelId
        } else {
            prefs.aiConfig.modelId
        }
        ChatUiState(
            conversations = conversations,
            activeConversationId = resolvedId,
            activeConversationTitle = activeConv?.title ?: "New Session",
            messages = messages,
            inputDraft = transient.draft,
            isStreaming = transient.streaming,
            hasApiKey = hasKey,
            aiConfig = prefs.aiConfig,
            activeProviderDisplayName = activeProviderDisplayName,
            activeProviderShortName = activeProviderShortName,
            activeModelId = activeModelId,
            errorBanner = transient.error,
            errorDiagnosticCode = transient.errorCode,
            canRetryLast = transient.failedPrompt != null && !transient.streaming,
            editingMessage = transient.editingMessage,
            toolsAvailable = toolExecutionEngine != null,
            toolsEnabled = transient.toolsEnabled && toolExecutionEngine != null,
            toolActions = transient.toolActions,
            agentModeAvailable = agentOrchestrator != null,
            agentModeEnabled = transient.agentSlice.enabled && agentOrchestrator != null,
            activeAgentRun = transient.agentSlice.run,
            activeAgentSteps = transient.agentSlice.steps,
            appliedMemoryCount = transient.agentSlice.appliedMemoryCount
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ChatUiState(
            toolsAvailable = toolExecutionEngine != null,
            agentModeAvailable = agentOrchestrator != null
        )
    )

    init {
        viewModelScope.launch {
            val initialList = conversationRepository.observeConversations().first()
            if (activeConversationIdFlow.value == null && initialList.isNotEmpty()) {
                activeConversationIdFlow.value = initialList.first().id
            }
        }
    }

    fun applyInitialDraftIfNew(draft: String?) {
        val clean = draft?.trim().orEmpty()
        if (clean.isEmpty() || clean == handledInitialDraft) return
        handledInitialDraft = clean
        draftFlow.value = clean
    }

    fun refreshCredentials() {
        credentialRefreshTick.value += 1
    }

    fun toggleToolsEnabled() {
        if (toolExecutionEngine == null) return
        toolsEnabledFlow.value = !toolsEnabledFlow.value
    }

    fun toggleAgentMode() {
        if (agentOrchestrator == null) return
        agentModeEnabledFlow.value = !agentModeEnabledFlow.value
    }

    fun dismissActiveAgentCard() {
        activeAgentRunIdFlow.value = null
    }

    fun clearToolActions() {
        toolActionsFlow.value = emptyList()
    }

    fun updateDraft(text: String) {
        draftFlow.value = text
    }

    fun beginEditMessage(message: ChatMessage) {
        if (message.role != ChatRole.USER || isStreamingFlow.value) return
        editingMessageFlow.value = message
    }

    fun cancelEditMessage() {
        editingMessageFlow.value = null
    }

    fun submitEditedMessage(message: ChatMessage, newContent: String) {
        val clean = newContent.trim()
        if (clean.isEmpty() || isStreamingFlow.value) return
        editingMessageFlow.value = null
        viewModelScope.launch {
            conversationRepository.upsertMessage(
                message.copy(
                    content = clean,
                    deliveryState = MessageDeliveryState.SENT,
                    errorMessage = null
                )
            )
            conversationRepository.deleteMessagesAfter(message.conversationId, message.timestamp)
            executeAssistantTurn(conversationId = message.conversationId, promptText = clean)
        }
    }

    fun selectConversation(conversationId: String) {
        cancelGeneration()
        errorBannerFlow.value = null
        errorCodeFlow.value = null
        failedUserPromptFlow.value = null
        toolActionsFlow.value = emptyList()
        activeConversationIdFlow.value = conversationId
    }

    fun startNewConversation() {
        cancelGeneration()
        errorBannerFlow.value = null
        errorCodeFlow.value = null
        failedUserPromptFlow.value = null
        toolActionsFlow.value = emptyList()
        viewModelScope.launch {
            val config = preferencesRepository.preferencesFlow.first().aiConfig
            val conversation = conversationRepository.createConversation(
                title = "New Session",
                providerType = config.providerType,
                modelId = config.modelId
            )
            activeConversationIdFlow.value = conversation.id
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            if (activeConversationIdFlow.value == conversationId) {
                cancelGeneration()
            }
            conversationRepository.deleteConversation(conversationId)
            if (activeConversationIdFlow.value == conversationId) {
                val remaining = conversationRepository.observeConversations().first()
                activeConversationIdFlow.value = remaining.firstOrNull()?.id
            }
        }
    }

    fun cancelGeneration() {
        val prevToken = activeRequestToken.incrementAndGet()
        val job = activeStreamJob
        val agentJob = activeAgentJob
        val runningAgentId = activeAgentRunIdFlow.value
        if (job == null && agentJob == null && !isStreamingFlow.value && prevToken > 0L) {
            isStreamingFlow.value = false
            return
        }
        val convId = activeConversationForStream
        val msgId = activeAssistantId
        val timestamp = activeAssistantTimestamp
        val config = activeConfigForStream
        val partial = activePartialBuffer.toString()

        activeStreamJob = null
        activeAgentJob = null
        isStreamingFlow.value = false
        job?.cancel()
        agentJob?.cancel()
        if (runningAgentId != null && agentOrchestrator != null) {
            viewModelScope.launch {
                runCatching { agentOrchestrator.cancelRun(runningAgentId) }
            }
        }

        if (convId != null && msgId != null && config != null) {
            viewModelScope.launch {
                conversationRepository.upsertMessage(
                    ChatMessage(
                        id = msgId,
                        conversationId = convId,
                        role = ChatRole.ASSISTANT,
                        content = partial,
                        timestamp = timestamp,
                        deliveryState = MessageDeliveryState.CANCELLED,
                        errorMessage = "Generation cancelled.",
                        modelUsed = config.modelId,
                        providerUsed = config.providerType
                    )
                )
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Generation Cancelled",
                        description = "Cancelled ${config.providerType.displayName} (${config.modelId}) response.",
                        status = ActivityStatus.INFO,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }
        activeAssistantId = null
        activeConversationForStream = null
        activeConfigForStream = null
        activePartialBuffer = StringBuilder()
    }

    fun sendMessage(overrideText: String? = null) {
        val text = (overrideText ?: draftFlow.value).trim()
        if (text.isEmpty() || isStreamingFlow.value) return

        draftFlow.value = ""
        errorBannerFlow.value = null
        errorCodeFlow.value = null
        failedUserPromptFlow.value = null

        activeStreamJob = viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val config = prefs.aiConfig
            val conversationId = ensureActiveConversation(config, initialPrompt = text)

            val userMessage = ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                role = ChatRole.USER,
                content = text,
                timestamp = System.currentTimeMillis(),
                deliveryState = MessageDeliveryState.SENT
            )
            conversationRepository.upsertMessage(userMessage)
            if (agentModeEnabledFlow.value && agentOrchestrator != null) {
                launchAgentGoalInChat(
                    conversationId = conversationId,
                    goal = text,
                    config = config,
                    privacyRedactLogs = prefs.privacyRedactLogs
                )
            } else {
                executeAssistantTurn(conversationId = conversationId, promptText = text)
            }
        }
    }

    private fun launchAgentGoalInChat(
        conversationId: String,
        goal: String,
        config: AiProviderConfig,
        privacyRedactLogs: Boolean
    ) {
        val orchestrator = agentOrchestrator ?: return
        val requestToken = activeRequestToken.incrementAndGet()
        activeAgentJob?.cancel()
        activeAgentJob = viewModelScope.launch {
            val target = providerFactory.resolveAgentTarget(config, credentialRepository)
            val run = orchestrator.startGoal(
                goal = goal,
                config = target.effectiveConfig,
                apiKey = target.apiKey,
                sourceConversationId = conversationId,
                privacyRedactLogs = privacyRedactLogs
            )
            if (requestToken != activeRequestToken.get()) return@launch
            activeAgentRunIdFlow.value = run.id
            maybePersistTerminalAgentSummary(conversationId, run, config)
        }
    }

    fun approveActiveAgentStep(stepId: String) {
        val orchestrator = agentOrchestrator ?: return
        val runId = activeAgentRunIdFlow.value ?: return
        val convId = activeConversationIdFlow.value ?: return
        activeAgentJob = viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val target = providerFactory.resolveAgentTarget(prefs.aiConfig, credentialRepository)
            val updated = orchestrator.approveStep(runId, stepId, target.effectiveConfig, target.apiKey, prefs.privacyRedactLogs)
            if (updated != null) {
                maybePersistTerminalAgentSummary(convId, updated, prefs.aiConfig)
            }
        }
    }

    fun denyActiveAgentStep(stepId: String) {
        val orchestrator = agentOrchestrator ?: return
        val runId = activeAgentRunIdFlow.value ?: return
        val convId = activeConversationIdFlow.value ?: return
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val updated = orchestrator.denyStep(runId, stepId)
            if (updated != null) {
                maybePersistTerminalAgentSummary(convId, updated, prefs.aiConfig)
            }
        }
    }

    fun pauseActiveAgentRun() {
        val orchestrator = agentOrchestrator ?: return
        val runId = activeAgentRunIdFlow.value ?: return
        viewModelScope.launch { orchestrator.pauseRun(runId) }
    }

    fun resumeActiveAgentRun() {
        val orchestrator = agentOrchestrator ?: return
        val runId = activeAgentRunIdFlow.value ?: return
        val convId = activeConversationIdFlow.value ?: return
        activeAgentJob = viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val target = providerFactory.resolveAgentTarget(prefs.aiConfig, credentialRepository)
            val updated = orchestrator.resumeRun(runId, target.effectiveConfig, target.apiKey, prefs.privacyRedactLogs)
            if (updated != null) {
                maybePersistTerminalAgentSummary(convId, updated, prefs.aiConfig)
            }
        }
    }

    fun cancelActiveAgentRun() {
        val orchestrator = agentOrchestrator ?: return
        val runId = activeAgentRunIdFlow.value ?: return
        val convId = activeConversationIdFlow.value ?: return
        viewModelScope.launch {
            orchestrator.cancelRun(runId)
            val prefs = preferencesRepository.preferencesFlow.first()
            val latest = orchestrator.observeRuns().first().find { it.id == runId }
            if (latest != null) {
                maybePersistTerminalAgentSummary(convId, latest, prefs.aiConfig)
            }
        }
    }

    private suspend fun maybePersistTerminalAgentSummary(
        conversationId: String,
        run: AgentRun,
        config: AiProviderConfig
    ) {
        val isBlockedOrWaiting = run.state == com.example.domain.model.AgentTaskState.WAITING_FOR_APPROVAL ||
            run.state == com.example.domain.model.AgentTaskState.WAITING_FOR_USER_INTERACTION ||
            (run.state == com.example.domain.model.AgentTaskState.PAUSED && !run.stopReason.isNullOrBlank())
        if (!run.state.isTerminal && !isBlockedOrWaiting) return

        val dedupeKey = if (run.state.isTerminal) {
            "${run.id}:TERMINAL"
        } else {
            "${run.id}:${run.state.name}:${run.stopReason.orEmpty().trim().lowercase()}"
        }
        if (run.state.isTerminal && !reportedTerminalAgentRunIds.add(run.id)) return
        if (!reportedAgentOutcomeKeys.add(dedupeKey)) return

        val summary = run.finalReportSummary?.takeIf { it.isNotBlank() }
            ?: buildFallbackOutcomeMessage(run)
        val maxTs = conversationRepository.getMessagesSnapshot(conversationId).maxOfOrNull { it.timestamp } ?: 0L
        conversationRepository.upsertMessage(
            ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                role = ChatRole.ASSISTANT,
                content = summary,
                timestamp = maxOf(System.currentTimeMillis(), maxTs + 1L),
                deliveryState = if (run.state == com.example.domain.model.AgentTaskState.FAILED) {
                    MessageDeliveryState.ERROR
                } else {
                    MessageDeliveryState.SENT
                },
                modelUsed = run.modelId ?: config.modelId,
                providerUsed = run.providerType ?: config.providerType
            )
        )
    }

    private fun buildFallbackOutcomeMessage(run: AgentRun): String {
        val reason = run.stopReason?.takeIf { it.isNotBlank() }
        return when (run.state) {
            com.example.domain.model.AgentTaskState.WAITING_FOR_APPROVAL ->
                "Paused for approval: ${reason ?: "Review and approve or deny the pending step to continue."}"
            com.example.domain.model.AgentTaskState.WAITING_FOR_USER_INTERACTION ->
                "Action waiting for your input: ${reason ?: "Complete the final action directly in the target app."}"
            com.example.domain.model.AgentTaskState.PAUSED ->
                "Task paused: ${reason ?: "Address the blocker above, then tap Resume to continue."}"
            else -> reason ?: "Agent run finished (${run.state.label})."
        }
    }

    private suspend fun executeAssistantTurn(
        conversationId: String,
        promptText: String,
        toolRound: Int = 0
    ) {
        val prefs = preferencesRepository.preferencesFlow.first()
        val resolvedTarget = providerFactory.resolveChatTarget(prefs.aiConfig, credentialRepository)
        val effectiveBaseConfig = resolvedTarget.effectiveConfig
        val config = effectiveBaseConfig
        conversationRepository.updateConversationProvider(
            conversationId = conversationId,
            providerType = effectiveBaseConfig.providerType,
            modelId = effectiveBaseConfig.modelId
        )

        if (!resolvedTarget.isCustom && !effectiveBaseConfig.providerType.supportsDirectApiKey) {
            val err = AiChatError.UnsupportedProvider(effectiveBaseConfig.providerType.displayName)
            persistErrorTurn(conversationId, effectiveBaseConfig, err, promptText, apiKey = null, partialText = "")
            return
        }

        val apiKey = resolvedTarget.apiKey
        if (resolvedTarget.requiresApiKey && apiKey.isNullOrBlank()) {
            val err = AiChatError.MissingCredentials(resolvedTarget.displayProviderName)
            persistErrorTurn(conversationId, effectiveBaseConfig, err, promptText, apiKey = null, partialText = "")
            return
        }

        val requestToken = activeRequestToken.incrementAndGet()
        isStreamingFlow.value = true
        val history = conversationRepository.getMessagesSnapshot(conversationId)
        val assistantMessageId = UUID.randomUUID().toString()
        val assistantTimestamp = maxOf(
            System.currentTimeMillis(),
            (history.maxOfOrNull { it.timestamp } ?: 0L) + 1L
        )
        val streamedBuffer = StringBuilder()

        activeAssistantId = assistantMessageId
        activeAssistantTimestamp = assistantTimestamp
        activeConversationForStream = conversationId
        activeConfigForStream = config
        activePartialBuffer = streamedBuffer

        conversationRepository.upsertMessage(
            ChatMessage(
                id = assistantMessageId,
                conversationId = conversationId,
                role = ChatRole.ASSISTANT,
                content = "",
                timestamp = assistantTimestamp,
                deliveryState = MessageDeliveryState.STREAMING,
                modelUsed = config.modelId,
                providerUsed = config.providerType
            )
        )

        val provider = resolvedTarget.provider
        val memoryManager = longTermMemoryManager
        val memoryPkg = if (memoryManager != null && toolRound == 0) {
            runCatching {
                memoryManager.retrieveForChat(
                    queryText = promptText,
                    conversationId = conversationId
                )
            }.getOrNull()
        } else null
        if (toolRound == 0 && requestToken == activeRequestToken.get()) {
            appliedMemoryCountFlow.value = memoryPkg?.selectedMemories?.size ?: 0
        }
        val effectiveConfig = if (!memoryPkg?.formattedPromptContext.isNullOrBlank()) {
            effectiveBaseConfig.copy(
                systemPrompt = "${effectiveBaseConfig.systemPrompt}\n\n${memoryPkg?.formattedPromptContext}"
            )
        } else {
            effectiveBaseConfig
        }

        val enabledTools = if (toolsEnabledFlow.value && toolRound < MAX_TOOL_ROUNDS) {
            toolExecutionEngine?.listRegisteredTools()
                ?.filter { it.status == ToolImplementationStatus.OPERATIONAL }
                .orEmpty()
        } else {
            emptyList()
        }

        val eventFlow = if (enabledTools.isNotEmpty()) {
            provider.streamChatWithTools(effectiveConfig, apiKey, history, enabledTools)
        } else {
            provider.streamChatCompletion(effectiveConfig, apiKey, history)
        }

        try {
            eventFlow.collect { event ->
                // Hard race-condition guard: ignore any late emission from a cancelled or superseded request.
                if (requestToken != activeRequestToken.get()) return@collect
                when (event) {
                    is AiStreamEvent.Delta -> {
                        streamedBuffer.append(event.textChunk)
                        conversationRepository.upsertMessage(
                            ChatMessage(
                                id = assistantMessageId,
                                conversationId = conversationId,
                                role = ChatRole.ASSISTANT,
                                content = streamedBuffer.toString(),
                                timestamp = assistantTimestamp,
                                deliveryState = MessageDeliveryState.STREAMING,
                                modelUsed = config.modelId,
                                providerUsed = config.providerType
                            )
                        )
                    }

                    is AiStreamEvent.Completed -> {
                        val finalContent = event.fullText.ifEmpty { streamedBuffer.toString() }
                        val resolvedModel = event.modelId ?: config.modelId
                        conversationRepository.upsertMessage(
                            ChatMessage(
                                id = assistantMessageId,
                                conversationId = conversationId,
                                role = ChatRole.ASSISTANT,
                                content = finalContent,
                                timestamp = assistantTimestamp,
                                deliveryState = MessageDeliveryState.SENT,
                                modelUsed = resolvedModel,
                                providerUsed = config.providerType
                            )
                        )
                        isStreamingFlow.value = false
                        clearActiveStreamTracking()
                        recordUsageSafe(config, resolvedModel, event.usage, success = true)
                        providerFactory.recordCustomProviderOutcome(
                            customProviderId = resolvedTarget.customProviderId,
                            modelId = resolvedModel,
                            success = true,
                            errorDetail = null
                        )
                        if (resolvedTarget.customProviderId == null) {
                            providerConnectionTracker?.markSuccess(
                                providerType = config.providerType,
                                detail = "Live chat succeeded ($resolvedModel)."
                            )
                        }
                        activityRepository.log(
                            ActivityLog(
                                id = UUID.randomUUID().toString(),
                                action = "AI Chat Completed",
                                description = "${resolvedTarget.displayProviderName} ($resolvedModel) completed request.",
                                status = ActivityStatus.SUCCESS,
                                timestamp = System.currentTimeMillis()
                            )
                        )
                        if (toolRound == 0 && longTermMemoryManager != null) {
                            viewModelScope.launch {
                                runCatching {
                                    longTermMemoryManager.learnFromConversationTurn(
                                        userMessage = promptText,
                                        assistantMessage = finalContent,
                                        conversationId = conversationId,
                                        aiConfig = config,
                                        apiKey = apiKey,
                                        useAiExtraction = false
                                    )
                                }
                            }
                        }
                    }

                    is AiStreamEvent.Cancelled -> {
                        val partial = event.partialText.ifEmpty { streamedBuffer.toString() }
                        conversationRepository.upsertMessage(
                            ChatMessage(
                                id = assistantMessageId,
                                conversationId = conversationId,
                                role = ChatRole.ASSISTANT,
                                content = partial,
                                timestamp = assistantTimestamp,
                                deliveryState = MessageDeliveryState.CANCELLED,
                                errorMessage = "Generation cancelled.",
                                modelUsed = config.modelId,
                                providerUsed = config.providerType
                            )
                        )
                        isStreamingFlow.value = false
                        clearActiveStreamTracking()
                    }

                    is AiStreamEvent.Failed -> {
                        val safeMessage = SecretRedactor.redact(event.error.userMessage, apiKey)
                        val partial = event.partialText.ifEmpty { streamedBuffer.toString() }
                        conversationRepository.upsertMessage(
                            ChatMessage(
                                id = assistantMessageId,
                                conversationId = conversationId,
                                role = ChatRole.ASSISTANT,
                                content = partial,
                                timestamp = assistantTimestamp,
                                deliveryState = MessageDeliveryState.ERROR,
                                errorMessage = safeMessage,
                                modelUsed = config.modelId,
                                providerUsed = config.providerType
                            )
                        )
                        errorBannerFlow.value = safeMessage
                        errorCodeFlow.value = event.error.diagnosticCode
                        failedUserPromptFlow.value = if (event.error.isRetryable) promptText else null
                        isStreamingFlow.value = false
                        clearActiveStreamTracking()
                        recordUsageSafe(config, config.modelId, event.usage, success = false)
                        providerFactory.recordCustomProviderOutcome(
                            customProviderId = resolvedTarget.customProviderId,
                            modelId = config.modelId,
                            success = false,
                            errorDetail = safeMessage
                        )
                        if (resolvedTarget.customProviderId == null) {
                            providerConnectionTracker?.markFailure(
                                providerType = config.providerType,
                                error = event.error
                            )
                        }
                        activityRepository.log(
                            ActivityLog(
                                id = UUID.randomUUID().toString(),
                                action = "AI Chat Error",
                                description = "${resolvedTarget.displayProviderName} (${config.modelId}) returned ${event.error.diagnosticCode}.",
                                status = ActivityStatus.FAILED,
                                timestamp = System.currentTimeMillis(),
                                errorDetail = safeMessage
                            )
                        )
                    }

                    is AiStreamEvent.ToolCallRequested -> {
                        val resolvedModel = event.modelId ?: config.modelId
                        val note = event.partialText.ifBlank {
                            "Proposed ${event.calls.size} tool action(s): ${event.calls.joinToString(", ") { it.toolId }}"
                        }
                        conversationRepository.upsertMessage(
                            ChatMessage(
                                id = assistantMessageId,
                                conversationId = conversationId,
                                role = ChatRole.ASSISTANT,
                                content = note,
                                timestamp = assistantTimestamp,
                                deliveryState = MessageDeliveryState.SENT,
                                modelUsed = resolvedModel,
                                providerUsed = config.providerType
                            )
                        )
                        isStreamingFlow.value = false
                        clearActiveStreamTracking()
                        recordUsageSafe(config, resolvedModel, event.usage, success = true)
                        providerFactory.recordCustomProviderOutcome(
                            customProviderId = resolvedTarget.customProviderId,
                            modelId = resolvedModel,
                            success = true,
                            errorDetail = null
                        )
                        if (resolvedTarget.customProviderId == null) {
                            providerConnectionTracker?.markSuccess(
                                providerType = config.providerType,
                                detail = "Live chat tool call succeeded ($resolvedModel)."
                            )
                        }
                        handleToolProposals(
                            conversationId = conversationId,
                            calls = event.calls,
                            promptText = promptText,
                            toolRound = toolRound,
                            privacyRedactLogs = prefs.privacyRedactLogs
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            if (requestToken == activeRequestToken.get()) {
                isStreamingFlow.value = false
                clearActiveStreamTracking()
            }
            throw ce
        }
    }

    private suspend fun handleToolProposals(
        conversationId: String,
        calls: List<ToolCallProposal>,
        promptText: String,
        toolRound: Int,
        privacyRedactLogs: Boolean
    ) {
        val engine = toolExecutionEngine ?: return
        val actions = calls.map { call ->
            val def = engine.findTool(call.toolId)
            ChatToolActionUi(
                callId = call.callId,
                toolId = call.toolId,
                toolName = def?.name ?: call.toolId,
                riskLevel = def?.riskLevel ?: ToolRiskLevel.HIGH,
                arguments = call.arguments,
                state = if (def == null) ChatToolActionState.FAILED else ChatToolActionState.AWAITING_APPROVAL,
                detail = if (def == null) "Unregistered tool rejected." else null
            )
        }
        toolActionsFlow.value = actions

        // Save plan to Tasks if planner is available and multi-step or approval-gated.
        val planner = commandPlanner
        if (planner != null && calls.size > 1) {
            val bundle = planner.buildPlanFromProposals(
                title = "Chat Plan: ${promptText.take(40)}",
                description = promptText,
                proposals = calls,
                sourceConversationId = conversationId
            )
            taskRepository?.upsertTask(bundle.task)
            if (bundle.steps.isNotEmpty()) {
                toolExecutionRepository?.upsertSteps(bundle.steps)
            }
        }

        // Auto-run only a single low-risk operational tool that does not require approval.
        if (calls.size == 1) {
            val call = calls.first()
            val def = engine.findTool(call.toolId)
            if (def != null && !engine.requiresApproval(call.toolId, call.arguments) && def.riskLevel == ToolRiskLevel.LOW) {
                executeToolActionInternal(
                    conversationId = conversationId,
                    callId = call.callId,
                    toolId = call.toolId,
                    arguments = call.arguments,
                    userConfirmed = false,
                    privacyRedactLogs = privacyRedactLogs,
                    followUpRound = toolRound + 1,
                    sourceTag = com.example.agent.control.ExecutionDispatchGateway.SOURCE_CHAT_AUTO_LOW_RISK
                )
            }
        }
    }

    fun approveToolAction(callId: String) {
        val action = toolActionsFlow.value.find { it.callId == callId } ?: return
        val convId = activeConversationIdFlow.value ?: return
        if (action.state != ChatToolActionState.AWAITING_APPROVAL) return
        val engine = toolExecutionEngine ?: return
        val fingerprint = engine.canonicalApprovalFingerprint(action.toolId, action.arguments)

        viewModelScope.launch {
            val redact = preferencesRepository.preferencesFlow.first().privacyRedactLogs
            executeToolActionInternal(
                conversationId = convId,
                callId = action.callId,
                toolId = action.toolId,
                arguments = action.arguments,
                userConfirmed = true,
                privacyRedactLogs = redact,
                followUpRound = 1,
                approvedFingerprint = fingerprint,
                sourceTag = "CHAT_MANUAL_TOOL"
            )
        }
    }

    fun denyToolAction(callId: String) {
        toolActionsFlow.value = toolActionsFlow.value.map { action ->
            if (action.callId == callId) {
                action.copy(state = ChatToolActionState.DENIED, summary = "Denied by user.")
            } else action
        }
    }

    private suspend fun executeToolActionInternal(
        conversationId: String,
        callId: String,
        toolId: String,
        arguments: Map<String, String>,
        userConfirmed: Boolean,
        privacyRedactLogs: Boolean,
        followUpRound: Int,
        approvedFingerprint: String? = null,
        sourceTag: String = "CHAT_MANUAL_TOOL"
    ) {
        val engine = toolExecutionEngine ?: return
        toolActionsFlow.value = toolActionsFlow.value.map { action ->
            if (action.callId == callId) action.copy(state = ChatToolActionState.RUNNING) else action
        }

        val gateway = dispatchGateway
        val result = if (gateway != null) {
            gateway.dispatchToolAction(
                request = ToolExecutionRequest(
                    toolId = toolId,
                    parameters = arguments,
                    requestedByConversationId = conversationId,
                    userConfirmed = userConfirmed,
                    context = ToolExecutionContext(
                        conversationId = conversationId,
                        source = sourceTag,
                        userConfirmed = userConfirmed,
                        privacyRedactLogs = privacyRedactLogs,
                        approvedActionFingerprint = approvedFingerprint
                    )
                ),
                sourceTag = sourceTag,
                taskId = "chat_${conversationId.take(12)}_$callId",
                stepId = callId,
                objective = "Chat tool $toolId"
            )
        } else {
            ToolExecutionResult.Failed(
                error = "ExecutionDispatchGateway unavailable; direct unserialized tool dispatch is disabled.",
                errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
            )
        }

        val (newState, summary, detail) = when (result) {
            is ToolExecutionResult.Succeeded -> {
                val requiresUser =
                    result.output[com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY]
                        ?.equals("true", ignoreCase = true) == true
                val verifiedFlag = result.output["verified"]?.lowercase()
                val prefix = when {
                    requiresUser -> "[Action pending your confirmation] "
                    verifiedFlag == "false" -> "[Unverified] "
                    else -> ""
                }
                val actionState = if (requiresUser || verifiedFlag == "false") {
                    ChatToolActionState.NEEDS_USER_ACTION
                } else {
                    ChatToolActionState.SUCCEEDED
                }
                Triple(
                    actionState,
                    "$prefix${result.summary}",
                    result.output.filterKeys { !it.startsWith("_") }.entries.take(6)
                        .joinToString(" • ") { "${it.key}=${it.value}" }
                        .ifBlank { null }
                )
            }
            is ToolExecutionResult.NeedsConfirmation -> Triple(
                ChatToolActionState.AWAITING_APPROVAL,
                "Approval required",
                result.reason
            )
            is ToolExecutionResult.MissingPermission -> Triple(
                ChatToolActionState.FAILED,
                "Permission required",
                result.detail
            )
            is ToolExecutionResult.Denied -> Triple(
                ChatToolActionState.FAILED,
                "Denied",
                result.reason
            )
            is ToolExecutionResult.TimedOut -> Triple(
                ChatToolActionState.FAILED,
                "Timed out",
                "Exceeded ${result.timeoutMs} ms timeout."
            )
            is ToolExecutionResult.Cancelled -> Triple(
                ChatToolActionState.DENIED,
                "Cancelled",
                result.reason
            )
            is ToolExecutionResult.NotImplemented -> Triple(
                ChatToolActionState.FAILED,
                "Unavailable",
                "Scheduled for ${result.targetPhase}."
            )
            is ToolExecutionResult.Failed -> Triple(
                ChatToolActionState.FAILED,
                "Failed (${result.errorType.code})",
                result.error
            )
        }

        toolActionsFlow.value = toolActionsFlow.value.map { action ->
            if (action.callId == callId) {
                action.copy(state = newState, summary = summary, detail = detail)
            } else action
        }

        // Persist redacted tool summary and request a concise follow-up response from the AI.
        if (newState == ChatToolActionState.SUCCEEDED ||
            newState == ChatToolActionState.NEEDS_USER_ACTION ||
            newState == ChatToolActionState.FAILED
        ) {
            val safeSummary = SecretRedactor.redact("$summary${detail?.let { " — $it" }.orEmpty()}")
            val existingMax = conversationRepository.getMessagesSnapshot(conversationId)
                .maxOfOrNull { it.timestamp } ?: 0L
            conversationRepository.upsertMessage(
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    conversationId = conversationId,
                    role = ChatRole.SYSTEM,
                    content = "Tool result [$toolId]: $safeSummary",
                    timestamp = maxOf(System.currentTimeMillis(), existingMax + 1L),
                    deliveryState = MessageDeliveryState.SENT
                )
            )
            if (followUpRound <= MAX_TOOL_ROUNDS && !isStreamingFlow.value) {
                executeAssistantTurn(
                    conversationId = conversationId,
                    promptText = "Summarize the tool result clearly for the user.",
                    toolRound = followUpRound
                )
            }
        }
    }

    private suspend fun persistErrorTurn(
        conversationId: String,
        config: AiProviderConfig,
        error: AiChatError,
        promptText: String,
        apiKey: String?,
        partialText: String
    ) {
        val safeMsg = SecretRedactor.redact(error.userMessage, apiKey)
        errorBannerFlow.value = safeMsg
        errorCodeFlow.value = error.diagnosticCode
        failedUserPromptFlow.value = if (error.isRetryable) promptText else null
        val existingMax = conversationRepository.getMessagesSnapshot(conversationId)
            .maxOfOrNull { it.timestamp } ?: 0L
        conversationRepository.upsertMessage(
            ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                role = ChatRole.ASSISTANT,
                content = partialText,
                timestamp = maxOf(System.currentTimeMillis(), existingMax + 1L),
                deliveryState = MessageDeliveryState.ERROR,
                errorMessage = safeMsg,
                modelUsed = config.modelId,
                providerUsed = config.providerType
            )
        )
        recordUsageSafe(config, config.modelId, usage = null, success = false)
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "AI Request Blocked",
                description = "${config.providerType.displayName}: ${error.diagnosticCode}.",
                status = ActivityStatus.FAILED,
                timestamp = System.currentTimeMillis(),
                errorDetail = safeMsg
            )
        )
    }

    private suspend fun recordUsageSafe(
        config: AiProviderConfig,
        modelId: String,
        usage: UsageMetadata?,
        success: Boolean
    ) {
        usageRepository.recordUsage(
            UsageRecord(
                id = UUID.randomUUID().toString(),
                providerType = config.providerType,
                modelId = modelId,
                timestamp = System.currentTimeMillis(),
                inputTokens = usage?.inputTokens,
                outputTokens = usage?.outputTokens,
                totalTokens = usage?.resolvedTotal(),
                isEstimated = usage?.isEstimated ?: false,
                success = success,
                streamingMode = config.streamingEnabled,
                estimatedCostUsd = null
            )
        )
    }

    private fun clearActiveStreamTracking() {
        activeAssistantId = null
        activeConversationForStream = null
        activeConfigForStream = null
        activePartialBuffer = StringBuilder()
    }

    fun retryLastPrompt() {
        val last = failedUserPromptFlow.value ?: return
        val convId = activeConversationIdFlow.value ?: return
        if (isStreamingFlow.value) return
        errorBannerFlow.value = null
        errorCodeFlow.value = null
        failedUserPromptFlow.value = null
        activeStreamJob = viewModelScope.launch {
            executeAssistantTurn(conversationId = convId, promptText = last)
        }
    }

    fun dismissError() {
        errorBannerFlow.value = null
        errorCodeFlow.value = null
    }

    private suspend fun ensureActiveConversation(
        config: AiProviderConfig,
        initialPrompt: String
    ): String {
        val existing = activeConversationIdFlow.value
        if (existing != null) {
            val currentList = conversationRepository.observeConversations().first()
            val match = currentList.find { it.id == existing }
            if (match != null) {
                if (match.title == "New Session" && initialPrompt.isNotBlank()) {
                    conversationRepository.updateConversationTitle(
                        existing,
                        initialPrompt.take(40)
                    )
                }
                return existing
            }
        }
        val created = conversationRepository.createConversation(
            title = initialPrompt.take(40).ifBlank { "New Session" },
            providerType = config.providerType,
            modelId = config.modelId
        )
        activeConversationIdFlow.value = created.id
        return created.id
    }

    override fun onCleared() {
        activeStreamJob?.cancel()
        activeAgentJob?.cancel()
        super.onCleared()
    }

    private data class AgentChatSlice(
        val enabled: Boolean,
        val run: AgentRun?,
        val steps: List<AgentPlanStep>,
        val appliedMemoryCount: Int = 0
    )

    private data class ExtraChatSlice(
        val failedPrompt: String?,
        val editingMessage: ChatMessage?,
        val refreshTick: Int,
        val toolsEnabled: Boolean,
        val toolActions: List<ChatToolActionUi>,
        val agentSlice: AgentChatSlice
    )

    private data class TransientChatState(
        val draft: String,
        val streaming: Boolean,
        val error: String?,
        val errorCode: String?,
        val failedPrompt: String?,
        val editingMessage: ChatMessage?,
        val refreshTick: Int,
        val toolsEnabled: Boolean,
        val toolActions: List<ChatToolActionUi>,
        val agentSlice: AgentChatSlice
    )

    companion object {
        private const val MAX_TOOL_ROUNDS = 2
    }
}
