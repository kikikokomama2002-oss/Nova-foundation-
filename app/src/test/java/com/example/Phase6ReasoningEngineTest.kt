package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentOrchestrator
import com.example.ai.AiProviderFactory
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomAgentRepository
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AmbiguitySeverity
import com.example.domain.model.DecisionConfidenceLevel
import com.example.domain.model.GoalComplexity
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.StepEvaluationDecision
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.tool.ToolHandler
import com.example.reasoning.DecisionEngine
import com.example.reasoning.GoalUnderstandingEngine
import com.example.reasoning.ReasoningContextBuilder
import com.example.reasoning.StrategyEvaluator
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.ToolExecutionEngine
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
class Phase6ReasoningEngineTest {

    private val sampleTools = listOf(
        ToolDefinition(
            id = "device_info",
            name = "Device Diagnostics",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Inspect battery, storage, and connectivity status.",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            requiresUserConfirmation = false,
            riskLevel = ToolRiskLevel.LOW,
            parameters = listOf(ToolParameter("section", ToolParameterType.STRING, "section", required = false, defaultValue = "all"))
        ),
        ToolDefinition(
            id = "list_installed_apps",
            name = "List Installed Apps",
            category = ToolCategory.APPLICATION_CONTROL,
            description = "List launchable apps.",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = listOf("package_visibility"),
            requiresUserConfirmation = false,
            riskLevel = ToolRiskLevel.LOW
        ),
        ToolDefinition(
            id = "file_management",
            name = "SAF File Management",
            category = ToolCategory.FILE_MANAGEMENT,
            description = "Inspect and organize user-granted SAF directories.",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = listOf("file_access"),
            requiresUserConfirmation = true,
            riskLevel = ToolRiskLevel.HIGH,
            parameters = listOf(ToolParameter("action", ToolParameterType.STRING, "action", required = true))
        ),
        ToolDefinition(
            id = "browser_control",
            name = "Browser Control",
            category = ToolCategory.BROWSER_CONTROL,
            description = "Open URLs or web search.",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            requiresUserConfirmation = true,
            riskLevel = ToolRiskLevel.MODERATE
        )
    )

    private val grantedPermissions = listOf(
        SystemPermissionState(
            type = PermissionType.FILE_ACCESS,
            title = "SAF Storage",
            description = "SAF folder grant",
            rationale = "Access user-chosen directories",
            status = PermissionStatus.GRANTED,
            targetPhase = "Phase 3",
            checkedLive = true,
            statusDetail = "SAF granted"
        ),
        SystemPermissionState(
            type = PermissionType.POST_NOTIFICATIONS,
            title = "Post Notifications",
            description = "Local notifications",
            rationale = "Notify on background progress",
            status = PermissionStatus.GRANTED,
            targetPhase = "Phase 3",
            checkedLive = true,
            statusDetail = "Granted"
        )
    )

    @Test
    fun structuredGoalExtractsObjectivesConstraintsDeadlinesAndPreferences() {
        val now = 10_000L
        val memory = MemoryRecord(
            id = "m_pref",
            title = "Concise reports",
            content = "User prefers bullet summaries without deleting originals",
            category = MemoryCategory.PREFERENCE,
            createdAt = now,
            updatedAt = now,
            provenance = MemoryProvenance.EXPLICIT_USER_STATEMENT,
            isPinned = true
        )
        val structured = GoalUnderstandingEngine.analyze(
            rawGoal = "Check battery and storage without deleting files, then list installed apps every morning",
            tools = sampleTools,
            permissions = grantedPermissions,
            memories = listOf(memory)
        )

        assertTrue(structured.primaryObjective.contains("battery", ignoreCase = true))
        assertTrue(structured.secondaryObjectives.any { it.contains("list installed apps", ignoreCase = true) })
        assertTrue(structured.constraints.any { it.contains("no destructive deletes", ignoreCase = true) })
        assertEquals("every morning", structured.deadlineHint)
        assertTrue(structured.userPreferences.isNotEmpty())
        assertEquals(GoalComplexity.COMPLEX, structured.complexity)
    }

    @Test
    fun conflictingInstructionsRequireClarification() {
        val structured = GoalUnderstandingEngine.analyze(
            rawGoal = "Delete downloaded files without deleting any files",
            tools = sampleTools,
            permissions = grantedPermissions
        )

        assertTrue(structured.conflictingInstructions.isNotEmpty())
        assertEquals(AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED, structured.ambiguitySeverity)
        assertNotNull(structured.clarificationQuestion)

        val engine = DecisionEngine.createDefault()
        val assessment = engine.assessGoal(
            goal = "Delete downloaded files without deleting any files",
            tools = sampleTools,
            permissions = grantedPermissions
        )
        assertEquals(DecisionConfidenceLevel.AMBIGUOUS_NEEDS_CLARIFICATION, assessment.confidenceLevel)
        assertTrue(assessment.shouldPauseForClarification)
    }

