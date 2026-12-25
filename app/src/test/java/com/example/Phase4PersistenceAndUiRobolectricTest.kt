package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomAgentRepository
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.presentation.chat.ChatAgentRunCard
import com.example.presentation.tasks.TasksDisplayMode
import com.example.presentation.tasks.TasksScreenContent
import com.example.presentation.tasks.TasksUiState
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-xxhdpi")
class Phase4PersistenceAndUiRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun roomMigration3To4_preservesPhase1To3DataAndAddsAgentTables() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_mig_3_4_${System.nanoTime()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `lastMessagePreview` TEXT NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `deliveryState` TEXT NOT NULL, `errorMessage` TEXT, `modelUsed` TEXT, `providerUsed` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_timestamp` ON `messages` (`timestamp`)")
                        db.execSQL(
                            "CREATE TABLE `usage_records` (`id` TEXT NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `inputTokens` INTEGER, `outputTokens` INTEGER, `totalTokens` INTEGER, `isEstimated` INTEGER NOT NULL, `success` INTEGER NOT NULL, `streamingMode` INTEGER NOT NULL, `estimatedCostUsd` REAL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_records_timestamp` ON `usage_records` (`timestamp`)")
                        db.execSQL(
                            "CREATE TABLE `tasks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, `errorDetail` TEXT, `riskLevel` TEXT NOT NULL, `requiredPermissionsCsv` TEXT NOT NULL, `estimatedSteps` INTEGER NOT NULL, `completedSteps` INTEGER NOT NULL, `sourceConversationId` TEXT, `summaryOutput` TEXT, `recoveredAfterRestart` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `tool_execution_steps` (`id` TEXT NOT NULL, `taskId` TEXT NOT NULL, `stepIndex` INTEGER NOT NULL, `toolId` TEXT NOT NULL, `toolName` TEXT NOT NULL, `argumentsJson` TEXT NOT NULL, `status` TEXT NOT NULL, `riskLevel` TEXT NOT NULL, `requiresApproval` INTEGER NOT NULL, `resultSummary` TEXT, `errorMessage` TEXT, `startedAt` INTEGER, `finishedAt` INTEGER, PRIMARY KEY(`id`), FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_tool_execution_steps_taskId` ON `tool_execution_steps` (`taskId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_tool_execution_steps_stepIndex` ON `tool_execution_steps` (`stepIndex`)")
                        db.execSQL(
                            "CREATE TABLE `notification_history` (`id` TEXT NOT NULL, `sourcePackage` TEXT NOT NULL, `title` TEXT NOT NULL, `body` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `isLocalNova` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_notification_history_timestamp` ON `notification_history` (`timestamp`)")
                        db.execSQL(
                            "CREATE TABLE `memories` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `activity_logs` (`id` TEXT NOT NULL, `action` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `taskId` TEXT, `errorDetail` TEXT, PRIMARY KEY(`id`))"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_activity_logs_timestamp` ON `activity_logs` (`timestamp`)")
                        db.execSQL(
                            "INSERT INTO `tasks` VALUES ('t_v3', 'Battery Check', 'From v3', 'COMPLETED', 'Diag', 10, 20, 0, NULL, 'LOW', '', 1, 1, NULL, '85%', 0)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()

        val migrated = Room.databaseBuilder(ctx, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            val db = migrated.openHelper.readableDatabase
            db.query("SELECT title, summaryOutput FROM tasks WHERE id = 't_v3'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Battery Check", c.getString(0))
                assertEquals("85%", c.getString(1))
            }
            listOf("agent_runs", "agent_steps", "agent_events").forEach { table ->
                db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='$table'").use { c ->
                    assertTrue("Missing table $table", c.moveToFirst())
                }
            }
        } finally {
            migrated.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomAgentRepository_supportsSharedStepIdsAcrossRunsRecoveryAndCascadeDelete() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomAgentRepository(db.agentRunDao(), db.agentStepDao(), db.agentEventDao())

            val run1 = AgentRun("r1", "Goal 1", AgentTaskState.RUNNING)
            val run2 = AgentRun("r2", "Goal 2", AgentTaskState.COMPLETED)
            repo.upsertRun(run1)
            repo.upsertRun(run2)

            // Same logical stepId "s1" across two distinct runs must not collide!
            repo.replaceSteps(
                "r1",
                listOf(
                    AgentPlanStep("s1", "r1", 0, "Done step", "Obj", "device_info", status = AgentStepStatus.COMPLETED, resultSummary = "OK"),
                    AgentPlanStep("s2", "r1", 1, "In-flight step", "Obj", "device_info", status = AgentStepStatus.RUNNING)
                )
            )
            repo.replaceSteps(
                "r2",
                listOf(
                    AgentPlanStep("s1", "r2", 0, "Run 2 step", "Obj", "device_info", status = AgentStepStatus.COMPLETED, resultSummary = "Run2 OK")
                )
            )
            repo.appendEvent(AgentEventRecord("e1", "r1", "START", "Started with key sk-test-1234567890"))

            val recovered = repo.recoverInterruptedRuns()
            assertEquals(1, recovered)

            val r1After = repo.getRun("r1")!!
            assertEquals(AgentTaskState.PAUSED, r1After.state)
            assertTrue(r1After.recoveredAfterRestart)
            val r1Steps = repo.getSteps("r1")
            assertEquals(AgentStepStatus.COMPLETED, r1Steps.first { it.stepId == "s1" }.status)
            assertEquals(AgentStepStatus.UNCERTAIN_AFTER_RESTART, r1Steps.first { it.stepId == "s2" }.status)

            // Run 2 remains intact
            assertEquals(AgentTaskState.COMPLETED, repo.getRun("r2")!!.state)
            assertEquals("Run2 OK", repo.getSteps("r2").first().resultSummary)

            // Secret redacted in persisted event
            val ev = repo.getEvents("r1").first()
            assertTrue(!ev.message.contains("sk-test-1234567890"))

            // Cascade delete removes steps and events for r1 only
            repo.deleteRun("r1")
            assertTrue(repo.getSteps("r1").isEmpty())
            assertTrue(repo.getEvents("r1").isEmpty())
            assertEquals(1, repo.getSteps("r2").size)
        } finally {
            db.close()
        }
    }

    @Test
    fun tasksScreen_agentModeRendersRecoveryBannerApprovalsAndReport() {
        val run = AgentRun(
            id = "run_ui",
            goal = "Audit device storage",
            state = AgentTaskState.WAITING_FOR_APPROVAL,
            planRationale = "Inspect metrics before deleting",
            completionCriteria = listOf("storage checked"),
            verificationStatus = AgentVerificationStatus.PARTIAL,
            finalReportSummary = "Partial: 1/2 steps completed.",
            recoveredAfterRestart = true
        )
        val step = AgentPlanStep(
            stepId = "s_del",
            runId = "run_ui",
            orderIndex = 0,
            description = "Delete temp cache",
            objective = "Cleanup",
            toolId = "saf_file_manage",
            riskLevel = ToolRiskLevel.HIGH,
            approvalStatus = AgentApprovalStatus.PENDING,
            status = AgentStepStatus.WAITING_FOR_APPROVAL
        )
        var approvedPair: Pair<String, String>? = null
        var cancelledId: String? = null

        composeRule.setContent {
            NovaTheme {
                TasksScreenContent(
                    state = TasksUiState(
                        displayMode = TasksDisplayMode.AGENT,
                        agentAvailable = true,
                        agentRuns = listOf(run),
                        selectedAgentRunId = "run_ui",
                        selectedAgentSteps = listOf(step),
                        selectedAgentEvents = listOf(AgentEventRecord("e1", "run_ui", "PLAN_READY", "Validated 1 step"))
                    ),
                    onBack = {},
                    onApproveAgentStep = { r, s -> approvedPair = r to s },
                    onCancelAgentRun = { cancelledId = it }
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("agent_run_card_run_ui").assertIsDisplayed()
        composeRule.onNodeWithText("Recovered", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithTag("agent_final_report_run_ui", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("agent_approve_s_del").performScrollTo().performClick()
        assertEquals("run_ui" to "s_del", approvedPair)
        composeRule.onNodeWithTag("agent_cancel_run_ui").performScrollTo().performClick()
        assertEquals("run_ui", cancelledId)
    }

    @Test
    fun chatAgentRunCard_triggersApproveAndDenyCallbacks() {
        val run = AgentRun("r_chat", "Clean old downloads", AgentTaskState.WAITING_FOR_APPROVAL)
        val step = AgentPlanStep(
            stepId = "s1", runId = "r_chat", orderIndex = 0, description = "Delete archive.zip",
            objective = "Delete", toolId = "saf_file_manage", riskLevel = ToolRiskLevel.HIGH,
            approvalStatus = AgentApprovalStatus.PENDING, status = AgentStepStatus.WAITING_FOR_APPROVAL
        )
        var approvedStep: String? = null
        var deniedStep: String? = null

        composeRule.setContent {
            NovaTheme {
                ChatAgentRunCard(
                    run = run,
                    steps = listOf(step),
                    onApproveStep = { approvedStep = it },
                    onDenyStep = { deniedStep = it },
                    onPause = {},
                    onResume = {},
                    onCancel = {},
                    onDismiss = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_agent_run_card").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_agent_approve_s1").performClick()
        composeRule.onNodeWithTag("chat_agent_deny_s1").performClick()
        assertEquals("s1", approvedStep)
        assertEquals("s1", deniedStep)
    }
}
