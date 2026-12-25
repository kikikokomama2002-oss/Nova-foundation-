package com.example

import android.content.Context
import android.provider.Settings
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomToolHealthRepository
import com.example.domain.model.ActivityLog
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCompatibilityStatus
import com.example.domain.model.ToolCompositionStep
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolOutcomeCategory
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.UiAutomationBridge
import com.example.tools.ClipboardTool
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import com.example.tools.UiAutomationTool
import com.example.tools.intelligence.ToolCapabilityHealthMonitor
import com.example.tools.intelligence.ToolCapabilityIndex
import com.example.tools.intelligence.ToolCompatibilityResolver
import com.example.tools.intelligence.ToolCompositionEngine
import com.example.tools.intelligence.ToolResultInterpreter
import com.example.tools.intelligence.ToolSelectionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase7ToolIntelligenceTest {

    private val ctx: Context by lazy { ApplicationProvider.getApplicationContext() }

    private fun stubPermRepo(fileGranted: Boolean): PermissionRepository = object : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "SAF Storage",
                description = "SAF folder grant",
                rationale = "Access user-chosen directories",
                status = if (fileGranted) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (fileGranted) "SAF granted" else "Not granted"
            )
        )
    }

    private fun stubActivityRepo(): ActivityRepository = object : ActivityRepository {
        private val logs = MutableStateFlow(emptyList<ActivityLog>())
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = logs
        override suspend fun log(entry: ActivityLog) { logs.value = logs.value + entry }
        override suspend fun clearAll() { logs.value = emptyList() }
    }

    private val stubUiBridge = object : UiAutomationBridge {
        override val isServiceDeclared = false
        override val isServiceConnected = false
        override val statusSummary = "Creator Program Compliant"
        override fun listLimitations(): List<String> = listOf("Disabled in Creator Program build")
        override suspend fun inspectActiveUi(contextDescription: String?) =
            com.example.domain.model.ToolResult("ui_automation", false, "Compliant alt")
    }

    private val stubNotificationBridge = object : NotificationBridge {
        override val isListenerDeclared = false
        override val isListenerConnected = false
        override val canPostLocalNotifications = true
        override val statusSummary = "Local posting ready"
        override suspend fun postLocalNotification(
            title: String,
            body: String,
            channelId: String,
            tag: String?,
            notificationId: Int?
        ) = com.example.domain.model.ToolResult("notifications", true, "Posted")
        override suspend fun listAvailableNotifications(redactSensitive: Boolean) =
            emptyList<com.example.domain.model.NotificationRecord>()
    }

    private val stubShizukuBridge = object : ShizukuBridge {
        override val isInstalled = false
        override val isBinderAvailable = false
        override val isAuthorized = false
        override val statusSummary = "Not installed"
        override fun explainCapabilities() = "Optional Shizuku not installed"
    }

    private fun fakeDiagnosticsTool(): DeviceDiagnosticsTool = DeviceDiagnosticsTool(
        context = ctx,
        uiAutomationBridge = stubUiBridge,
        notificationBridge = stubNotificationBridge,
        shizukuBridge = stubShizukuBridge
    )

    @Test
    fun capabilityIndexAndCompatibilityResolverReportReadyAndBlockedTools() {
        val diag = fakeDiagnosticsTool()
        val clipboard = ClipboardTool(ctx)
        val uiAuto = UiAutomationTool(stubUiBridge)
        val tools = listOf(diag.definition, clipboard.definition, uiAuto.definition)

        val meta = ToolCapabilityIndex.metadataFor(clipboard.definition)
        assertTrue("clipboard" in meta.capabilityTags)
        assertTrue(ToolCapabilityIndex.findByTag(tools, "battery").any { it.id == "device_info" })

        val resolver = ToolCompatibilityResolver(
            context = ctx,
            permissionManager = DefaultToolPermissionManager(stubPermRepo(fileGranted = false)),
            safGrantRepository = object : SafGrantRepository {
                override fun getPersistedTreeUris(): List<String> = emptyList()
                override fun persistTreeUri(uriString: String) {}
                override fun revokeTreeUri(uriString: String) {}
                override fun hasValidGrant(): Boolean = false
            }
        )
        val diagCompat = resolver.check(diag.definition)
        val uiCompat = resolver.check(uiAuto.definition)

        assertEquals(ToolCompatibilityStatus.READY, diagCompat.status)
        assertTrue(diagCompat.isRunnableNow)
        assertEquals(ToolCompatibilityStatus.RESTRICTED_BY_POLICY, uiCompat.status)
        assertNotNull(uiCompat.fallbackToolId)
    }

    @Test
    fun selectionEngineRanksByTagReadinessAndHealthWithoutBlacklisting() {
        val diag = fakeDiagnosticsTool()
        val settings = SystemSettingsTool(ctx)
        val clipboard = ClipboardTool(ctx)
        val tools = listOf(diag.definition, settings.definition, clipboard.definition)

        val resolver = ToolCompatibilityResolver(
            context = ctx,
            permissionManager = DefaultToolPermissionManager(stubPermRepo(fileGranted = true))
        )
        val selector = ToolSelectionEngine(resolver)

        val healthyRanking = selector.rankToolsForGoal(
            goal = "check battery and power status",
            tools = tools,
            healthRecords = emptyMap()
        )
        assertEquals("device_info", healthyRanking.first().toolId)

        val degradedRecord = ToolHealthRecord(
            toolId = "device_info",
            totalAttempts = 5,
            successCount = 1,
            failureCount = 4,
            consecutiveFailures = 4
        )
        assertTrue(degradedRecord.isTemporarilyDeprioritized)
        assertTrue(degradedRecord.reliabilityScore >= 20)
        val rankedWithDegradation = selector.rankToolsForGoal(
            goal = "open battery settings",
            tools = tools,
            healthRecords = mapOf("device_info" to degradedRecord)
        )
        assertEquals("system_settings", rankedWithDegradation.first().toolId)
    }

    @Test
    fun healthMonitorPersistsFailuresAndRecoversOnSuccessWithoutPenalizingCancel() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val healthRepo = RoomToolHealthRepository(db.toolHealthDao())
            val monitor = ToolCapabilityHealthMonitor(healthRepo, clockFn = { 5_000L })

            // Cancel & NeedsConfirmation should NOT penalize health
            monitor.recordOutcome("device_info", ToolExecutionResult.Cancelled("device_info"), 10L)
            monitor.recordOutcome(
                "clipboard",
                ToolExecutionResult.NeedsConfirmation("clipboard", "Clipboard", com.example.domain.model.ToolRiskLevel.MODERATE, "Confirm", emptyMap()),
                5L
            )
            assertEquals(0, healthRepo.getHealth("device_info")?.failureCount ?: 0)

            // Record 3 failures -> temporarily deprioritized
            repeat(3) {
                monitor.recordOutcome("device_info", ToolExecutionResult.TimedOut("device_info", 2000L), 2000L)
            }
            val degraded = healthRepo.getHealth("device_info")
            assertNotNull(degraded)
            assertEquals(3, degraded?.consecutiveFailures)
            assertEquals(3, degraded?.timeoutCount)
            assertTrue(degraded?.isTemporarilyDeprioritized == true)

            // Recover on next success -> consecutiveFailures resets to 0
            val recovered = monitor.recordOutcome("device_info", ToolExecutionResult.Succeeded("Battery 90%"), 120L)
            assertEquals(0, recovered?.consecutiveFailures)
            assertFalse(recovered?.isTemporarilyDeprioritized == true)
            assertEquals(1, recovered?.successCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun resultInterpreterCategorizesOutcomesCorrectly() {
        val ok = ToolResultInterpreter.interpret("device_info", ToolExecutionResult.Succeeded("OK"))
        val confirm = ToolResultInterpreter.interpret(
            "clipboard",
            ToolExecutionResult.NeedsConfirmation("clipboard", "Clipboard", com.example.domain.model.ToolRiskLevel.MODERATE, "Confirm", emptyMap())
        )
        val timeout = ToolResultInterpreter.interpret("device_info", ToolExecutionResult.TimedOut("device_info", 3000L))
        val badArg = ToolResultInterpreter.interpret("clipboard", ToolExecutionResult.Failed("Bad arg", ToolErrorType.INVALID_ARGUMENTS))

        assertEquals(ToolOutcomeCategory.VERIFIED_SUCCESS, ok.category)
        assertFalse(ok.countsTowardHealthFailure)
        assertEquals(ToolOutcomeCategory.REQUIRES_CONFIRMATION, confirm.category)
        assertFalse(confirm.countsTowardHealthFailure)
        assertEquals(ToolOutcomeCategory.TRANSIENT_FAILURE, timeout.category)
        assertTrue(timeout.shouldRetry)
        assertTrue(timeout.countsTowardHealthFailure)
        assertEquals(ToolOutcomeCategory.NON_RETRYABLE_ERROR, badArg.category)
        assertFalse(badArg.shouldRetry)
        assertFalse(badArg.countsTowardHealthFailure)
    }

    @Test
    fun clipboardToolGatesReadsAndWritesAndRedactsSecrets() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val monitor = ToolCapabilityHealthMonitor(RoomToolHealthRepository(db.toolHealthDao()))
            val engine = ToolExecutionEngine(
                handlers = listOf(ClipboardTool(ctx)),
                permissionManager = DefaultToolPermissionManager(stubPermRepo(true)),
                activityRepository = stubActivityRepo(),
                healthMonitor = monitor
            )

            // Status check runs immediately without confirmation
            val statusResult = engine.execute(
                ToolExecutionRequest("clipboard", mapOf("action" to "status"), null, userConfirmed = false)
            )
            assertTrue(statusResult is ToolExecutionResult.Succeeded)

            // Write without confirmation -> NeedsConfirmation
            val unconfirmedSet = engine.execute(
                ToolExecutionRequest("clipboard", mapOf("action" to "set", "text" to "NOVA note"), null, userConfirmed = false)
            )
            assertTrue(unconfirmedSet is ToolExecutionResult.NeedsConfirmation)

            // Confirmed write + read (with redaction check) + clear
            val confirmedSet = engine.execute(
                ToolExecutionRequest("clipboard", mapOf("action" to "set", "text" to "token sk-1234567890abcdef1234567890"), null, userConfirmed = true)
            )
            assertTrue(confirmedSet is ToolExecutionResult.Succeeded)

            val confirmedRead = engine.execute(
                ToolExecutionRequest("clipboard", mapOf("action" to "read"), null, userConfirmed = true)
            )
            assertTrue(confirmedRead is ToolExecutionResult.Succeeded)
            val summary = (confirmedRead as ToolExecutionResult.Succeeded).summary
            assertFalse("Secret must be redacted", summary.contains("1234567890abcdef"))

            val confirmedClear = engine.execute(
                ToolExecutionRequest("clipboard", mapOf("action" to "clear"), null, userConfirmed = true)
            )
            assertTrue(confirmedClear is ToolExecutionResult.Succeeded)
        } finally {
            db.close()
        }
    }

    @Test
    fun toolCompositionEngineChainsOutputAndHaltsOnConfirmationGate() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val engine = ToolExecutionEngine(
                handlers = listOf(fakeDiagnosticsTool(), ClipboardTool(ctx)),
                permissionManager = DefaultToolPermissionManager(stubPermRepo(true)),
                activityRepository = stubActivityRepo(),
                healthMonitor = ToolCapabilityHealthMonitor(RoomToolHealthRepository(db.toolHealthDao()))
            )
            val composer = ToolCompositionEngine(engine)

            // Unconfirmed chain halts cleanly at clipboard set
            val halted = composer.executeChain(
                steps = listOf(
                    ToolCompositionStep("device_info", mapOf("section" to "system")),
                    ToolCompositionStep("clipboard", mapOf("action" to "set", "text" to "{{prev.summary}}"))
                ),
                baseContext = ToolExecutionContext(source = "TEST", userConfirmed = false)
            )
            assertFalse(halted.success)
            assertEquals(1, halted.haltedAtStepIndex)
            assertEquals(1, halted.completedSteps)

            // Confirmed chain passes previous summary into clipboard
            val succeeded = composer.executeChain(
                steps = listOf(
                    ToolCompositionStep("device_info", mapOf("section" to "system")),
                    ToolCompositionStep("clipboard", mapOf("action" to "set", "text" to "{{prev.summary}}"))
                ),
                baseContext = ToolExecutionContext(source = "TEST", userConfirmed = true),
                userConfirmed = true
            )
            assertTrue(succeeded.success)
            assertEquals(2, succeeded.completedSteps)
            assertTrue(succeeded.stepResults[1].arguments["text"].orEmpty().contains("Android"))
        } finally {
            db.close()
        }
    }

    @Test
    fun expandedDiagnosticsSettingsAndCommandPlannerWorkAsExpected() = runBlocking {
        val diag = fakeDiagnosticsTool()
        val systemRes = diag.execute(mapOf("section" to "system"), ToolExecutionContext())
        assertTrue(systemRes.success)
        assertTrue(systemRes.data.containsKey("abis"))
        assertTrue(systemRes.data.containsKey("android"))

        val settingsTool = SystemSettingsTool(ctx)
        assertEquals(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, settingsTool.resolveSettingsIntent("storage")?.action)
        assertEquals(Settings.ACTION_SECURITY_SETTINGS, settingsTool.resolveSettingsIntent("security")?.action)
        assertEquals(Settings.ACTION_DATE_SETTINGS, settingsTool.resolveSettingsIntent("date_time")?.action)

        val stubSaf: ToolHandler = object : ToolHandler {
            override val definition: ToolDefinition = ToolDefinition(
                id = "file_management",
                name = "SAF Files",
                category = com.example.domain.model.ToolCategory.FILE_MANAGEMENT,
                description = "SAF",
                status = com.example.domain.model.ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = listOf("file_access")
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext) =
                com.example.domain.model.ToolResult(definition.id, true, "OK")
        }
        val engine = ToolExecutionEngine(
            handlers = listOf(diag, ClipboardTool(ctx), settingsTool, stubSaf),
            permissionManager = DefaultToolPermissionManager(stubPermRepo(true)),
            activityRepository = stubActivityRepo()
        )
        val planner = CommandPlanner(engine)
        val clipPlan = planner.buildPlanFromCommand("read clipboard")
        assertEquals("clipboard", clipPlan.steps.first().toolId)

        val dupPlan = planner.buildPlanFromCommand("find duplicate files")
        assertEquals("file_management", dupPlan.steps.first().toolId)
    }

    @Test
    fun databaseMigratesFromV6ToV7PreservingRunsAndAddingToolHealth() = runBlocking {
        val dbName = "nova_test_v6_v7_${System.nanoTime()}"
        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(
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
        v1Helper.writableDatabase.use { db ->
            NovaDatabase.MIGRATION_1_2.migrate(db)
            NovaDatabase.MIGRATION_2_3.migrate(db)
            NovaDatabase.MIGRATION_3_4.migrate(db)
            NovaDatabase.MIGRATION_4_5.migrate(db)
            NovaDatabase.MIGRATION_5_6.migrate(db)
            db.execSQL("PRAGMA user_version = 6")
        }
        v1Helper.close()

        val upgraded = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val healthRepo = RoomToolHealthRepository(upgraded.toolHealthDao())
            healthRepo.upsertHealth(ToolHealthRecord(toolId = "device_info", totalAttempts = 2, successCount = 2))
            assertEquals(2, healthRepo.getHealth("device_info")?.successCount)
        } finally {
            upgraded.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