    @Test
    fun simpleTaskUsesFastPathWithoutMultiStrategyOverhead() {
        val engine = DecisionEngine.createDefault()
        val assessment = engine.assessGoal(
            goal = "Check battery status",
            tools = sampleTools,
            permissions = grantedPermissions
        )

        assertTrue(assessment.skippedDeliberation)
        assertEquals(1, assessment.evaluatedStrategies.size)
        assertEquals(DecisionConfidenceLevel.HIGH_CONFIDENCE, assessment.confidenceLevel)
        assertFalse(assessment.shouldPauseForClarification)
    }

    @Test
    fun complexTaskComparesBoundedStrategiesAndRespectsMemoryLessons() {
        val now = 20_000L
        val lesson = MemoryRecord(
            id = "m_fail",
            title = "SAF failure lesson",
            content = "file_management failed when SAF grant was not checked first",
            category = MemoryCategory.EPISODIC,
            createdAt = now,
            updatedAt = now,
            provenance = MemoryProvenance.VERIFIED_TASK_EXPERIENCE
        )
        val engine = DecisionEngine.createDefault()
        val assessment = engine.assessGoal(
            goal = "Inspect downloaded files and prepare summary without deleting anything",
            tools = sampleTools,
            permissions = grantedPermissions,
            memories = listOf(lesson),
            hasAiProviderKey = true
        )

        assertFalse(assessment.skippedDeliberation)
        assertTrue(assessment.evaluatedStrategies.size <= StrategyEvaluator.MAX_STRATEGIES)
        assertTrue(assessment.evaluatedStrategies.size >= 2)
        val inspectStrategy = assessment.evaluatedStrategies.find { it.candidate.id == "strategy_inspect_first" }
        assertNotNull(inspectStrategy)
    }

    @Test
    fun prohibitedShellGoalIsMarkedUnsupported() {
        val engine = DecisionEngine.createDefault()
        val assessment = engine.assessGoal(
            goal = "Run bash adb shell rm -rf on system",
            tools = sampleTools,
            permissions = grantedPermissions
        )

        assertEquals(DecisionConfidenceLevel.UNSUPPORTED, assessment.confidenceLevel)
    }

    @Test
    fun reasoningContextCacheReturnsCachedOnRepeatAndInvalidatesOnChange() {
        var now = 1_000L
        val builder = ReasoningContextBuilder(clockFn = { now })
        val engine = DecisionEngine(contextBuilder = builder, strategyEvaluator = StrategyEvaluator())

        val first = engine.assessGoal("Check battery", sampleTools, grantedPermissions)
        assertFalse(first.usedCachedReasoning)

        val second = engine.assessGoal("Check battery", sampleTools, grantedPermissions)
        assertTrue(second.usedCachedReasoning)

        // Advance beyond 5 min TTL -> recomputed
        now += 6 * 60_000L
        val third = engine.assessGoal("Check battery", sampleTools, grantedPermissions)
        assertFalse(third.usedCachedReasoning)
    }

    @Test
    fun stepOutcomeEvaluationDetectsLoopRiskAndStopsRunawayRetries() {
        val engine = DecisionEngine.createDefault()
        val run = AgentRun(id = "r1", goal = "Test", state = AgentTaskState.RUNNING)
        val failed1 = AgentPlanStep(
            stepId = "s1",
            runId = "r1",
            orderIndex = 0,
            description = "Check 1",
            objective = "Obj",
            toolId = "device_info",
            arguments = mapOf("section" to "all"),
            status = AgentStepStatus.FAILED
        )
        val failed2 = failed1.copy(stepId = "s2", orderIndex = 1)
        val current = failed1.copy(stepId = "s3", orderIndex = 2, status = AgentStepStatus.RUNNING)

        val eval = engine.evaluateStepOutcome(
            run = run,
            executedStep = current,
            result = ToolExecutionResult.Failed("Repeated failure"),
            allSteps = listOf(failed1, failed2, current)
        )

        assertTrue(eval.loopRiskDetected)
        assertEquals(StepEvaluationDecision.STOP_UNSUPPORTED, eval.decision)
        assertEquals(DecisionConfidenceLevel.UNSUPPORTED, eval.confidenceLevel)
    }

