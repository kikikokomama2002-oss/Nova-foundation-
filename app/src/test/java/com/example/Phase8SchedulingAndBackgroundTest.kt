package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import android.util.Log
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import java.util.concurrent.Executor
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.ai.AiProviderFactory
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomActivityRepository
import com.example.data.repository.RoomAgentRepository
import com.example.data.repository.RoomConversationRepository
import com.example.data.repository.RoomMemoryRepository
import com.example.data.repository.RoomScheduledTaskRepository
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.NotificationRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledExecutionStatus
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolResult
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.CredentialRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.UiAutomationBridge
import com.example.scheduler.AgentScheduleManager
import com.example.scheduler.BackgroundExecutionCoordinator
import com.example.scheduler.BackgroundExecutionOutcome
import com.example.scheduler.NotificationCoordinator
import com.example.scheduler.ProactiveSuggestionEngine
import com.example.scheduler.ScheduledTaskRecoveryManager
import com.example.scheduler.ScheduledTaskWorker
import com.example.scheduler.TaskTriggerEngine
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.AgentRepository
import com.example.domain.tool.ToolHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase8SchedulingAndBackgroundTest {

    private lateinit var ctx: Context
    private lateinit var db: NovaDatabase
    private lateinit var prefsFlow: MutableStateFlow<AppPreferences>
    private lateinit var prefsRepo: PreferencesRepository
    private lateinit var credRepo: CredentialRepository
    private lateinit var permRepo: PermissionRepository
    private lateinit var activityRepo: RoomActivityRepository
    private lateinit var agentRepo: RoomAgentRepository
    private lateinit var scheduleRepo: RoomScheduledTaskRepository
    private lateinit var postedAlerts: MutableList<Pair<String, String>>
    private lateinit var orchestrator: AgentOrchestrator
    private lateinit var coordinator: BackgroundExecutionCoordinator
    private lateinit var scheduleManager: AgentScheduleManager
    private lateinit var recoveryManager: ScheduledTaskRecoveryManager
    private lateinit var memRepo: RoomMemoryRepository
    private lateinit var convRepo: RoomConversationRepository
    private lateinit var notifBridge: NotificationBridge
    private lateinit var uiBridge: UiAutomationBridge
    private lateinit var shizukuBridge: ShizukuBridge

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        val wmConfig = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setTaskExecutor(SynchronousExecutor())
            .setExecutor(Executor { /* tests drive ScheduledTaskWorker explicitly to avoid background races */ })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx, wmConfig)

        db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        prefsFlow = MutableStateFlow(
            AppPreferences(
                notificationsEnabled = true,
                backgroundExecutionEnabled = true,
                proactiveSuggestionsEnabled = true
            )
        )
        prefsRepo = object : PreferencesRepository {
            override val preferencesFlow: Flow<AppPreferences> = prefsFlow
            override suspend fun updateThemeMode(mode: AppThemeMode) {}
            override suspend fun updateLanguage(language: AppLanguage) {}
            override suspend fun updateNotificationsEnabled(enabled: Boolean) {
                prefsFlow.value = prefsFlow.value.copy(notificationsEnabled = enabled)
            }
            override suspend fun updateSaveConversationHistory(enabled: Boolean) {}
            override suspend fun updatePrivacyRedactLogs(enabled: Boolean) {}
            override suspend fun updateBackgroundExecutionEnabled(enabled: Boolean) {
                prefsFlow.value = prefsFlow.value.copy(backgroundExecutionEnabled = enabled)
            }
            override suspend fun updateProactiveSuggestionsEnabled(enabled: Boolean) {
                prefsFlow.value = prefsFlow.value.copy(proactiveSuggestionsEnabled = enabled)
            }
            override suspend fun updateAiConfig(config: AiProviderConfig) {}
            override suspend fun updateVoiceSettings(settings: VoiceSettings) {}
        }

        credRepo = object : CredentialRepository {
            override fun hasApiKey(providerType: AiProviderType) = false
            override fun getApiKey(providerType: AiProviderType): String? = null
            override fun saveApiKey(providerType: AiProviderType, apiKey: String) = false
            override fun clearApiKey(providerType: AiProviderType) {}
            override fun getMaskedHint(providerType: AiProviderType): String? = null
            override fun getKeyStorageStatus() = "Test store"
        }

        permRepo = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
                SystemPermissionState(
                    type = PermissionType.POST_NOTIFICATIONS,
                    title = "Notifications",
                    description = "Post NOVA local notifications",
                    rationale = "Remind user on schedule outcome",
                    status = PermissionStatus.GRANTED,
                    targetPhase = "Phase 3",
                    checkedLive = true,
                    statusDetail = "Notifications permitted"
                )
            )
        }

        postedAlerts = mutableListOf()
        notifBridge = object : NotificationBridge {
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
            ): ToolResult {
                postedAlerts.add(title to body)
                return ToolResult("notifications", true, "Posted")
            }
            override suspend fun listAvailableNotifications(redactSensitive: Boolean) =
                emptyList<NotificationRecord>()
        }

        uiBridge = object : UiAutomationBridge {
            override val isServiceDeclared = false
            override val isServiceConnected = false
            override val statusSummary = "Compliant"
            override fun listLimitations() = emptyList<String>()
            override suspend fun inspectActiveUi(contextDescription: String?) =
                ToolResult("ui_automation", false, "Unavailable")
        }

        shizukuBridge = object : ShizukuBridge {
            override val isInstalled = false
            override val isBinderAvailable = false
            override val isAuthorized = false
            override val statusSummary = "Absent"
            override fun explainCapabilities() = "Optional"
        }

        activityRepo = RoomActivityRepository(db.activityLogDao())
        convRepo = RoomConversationRepository(db.conversationDao(), db.messageDao())
        memRepo = RoomMemoryRepository(db.memoryDao())
        agentRepo = RoomAgentRepository(db.agentRunDao(), db.agentStepDao(), db.agentEventDao())
        scheduleRepo = RoomScheduledTaskRepository(db.scheduledTaskDao(), db.scheduledTaskExecutionDao())

        val engine = ToolExecutionEngine(
            handlers = listOf(
                DeviceDiagnosticsTool(ctx, uiBridge, notifBridge, shizukuBridge),
                SystemSettingsTool(ctx)
            ),
            permissionManager = DefaultToolPermissionManager(permRepo),
            activityRepository = activityRepo
        )
        val planner = CommandPlanner(engine)
        val factory = AiProviderFactory()
        orchestrator = AgentOrchestrator.createDefault(
            agentRepository = agentRepo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = planner,
            memoryRepository = memRepo,
            conversationRepository = convRepo,
            activityRepository = activityRepo,
            permissionRepository = permRepo
        )

        val triggerEngine = TaskTriggerEngine(ctx)
        val notifCoordinator = NotificationCoordinator(notifBridge, prefsRepo)
        coordinator = BackgroundExecutionCoordinator(
            scheduledTaskRepository = scheduleRepo,
            agentOrchestrator = orchestrator,
            preferencesRepository = prefsRepo,
            credentialRepository = credRepo,
            activityRepository = activityRepo,
            triggerEngine = triggerEngine,
            notificationCoordinator = notifCoordinator
        )
        ScheduledTaskWorker.coordinatorOverride = coordinator
        scheduleManager = AgentScheduleManager(
            context = ctx,
            scheduledTaskRepository = scheduleRepo,
            triggerEngine = triggerEngine,
            executionCoordinator = coordinator,
            preferencesRepository = prefsRepo,
            activityRepository = activityRepo
        )
        recoveryManager = ScheduledTaskRecoveryManager(
            scheduledTaskRepository = scheduleRepo,
            scheduleManager = scheduleManager,
            preferencesRepository = prefsRepo,
            activityRepository = activityRepo
        )
    }

    @After
    fun tearDown() {
        ScheduledTaskWorker.coordinatorOverride = null
        db.close()
    }

    @Test
    fun scheduleManagerEnqueuesUniqueWorkClampsIntervalAndPreventsDuplicates() = runBlocking {
        val first = scheduleManager.scheduleTask(
            title = "Battery Check",
            goalOrCommand = "Check battery status",
            triggerType = ScheduledTriggerType.PERIODIC,
            intervalMinutes = 5L, // below 15m -> clamped
            constraints = ScheduleConstraintSpec(requiresBatteryNotLow = true),
            requiresApprovalBeforeExecution = false
        )
        assertFalse(first.deduplicated)
        assertTrue(first.workEnqueued)
        assertEquals(ScheduledTask.MIN_PERIODIC_INTERVAL_MINUTES, first.task.intervalMinutes)
        assertEquals(ScheduledTaskStatus.SCHEDULED, first.task.status)

        val wm = WorkManager.getInstance(ctx)
        val infos = wm.getWorkInfosForUniqueWork(AgentScheduleManager.uniqueWorkName(first.task.id)).get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos.first().state)

        // Submitting identical periodic goal deduplicates instead of multiplying jobs
        val duplicate = scheduleManager.scheduleTask(
            title = "Battery Check Updated",
            goalOrCommand = "  check battery status ",
            triggerType = ScheduledTriggerType.PERIODIC,
            intervalMinutes = 10L
        )
        assertTrue(duplicate.deduplicated)
        assertEquals(first.task.id, duplicate.task.id)
        assertEquals(1, scheduleRepo.getAllScheduledTasks().size)
    }

    @Test
    fun workerExecutesLowRiskTaskAndPostsOutcomeNotification() = runBlocking {
        val created = scheduleManager.scheduleTask(
            title = "Auto Battery Snapshot",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            initialDelayMinutes = 0L,
            requiresApprovalBeforeExecution = false
        )

        val worker = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to created.task.id))
            .build()
        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val saved = scheduleRepo.getScheduledTask(created.task.id)!!
        assertEquals(ScheduledTaskStatus.COMPLETED, saved.status)
        assertEquals(1, saved.runCount)
        assertNotNull(saved.lastAgentRunId)

        val history = scheduleRepo.getRecentExecutionsSnapshot(10)
        assertEquals(1, history.size)
        assertEquals(ScheduledExecutionStatus.SUCCEEDED, history.first().status)
        assertTrue(history.first().notificationPosted)
        assertTrue(postedAlerts.any { it.first.contains("Schedule Complete") })
    }

    @Test
    fun approvalGatedSchedulePausesForConfirmationAndNotifiesWithoutAutoRunning() = runBlocking {
        val created = scheduleManager.scheduleTask(
            title = "Gated Wi-Fi Settings",
            goalOrCommand = "Open wifi settings",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = true
        )

        val outcome = scheduleManager.runNow(created.task.id)
        assertTrue(outcome is BackgroundExecutionOutcome.AwaitingApproval)

        val saved = scheduleRepo.getScheduledTask(created.task.id)!!
        assertEquals(ScheduledTaskStatus.AWAITING_APPROVAL, saved.status)
        val history = scheduleRepo.getRecentExecutionsSnapshot(10)
        assertEquals(ScheduledExecutionStatus.AWAITING_APPROVAL, history.first().status)
        assertTrue(postedAlerts.any { it.first.contains("Approval Needed") })
    }

    @Test
    fun workerSkipsDuplicateWindowAndHonorsDisabledBackgroundPreference() = runBlocking {
        val created = scheduleManager.scheduleTask(
            title = "Periodic Health",
            goalOrCommand = "Check battery status",
            triggerType = ScheduledTriggerType.PERIODIC,
            intervalMinutes = 60L,
            requiresApprovalBeforeExecution = false
        )

        // Run once cleanly
        val first = coordinator.executeScheduledTask(created.task.id, triggeredByWorker = true)
        assertTrue(first is BackgroundExecutionOutcome.Succeeded)

        // Immediate duplicate worker fire inside 60s cooldown is skipped safely
        val dup = coordinator.executeScheduledTask(created.task.id, triggeredByWorker = true)
        assertTrue(dup is BackgroundExecutionOutcome.Skipped)
        val executions = scheduleRepo.getRecentExecutionsSnapshot(10)
        assertEquals(ScheduledExecutionStatus.SKIPPED_DUPLICATE, executions.first().status)

        // Disabling background execution pauses scheduled worker execution
        prefsRepo.updateBackgroundExecutionEnabled(false)
        val disabledSkip = coordinator.executeScheduledTask(created.task.id, triggeredByWorker = true)
        assertTrue(disabledSkip is BackgroundExecutionOutcome.Skipped)
        assertEquals(ScheduledTaskStatus.PAUSED, scheduleRepo.getScheduledTask(created.task.id)!!.status)
    }

    @Test
    fun recoveryManagerMarksInterruptedSchedulesAndRearmsActivePeriodicJobs() = runBlocking {
        val now = System.currentTimeMillis()
        val interrupted = ScheduledTask(
            id = "sched-interrupted",
            title = "Interrupted Job",
            goalOrCommand = "Check battery status",
            triggerType = ScheduledTriggerType.ONE_TIME,
            status = ScheduledTaskStatus.RUNNING,
            dedupKey = "k1",
            createdAt = now,
            updatedAt = now
        )
        val activePeriodic = ScheduledTask(
            id = "sched-periodic",
            title = "Active Periodic",
            goalOrCommand = "Check storage diagnostics",
            triggerType = ScheduledTriggerType.PERIODIC,
            status = ScheduledTaskStatus.SCHEDULED,
            intervalMinutes = 60L,
            dedupKey = "k2",
            nextRunAt = now + 3_600_000L,
            createdAt = now,
            updatedAt = now
        )
        scheduleRepo.upsertScheduledTask(interrupted)
        scheduleRepo.upsertScheduledTask(activePeriodic)

        val report = recoveryManager.reconcileOnStartup("BOOT_COMPLETED")
        assertEquals(1, report.pausedInterruptedCount)
        assertEquals(1, report.reEnqueuedCount)
        assertEquals(
            ScheduledTaskStatus.NEEDS_RECOVERY,
            scheduleRepo.getScheduledTask(interrupted.id)!!.status
        )
        assertEquals(
            ScheduledTaskStatus.SCHEDULED,
            scheduleRepo.getScheduledTask(activePeriodic.id)!!.status
        )
    }

    @Test
    fun proactiveSuggestionEngineSurfacesContextAwareAndDismissibleSuggestions() {
        val engine = ProactiveSuggestionEngine()
        val runs = listOf(
            AgentRun(
                id = "r1",
                goal = "Check battery status",
                state = AgentTaskState.WAITING_FOR_APPROVAL,
                budgetLimits = AgentBudgetLimits(),
                stopReason = "Approve high-risk step"
            ),
            AgentRun(
                id = "r2",
                goal = "Check storage diagnostics",
                state = AgentTaskState.COMPLETED,
                budgetLimits = AgentBudgetLimits()
            )
        )
        val health = listOf(
            ToolHealthRecord(
                toolId = "browser_control",
                totalAttempts = 3,
                successCount = 1,
                failureCount = 2,
                consecutiveFailures = 2,
                lastFailureReason = "No browser resolved"
            )
        )
        val memories = listOf(
            MemoryRecord(
                id = "m1",
                title = "Docs workflow",
                content = "Organize download files weekly",
                category = MemoryCategory.PREFERENCE,
                createdAt = 1L,
                updatedAt = 1L
            )
        )

        val suggestions = engine.generateSuggestions(
            proactiveEnabled = true,
            agentRuns = runs,
            scheduledTasks = emptyList(),
            memories = memories,
            permissions = permRepo.checkAllPermissions(),
            toolHealth = health
        )
        assertTrue(suggestions.any { it.categoryTag == "followup" })
        assertTrue(suggestions.any { it.categoryTag == "diagnostics" })
        assertTrue(suggestions.any { it.categoryTag == "reliability" })

        val topId = suggestions.first().id
        engine.dismiss(topId)
        val afterDismiss = engine.generateSuggestions(
            proactiveEnabled = true,
            agentRuns = runs,
            scheduledTasks = emptyList(),
            memories = memories,
            permissions = permRepo.checkAllPermissions(),
            toolHealth = health
        )
        assertFalse(afterDismiss.any { it.id == topId })

        val disabled = engine.generateSuggestions(
            proactiveEnabled = false,
            agentRuns = runs,
            scheduledTasks = emptyList(),
            memories = memories,
            permissions = permRepo.checkAllPermissions(),
            toolHealth = health
        )
        assertTrue(disabled.isEmpty())
    }

    @Test
    fun roomMigrationFromV7ToV8CreatesSchedulingTablesCleanly() {
        val dbName = "nova-v7-to-v8-test-${System.nanoTime()}.db"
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
            vdb.execSQL(
                "INSERT INTO `tool_health` VALUES ('device_info', 2, 2, 0, 0, 0, 100, NULL, NULL, 12, 100)"
            )
            vdb.execSQL("PRAGMA user_version = 7")
        }
        helperV1.close()

        val migratedDb = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            val existingHealth = migratedDb.toolHealthDao().getByToolId("device_info")
            assertNotNull(existingHealth)
            assertEquals(2, existingHealth!!.successCount)

            val repo = RoomScheduledTaskRepository(
                migratedDb.scheduledTaskDao(),
                migratedDb.scheduledTaskExecutionDao()
            )
            val task = ScheduledTask(
                id = "migrated-sched-1",
                title = "Post-migration schedule",
                goalOrCommand = "Check battery status",
                dedupKey = "migrated-dedup",
                createdAt = 1L,
                updatedAt = 1L
            )
            repo.upsertScheduledTask(task)
            assertEquals(1, repo.getAllScheduledTasks().size)
        }
        migratedDb.close()
        ctx.deleteDatabase(dbName)
    }

    private fun buildTestCoordinator(
        customToolHandler: ToolHandler,
        agentRepositoryOverride: AgentRepository = agentRepo
    ): BackgroundExecutionCoordinator {
        val customEngine = ToolExecutionEngine(
            handlers = listOf(customToolHandler),
            permissionManager = DefaultToolPermissionManager(permRepo),
            activityRepository = activityRepo
        )
        val customPlanner = CommandPlanner(customEngine)
        val customOrchestrator = AgentOrchestrator.createDefault(
            agentRepository = agentRepositoryOverride,
            providerFactory = AiProviderFactory(),
            toolExecutionEngine = customEngine,
            commandPlanner = customPlanner,
            memoryRepository = memRepo,
            conversationRepository = convRepo,
            activityRepository = activityRepo,
            permissionRepository = permRepo
        )
        return BackgroundExecutionCoordinator(
            scheduledTaskRepository = scheduleRepo,
            agentOrchestrator = customOrchestrator,
            preferencesRepository = prefsRepo,
            credentialRepository = credRepo,
            activityRepository = activityRepo,
            triggerEngine = TaskTriggerEngine(ctx),
            notificationCoordinator = NotificationCoordinator(notifBridge, prefsRepo)
        )
    }

    private fun diagnosticsToolHandler(
        onExecute: suspend (Map<String, String>, ToolExecutionContext) -> ToolResult
    ): ToolHandler = object : ToolHandler {
        override val definition = ToolDefinition(
            id = DeviceDiagnosticsTool.TOOL_ID,
            name = "Device Diagnostics",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Test diagnostics handler",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            requiresUserConfirmation = false,
            riskLevel = ToolRiskLevel.LOW
        )

        override suspend fun execute(
            parameters: Map<String, String>,
            context: ToolExecutionContext
        ): ToolResult = onExecute(parameters, context)
    }

    @Test
    fun concurrentWorkerCannotReportSuccessWhileTaskIsRunningAndNeverDuplicatesCompletion() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var executions = 0
        val gatedCoordinator = buildTestCoordinator(
            diagnosticsToolHandler { _, _ ->
                executions += 1
                started.complete(Unit)
                release.await()
                ToolResult(
                    toolId = DeviceDiagnosticsTool.TOOL_ID,
                    success = true,
                    summary = "Battery 85% OK",
                    data = mapOf("battery_percent" to "85", "verified" to "true")
                )
            }
        )
        ScheduledTaskWorker.coordinatorOverride = gatedCoordinator

        val created = scheduleManager.scheduleTask(
            title = "Concurrent Battery Check",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            initialDelayMinutes = 0L,
            requiresApprovalBeforeExecution = false
        )

        val worker1Deferred = async(Dispatchers.Default) {
            TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
                .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to created.task.id))
                .build()
                .doWork()
        }

        withTimeout(5_000L) { started.await() }
        assertEquals(ScheduledTaskStatus.RUNNING, scheduleRepo.getScheduledTask(created.task.id)!!.status)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })

        val worker2Result = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to created.task.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.retry(), worker2Result)
        assertEquals(ScheduledTaskStatus.RUNNING, scheduleRepo.getScheduledTask(created.task.id)!!.status)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })

        release.complete(Unit)
        val worker1Result = withTimeout(5_000L) { worker1Deferred.await() }
        assertEquals(ListenableWorker.Result.success(), worker1Result)
        assertEquals(1, executions)

        val saved = scheduleRepo.getScheduledTask(created.task.id)!!
        assertEquals(ScheduledTaskStatus.COMPLETED, saved.status)
        assertEquals(1, saved.runCount)
        assertNotNull(saved.lastAgentRunId)

        val history = scheduleRepo.getRecentExecutionsSnapshot(10)
        assertEquals(1, history.size)
        assertEquals(ScheduledExecutionStatus.SUCCEEDED, history.first().status)
        assertEquals(saved.lastAgentRunId, history.first().agentRunId)
        assertEquals(1, postedAlerts.count { it.first.contains("Schedule Complete") })
    }

    @Test
    fun workerReturnsRetryWhenUnderlyingAgentRunRemainsRunning() = runBlocking {
        val task = scheduleManager.scheduleTask(
            title = "Still Running Check",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        ).task
        val stuckRunId = "run-stuck-running"
        val customEngine = ToolExecutionEngine(
            handlers = listOf(
                diagnosticsToolHandler { _, _ ->
                    ToolResult(DeviceDiagnosticsTool.TOOL_ID, true, "ok", mapOf("verified" to "true"))
                }
            ),
            permissionManager = DefaultToolPermissionManager(permRepo),
            activityRepository = activityRepo
        )
        var capturedRunId: String? = null
        var getRunCalls = 0
        val stuckOrchestrator = AgentOrchestrator.createDefault(
            agentRepository = object : AgentRepository by agentRepo {
                override suspend fun getRun(runId: String): AgentRun? {
                    val existing = agentRepo.getRun(runId) ?: return null
                    if (existing.state == AgentTaskState.PLAN_READY) {
                        capturedRunId = runId
                        getRunCalls += 1
                        return if (getRunCalls == 1) {
                            // VERIFYING -> RUNNING is rejected by AgentStateManager.
                            existing.copy(state = AgentTaskState.VERIFYING)
                        } else {
                            // Simulate the fallback lookup returning a still-RUNNING AgentRun.
                            existing.copy(state = AgentTaskState.RUNNING)
                        }
                    }
                    return existing
                }
            },
            providerFactory = AiProviderFactory(),
            toolExecutionEngine = customEngine,
            commandPlanner = CommandPlanner(customEngine),
            memoryRepository = memRepo,
            conversationRepository = convRepo,
            activityRepository = activityRepo,
            permissionRepository = permRepo
        )
        val stuckCoordinator = BackgroundExecutionCoordinator(
            scheduledTaskRepository = scheduleRepo,
            agentOrchestrator = stuckOrchestrator,
            preferencesRepository = prefsRepo,
            credentialRepository = credRepo,
            activityRepository = activityRepo,
            triggerEngine = TaskTriggerEngine(ctx),
            notificationCoordinator = NotificationCoordinator(notifBridge, prefsRepo)
        )
        ScheduledTaskWorker.coordinatorOverride = stuckCoordinator

        // 1. Underlying AgentRun remains RUNNING after startGoal -> worker must return Retry, never Success.
        val firstWorkerResult = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to task.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.retry(), firstWorkerResult)

        val savedAfterFirst = scheduleRepo.getScheduledTask(task.id)!!
        assertEquals(ScheduledTaskStatus.RUNNING, savedAfterFirst.status)
        assertNotNull(capturedRunId)
        assertEquals(capturedRunId, savedAfterFirst.lastAgentRunId)
        assertEquals(0, savedAfterFirst.runCount)
        assertTrue(scheduleRepo.getRecentExecutionsSnapshot(10).isEmpty())
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })

        // 2. Subsequent invocation while task is still RUNNING must return StillRunning / Retry.
        val direct = stuckCoordinator.executeScheduledTask(task.id, triggeredByWorker = true)
        assertTrue(direct is BackgroundExecutionOutcome.StillRunning)
        val secondWorkerResult = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to task.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.retry(), secondWorkerResult)
        assertEquals(ScheduledTaskStatus.RUNNING, scheduleRepo.getScheduledTask(task.id)!!.status)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })
    }

    @Test
    fun partialUnverifiedAndFailedRunsNeverMarkCompletedOrPostCompletionNotification() = runBlocking {
        // 1. Unverified tool output -> PARTIALLY_COMPLETED -> NEEDS_RECOVERY + FAILED history
        val partialCoordinator = buildTestCoordinator(
            diagnosticsToolHandler { _, _ ->
                ToolResult(
                    toolId = DeviceDiagnosticsTool.TOOL_ID,
                    success = true,
                    summary = "Unverified output",
                    data = mapOf("verified" to "false")
                )
            }
        )
        ScheduledTaskWorker.coordinatorOverride = partialCoordinator
        val partialTask = scheduleManager.scheduleTask(
            title = "Partial Diagnostics",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        ).task
        val partialResult = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to partialTask.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.failure(), partialResult)

        val savedPartial = scheduleRepo.getScheduledTask(partialTask.id)!!
        assertEquals(ScheduledTaskStatus.NEEDS_RECOVERY, savedPartial.status)
        assertEquals(1, savedPartial.runCount)
        assertEquals(1, savedPartial.failureCount)
        assertNotNull(savedPartial.lastAgentRunId)
        val partialHistory = scheduleRepo.getRecentExecutionsSnapshot(10)
            .filter { it.scheduledTaskId == partialTask.id }
        assertEquals(1, partialHistory.size)
        assertEquals(ScheduledExecutionStatus.FAILED, partialHistory.first().status)
        assertEquals(savedPartial.lastAgentRunId, partialHistory.first().agentRunId)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })
        assertTrue(postedAlerts.any { it.first.contains("Schedule Issue") })

        // 2. Hard failure -> FAILED + FAILED history
        postedAlerts.clear()
        val failingCoordinator = buildTestCoordinator(
            diagnosticsToolHandler { _, _ ->
                ToolResult(
                    toolId = DeviceDiagnosticsTool.TOOL_ID,
                    success = false,
                    summary = "Battery service unavailable",
                    errorType = ToolErrorType.EXECUTION_FAILED,
                    errorMessage = "Sensor failed"
                )
            }
        )
        ScheduledTaskWorker.coordinatorOverride = failingCoordinator
        val failedTask = scheduleManager.scheduleTask(
            title = "Failed Diagnostics",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        ).task
        val failedResult = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to failedTask.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.failure(), failedResult)

        val savedFailed = scheduleRepo.getScheduledTask(failedTask.id)!!
        assertEquals(ScheduledTaskStatus.FAILED, savedFailed.status)
        assertEquals(1, savedFailed.runCount)
        assertEquals(1, savedFailed.failureCount)
        assertNotNull(savedFailed.lastAgentRunId)
        val failedHistory = scheduleRepo.getRecentExecutionsSnapshot(10)
            .filter { it.scheduledTaskId == failedTask.id }
        assertEquals(1, failedHistory.size)
        assertEquals(ScheduledExecutionStatus.FAILED, failedHistory.first().status)
        assertEquals(savedFailed.lastAgentRunId, failedHistory.first().agentRunId)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })
        assertTrue(postedAlerts.any { it.first.contains("Schedule Issue") })

        // 3. Blocked on permission -> PAUSED + PAUSED history (no completion alert)
        postedAlerts.clear()
        val blockedCoordinator = buildTestCoordinator(
            diagnosticsToolHandler { _, _ ->
                ToolResult(
                    toolId = DeviceDiagnosticsTool.TOOL_ID,
                    success = false,
                    summary = "Permission required",
                    errorType = ToolErrorType.PERMISSION_DENIED,
                    errorMessage = "Missing permission"
                )
            }
        )
        val blockedTask = scheduleManager.scheduleTask(
            title = "Blocked Diagnostics",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        ).task
        val blockedOutcome = blockedCoordinator.executeScheduledTask(blockedTask.id, triggeredByWorker = true)
        assertTrue(blockedOutcome is BackgroundExecutionOutcome.Paused)

        val savedBlocked = scheduleRepo.getScheduledTask(blockedTask.id)!!
        assertEquals(ScheduledTaskStatus.PAUSED, savedBlocked.status)
        assertEquals(1, savedBlocked.runCount)
        assertNotNull(savedBlocked.lastAgentRunId)
        val blockedHistory = scheduleRepo.getRecentExecutionsSnapshot(10)
            .filter { it.scheduledTaskId == blockedTask.id }
        assertEquals(1, blockedHistory.size)
        assertEquals(ScheduledExecutionStatus.PAUSED, blockedHistory.first().status)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })
    }

    @Test
    fun approvalRequiredScheduleNeverMarksCompletedOrPostsCompletionNotification() = runBlocking {
        val created = scheduleManager.scheduleTask(
            title = "Approval Gated Diagnostics",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = true
        )

        val workerResult = TestListenableWorkerBuilder<ScheduledTaskWorker>(ctx)
            .setInputData(workDataOf(ScheduledTaskWorker.KEY_SCHEDULED_TASK_ID to created.task.id))
            .build()
            .doWork()
        assertEquals(ListenableWorker.Result.success(), workerResult)

        val saved = scheduleRepo.getScheduledTask(created.task.id)!!
        assertEquals(ScheduledTaskStatus.AWAITING_APPROVAL, saved.status)
        assertEquals(1, saved.runCount)
        assertNotNull(saved.lastAgentRunId)

        val history = scheduleRepo.getRecentExecutionsSnapshot(10)
            .filter { it.scheduledTaskId == created.task.id }
        assertEquals(1, history.size)
        assertEquals(ScheduledExecutionStatus.AWAITING_APPROVAL, history.first().status)
        assertEquals(saved.lastAgentRunId, history.first().agentRunId)
        assertTrue(postedAlerts.any { it.first.contains("Approval Needed") })
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })
    }

    @Test
    fun cancellationLeavesTaskInNeedsRecoveryAndPropagatesCancellationException() = runBlocking {
        val cancellingRepo = object : AgentRepository by agentRepo {
            override suspend fun upsertRun(run: AgentRun) {
                if (run.state == AgentTaskState.RUNNING) {
                    throw CancellationException("Worker cancelled mid-flight")
                }
                agentRepo.upsertRun(run)
            }
        }
        val cancellingCoordinator = buildTestCoordinator(
            customToolHandler = diagnosticsToolHandler { _, _ ->
                ToolResult(DeviceDiagnosticsTool.TOOL_ID, true, "ok", mapOf("verified" to "true"))
            },
            agentRepositoryOverride = cancellingRepo
        )
        val task = scheduleManager.scheduleTask(
            title = "Cancellable Diagnostics",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            requiresApprovalBeforeExecution = false
        ).task

        var propagated = false
        try {
            cancellingCoordinator.executeScheduledTask(task.id, triggeredByWorker = true)
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(propagated)

        val saved = scheduleRepo.getScheduledTask(task.id)!!
        assertEquals(ScheduledTaskStatus.NEEDS_RECOVERY, saved.status)
        val history = scheduleRepo.getRecentExecutionsSnapshot(10)
            .filter { it.scheduledTaskId == task.id }
        assertEquals(1, history.size)
        assertEquals(ScheduledExecutionStatus.CANCELLED, history.first().status)
        assertTrue(postedAlerts.none { it.first.contains("Schedule Complete") })

        // WorkManager must skip NEEDS_RECOVERY tasks until reviewed.
        val skipped = cancellingCoordinator.executeScheduledTask(task.id, triggeredByWorker = true)
        assertTrue(skipped is BackgroundExecutionOutcome.Skipped)
    }

    @Test
    fun scheduleManagerPersistsBeforeEnqueueingAndPreservesConcurrentStatus() = runBlocking {
        val created = scheduleManager.scheduleTask(
            title = "Persist Order Check",
            goalOrCommand = "Check battery diagnostics",
            triggerType = ScheduledTriggerType.ONE_TIME,
            initialDelayMinutes = 0L,
            requiresApprovalBeforeExecution = false
        )
        val persisted = scheduleRepo.getScheduledTask(created.task.id)
        assertNotNull(persisted)
        assertEquals(created.task.workRequestId, persisted!!.workRequestId)

        // Targeted workRequestId update must not overwrite COMPLETED status.
        scheduleRepo.upsertScheduledTask(persisted.copy(status = ScheduledTaskStatus.COMPLETED))
        scheduleRepo.updateWorkRequestId(persisted.id, "updated-req-id")
        val afterUpdate = scheduleRepo.getScheduledTask(persisted.id)!!
        assertEquals(ScheduledTaskStatus.COMPLETED, afterUpdate.status)
        assertEquals("updated-req-id", afterUpdate.workRequestId)
    }
}
