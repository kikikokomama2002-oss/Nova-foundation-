package com.example.presentation.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ConnectionStatus
import com.example.domain.model.NovaTask
import com.example.domain.model.PermissionStatus
import com.example.domain.model.ProactiveSuggestion
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ReliabilityRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolCatalogueRepository
import com.example.domain.repository.ToolHealthRepository
import com.example.domain.model.ReliabilitySnapshot
import com.example.scheduler.AgentScheduleManager
import com.example.scheduler.ProactiveSuggestionEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val providerName: String = AiProviderType.OPENAI.displayName,
    val modelId: String = AiProviderConfig.DEFAULT_OPENAI_MODEL,
    val connectionStatus: ConnectionStatus = ConnectionStatus.NOT_CONFIGURED,
    val hasApiKey: Boolean = false,
    val activeTask: NovaTask? = null,
    val activeTaskCount: Int = 0,
    val pendingTaskCount: Int = 0,
    val awaitingApprovalCount: Int = 0,
    val activeAgentCount: Int = 0,
    val awaitingAgentApprovalCount: Int = 0,
    val latestAgentRun: AgentRun? = null,
    val activeScheduleCount: Int = 0,
    val proactiveSuggestions: List<ProactiveSuggestion> = emptyList(),
    val suggestionFeedback: String? = null,
    val grantedPermissionsCount: Int = 0,
    val totalPermissionsCount: Int = 6,
    val operationalToolsCount: Int = 0,
    val totalToolsCount: Int = 0,
    val conversationCount: Int = 0,
    val reliabilityScore: Int? = null,
    val commandDraft: String = ""
)

