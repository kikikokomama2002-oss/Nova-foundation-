package com.example.presentation.settings

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.automation.AccessibilitySelfTestReport
import com.example.automation.AccessibilityServiceStatus
import com.example.automation.AccessibilityUiAutomationBridge
import kotlinx.coroutines.Job
import com.example.domain.model.AgentPerformanceTelemetry
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.MaintenanceReport
import com.example.domain.model.ReliabilitySnapshot
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ReliabilityRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.domain.repository.ToolExecutionRepository
import com.example.domain.repository.UsageRepository
import com.example.reliability.AgentPerformanceAnalyzer
import com.example.reliability.ImprovementCandidateEngine
import com.example.reliability.OptimizationManager
import com.example.reliability.ReliabilityScorer
import com.example.reliability.StrategyLearningManager
import com.example.scheduler.AgentScheduleManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val preferences: AppPreferences = AppPreferences(),
    val deviceSummary: String = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE}",
    val feedbackMessage: String? = null,
    val latestSnapshot: ReliabilitySnapshot? = null,
    val recentSnapshots: List<ReliabilitySnapshot> = emptyList(),
    val improvementCandidates: List<ImprovementCandidate> = emptyList(),
    val telemetry: AgentPerformanceTelemetry? = null,
    val lastMaintenanceReport: MaintenanceReport? = null,
    val isReliabilityBusy: Boolean = false,
    val safActiveTreeUri: String? = null,
    val safFolderLabel: String? = null,
    val safStatusSummary: String = "Not Granted",
    val safFeedback: String? = null,
    val accessibilityStatus: AccessibilityServiceStatus? = null,
    val accessibilitySelfTestRunning: Boolean = false,
    val accessibilitySelfTestReport: AccessibilitySelfTestReport? = null
)

class SettingsViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val conversationRepository: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val activityRepository: ActivityRepository,
    private val credentialRepository: CredentialRepository,
    private val usageRepository: UsageRepository,
    private val toolExecutionRepository: ToolExecutionRepository? = null,
    private val notificationHistoryRepository: NotificationHistoryRepository? = null,
    private val agentRepository: AgentRepository? = null,
    private val longTermMemoryManager: com.example.memory.LongTermMemoryManager? = null,
    private val scheduledTaskRepository: ScheduledTaskRepository? = null,
    private val agentScheduleManager: AgentScheduleManager? = null,
    private val reliabilityRepository: ReliabilityRepository? = null,
    private val agentPerformanceAnalyzer: AgentPerformanceAnalyzer? = null,
    private val reliabilityScorer: ReliabilityScorer? = null,
    private val improvementCandidateEngine: ImprovementCandidateEngine? = null,
    private val strategyLearningManager: StrategyLearningManager? = null,
    private val optimizationManager: OptimizationManager? = null,
    private val safGrantRepository: SafGrantRepository? = null,
    private val customProviderRepository: com.example.domain.repository.CustomProviderRepository? = null,
    private val uiAutomationBridge: AccessibilityUiAutomationBridge? = null,
    private val dispatchGateway: com.example.agent.control.ExecutionDispatchGateway? = null
) : ViewModel() {

    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val telemetryFlow = MutableStateFlow<AgentPerformanceTelemetry?>(null)
    private val maintenanceReportFlow = MutableStateFlow<MaintenanceReport?>(null)
    private val busyFlow = MutableStateFlow(false)
    private val safRevisionFlow = MutableStateFlow(0)
    private val safFeedbackFlow = MutableStateFlow<String?>(null)
    private val accessibilityRevisionFlow = MutableStateFlow(0)
    private val accessibilitySelfTestRunningFlow = MutableStateFlow(false)
    private val accessibilitySelfTestReportFlow = MutableStateFlow<AccessibilitySelfTestReport?>(null)
    private var selfTestJob: Job? = null

    private val snapshotsFlow = reliabilityRepository?.observeReliabilitySnapshots(5) ?: flowOf(emptyList())
    private val candidatesFlow = reliabilityRepository?.observeImprovementCandidates() ?: flowOf(emptyList())

    private val reliabilitySliceFlow = combine(
        snapshotsFlow,
        candidatesFlow,
        telemetryFlow,
        maintenanceReportFlow,
        busyFlow
    ) { snapshots, candidates, telemetry, maintenance, busy ->
        ReliabilityUiSlice(
            snapshots = snapshots,
            candidates = candidates,
            telemetry = telemetry,
            maintenance = maintenance,
            busy = busy
        )
    }

    private val safSliceFlow = combine(safRevisionFlow, safFeedbackFlow) { _, safMsg ->
        val treeUri = safGrantRepository?.getPersistedTreeUris()?.firstOrNull()
        Triple(
            treeUri,
            treeUri?.let { safGrantRepository?.getReadableFolderName(it) },
            (safGrantRepository?.getGrantStatusSummary(treeUri) ?: "Not Granted") to safMsg
        )
    }

    private val accessibilitySliceFlow = combine(
        accessibilityRevisionFlow,
        accessibilitySelfTestRunningFlow,
        accessibilitySelfTestReportFlow
    ) { _, running, report ->
        Triple(uiAutomationBridge?.getServiceStatus(), running, report)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        preferencesRepository.preferencesFlow,
        feedbackFlow,
        reliabilitySliceFlow,
        safSliceFlow,
        accessibilitySliceFlow
    ) { prefs, feedback, rel, saf, a11y ->
        SettingsUiState(
            preferences = prefs,
            feedbackMessage = feedback,
            latestSnapshot = rel.snapshots.firstOrNull(),
            recentSnapshots = rel.snapshots,
            improvementCandidates = rel.candidates,
            telemetry = rel.telemetry,
            lastMaintenanceReport = rel.maintenance,
            isReliabilityBusy = rel.busy,
            safActiveTreeUri = saf.first,
            safFolderLabel = saf.second,
            safStatusSummary = saf.third.first,
            safFeedback = saf.third.second,
            accessibilityStatus = a11y.first,
            accessibilitySelfTestRunning = a11y.second,
            accessibilitySelfTestReport = a11y.third
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(
            accessibilityStatus = uiAutomationBridge?.getServiceStatus()
        )
    )

    fun refreshSafStatus() {
        safRevisionFlow.value += 1
    }

    fun refreshAccessibilityStatus() {
        accessibilityRevisionFlow.value += 1
    }

    fun runAccessibilitySelfTest() {
        val gateway = dispatchGateway
        if (gateway == null) {
            feedbackFlow.value = "ExecutionDispatchGateway unavailable; diagnostic self-test is disabled."
            return
        }
        if (accessibilitySelfTestRunningFlow.value) return
        selfTestJob?.cancel()
        accessibilitySelfTestRunningFlow.value = true
        accessibilitySelfTestReportFlow.value = null
        selfTestJob = viewModelScope.launch {
            try {
                val report = gateway.runAccessibilitySelfTest(
                    isCancelled = { selfTestJob?.isActive == false }
                )
                accessibilitySelfTestReportFlow.value = report
                accessibilityRevisionFlow.value += 1
                feedbackFlow.value = report.summary
            } finally {
                accessibilitySelfTestRunningFlow.value = false
            }
        }
    }

    fun cancelAccessibilitySelfTest() {
        selfTestJob?.cancel()
        accessibilitySelfTestRunningFlow.value = false
    }

    fun persistSafTreeUri(uriString: String) {
        val repo = safGrantRepository ?: return
        val ok = repo.persistTreeUriWithResult(uriString)
        val label = repo.getReadableFolderName(uriString)
        val status = repo.getGrantStatusSummary(uriString)
        safFeedbackFlow.value = if (ok) {
            "Working folder set to \"$label\" ($status)."
        } else {
            "Could not persist folder permission. Try selecting a different folder."
        }
        safRevisionFlow.value += 1
    }

    fun revokeSafTreeUri(uriString: String) {
        val repo = safGrantRepository ?: return
        repo.revokeTreeUri(uriString)
        safFeedbackFlow.value = "Working folder access revoked."
        safRevisionFlow.value += 1
    }

    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { preferencesRepository.updateThemeMode(mode) }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch { preferencesRepository.updateLanguage(language) }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateNotificationsEnabled(enabled) }
    }

    fun setSaveConversationHistory(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateSaveConversationHistory(enabled) }
    }

    fun setPrivacyRedactLogs(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updatePrivacyRedactLogs(enabled) }
    }

    fun setAutoExtractMemories(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateAutoExtractMemories(enabled) }
    }

    fun setRetainTaskExperiences(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateRetainTaskExperiences(enabled) }
    }

    fun setMemoryConsolidationEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.updateMemoryConsolidationEnabled(enabled) }
    }

    fun setBackgroundExecutionEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateBackgroundExecutionEnabled(enabled)
            if (!enabled) {
                agentScheduleManager?.pauseAllActiveDueToSetting()
            }
            feedbackFlow.value = if (enabled) {
                "Background WorkManager automation enabled."
            } else {
                "Background automation disabled; active schedules paused."
            }
        }
    }

    fun setProactiveSuggestionsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateProactiveSuggestionsEnabled(enabled)
        }
    }

    fun refreshReliabilityAndProposals() {
        val analyzer = agentPerformanceAnalyzer ?: return
        val scorer = reliabilityScorer ?: return
        val repo = reliabilityRepository ?: return
        viewModelScope.launch {
            busyFlow.value = true
            try {
                val telemetry = analyzer.analyze()
                telemetryFlow.value = telemetry
                val snapshot = scorer.score(telemetry)
                repo.recordSnapshot(snapshot)
                val candidates = improvementCandidateEngine?.evaluateAndPropose(telemetry, snapshot.overallScore).orEmpty()
                feedbackFlow.value = "Telemetry analyzed: reliability ${snapshot.overallScore}/100 (${candidates.size} improvement record(s))."
            } finally {
                busyFlow.value = false
            }
        }
    }

    fun runDatabaseMaintenance() {
        val manager = optimizationManager ?: return
        viewModelScope.launch {
            busyFlow.value = true
            try {
                val report = manager.runMaintenance()
                maintenanceReportFlow.value = report
                feedbackFlow.value = report.summary
            } finally {
                busyFlow.value = false
            }
        }
    }

    fun approveImprovementCandidate(candidateId: String) {
        val learningManager = strategyLearningManager ?: return
        viewModelScope.launch {
            val currentScore = uiState.value.latestSnapshot?.overallScore
                ?: reliabilityRepository?.getLatestSnapshot()?.overallScore
                ?: 85
            val result = learningManager.applyCandidate(
                candidateId = candidateId,
                currentScore = currentScore,
                userConfirmed = true
            )
            feedbackFlow.value = result?.statusNote ?: "Candidate updated."
        }
    }

    fun rollbackImprovementCandidate(candidateId: String) {
        val learningManager = strategyLearningManager ?: return
        viewModelScope.launch {
            val result = learningManager.rollbackCandidate(candidateId)
            feedbackFlow.value = result?.statusNote ?: "Candidate rolled back."
        }
    }

    fun dismissImprovementCandidate(candidateId: String) {
        val learningManager = strategyLearningManager ?: return
        viewModelScope.launch {
            val result = learningManager.dismissCandidate(candidateId)
            feedbackFlow.value = result?.statusNote ?: "Candidate dismissed."
        }
    }

    fun clearLongTermMemories() {
        viewModelScope.launch {
            longTermMemoryManager?.clearAllLongTermMemories(preserveDemoData = false)
                ?: memoryRepository.deleteAllMemories()
            feedbackFlow.value = "All NOVA long-term memories and rejected-suggestion history cleared."
        }
    }

    fun wipeLocalData() {
        viewModelScope.launch {
            conversationRepository.deleteAllConversations()
            longTermMemoryManager?.clearAllLongTermMemories(preserveDemoData = false)
                ?: memoryRepository.deleteAllMemories()
            activityRepository.clearAll()
            usageRepository.clearAll()
            toolExecutionRepository?.clearAll()
            notificationHistoryRepository?.clearAll()
            agentRepository?.clearAll()
            scheduledTaskRepository?.clearAll()
            reliabilityRepository?.clearAll()
            customProviderRepository?.clearAll()
            telemetryFlow.value = null
            maintenanceReportFlow.value = null
            AiProviderType.entries.forEach { credentialRepository.clearApiKey(it) }
            credentialRepository.clearAllCustomApiKeys()
            val prefs = preferencesRepository.preferencesFlow.first()
            if (prefs.aiConfig.isUsingCustomChatProvider || prefs.aiConfig.isUsingCustomAgentProvider) {
                preferencesRepository.updateAiConfig(
                    prefs.aiConfig.copy(
                        activeCustomProviderId = null,
                        activeCustomModelId = null,
                        agentCustomProviderId = null,
                        agentCustomModelId = null
                    )
                )
            }
            feedbackFlow.value = "Local chats, custom providers, models, agent runs, schedules, telemetry, usage records, tool history, notifications, memories, activity logs, and saved API keys cleared."
        }
    }

    private data class ReliabilityUiSlice(
        val snapshots: List<ReliabilitySnapshot>,
        val candidates: List<ImprovementCandidate>,
        val telemetry: AgentPerformanceTelemetry?,
        val maintenance: MaintenanceReport?,
        val busy: Boolean
    )
}
