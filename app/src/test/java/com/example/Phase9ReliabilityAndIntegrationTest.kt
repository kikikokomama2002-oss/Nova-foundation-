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
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.agent.AgentOrchestrator
import com.example.ai.AiProviderFactory
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomActivityRepository
import com.example.data.repository.RoomAgentRepository
import com.example.data.repository.RoomConversationRepository
import com.example.data.repository.RoomMemoryRepository
import com.example.data.repository.RoomReliabilityRepository
import com.example.data.repository.RoomScheduledTaskRepository
import com.example.data.repository.RoomToolHealthRepository
import com.example.data.repository.RoomUsageRepository
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementCategory
import com.example.domain.model.ImprovementStatus
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.NotificationRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.ScheduledTaskExecutionRecord
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.UiAutomationBridge
import com.example.memory.LongTermMemoryManager
import com.example.presentation.settings.SettingsScreen
import com.example.presentation.settings.SettingsViewModel
import com.example.reasoning.DecisionEngine
import com.example.reliability.AgentPerformanceAnalyzer
import com.example.reliability.ImprovementCandidateEngine
import com.example.reliability.OptimizationManager
import com.example.reliability.RegressionCheckResult
import com.example.reliability.RegressionGuard
import com.example.reliability.ReliabilityScorer
import com.example.reliability.StrategyLearningManager
import com.example.scheduler.AgentScheduleManager
import com.example.scheduler.BackgroundExecutionCoordinator
import com.example.scheduler.BackgroundExecutionOutcome
import com.example.scheduler.NotificationCoordinator
import com.example.scheduler.TaskTriggerEngine
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import com.example.tools.intelligence.ToolCapabilityHealthMonitor
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class Phase9ReliabilityAndIntegrationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var ctx: Context
    private lateinit var db: NovaDatabase
    private lateinit var prefsFlow: MutableStateFlow<AppPreferences>
    private lateinit var prefsRepo: PreferencesRepository
    private lateinit var credRepo: CredentialRepository
    private lateinit var permRepo: PermissionRepository
    private lateinit var activityRepo: RoomActivityRepository
    private lateinit var memoryRepo: RoomMemoryRepository
    private lateinit var agentRepo: RoomAgentRepository
    private lateinit var healthRepo: RoomToolHealthRepository
    private lateinit var scheduleRepo: RoomScheduledTaskRepository
    private lateinit var reliabilityRepo: RoomReliabilityRepository
    private lateinit var analyzer: AgentPerformanceAnalyzer
    private lateinit var scorer: ReliabilityScorer
    private lateinit var guard: RegressionGuard
    private lateinit var candidateEngine: ImprovementCandidateEngine
    private lateinit var learningManager: StrategyLearningManager
    private lateinit var optimizationManager: OptimizationManager

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx)

        db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        prefsFlow = MutableStateFlow(
            AppPreferences(
                notificationsEnabled = true,
                backgroundExecutionEnabled = true,
                proactiveSuggestionsEnabled = true,
                memoryConsolidationEnabled = false
            )
        )
        prefsRepo = object : PreferencesRepository {
            override val preferencesFlow: Flow<AppPreferences> = prefsFlow
            override suspend fun updateThemeMode(mode: AppThemeMode) {}
            override suspend fun updateLanguage(language: AppLanguage) {}
            override suspend fun updateNotificationsEnabled(enabled: Boolean) {}
            override suspend fun updateSaveConversationHistory(enabled: Boolean) {}
            override suspend fun updatePrivacyRedactLogs(enabled: Boolean) {}
            override suspend fun updateAiConfig(config: AiProviderConfig) {}
            override suspend fun updateVoiceSettings(settings: VoiceSettings) {}
        }
        credRepo = object : CredentialRepository {
            override fun hasApiKey(providerType: AiProviderType) = false
            override fun getApiKey(providerType: AiProviderType): String? = null
            override fun saveApiKey(providerType: AiProviderType, apiKey: String) = false
            override fun clearApiKey(providerType: AiProviderType) {}
            override fun getMaskedHint(providerType: AiProviderType): String? = null
            override fun getKeyStorageStatus() = "Test Store"
        }
        permRepo = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
                SystemPermissionState(
                    type = PermissionType.POST_NOTIFICATIONS,
                    title = "Notifications",
                    description = "Post notifications",
                    rationale = "Notify user",
                    status = PermissionStatus.GRANTED,
                    targetPhase = "Phase 3",
                    checkedLive = true,
                    statusDetail = "Granted"
                )
            )
        }

        activityRepo = RoomActivityRepository(db.activityLogDao())
        memoryRepo = RoomMemoryRepository(db.memoryDao())
        agentRepo = RoomAgentRepository(db.agentRunDao(), db.agentStepDao(), db.agentEventDao())
        healthRepo = RoomToolHealthRepository(db.toolHealthDao())
        scheduleRepo = RoomScheduledTaskRepository(db.scheduledTaskDao(), db.scheduledTaskExecutionDao())
        reliabilityRepo = RoomReliabilityRepository(
            db.improvementCandidateDao(),
            db.reliabilitySnapshotDao()
        )

        analyzer = AgentPerformanceAnalyzer(agentRepo, healthRepo, scheduleRepo)
        scorer = ReliabilityScorer()
        guard = RegressionGuard()
        candidateEngine = ImprovementCandidateEngine(reliabilityRepo)
        learningManager = StrategyLearningManager(reliabilityRepo, memoryRepo, activityRepo, guard)
        optimizationManager = OptimizationManager(activityRepo, scheduleRepo, memoryRepo, null)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun analyzerAndScorerAccuratelyReflectMeasuredRunsDegradedToolsAndSchedules() = runBlocking {
        agentRepo.upsertRun(
            AgentRun(
                id = "run-ok",
                goal = "Check battery status",
                state = AgentTaskState.COMPLETED,
                budgetLimits = AgentBudgetLimits(),
                budgetUsage = AgentBudgetUsage(iterationsUsed = 1, replansUsed = 0)
            )
        )
        agentRepo.replaceSteps(
            "run-ok",
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = "run-ok",
                    orderIndex = 0,
                    description = "Check battery",
                    objective = "Read battery telemetry",
                    toolId = "device_info",
                    status = AgentStepStatus.COMPLETED,
                    retryCount = 0
                )
            )
        )
        agentRepo.upsertRun(
            AgentRun(
                id = "run-fail",
                goal = "Open missing tool",
                state = AgentTaskState.FAILED,
                budgetLimits = AgentBudgetLimits(),
                budgetUsage = AgentBudgetUsage(iterationsUsed = 2, replansUsed = 1)
            )
        )
        agentRepo.replaceSteps(
            "run-fail",
            listOf(
                AgentPlanStep(
                    stepId = "s2",
                    runId = "run-fail",
                    orderIndex = 0,
                    description = "Retry step",
                    objective = "Retry failing tool",
                    toolId = "browser_control",
                    status = AgentStepStatus.FAILED,
                    retryCount = 1
                )
            )
        )

        val healthMonitor = ToolCapabilityHealthMonitor(healthRepo)
        healthMonitor.recordOutcome("device_info", ToolExecutionResult.Succeeded("ok"), durationMs = 1500L)
        repeat(3) {
            healthMonitor.recordOutcome("browser_control", ToolExecutionResult.TimedOut("browser_control", 2000L), durationMs = 200L)
        }

        scheduleRepo.upsertScheduledTask(
            ScheduledTask(
                id = "sched-1",
                title = "Health check",
                goalOrCommand = "Check battery",
                dedupKey = "k-health",
                createdAt = 10L,
                updatedAt = 10L
            )
        )
        scheduleRepo.recordExecution(
            ScheduledTaskExecutionRecord(
                id = "exec-1",
                scheduledTaskId = "sched-1",
                scheduledTaskTitle = "Health check",
                status = ScheduledExecutionStatus.SUCCEEDED,
                startedAt = 10L,
                finishedAt = 20L,
                summary = "Done"
            )
        )

        val telemetry = analyzer.analyze()
        assertEquals(2, telemetry.totalRuns)
        assertEquals(1, telemetry.completedRuns)
        assertEquals(1, telemetry.failedRuns)
        assertEquals(0.5f, telemetry.agentSuccessRate, 0.01f)
        assertEquals(0.5f, telemetry.retryRate, 0.01f)
        assertEquals(0.5f, telemetry.replanRate, 0.01f)
        assertTrue(telemetry.degradedToolIds.contains("browser_control"))
        assertEquals(1.0f, telemetry.scheduleSuccessRate, 0.01f)

        val snapshot = scorer.score(telemetry)
        assertTrue(snapshot.overallScore in 10..80)
        assertTrue(snapshot.summary.contains("browser_control"))

        reliabilityRepo.recordSnapshot(snapshot)
        assertEquals(snapshot.id, reliabilityRepo.getLatestSnapshot()?.id)
    }

    @Test
    fun regressionGuardBlocksUnconfirmedOutOfBoundsAndRegressionsAndSupportsApplyRollback() = runBlocking {
        val healthMonitor = ToolCapabilityHealthMonitor(healthRepo)
        healthMonitor.recordOutcome("device_info", ToolExecutionResult.Succeeded("ok"), durationMs = 1600L)
        repeat(3) { healthMonitor.recordOutcome("browser_control", ToolExecutionResult.TimedOut("browser_control", 2000L), durationMs = 200L) }
        agentRepo.upsertRun(
            AgentRun(
                id = "r-replan",
                goal = "Complex task",
                state = AgentTaskState.COMPLETED,
                budgetLimits = AgentBudgetLimits(),
                budgetUsage = AgentBudgetUsage(replansUsed = 1)
            )
        )
        val telemetry = analyzer.analyze()
        val snapshot = scorer.score(telemetry)
        val candidates = candidateEngine.evaluateAndPropose(telemetry, snapshot.overallScore)
        assertTrue(candidates.size >= 2)

        val timeoutCand = candidates.first { it.targetKey == "tool_timeout_multiplier" }

        val blockedUnconfirmed = learningManager.applyCandidate(
            candidateId = timeoutCand.id,
            currentScore = 80,
            userConfirmed = false
        )!!
        assertEquals(ImprovementStatus.BLOCKED_REGRESSION, blockedUnconfirmed.status)
        assertEquals("1.0", learningManager.getParameter("tool_timeout_multiplier", "1.0"))

        val lowScoreBlock = guard.validateApplication(timeoutCand, currentScore = 30, userConfirmed = true)
        assertTrue(lowScoreBlock is RegressionCheckResult.Blocked)
        val dropBlock = guard.validateApplication(
            timeoutCand.copy(baselineScore = 90),
            currentScore = 60,
            userConfirmed = true
        )
        assertTrue(dropBlock is RegressionCheckResult.Blocked)

        val badKey = ImprovementCandidate(
            id = "bad-1",
            title = "Bad key",
            rationale = "Invalid",
            category = ImprovementCategory.TOOL_TIMEOUT_BUFFER,
            targetKey = "arbitrary_code",
            proposedValue = "99.0",
            expectedBenefit = "None"
        )
        assertTrue(guard.validateApplication(badKey, 90, true) is RegressionCheckResult.Blocked)
        assertTrue(
            guard.validateApplication(
                timeoutCand.copy(proposedValue = "5.0"),
                90,
                true
            ) is RegressionCheckResult.Blocked
        )

        val applied = learningManager.applyCandidate(
            candidateId = timeoutCand.id,
            currentScore = timeoutCand.baselineScore,
            userConfirmed = true
        )!!
        assertEquals(ImprovementStatus.APPROVED_APPLIED, applied.status)
        assertEquals("1.25", learningManager.getParameter("tool_timeout_multiplier", "1.0"))
        assertNotNull(memoryRepo.getMemoryById("tuning_tool_timeout_multiplier"))

        val rolledBack = learningManager.rollbackCandidate(timeoutCand.id)!!
        assertEquals(ImprovementStatus.ROLLED_BACK, rolledBack.status)
        assertEquals("1.0", learningManager.getParameter("tool_timeout_multiplier", "1.0"))
        assertNull(memoryRepo.getMemoryById("tuning_tool_timeout_multiplier"))
    }

    @Test
    fun optimizationManagerPrunesOldLogsAndExecutionsAndRemovesOnlyExpiredNonPinnedMemories() = runBlocking {
        val now = 1_000_000L
        repeat(10) { idx ->
            activityRepo.log(
                ActivityLog(
                    id = "log-$idx",
                    action = "Action $idx",
                    description = "Desc",
                    status = ActivityStatus.INFO,
                    timestamp = now + idx
                )
            )
        }
        scheduleRepo.upsertScheduledTask(
            ScheduledTask(
                id = "sched-maint",
                title = "Maint",
                goalOrCommand = "Check battery",
                dedupKey = "maint-k",
                createdAt = now,
                updatedAt = now
            )
        )
        repeat(8) { idx ->
            scheduleRepo.recordExecution(
                ScheduledTaskExecutionRecord(
                    id = "sexec-$idx",
                    scheduledTaskId = "sched-maint",
                    scheduledTaskTitle = "Maint",
                    status = ScheduledExecutionStatus.SUCCEEDED,
                    startedAt = now + idx,
                    finishedAt = now + idx + 1,
                    summary = "Ok"
                )
            )
        }
        memoryRepo.upsertMemory(
            MemoryRecord(
                id = "mem-expired",
                title = "Temp note",
                content = "Expired content",
                category = MemoryCategory.EPISODIC,
                isPinned = false,
                expiresAt = now - 100L,
                createdAt = 100L,
                updatedAt = 100L
            )
        )
        memoryRepo.upsertMemory(
            MemoryRecord(
                id = "mem-pinned",
                title = "Pinned rule",
                content = "Never delete pinned",
                category = MemoryCategory.CONSTRAINT,
                isPinned = true,
                expiresAt = now - 100L,
                createdAt = 100L,
                updatedAt = 100L
            )
        )

        val report = optimizationManager.runMaintenance(
            maxActivityLogs = 4,
            maxScheduleExecutions = 3,
            now = now
        )
        assertEquals(6, report.prunedActivityLogs)
        assertEquals(5, report.prunedScheduleExecutions)
        assertEquals(1, report.expiredMemoriesRemoved)

        val logs = activityRepo.observeActivityLogs().first()
        assertEquals(5, logs.size)
        assertEquals(3, scheduleRepo.getRecentExecutionsSnapshot(20).size)
        assertNull(memoryRepo.getMemoryById("mem-expired"))
        assertNotNull(memoryRepo.getMemoryById("mem-pinned"))
    }

    @Test
    fun roomMigrationV1ThroughV9PreservesExistingDataAndCreatesReliabilityTables() {
        val dbName = "nova-v1-to-v9-test-${System.nanoTime()}.db"
        ctx.deleteDatabase(dbName)

        val helperV1 = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastMessagePreview` TEXT NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `deliveryState` TEXT NOT NULL, `errorMessage` TEXT, `modelUsed` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_timestamp` ON `messages` (`timestamp`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `tasks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, `errorDetail` TEXT, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `memories` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `activity_logs` (`id` TEXT NOT NULL, `action` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `taskId` TEXT, `errorDetail` TEXT, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_activity_logs_timestamp` ON `activity_logs` (`timestamp`)")
                        db.execSQL("INSERT INTO `memories` VALUES ('v1-mem', 'Legacy Pref', 'Offline first', 'PREFERENCE', 100, 100, 1, 0)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helperV1.writableDatabase.use { vdb ->
            NovaDatabase.MIGRATION_1_2.migrate(vdb)
            NovaDatabase.MIGRATION_2_3.migrate(vdb)
            NovaDatabase.MIGRATION_3_4.migrate(vdb)
            NovaDatabase.MIGRATION_4_5.migrate(vdb)
            NovaDatabase.MIGRATION_5_6.migrate(vdb)
            NovaDatabase.MIGRATION_6_7.migrate(vdb)
            NovaDatabase.MIGRATION_7_8.migrate(vdb)
            vdb.execSQL("PRAGMA user_version = 8")
        }
        helperV1.close()

        val upgraded = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            val preserved = RoomMemoryRepository(upgraded.memoryDao()).getMemoryById("v1-mem")
            assertNotNull(preserved)
            assertEquals("Offline first", preserved!!.content)

            val relRepo = RoomReliabilityRepository(
                upgraded.improvementCandidateDao(),
                upgraded.reliabilitySnapshotDao()
            )
            relRepo.upsertCandidate(
                ImprovementCandidate(
                    id = "cand-v9",
                    title = "Verified proposal",
                    rationale = "Test migration",
                    category = ImprovementCategory.TOOL_TIMEOUT_BUFFER,
                    targetKey = "tool_timeout_multiplier",
                    proposedValue = "1.25",
                    expectedBenefit = "Resilience"
                )
            )
            assertEquals(1, relRepo.getImprovementCandidatesSnapshot().size)
        }
        upgraded.close()
        ctx.deleteDatabase(dbName)
    }

    @Test
    fun endToEndPhase6Through9PipelineExecutesScoresProposesAppliesAndOptimizes() = runBlocking {
        val convRepo = RoomConversationRepository(db.conversationDao(), db.messageDao())
        val notifBridge = object : NotificationBridge {
            override val isListenerDeclared = false
            override val isListenerConnected = false
            override val canPostLocalNotifications = true
            override val statusSummary = "Ready"
            override suspend fun postLocalNotification(
                title: String,
                body: String,
                channelId: String,
                tag: String?,
                notificationId: Int?
            ) = com.example.domain.model.ToolResult("notifications", true, "Posted")
            override suspend fun listAvailableNotifications(redactSensitive: Boolean) =
                emptyList<NotificationRecord>()
        }
        val uiBridge = object : UiAutomationBridge {
            override val isServiceDeclared = false
            override val isServiceConnected = false
            override val statusSummary = "Compliant"
            override fun listLimitations() = emptyList<String>()
            override suspend fun inspectActiveUi(contextDescription: String?) =
                com.example.domain.model.ToolResult("ui_automation", false, "Unavailable")
        }
        val shizukuBridge = object : ShizukuBridge {
            override val isInstalled = false
            override val isBinderAvailable = false
            override val isAuthorized = false
            override val statusSummary = "Absent"
            override fun explainCapabilities() = "Optional"
        }

        val healthMonitor = ToolCapabilityHealthMonitor(healthRepo)
        val engine = ToolExecutionEngine(
            handlers = listOf(
                DeviceDiagnosticsTool(ctx, uiBridge, notifBridge, shizukuBridge),
                SystemSettingsTool(ctx)
            ),
            permissionManager = DefaultToolPermissionManager(permRepo),
            activityRepository = activityRepo,
            healthMonitor = healthMonitor
        )
        val planner = CommandPlanner(engine)
        val decisionEngine = DecisionEngine.createDefault(planner)
        val memoryManager = LongTermMemoryManager(memoryRepo, prefsRepo)
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = agentRepo,
            providerFactory = AiProviderFactory(),
            toolExecutionEngine = engine,
            commandPlanner = planner,
            memoryRepository = memoryRepo,
            conversationRepository = convRepo,
            activityRepository = activityRepo,
            longTermMemoryManager = memoryManager,
            decisionEngine = decisionEngine,
            permissionRepository = permRepo,
            healthMonitor = healthMonitor
        )

        val triggerEngine = TaskTriggerEngine(ctx)
        val coordinator = BackgroundExecutionCoordinator(
            scheduledTaskRepository = scheduleRepo,
            agentOrchestrator = orchestrator,
            preferencesRepository = prefsRepo,
            credentialRepository = credRepo,
            activityRepository = activityRepo,
            triggerEngine = triggerEngine,
            notificationCoordinator = NotificationCoordinator(notifBridge, prefsRepo)
        )
        val schedManager = AgentScheduleManager(
            context = ctx,
            scheduledTaskRepository = scheduleRepo,
            triggerEngine = triggerEngine,
            executionCoordinator = coordinator,
            preferencesRepository = prefsRepo,
            activityRepository = activityRepo
        )

        val run = orchestrator.startGoal(
            goal = "Check battery diagnostics",
            config = AiProviderConfig(),
            apiKey = null,
            autoExecute = true
        )
        assertEquals(AgentTaskState.COMPLETED, run.state)
        assertNotNull(healthRepo.getHealth("device_info"))

        val sched = schedManager.scheduleTask(
            title = "Scheduled Diagnostics",
            goalOrCommand = "Check battery status",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        )
        val bgOutcome = schedManager.runNow(sched.task.id)
        assertTrue(bgOutcome is BackgroundExecutionOutcome.Succeeded)

        val telemetry = analyzer.analyze()
        assertTrue(telemetry.totalRuns >= 2)
        assertEquals(1.0f, telemetry.agentSuccessRate, 0.01f)
        val snapshot = scorer.score(telemetry)
        assertTrue(snapshot.overallScore >= 85)
        reliabilityRepo.recordSnapshot(snapshot)

        val maintenance = optimizationManager.runMaintenance()
        assertNotNull(maintenance.summary)
    }

    @Test
    fun settingsScreenDisplaysReliabilityControlsAnalyzeApproveRollbackAndOptimize() {
        runBlocking {
            val healthMonitor = ToolCapabilityHealthMonitor(healthRepo)
            healthMonitor.recordOutcome("device_info", ToolExecutionResult.Succeeded("ok"), durationMs = 1500L)
        }
        val vm = SettingsViewModel(
            preferencesRepository = prefsRepo,
            conversationRepository = RoomConversationRepository(db.conversationDao(), db.messageDao()),
            memoryRepository = memoryRepo,
            activityRepository = activityRepo,
            credentialRepository = credRepo,
            usageRepository = RoomUsageRepository(db.usageDao()),
            scheduledTaskRepository = scheduleRepo,
            reliabilityRepository = reliabilityRepo,
            agentPerformanceAnalyzer = analyzer,
            reliabilityScorer = scorer,
            improvementCandidateEngine = candidateEngine,
            strategyLearningManager = learningManager,
            optimizationManager = optimizationManager
        )

        composeRule.setContent {
            NovaTheme {
                SettingsScreen(viewModel = vm, onBack = {})
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("settings_analyze_telemetry_button"))
        composeRule.onNodeWithTag("settings_analyze_telemetry_button").performClick()
        composeRule.waitUntil(5_000L) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            vm.uiState.value.latestSnapshot != null &&
                vm.uiState.value.improvementCandidates.any { it.targetKey == "tool_timeout_multiplier" }
        }

        val candId = "cand_tool_timeout_multiplier"
        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("candidate_approve_$candId"))
        composeRule.onNodeWithTag("candidate_approve_$candId").performClick()
        composeRule.waitUntil(5_000L) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            vm.uiState.value.improvementCandidates.firstOrNull { it.id == candId }?.status ==
                ImprovementStatus.APPROVED_APPLIED
        }

        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("candidate_rollback_$candId"))
        composeRule.onNodeWithTag("candidate_rollback_$candId").performClick()
        composeRule.waitUntil(5_000L) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            vm.uiState.value.improvementCandidates.firstOrNull { it.id == candId }?.status ==
                ImprovementStatus.ROLLED_BACK
        }

        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasTestTag("settings_optimize_storage_button"))
        composeRule.onNodeWithTag("settings_optimize_storage_button").performClick()
        composeRule.waitUntil(5_000L) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            vm.uiState.value.lastMaintenanceReport != null
        }

        composeRule.onNodeWithTag("settings_list").performScrollToNode(hasText("Phase 9 — Production Release"))
        composeRule.onNodeWithText("Phase 9 — Production Release").assertIsDisplayed()
    }
}