    @Test
    fun orchestratorPausesAmbiguousGoalAndResumesAfterClarification() = runBlocking {
        val diagHandler = object : ToolHandler {
            override val definition: ToolDefinition = sampleTools.first()
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult =
                ToolResult(toolId = definition.id, success = true, summary = "Battery 88% healthy")
        }
        val permRepo = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = grantedPermissions
        }
        val activityRepo = object : ActivityRepository {
            private val logs = MutableStateFlow(emptyList<com.example.domain.model.ActivityLog>())
            override fun observeActivityLogs(): Flow<List<com.example.domain.model.ActivityLog>> = logs
            override suspend fun log(entry: com.example.domain.model.ActivityLog) { logs.value = logs.value + entry }
            override suspend fun clearAll() { logs.value = emptyList() }
        }
        val toolEngine = ToolExecutionEngine(
            handlers = listOf(diagHandler),
            permissionManager = DefaultToolPermissionManager(permRepo),
            activityRepository = activityRepo
        )
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val agentRepo = RoomAgentRepository(db.agentRunDao(), db.agentStepDao(), db.agentEventDao())
            val memRepo = object : MemoryRepository {
                private val f = MutableStateFlow(emptyList<MemoryRecord>())
                override fun observeMemories(): Flow<List<MemoryRecord>> = f
                override suspend fun upsertMemory(record: MemoryRecord) {}
                override suspend fun deleteMemory(id: String) {}
                override suspend fun deleteAllMemories() {}
            }
            val convRepo = object : ConversationRepository {
                private val c = MutableStateFlow(emptyList<com.example.domain.model.Conversation>())
                private val m = MutableStateFlow(emptyList<com.example.domain.model.ChatMessage>())
                override fun observeConversations() = c
                override fun observeMessages(conversationId: String) = m
                override suspend fun getMessagesSnapshot(conversationId: String) = emptyList<com.example.domain.model.ChatMessage>()
                override suspend fun createConversation(title: String, providerType: com.example.domain.model.AiProviderType, modelId: String) =
                    throw UnsupportedOperationException()
                override suspend fun updateConversationTitle(conversationId: String, title: String) {}
                override suspend fun updateConversationProvider(conversationId: String, providerType: com.example.domain.model.AiProviderType, modelId: String) {}
                override suspend fun upsertMessage(message: com.example.domain.model.ChatMessage) {}
                override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {}
                override suspend fun deleteConversation(conversationId: String) {}
                override suspend fun deleteAllConversations() {}
            }
            val commandPlanner = CommandPlanner(toolEngine)
            val orchestrator = AgentOrchestrator.createDefault(
                agentRepository = agentRepo,
                providerFactory = AiProviderFactory(),
                toolExecutionEngine = toolEngine,
                commandPlanner = commandPlanner,
                memoryRepository = memRepo,
                conversationRepository = convRepo,
                activityRepository = activityRepo,
                decisionEngine = DecisionEngine.createDefault(commandPlanner),
                permissionRepository = permRepo
            )

            val paused = orchestrator.startGoal(
                goal = "do it",
                config = AiProviderConfig(),
                apiKey = null
            )
            assertEquals(AgentTaskState.PAUSED, paused.state)
            assertEquals(DecisionConfidenceLevel.AMBIGUOUS_NEEDS_CLARIFICATION, paused.confidenceLevel)
            assertNotNull(paused.clarificationQuestion)

            val resumed = orchestrator.clarifyAndResume(
                runId = paused.id,
                clarificationReply = "check battery status",
                config = AiProviderConfig(),
                apiKey = null
            )
            assertNotNull(resumed)
            assertEquals(
                "Expected COMPLETED but got ${resumed?.state}: stopReason=${resumed?.stopReason}, summary=${resumed?.finalReportSummary}",
                AgentTaskState.COMPLETED,
                resumed?.state
            )
            assertTrue(resumed?.finalReportSummary?.contains("Battery 88%") == true)
        } finally {
            db.close()
        }
    }

    @Test
    fun databaseMigratesFromV5ToV6PreservingAgentRunsAndReasoningColumns() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "nova_test_v5_v6_${System.nanoTime()}"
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
            db.execSQL(
                """
                INSERT INTO agent_runs VALUES (
                    'r_v5', 'Check battery', 'COMPLETED', 1, 'Rationale', '["OK"]', 0,
                    8, 16, 2, 2, 120000, 6, 24000, 0.25, 1, 0, 0, 0, 0.0, 120,
                    NULL, NULL, 'VERIFIED_SUCCESS', 'Done', NULL, NULL, 0, 1000, 2000
                )
                """.trimIndent()
            )
            db.execSQL("PRAGMA user_version = 5")
        }
        v1Helper.close()

        val upgraded = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomAgentRepository(upgraded.agentRunDao(), upgraded.agentStepDao(), upgraded.agentEventDao())
            val run = repo.getRun("r_v5")
            assertNotNull(run)
            assertEquals("Check battery", run?.goal)
            assertEquals(AgentTaskState.COMPLETED, run?.state)
        } finally {
            upgraded.close()
            ctx.deleteDatabase(dbName)
        }
    }
}
