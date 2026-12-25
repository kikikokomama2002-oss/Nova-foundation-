package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.NovaDatabase
import com.example.data.local.TaskEntity
import com.example.data.local.ToolExecutionStepEntity
import com.example.data.repository.RoomTaskRepository
import com.example.data.repository.RoomToolExecutionRepository
import com.example.domain.model.NovaTask
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ToolStepStatus
import com.example.presentation.chat.ChatToolActionCard
import com.example.presentation.chat.ChatToolActionState
import com.example.presentation.chat.ChatToolActionUi
import com.example.presentation.permissions.PermissionsScreenContent
import com.example.presentation.permissions.PermissionsUiState
import com.example.presentation.tasks.TasksScreenContent
import com.example.presentation.tasks.TasksUiState
import com.example.presentation.tools.ToolsScreenContent
import com.example.presentation.tools.ToolsUiState
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.flow.first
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
class Phase3PersistenceAndUiRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun roomMigration2To3_preservesExistingRecordsAndAddsPhase3Tables() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_mig_2_3_${System.nanoTime()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val helper = factory.create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `lastMessagePreview` TEXT NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `messages` (`id` TEXT NOT NULL, `conversationId` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `deliveryState` TEXT NOT NULL, `errorMessage` TEXT, `modelUsed` TEXT, `providerUsed` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)"
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_messages_timestamp` ON `messages` (`timestamp`)"
                        )
                        db.execSQL(
                            "CREATE TABLE `usage_records` (`id` TEXT NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `inputTokens` INTEGER, `outputTokens` INTEGER, `totalTokens` INTEGER, `isEstimated` INTEGER NOT NULL, `success` INTEGER NOT NULL, `streamingMode` INTEGER NOT NULL, `estimatedCostUsd` REAL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_usage_records_timestamp` ON `usage_records` (`timestamp`)"
                        )
                        db.execSQL(
                            "CREATE TABLE `tasks` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, `errorDetail` TEXT, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `memories` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `content` TEXT NOT NULL, `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL, `isDemoData` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE TABLE `activity_logs` (`id` TEXT NOT NULL, `action` TEXT NOT NULL, `description` TEXT NOT NULL, `status` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `taskId` TEXT, `errorDetail` TEXT, PRIMARY KEY(`id`))"
                        )
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_activity_logs_timestamp` ON `activity_logs` (`timestamp`)"
                        )
                        db.execSQL(
                            "INSERT INTO `tasks` VALUES ('t1', 'Legacy Task', 'From v2', 'PENDING', 'General', 100, 100, 0, NULL)"
                        )
                        db.execSQL(
                            "INSERT INTO `messages` VALUES ('m1', 'c1', 'ASSISTANT', 'Hello', 10, 'SENT', NULL, 'gemini-2.5-flash', 'GEMINI')"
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
            db.query("SELECT title, riskLevel, recoveredAfterRestart FROM tasks WHERE id = 't1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Legacy Task", c.getString(0))
                assertEquals("LOW", c.getString(1))
                assertEquals(0, c.getInt(2))
            }
            db.query("SELECT providerUsed FROM messages WHERE id = 'm1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("GEMINI", c.getString(0))
            }
            db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='tool_execution_steps'").use { c ->
                assertTrue(c.moveToFirst())
            }
            db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='notification_history'").use { c ->
                assertTrue(c.moveToFirst())
            }
        } finally {
            migrated.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun taskRecoveryAndCascadeDelete_workSafely() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val taskRepo = RoomTaskRepository(db.taskDao())
            val stepsRepo = RoomToolExecutionRepository(db.toolExecutionStepDao())

            db.taskDao().insertAll(
                listOf(
                    TaskEntity("real_run", "Run", "In flight", "RUNNING", "Diag", 1, 1, isDemoData = false, errorDetail = null),
                    TaskEntity("demo_act", "Demo", "Preview", "ACTIVE", "Diag", 1, 1, isDemoData = true, errorDetail = null)
                )
            )
            stepsRepo.upsertSteps(
                listOf(
                    ToolExecutionStep(
                        id = "s1",
                        taskId = "real_run",
                        stepIndex = 0,
                        toolId = "device_info",
                        toolName = "Device Diagnostics",
                        argumentsJson = "{}",
                        status = ToolStepStatus.RUNNING,
                        riskLevel = ToolRiskLevel.LOW,
                        requiresApproval = false
                    )
                )
            )

            val recovered = taskRepo.recoverInterruptedTasks()
            assertEquals(1, recovered)

            val realAfter = taskRepo.getTask("real_run")!!
            assertEquals(TaskStatus.PAUSED, realAfter.status)
            assertTrue(realAfter.recoveredAfterRestart)

            val demoAfter = taskRepo.getTask("demo_act")!!
            assertEquals(TaskStatus.ACTIVE, demoAfter.status)

            taskRepo.deleteTask("real_run")
            val remainingSteps = stepsRepo.getStepsForTask("real_run")
            assertTrue(remainingSteps.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun toolsScreen_rendersOperationalStatusRiskAndOpensTestDialog() {
        val tool = ToolDefinition(
            id = "app_control",
            name = "Application Control",
            category = ToolCategory.APPLICATION_CONTROL,
            description = "Launch apps safely",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = listOf("package_visibility"),
            riskLevel = ToolRiskLevel.MODERATE,
            requiresUserConfirmation = false
        )
        var clickedToolId: String? = null
        composeRule.setContent {
            NovaTheme {
                ToolsScreenContent(
                    state = ToolsUiState(
                        tools = listOf(tool),
                        permissionStatuses = mapOf("package_visibility" to PermissionStatus.GRANTED)
                    ),
                    onBack = {},
                    onOpenRunDialog = { clickedToolId = it.id }
                )
            }
        }

        composeRule.onNodeWithTag("tool_card_app_control").assertIsDisplayed()
        composeRule.onNodeWithText("Operational", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithText("Moderate", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithTag("tool_run_app_control").performClick()
        assertEquals("app_control", clickedToolId)
    }

    @Test
    fun permissionsScreen_rendersCompliantAlternativeAndSafActions() {
        val items = listOf(
            SystemPermissionState(
                type = PermissionType.ACCESSIBILITY,
                title = "Accessibility Service",
                description = "Omitted in Creator Program build",
                rationale = "Compliant alternative",
                status = PermissionStatus.RESTRICTED_BY_POLICY,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = "Compliant mode"
            ),
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "File Access (SAF)",
                description = "Grant a folder via SAF",
                rationale = "Zero broad storage permission",
                status = PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = "0 folders granted"
            )
        )
        var safClicked = false
        composeRule.setContent {
            NovaTheme {
                PermissionsScreenContent(
                    state = PermissionsUiState(permissions = items),
                    onBack = {},
                    onGrantSafFolder = { safClicked = true }
                )
            }
        }

        composeRule.onNodeWithTag("permission_card_accessibility").assertIsDisplayed()
        composeRule.onNodeWithText("Compliant Alt", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithTag("permission_action_file_access").performClick()
        assertTrue(safClicked)
    }

    @Test
    fun tasksScreen_displaysRecoveryBannerAndApproveAction() {
        val task = NovaTask(
            id = "t_recover",
            title = "Check Battery & Storage",
            description = "Inspect device status",
            status = TaskStatus.PAUSED,
            category = "Device Diagnostics",
            createdAt = 1_000L,
            updatedAt = 2_000L,
            isDemoData = false,
            estimatedSteps = 1,
            completedSteps = 0,
            recoveredAfterRestart = true
        )
        val step = ToolExecutionStep(
            id = "st_1",
            taskId = "t_recover",
            stepIndex = 0,
            toolId = "device_info",
            toolName = "Device Diagnostics",
            argumentsJson = """{"section":"all"}""",
            status = ToolStepStatus.PENDING,
            riskLevel = ToolRiskLevel.LOW,
            requiresApproval = false
        )
        var approvedId: String? = null
        composeRule.setContent {
            NovaTheme {
                TasksScreenContent(
                    state = TasksUiState(
                        selectedStatus = TaskStatus.PAUSED,
                        allTasks = listOf(task),
                        filteredTasks = listOf(task),
                        selectedTaskId = "t_recover",
                        selectedTaskSteps = listOf(step)
                    ),
                    onBack = {},
                    onApproveAndExecute = { approvedId = it }
                )
            }
        }

        composeRule.onNodeWithText("Recovered", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithTag("task_approve_t_recover").performClick()
        assertEquals("t_recover", approvedId)
    }

    @Test
    fun chatToolActionCard_triggersApproveAndDenyCallbacks() {
        var approved = false
        var denied = false
        composeRule.setContent {
            NovaTheme {
                ChatToolActionCard(
                    action = ChatToolActionUi(
                        callId = "call_42",
                        toolId = "app_control",
                        toolName = "Application Control",
                        riskLevel = ToolRiskLevel.MODERATE,
                        arguments = mapOf("action" to "launch", "target" to "Settings"),
                        state = ChatToolActionState.AWAITING_APPROVAL
                    ),
                    onApprove = { approved = true },
                    onDeny = { denied = true }
                )
            }
        }

        composeRule.onNodeWithTag("chat_tool_approval_card").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_tool_approve_call_42").performClick()
        composeRule.onNodeWithTag("chat_tool_deny_call_42").performClick()
        assertTrue(approved)
        assertTrue(denied)
    }
}
