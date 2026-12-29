package com.example.app

import android.content.Context
import com.example.agent.AgentOrchestrator
import com.example.ai.AiProviderFactory
import com.example.ai.CustomModelDiscoveryEngine
import com.example.ai.ProviderConnectionTracker
import com.example.data.local.NovaDatabase
import com.example.data.local.SeedData
import com.example.data.preferences.AppPreferencesDataStore
import com.example.data.preferences.novaPreferencesDataStore
import com.example.data.repository.DataStorePreferencesRepository
import com.example.data.repository.RoomActivityRepository
import com.example.data.repository.RoomAgentRepository
import com.example.data.repository.RoomConversationRepository
import com.example.data.repository.RoomCustomProviderRepository
import com.example.data.repository.RoomMemoryRepository
import com.example.data.repository.RoomNotificationHistoryRepository
import com.example.data.repository.RoomReliabilityRepository
import com.example.data.repository.RoomScheduledTaskRepository
import com.example.data.repository.RoomTaskRepository
import com.example.data.repository.RoomToolExecutionRepository
import com.example.data.repository.RoomToolHealthRepository
import com.example.data.repository.RoomUsageRepository
import com.example.data.repository.SystemPermissionRepository
import com.example.domain.ai.ToolExecutorRegistry
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.CustomProviderRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.ReliabilityRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.repository.ScheduledTaskRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolCatalogueRepository
import com.example.domain.repository.ToolExecutionRepository
import com.example.domain.repository.ToolHealthRepository
import com.example.domain.repository.UsageRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.UiAutomationBridge
import com.example.memory.LongTermMemoryManager
import com.example.reliability.AgentPerformanceAnalyzer
import com.example.reliability.ImprovementCandidateEngine
import com.example.reliability.OptimizationManager
import com.example.reliability.RegressionGuard
import com.example.reliability.ReliabilityScorer
import com.example.reliability.StrategyLearningManager
import com.example.scheduler.AgentScheduleManager
import com.example.scheduler.BackgroundExecutionCoordinator
import com.example.scheduler.NotificationCoordinator
import com.example.scheduler.ProactiveSuggestionEngine
import com.example.scheduler.ScheduledTaskRecoveryManager
import com.example.scheduler.TaskTriggerEngine
import com.example.security.SecureCredentialStore
import com.example.tools.AndroidSafGrantRepository
import com.example.tools.AppControlTool
import com.example.tools.AppResolver
import com.example.tools.BrowserControlTool
import com.example.tools.ClipboardTool
import com.example.tools.CommandPlanner
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CalendarAlarmIntegrationAdapter
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.DirectShareTargetAdapter
import com.example.automation.GenericAppLaunchAdapter
import com.example.automation.MessagingIntegrationAdapter
import com.example.automation.NotesIntegrationAdapter
import com.example.tools.AppDiscoveryEngine
import com.example.tools.CompliantNotificationBridge
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceActionsTool
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.ListInstalledAppsTool
import com.example.tools.MediaControlTool
import com.example.tools.NotificationsTool
import com.example.shizuku.DefaultRikkaShizukuBackend
import com.example.shizuku.DeviceCapabilityManager
import com.example.shizuku.DeviceExecutionRouter
import com.example.shizuku.ShizukuEnhancedBridge
import com.example.shizuku.ShizukuEnvironmentTool
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuPackageInspectTool
import com.example.tools.ContactResolver
import com.example.tools.SafFileManagementTool
import com.example.tools.ShizukuStatusTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import com.example.tools.UiAutomationTool
import com.example.tools.intelligence.ToolCapabilityHealthMonitor
import com.example.tools.intelligence.ToolCompatibilityResolver
import com.example.tools.intelligence.ToolCompositionEngine
import com.example.tools.intelligence.ToolSelectionEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Clean Constructor-Injection container for NOVA Phase 3.
 */
class NovaAppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: NovaDatabase = NovaDatabase.getInstance(appContext)
    val preferencesDataStore: AppPreferencesDataStore =
        AppPreferencesDataStore(appContext.novaPreferencesDataStore)

    val conversationRepository: ConversationRepository =
        RoomConversationRepository(database.conversationDao(), database.messageDao())
    val usageRepository: UsageRepository = RoomUsageRepository(database.usageDao())
    val taskRepository: TaskRepository = RoomTaskRepository(database.taskDao())
    val toolExecutionRepository: ToolExecutionRepository =
        RoomToolExecutionRepository(database.toolExecutionStepDao())
    val notificationHistoryRepository: NotificationHistoryRepository =
        RoomNotificationHistoryRepository(database.notificationHistoryDao())
    val memoryRepository: MemoryRepository = RoomMemoryRepository(database.memoryDao())
    val activityRepository: ActivityRepository = RoomActivityRepository(database.activityLogDao())
    val preferencesRepository: PreferencesRepository =
        DataStorePreferencesRepository(preferencesDataStore)
    val credentialRepository: CredentialRepository = SecureCredentialStore.create(appContext)

    val safGrantRepository: SafGrantRepository = AndroidSafGrantRepository(appContext)
    val accessibilityUiAutomationBridge: AccessibilityUiAutomationBridge =
        AccessibilityUiAutomationBridge(appContext)
    val uiAutomationBridge: UiAutomationBridge = accessibilityUiAutomationBridge
    val notificationBridge: NotificationBridge =
        CompliantNotificationBridge(appContext, notificationHistoryRepository)
    val shizukuManager: ShizukuManager = ShizukuManager(DefaultRikkaShizukuBackend(appContext))
    val shizukuBridge: ShizukuEnhancedBridge = ShizukuEnhancedBridge(appContext, shizukuManager)
    val permissionRepository: PermissionRepository =
        SystemPermissionRepository(appContext, safGrantRepository, shizukuManager)
    val contactResolver: ContactResolver = ContactResolver(appContext)
    val appDiscoveryEngine: AppDiscoveryEngine = AppDiscoveryEngine(appContext)
    val appIntegrationRegistry: AppIntegrationRegistry = AppIntegrationRegistry(
        listOf(
            CalendarAlarmIntegrationAdapter(),
            NotesIntegrationAdapter(appDiscoveryEngine),
            MessagingIntegrationAdapter(contactResolver),
            DirectShareTargetAdapter(appDiscoveryEngine),
            GenericAppLaunchAdapter(appDiscoveryEngine)
        )
    )
    val crossAppExecutionEngine: CrossAppExecutionEngine = CrossAppExecutionEngine(
        context = appContext,
        integrationRegistry = appIntegrationRegistry,
        uiAutomationBridge = accessibilityUiAutomationBridge,
        shizukuManager = shizukuManager,
        appDiscoveryEngine = appDiscoveryEngine
    )
    val deviceExecutionRouter: DeviceExecutionRouter = DeviceExecutionRouter(
        shizukuManager = shizukuManager,
        canWriteSettingsProvider = {
            runCatching { android.provider.Settings.System.canWrite(appContext) }.getOrDefault(false)
        },
        hasContactsPermissionProvider = { contactResolver.hasContactsPermission() },
        hasSafGrantProvider = { safGrantRepository.hasValidGrant() }
    )
    val deviceCapabilityManager: DeviceCapabilityManager =
        DeviceCapabilityManager(shizukuManager, permissionRepository, uiAutomationBridge)
    val appResolver: AppResolver = AppResolver(appContext)
    val toolHealthRepository: ToolHealthRepository = RoomToolHealthRepository(database.toolHealthDao())
    val toolHealthMonitor: ToolCapabilityHealthMonitor = ToolCapabilityHealthMonitor(toolHealthRepository)
    val toolPermissionManager = DefaultToolPermissionManager(permissionRepository)
    val toolCompatibilityResolver = ToolCompatibilityResolver(appContext, toolPermissionManager, safGrantRepository)
    val toolSelectionEngine = ToolSelectionEngine(toolCompatibilityResolver)

    val toolExecutionEngine: ToolExecutionEngine = ToolExecutionEngine(
        handlers = listOf(
            DeviceDiagnosticsTool(appContext, uiAutomationBridge, notificationBridge, shizukuBridge),
            ListInstalledAppsTool(appResolver),
            AppControlTool(appContext, appResolver),
            BrowserControlTool(appContext),
            SystemSettingsTool(appContext),
            DeviceActionsTool(appContext, contactResolver),
            MediaControlTool(appContext),
            SafFileManagementTool(appContext, safGrantRepository),
            ClipboardTool(appContext),
            NotificationsTool(notificationBridge),
            UiAutomationTool(uiAutomationBridge),
            CrossAppWorkflowTool(crossAppExecutionEngine),
            ShizukuStatusTool(shizukuBridge),
            ShizukuEnvironmentTool(shizukuManager, deviceCapabilityManager),
            ShizukuPackageInspectTool(shizukuBridge, appResolver)
        ),
        permissionManager = toolPermissionManager,
        activityRepository = activityRepository,
        healthMonitor = toolHealthMonitor
    )

    val dispatchMutex: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex()
    val executionJournalRepository: com.example.agent.control.ExecutionJournalRepository =
        com.example.agent.control.RoomExecutionJournalRepository(
            claimDao = database.executionClaimDao(),
            grantDao = database.approvalGrantDao(),
            noProgressDao = database.executionNoProgressDao()
        )
    val commandPlanner: CommandPlanner = CommandPlanner(toolExecutionEngine, appResolver)
    val toolCatalogueRepository: ToolCatalogueRepository = toolExecutionEngine
    val toolExecutorRegistry: ToolExecutorRegistry = toolExecutionEngine

    val customProviderRepository: CustomProviderRepository = RoomCustomProviderRepository(
        providerDao = database.customProviderDao(),
        modelDao = database.customModelDao()
    )
    val customModelDiscoveryEngine: CustomModelDiscoveryEngine = CustomModelDiscoveryEngine()
    val providerConnectionTracker: ProviderConnectionTracker = ProviderConnectionTracker(appContext)

    val aiProviderFactory: AiProviderFactory = AiProviderFactory(
        customProviderRepository = customProviderRepository,
        discoveryEngine = customModelDiscoveryEngine
    )

    val longTermMemoryManager: LongTermMemoryManager = LongTermMemoryManager(
        memoryRepository = memoryRepository,
        preferencesRepository = preferencesRepository,
        providerFactory = aiProviderFactory
    )

    val agentRepository: AgentRepository = RoomAgentRepository(
        runDao = database.agentRunDao(),
        stepDao = database.agentStepDao(),
        eventDao = database.agentEventDao()
    )

    val decisionEngine: com.example.reasoning.DecisionEngine =
        com.example.reasoning.DecisionEngine.createDefault(commandPlanner)

    val notificationCoordinator: NotificationCoordinator = NotificationCoordinator(
        notificationBridge = notificationBridge,
        preferencesRepository = preferencesRepository
    )

    val runtimeCapabilityNegotiator: com.example.agent.control.CapabilityNegotiator =
        com.example.agent.control.NovaRuntimeCapabilityNegotiator(
            uiAutomationBridge = accessibilityUiAutomationBridge,
            shizukuManager = shizukuManager,
            permissionRepository = permissionRepository
        )

    val controlPlaneObservationProvider: com.example.agent.control.ObservationProvider =
        com.example.agent.control.ObservationProvider {
            val driver = accessibilityUiAutomationBridge.currentDriver()
            val dm = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
            val rotation = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
                ?: android.view.Surface.ROTATION_0
            val metrics = appContext.resources.displayMetrics
            val snap = runCatching { driver?.captureScreen() }.getOrNull()
            com.example.agent.control.AndroidAgentObservation.fromUiSnapshot(
                snapshot = snap,
                screenWidth = metrics.widthPixels,
                screenHeight = metrics.heightPixels,
                displayRotation = rotation,
                capabilitySummary = accessibilityUiAutomationBridge.statusSummary
            )
        }

    val agentOrchestrator: AgentOrchestrator = AgentOrchestrator.createDefault(
        agentRepository = agentRepository,
        providerFactory = aiProviderFactory,
        toolExecutionEngine = toolExecutionEngine,
        commandPlanner = commandPlanner,
        memoryRepository = memoryRepository,
        conversationRepository = conversationRepository,
        activityRepository = activityRepository,
        longTermMemoryManager = longTermMemoryManager,
        decisionEngine = decisionEngine,
        permissionRepository = permissionRepository,
        healthMonitor = toolHealthMonitor,
        notificationCoordinator = notificationCoordinator,
        observationProvider = controlPlaneObservationProvider,
        capabilityNegotiator = runtimeCapabilityNegotiator,
        dispatchMutex = dispatchMutex,
        journalRepository = executionJournalRepository
    )

    val executionDispatchGateway: com.example.agent.control.ExecutionDispatchGateway =
        com.example.agent.control.ExecutionDispatchGateway(
            toolExecutionEngine = toolExecutionEngine,
            controller = agentOrchestrator.controlPlaneController
                ?: com.example.agent.control.AgentExecutionController(
                    observationProvider = controlPlaneObservationProvider,
                    motor = com.example.agent.control.NovaToolEngineMotor(toolExecutionEngine),
                    capabilityNegotiator = runtimeCapabilityNegotiator,
                    executionMutex = dispatchMutex,
                    journalRepository = executionJournalRepository
                ),
            journalRepository = executionJournalRepository,
            dispatchMutex = dispatchMutex,
            uiAutomationBridge = accessibilityUiAutomationBridge
        )

    val toolCompositionEngine = ToolCompositionEngine(toolExecutionEngine, executionDispatchGateway)

    val scheduledTaskRepository: ScheduledTaskRepository = RoomScheduledTaskRepository(
        taskDao = database.scheduledTaskDao(),
        executionDao = database.scheduledTaskExecutionDao()
    )

    val taskTriggerEngine: TaskTriggerEngine = TaskTriggerEngine(appContext)

    val backgroundExecutionCoordinator: BackgroundExecutionCoordinator = BackgroundExecutionCoordinator(
        scheduledTaskRepository = scheduledTaskRepository,
        agentOrchestrator = agentOrchestrator,
        preferencesRepository = preferencesRepository,
        credentialRepository = credentialRepository,
        activityRepository = activityRepository,
        triggerEngine = taskTriggerEngine,
        notificationCoordinator = notificationCoordinator
    )

    val agentScheduleManager: AgentScheduleManager = AgentScheduleManager(
        context = appContext,
        scheduledTaskRepository = scheduledTaskRepository,
        triggerEngine = taskTriggerEngine,
        executionCoordinator = backgroundExecutionCoordinator,
        preferencesRepository = preferencesRepository,
        activityRepository = activityRepository
    )

    val scheduledTaskRecoveryManager: ScheduledTaskRecoveryManager = ScheduledTaskRecoveryManager(
        scheduledTaskRepository = scheduledTaskRepository,
        scheduleManager = agentScheduleManager,
        preferencesRepository = preferencesRepository,
        activityRepository = activityRepository
    )

    val proactiveSuggestionEngine: ProactiveSuggestionEngine = ProactiveSuggestionEngine()

    val reliabilityRepository: ReliabilityRepository = RoomReliabilityRepository(
        candidateDao = database.improvementCandidateDao(),
        snapshotDao = database.reliabilitySnapshotDao()
    )
    val agentPerformanceAnalyzer: AgentPerformanceAnalyzer = AgentPerformanceAnalyzer(
        agentRepository = agentRepository,
        toolHealthRepository = toolHealthRepository,
        scheduledTaskRepository = scheduledTaskRepository
    )
    val reliabilityScorer: ReliabilityScorer = ReliabilityScorer()
    val regressionGuard: RegressionGuard = RegressionGuard()
    val strategyLearningManager: StrategyLearningManager = StrategyLearningManager(
        reliabilityRepository = reliabilityRepository,
        memoryRepository = memoryRepository,
        activityRepository = activityRepository,
        regressionGuard = regressionGuard
    )
    val improvementCandidateEngine: ImprovementCandidateEngine = ImprovementCandidateEngine(
        reliabilityRepository = reliabilityRepository
    )
    val optimizationManager: OptimizationManager = OptimizationManager(
        activityRepository = activityRepository,
        scheduledTaskRepository = scheduledTaskRepository,
        memoryRepository = memoryRepository,
        longTermMemoryManager = longTermMemoryManager
    )

    // SKYDIVING — voice-controlled screen interaction integrated with existing Accessibility & AI stack
    val skydivingVoiceController: com.example.skydiving.SkydivingVoiceController =
        com.example.skydiving.AndroidSkydivingVoiceController(appContext)
    val skydivingScreenObserver: com.example.skydiving.SkydivingScreenObserver =
        com.example.skydiving.SkydivingScreenObserver(
            bridge = accessibilityUiAutomationBridge,
            ownPackageName = appContext.packageName,
            screenChangeSequenceProvider = {
                com.example.automation.NovaAccessibilityService.currentScreenChangeSequence()
            }
        )
    val skydivingCommandEngine: com.example.skydiving.SkydivingCommandEngine =
        com.example.skydiving.SkydivingCommandEngine(
            aiPlanner = com.example.skydiving.NovaProviderSkydivingAiPlanner(
                providerFactory = aiProviderFactory,
                credentialRepository = credentialRepository,
                configProvider = { preferencesRepository.preferencesFlow.first().aiConfig }
            )
        )
    val skydivingSessionManager: com.example.skydiving.SkydivingSessionManager =
        com.example.skydiving.SkydivingSessionManager(
            observer = skydivingScreenObserver,
            voiceController = skydivingVoiceController,
            commandEngine = skydivingCommandEngine,
            appLauncher = com.example.skydiving.SkydivingSessionManager.createAndroidAppLauncher(
                context = appContext,
                appDiscoveryEngine = appDiscoveryEngine
            ),
            driverProvider = { accessibilityUiAutomationBridge.currentDriver() },
            capabilityProvider = {
                val aiCfg = preferencesRepository.preferencesFlow.first().aiConfig
                val resolved = runCatching {
                    aiProviderFactory.resolveAgentTarget(aiCfg, credentialRepository)
                }.getOrNull()
                val aiReady = resolved != null && (!resolved.requiresApiKey || !resolved.apiKey.isNullOrBlank())
                com.example.skydiving.SkydivingSessionManager.inspectAndroidCapabilities(
                    context = appContext,
                    bridge = accessibilityUiAutomationBridge,
                    voiceController = skydivingVoiceController,
                    aiConfigured = aiReady,
                    aiProviderLabel = resolved?.displayProviderName ?: "Local Command Mode"
                )
            },
            speechRateProvider = { preferencesRepository.preferencesFlow.first().voiceSettings.ttsSpeechRate },
            languageCodeProvider = { preferencesRepository.preferencesFlow.first().voiceSettings.languageCode },
            screenChangeSequenceFlow = com.example.automation.NovaAccessibilityService.screenChangeFlow.let { flow ->
                kotlinx.coroutines.flow.flow {
                    flow.collect { emit(it.sequence) }
                }
            }
        ).also { manager ->
            manager.onStartOverlayRequested = {
                com.example.skydiving.SkydivingOverlayService.start(appContext)
            }
            manager.onStopOverlayRequested = {
                com.example.skydiving.SkydivingOverlayService.stop(appContext)
            }
        }

    init {
        runCatching { shizukuManager.initialize() }
        initializeAndRecover()
    }

    private fun initializeAndRecover() {
        initScope.launch {
            val reconciledClaims = executionDispatchGateway.reconcileOnStartup()
            if (reconciledClaims > 0) {
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Execution Claims Reconciled",
                        description = "Marked $reconciledClaims interrupted in-flight action(s) as UNCERTAIN (no automatic retry) after restart.",
                        status = ActivityStatus.INFO,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
            agentOrchestrator.recoverInterruptedRuns()
            scheduledTaskRecoveryManager.reconcileOnStartup("APP_START")
            val recoveredCount = taskRepository.recoverInterruptedTasks()
            if (recoveredCount > 0) {
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Tasks Recovered Safely",
                        description = "Paused $recoveredCount interrupted task(s) after restart. Review and approve before resuming.",
                        status = ActivityStatus.INFO,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            if (database.taskDao().count() == 0) {
                database.taskDao().insertAll(SeedData.demoTasks())
            }
            if (database.memoryDao().count() == 0) {
                database.memoryDao().insertAll(SeedData.demoMemories())
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Automation Engine Ready",
                        description = "NOVA Phase 9 ready with registry-controlled Android tools (Creator Program-compliant mode).",
                        status = ActivityStatus.INFO,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            if (reliabilityRepository.getLatestSnapshot() == null) {
                val telemetry = agentPerformanceAnalyzer.analyze()
                val snapshot = reliabilityScorer.score(telemetry)
                reliabilityRepository.recordSnapshot(snapshot)
            }
        }
    }
}