class HomeViewModel(
    preferencesRepository: PreferencesRepository,
    private val credentialRepository: CredentialRepository,
    taskRepository: TaskRepository,
    private val permissionRepository: PermissionRepository,
    conversationRepository: ConversationRepository,
    private val toolCatalogueRepository: ToolCatalogueRepository? = null,
    private val agentRepository: AgentRepository? = null,
    private val scheduledTaskRepository: ScheduledTaskRepository? = null,
    private val memoryRepository: MemoryRepository? = null,
    private val toolHealthRepository: ToolHealthRepository? = null,
    private val proactiveSuggestionEngine: ProactiveSuggestionEngine? = null,
    private val agentScheduleManager: AgentScheduleManager? = null,
    private val reliabilityRepository: ReliabilityRepository? = null
) : ViewModel() {

    private val draftFlow = MutableStateFlow("")
    private val refreshTick = MutableStateFlow(0)
    private val suggestionFeedbackFlow = MutableStateFlow<String?>(null)

    private val agentRunsFlow = agentRepository?.observeRuns() ?: flowOf(emptyList())
    private val schedulesFlow = scheduledTaskRepository?.observeScheduledTasks() ?: flowOf(emptyList())
    private val memoriesFlow = memoryRepository?.observeMemories() ?: flowOf(emptyList())
    private val healthFlow = toolHealthRepository?.observeAllHealth() ?: flowOf(emptyList())
    private val reliabilityFlow = reliabilityRepository?.observeReliabilitySnapshots(1) ?: flowOf(emptyList())

    private val proactiveSliceFlow = combine(
        schedulesFlow,
        memoriesFlow,
        healthFlow,
        suggestionFeedbackFlow,
        reliabilityFlow
    ) { schedules, memories, health, feedback, snapshots ->
        ProactiveSlice(schedules, memories, health, feedback, snapshots.firstOrNull())
    }

    val uiState: StateFlow<HomeUiState> = combine(
        preferencesRepository.preferencesFlow,
        taskRepository.observeTasks(),
        conversationRepository.observeConversations(),
        agentRunsFlow,
        combine(draftFlow, refreshTick, proactiveSliceFlow) { draft, tick, proactive ->
            Triple(draft, tick, proactive)
        }
    ) { prefs, tasks, conversations, agentRuns, (draft, _, proactive) ->
        val aiConfig = prefs.aiConfig
        val isCustom = aiConfig.isUsingCustomChatProvider
        val hasKey = if (isCustom) {
            true
        } else {
            credentialRepository.hasApiKey(aiConfig.providerType)
        }
        val status = when {
            isCustom -> ConnectionStatus.READY
            !aiConfig.providerType.supportsDirectApiKey -> ConnectionStatus.NOT_CONFIGURED
            hasKey -> ConnectionStatus.READY
            else -> ConnectionStatus.NOT_CONFIGURED
        }
        val permissions = permissionRepository.checkAllPermissions()
        val tools = toolCatalogueRepository?.getToolCatalogue().orEmpty()
        val operationalCount = tools.count { it.status == ToolImplementationStatus.OPERATIONAL }
        val activeTasks = tasks.filter { it.status.isActiveOrRunning }
        val pendingTasks = tasks.filter { it.status == TaskStatus.PENDING }
        val awaitingTasks = tasks.filter { it.status == TaskStatus.AWAITING_APPROVAL }
        val activeAgents = agentRuns.filter { it.state.isInFlight }
        val awaitingAgents = agentRuns.filter { it.state == AgentTaskState.WAITING_FOR_APPROVAL }
        val pausedAgents = agentRuns.filter { it.state == AgentTaskState.PAUSED }
        val latestAgent = activeAgents.firstOrNull()
            ?: awaitingAgents.firstOrNull()
            ?: pausedAgents.firstOrNull()
            ?: agentRuns.firstOrNull()

        val suggestions = proactiveSuggestionEngine?.generateSuggestions(
            proactiveEnabled = prefs.proactiveSuggestionsEnabled,
            agentRuns = agentRuns,
            scheduledTasks = proactive.schedules,
            memories = proactive.memories,
            permissions = permissions,
            toolHealth = proactive.health
        ).orEmpty()

        HomeUiState(
            providerName = if (isCustom) "Custom Provider" else aiConfig.providerType.displayName,
            modelId = if (isCustom) aiConfig.activeCustomModelId.orEmpty() else aiConfig.modelId,
            connectionStatus = status,
            hasApiKey = hasKey,
            activeTask = activeTasks.firstOrNull() ?: awaitingTasks.firstOrNull() ?: pendingTasks.firstOrNull(),
            activeTaskCount = activeTasks.size,
            pendingTaskCount = pendingTasks.size,
            awaitingApprovalCount = awaitingTasks.size,
            activeAgentCount = activeAgents.size,
            awaitingAgentApprovalCount = awaitingAgents.size,
            latestAgentRun = latestAgent,
            activeScheduleCount = proactive.schedules.count { it.status == ScheduledTaskStatus.SCHEDULED },
            proactiveSuggestions = suggestions,
            suggestionFeedback = proactive.feedback,
            grantedPermissionsCount = permissions.count { it.status == PermissionStatus.GRANTED },
            totalPermissionsCount = permissions.size,
            operationalToolsCount = operationalCount,
            totalToolsCount = tools.size,
            conversationCount = conversations.size,
            reliabilityScore = proactive.latestSnapshot?.overallScore,
            commandDraft = draft
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = HomeUiState()
    )

    fun updateDraft(text: String) {
        draftFlow.value = text
    }

    fun consumeDraft(): String {
        val current = draftFlow.value.trim()
        draftFlow.value = ""
        return current
    }

    fun refreshStatus() {
        refreshTick.value += 1
    }

    fun dismissSuggestion(suggestionId: String) {
        proactiveSuggestionEngine?.dismiss(suggestionId)
        refreshTick.value += 1
    }

    fun scheduleSuggestion(suggestion: ProactiveSuggestion) {
        val manager = agentScheduleManager ?: return
        viewModelScope.launch {
            val outcome = manager.scheduleTask(
                title = suggestion.title,
                goalOrCommand = suggestion.suggestedGoal,
                triggerType = if (suggestion.suggestedTriggerType == ScheduledTriggerType.ONE_TIME) {
                    ScheduledTriggerType.ONE_TIME
                } else {
                    suggestion.suggestedTriggerType
                },
                intervalMinutes = suggestion.suggestedIntervalMinutes,
                initialDelayMinutes = 5L,
                constraints = ScheduleConstraintSpec(
                    requiresCharging = suggestion.suggestedTriggerType == ScheduledTriggerType.CONSTRAINT_BASED
                ),
                requiresApprovalBeforeExecution = true
            )
            proactiveSuggestionEngine?.dismiss(suggestion.id)
            suggestionFeedbackFlow.value = outcome.message
            refreshTick.value += 1
        }
    }

    fun clearSuggestionFeedback() {
        suggestionFeedbackFlow.value = null
    }

    private data class ProactiveSlice(
        val schedules: List<ScheduledTask>,
        val memories: List<com.example.domain.model.MemoryRecord>,
        val health: List<com.example.domain.model.ToolHealthRecord>,
        val feedback: String?,
        val latestSnapshot: ReliabilitySnapshot? = null
    )
}
