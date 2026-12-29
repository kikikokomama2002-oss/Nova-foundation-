package com.example.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.app.NovaAppContainer
import com.example.presentation.activity.ActivityViewModel
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.home.HomeViewModel
import com.example.presentation.memory.MemoryViewModel
import com.example.presentation.models.AiModelsViewModel
import com.example.presentation.models.CustomProvidersViewModel
import com.example.presentation.permissions.PermissionsViewModel
import com.example.presentation.settings.SettingsViewModel
import com.example.presentation.shizuku.ShizukuViewModel
import com.example.presentation.tasks.TasksViewModel
import com.example.presentation.tools.ToolsViewModel
import com.example.presentation.voice.VoiceViewModel

class NovaViewModelFactory(
    private val container: NovaAppContainer
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(HomeViewModel::class.java) -> HomeViewModel(
                preferencesRepository = container.preferencesRepository,
                credentialRepository = container.credentialRepository,
                taskRepository = container.taskRepository,
                permissionRepository = container.permissionRepository,
                conversationRepository = container.conversationRepository,
                toolCatalogueRepository = container.toolCatalogueRepository,
                agentRepository = container.agentRepository,
                scheduledTaskRepository = container.scheduledTaskRepository,
                memoryRepository = container.memoryRepository,
                toolHealthRepository = container.toolHealthRepository,
                proactiveSuggestionEngine = container.proactiveSuggestionEngine,
                agentScheduleManager = container.agentScheduleManager,
                reliabilityRepository = container.reliabilityRepository
            ) as T

            modelClass.isAssignableFrom(ChatViewModel::class.java) -> ChatViewModel(
                conversationRepository = container.conversationRepository,
                preferencesRepository = container.preferencesRepository,
                credentialRepository = container.credentialRepository,
                activityRepository = container.activityRepository,
                usageRepository = container.usageRepository,
                providerFactory = container.aiProviderFactory,
                toolExecutionEngine = container.toolExecutionEngine,
                commandPlanner = container.commandPlanner,
                taskRepository = container.taskRepository,
                toolExecutionRepository = container.toolExecutionRepository,
                agentOrchestrator = container.agentOrchestrator,
                longTermMemoryManager = container.longTermMemoryManager,
                providerConnectionTracker = container.providerConnectionTracker,
                dispatchGateway = container.executionDispatchGateway
            ) as T

            modelClass.isAssignableFrom(TasksViewModel::class.java) -> TasksViewModel(
                taskRepository = container.taskRepository,
                toolExecutionRepository = container.toolExecutionRepository,
                toolExecutionEngine = container.toolExecutionEngine,
                commandPlanner = container.commandPlanner,
                preferencesRepository = container.preferencesRepository,
                agentOrchestrator = container.agentOrchestrator,
                agentRepository = container.agentRepository,
                credentialRepository = container.credentialRepository,
                scheduledTaskRepository = container.scheduledTaskRepository,
                agentScheduleManager = container.agentScheduleManager,
                dispatchGateway = container.executionDispatchGateway
            ) as T

            modelClass.isAssignableFrom(PermissionsViewModel::class.java) -> PermissionsViewModel(
                permissionRepository = container.permissionRepository,
                safGrantRepository = container.safGrantRepository
            ) as T

            modelClass.isAssignableFrom(ToolsViewModel::class.java) -> ToolsViewModel(
                toolExecutionEngine = container.toolExecutionEngine,
                permissionRepository = container.permissionRepository,
                preferencesRepository = container.preferencesRepository,
                toolHealthRepository = container.toolHealthRepository,
                compatibilityResolver = container.toolCompatibilityResolver,
                safGrantRepository = container.safGrantRepository,
                dispatchGateway = container.executionDispatchGateway
            ) as T

            modelClass.isAssignableFrom(MemoryViewModel::class.java) -> MemoryViewModel(
                memoryRepository = container.memoryRepository,
                longTermMemoryManager = container.longTermMemoryManager
            ) as T

            modelClass.isAssignableFrom(ActivityViewModel::class.java) -> ActivityViewModel(
                activityRepository = container.activityRepository
            ) as T

            modelClass.isAssignableFrom(VoiceViewModel::class.java) -> VoiceViewModel(
                preferencesRepository = container.preferencesRepository
            ) as T

            modelClass.isAssignableFrom(AiModelsViewModel::class.java) -> AiModelsViewModel(
                preferencesRepository = container.preferencesRepository,
                credentialRepository = container.credentialRepository,
                activityRepository = container.activityRepository,
                usageRepository = container.usageRepository,
                providerFactory = container.aiProviderFactory,
                providerConnectionTracker = container.providerConnectionTracker
            ) as T

            modelClass.isAssignableFrom(CustomProvidersViewModel::class.java) -> CustomProvidersViewModel(
                customProviderRepository = container.customProviderRepository,
                credentialRepository = container.credentialRepository,
                preferencesRepository = container.preferencesRepository,
                activityRepository = container.activityRepository,
                discoveryEngine = container.customModelDiscoveryEngine
            ) as T

            modelClass.isAssignableFrom(SettingsViewModel::class.java) -> SettingsViewModel(
                preferencesRepository = container.preferencesRepository,
                conversationRepository = container.conversationRepository,
                memoryRepository = container.memoryRepository,
                activityRepository = container.activityRepository,
                credentialRepository = container.credentialRepository,
                usageRepository = container.usageRepository,
                toolExecutionRepository = container.toolExecutionRepository,
                notificationHistoryRepository = container.notificationHistoryRepository,
                agentRepository = container.agentRepository,
                longTermMemoryManager = container.longTermMemoryManager,
                scheduledTaskRepository = container.scheduledTaskRepository,
                agentScheduleManager = container.agentScheduleManager,
                reliabilityRepository = container.reliabilityRepository,
                agentPerformanceAnalyzer = container.agentPerformanceAnalyzer,
                reliabilityScorer = container.reliabilityScorer,
                improvementCandidateEngine = container.improvementCandidateEngine,
                strategyLearningManager = container.strategyLearningManager,
                optimizationManager = container.optimizationManager,
                safGrantRepository = container.safGrantRepository,
                customProviderRepository = container.customProviderRepository,
                uiAutomationBridge = container.accessibilityUiAutomationBridge,
                dispatchGateway = container.executionDispatchGateway
            ) as T

            modelClass.isAssignableFrom(ShizukuViewModel::class.java) -> ShizukuViewModel(
                shizukuManager = container.shizukuManager,
                capabilityManager = container.deviceCapabilityManager
            ) as T

            modelClass.isAssignableFrom(com.example.presentation.skydiving.SkydivingViewModel::class.java) ->
                com.example.presentation.skydiving.SkydivingViewModel(
                    sessionManager = container.skydivingSessionManager
                ) as T

            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
