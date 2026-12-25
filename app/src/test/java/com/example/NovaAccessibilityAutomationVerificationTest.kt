package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.automation.AccessibilitySelfTestRunner
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CrossAppCapability
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.ExecutionStrategy
import com.example.automation.ManualInterventionReason
import com.example.automation.NodeBounds
import com.example.automation.UiAutomationAction
import com.example.automation.UiAutomationDriver
import com.example.automation.UiAutomationRunState
import com.example.automation.UiAutomationStateMachine
import com.example.automation.UiAutomationStepSpec
import com.example.automation.UiElementFinder
import com.example.automation.UiNodeMatchResult
import com.example.automation.UiNodeSelector
import com.example.automation.UiScreenSnapshot
import com.example.automation.WorkflowStage
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolResult
import com.example.domain.tool.UiAutomationBridge
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolDispatcher
import com.example.tools.DefaultToolValidator
import com.example.tools.ToolExecutionEngine
import com.example.tools.UiAutomationTool
import kotlinx.coroutines.test.runTest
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
class NovaAccessibilityAutomationVerificationTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    // 1. Service connection & dynamic ToolDefinition availability
    @Test
    fun uiAutomationTool_reportsDynamicStatusBasedOnServiceLifecycle() {
        val undeclaredBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { false },
            enabledChecker = { false }
        )
        assertEquals(ToolImplementationStatus.RESTRICTED_BY_POLICY, UiAutomationTool(undeclaredBridge).definition.status)

        val disabledBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { false }
        )
        assertEquals(ToolImplementationStatus.REQUIRES_SETUP, UiAutomationTool(disabledBridge).definition.status)

        val connectedDriver = ScriptedDriver(isConnected = true)
        val connectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { connectedDriver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        assertEquals(ToolImplementationStatus.OPERATIONAL, UiAutomationTool(connectedBridge).definition.status)
        assertTrue(UiAutomationTool(connectedBridge).definition.parameters.any { it.name == "action" })
    }

    // 2. Node discovery & matching (hintText, clickable ancestor, deduplication, editable)
    @Test
    fun uiElementFinder_matchesHintTextClickableAncestorAndDeduplicatesNestedLabels() {
        val pkg = "com.android.settings"
        val snap = UiScreenSnapshot(
            packageName = pkg,
            root = AccessibleNode(
                nodeId = "root",
                packageName = pkg,
                children = listOf(
                    AccessibleNode(
                        nodeId = "search_bar",
                        packageName = pkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "com.android.settings:id/search_src_text",
                        text = "",
                        hintText = "Search settings",
                        isEditable = true,
                        supportsSetText = true,
                        bounds = NodeBounds(40, 120, 1040, 240)
                    ),
                    AccessibleNode(
                        nodeId = "battery_row",
                        packageName = pkg,
                        className = "android.widget.LinearLayout",
                        text = "Battery",
                        isClickable = true,
                        supportsClick = true,
                        bounds = NodeBounds(0, 300, 1080, 440),
                        children = listOf(
                            AccessibleNode(
                                nodeId = "battery_title",
                                packageName = pkg,
                                className = "android.widget.TextView",
                                text = "Battery",
                                isClickable = false,
                                hasClickableAncestor = true,
                                bounds = NodeBounds(60, 330, 300, 400)
                            )
                        )
                    ),
                    AccessibleNode(
                        nodeId = "wifi_title",
                        packageName = pkg,
                        className = "android.widget.TextView",
                        text = "Network & internet",
                        isClickable = false,
                        hasClickableAncestor = true,
                        bounds = NodeBounds(60, 500, 500, 570)
                    )
                )
            )
        )

        // hintText matching when text is empty
        val searchMatch = UiElementFinder.find(snap, UiNodeSelector(hintText = "Search settings", requireEditable = true))
        assertTrue(searchMatch is UiNodeMatchResult.Matched)
        assertEquals("search_bar", (searchMatch as UiNodeMatchResult.Matched).candidate.node.nodeId)

        // Nested parent/child with identical "Battery" label should NOT be Ambiguous
        val batteryMatch = UiElementFinder.find(snap, UiNodeSelector(exactText = "Battery", requireClickable = true))
        assertTrue("Expected Matched without nested duplicate Ambiguous, got $batteryMatch", batteryMatch is UiNodeMatchResult.Matched)
        assertEquals("battery_row", (batteryMatch as UiNodeMatchResult.Matched).candidate.node.nodeId)

        // Clickable ancestor matching when allowClickableAncestor = true vs false
        val ancestorAllowed = UiElementFinder.find(
            snap,
            UiNodeSelector(exactText = "Network & internet", requireClickable = true, allowClickableAncestor = true)
        )
        assertTrue(ancestorAllowed is UiNodeMatchResult.Matched)
        val ancestorBlocked = UiElementFinder.find(
            snap,
            UiNodeSelector(exactText = "Network & internet", requireClickable = true, allowClickableAncestor = false)
        )
        assertTrue(ancestorBlocked is UiNodeMatchResult.NotFound)

        // Direct nodeId lookup
        assertNotNull(UiElementFinder.findNodeById(snap, "battery_title"))
    }

    // 3. Click execution + controlled node-bounds gesture fallback
    @Test
    fun stateMachine_clickUsesBoundsFallbackOnlyWhenAllowedAndRecordsIt() = runTest {
        val pkg = "org.example.app"
        val screen1 = simpleButtonScreen(pkg, "Submit", bounds = NodeBounds(100, 200, 500, 320))
        val screen2 = simpleTextScreen(pkg, "Submitted")

        val driverNoFallback = ScriptedDriver(
            isConnected = true,
            currentScreen = screen1,
            onClick = { _, _ ->
                lastActionError = "ACTION_CLICK returned false"
                false
            }
        )
        val noFbReport = UiAutomationStateMachine(driverNoFallback, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "click_submit",
                    description = "Click Submit",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Submit", requireClickable = true)),
                    expectedPackageBefore = pkg,
                    expectedTextAfter = "Submitted",
                    allowCoordinateFallback = false,
                    maxRetries = 0,
                    timeoutMs = 200L
                )
            )
        )
        assertFalse(noFbReport.completed)
        assertFalse(noFbReport.usedCoordinateFallback)
        assertTrue(driverNoFallback.tappedCoords.isEmpty())

        val driverWithFallback = ScriptedDriver(
            isConnected = true,
            currentScreen = screen1,
            onClick = { _, _ ->
                lastActionError = "ACTION_CLICK returned false"
                false
            },
            onTap = { _, _ ->
                currentScreen = screen2
                true
            }
        )
        val fbReport = UiAutomationStateMachine(driverWithFallback, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "click_submit",
                    description = "Click Submit",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Submit", requireClickable = true)),
                    expectedPackageBefore = pkg,
                    expectedTextAfter = "Submitted",
                    allowCoordinateFallback = true,
                    maxRetries = 0,
                    timeoutMs = 500L,
                    milestoneOnSuccess = WorkflowStage.FINAL_VERIFIED
                )
            )
        )
        assertTrue(fbReport.completed)
        assertTrue(fbReport.usedCoordinateFallback)
        assertEquals(listOf(300 to 260), driverWithFallback.tappedCoords)
    }

    // 4. Text input + post-input editable node verification
    @Test
    fun stateMachine_setTextVerifiesUpdatedEditableNodeAndRejectsFalseSuccess() = runTest {
        val pkg = "com.android.settings"
        val editScreenEmpty = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "r", pkg,
                children = listOf(
                    AccessibleNode("q", pkg, className = "android.widget.EditText", hintText = "Search", isEditable = true, supportsSetText = true)
                )
            )
        )
        // Driver claims performSetText returned true, but screen text never updates -> MUST FAIL!
        val lyingDriver = ScriptedDriver(
            isConnected = true,
            currentScreen = editScreenEmpty,
            onSetText = { _, _ -> true }
        )
        var fakeTime = 0L
        val failReport = UiAutomationStateMachine(
            lyingDriver,
            delayFn = { fakeTime += it },
            clockFn = { fakeTime }
        ).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "type_query",
                    description = "Enter Battery",
                    action = UiAutomationAction.SetText(UiNodeSelector(hintText = "Search", requireEditable = true), "Battery"),
                    verifyTextEntered = true,
                    maxRetries = 0,
                    timeoutMs = 300L,
                    pollIntervalMs = 100L
                )
            )
        )
        assertFalse(failReport.completed)
        assertEquals(UiAutomationRunState.FAILED, failReport.finalState)

        // Driver updates editable node text -> PASSES!
        val honestDriver = ScriptedDriver(
            isConnected = true,
            currentScreen = editScreenEmpty,
            onSetText = { _, txt ->
                currentScreen = UiScreenSnapshot(
                    pkg,
                    root = AccessibleNode(
                        "r", pkg,
                        children = listOf(
                            AccessibleNode("q", pkg, className = "android.widget.EditText", text = txt, hintText = "Search", isEditable = true, supportsSetText = true)
                        )
                    )
                )
                true
            }
        )
        val passReport = UiAutomationStateMachine(
            honestDriver,
            delayFn = { fakeTime += it },
            clockFn = { fakeTime }
        ).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "type_query",
                    description = "Enter Battery",
                    action = UiAutomationAction.SetText(UiNodeSelector(hintText = "Search", requireEditable = true), "Battery"),
                    verifyTextEntered = true,
                    maxRetries = 0,
                    timeoutMs = 500L,
                    pollIntervalMs = 100L,
                    milestoneOnSuccess = WorkflowStage.CONTENT_COMPOSED
                )
            )
        )
        assertTrue(passReport.completed)
        assertEquals(WorkflowStage.CONTENT_COMPOSED, passReport.reachedStage)
    }

    // 5. UI transition waiting, stale node recapture, and retry limit
    @Test
    fun stateMachine_handlesDelayedTransitionStaleNodeRecoveryAndRetryLimit() = runTest {
        val pkg = "org.example.app"
        var captureCount = 0
        var clickAttempts = 0
        var now = 0L

        val driver = ScriptedDriver(
            isConnected = true,
            currentScreen = simpleButtonScreen(pkg, "Next"),
            onCapture = {
                captureCount++
                // Transition appears on capture >= 5 after delayed UI update
                if (clickAttempts >= 2 && captureCount >= 5) simpleTextScreen(pkg, "Page 2")
                else simpleButtonScreen(pkg, "Next")
            },
            onClick = { _, _ ->
                clickAttempts++
                if (clickAttempts == 1) {
                    lastActionError = "Stale node detected — view detached from window."
                    false
                } else {
                    true
                }
            }
        )

        val report = UiAutomationStateMachine(
            driver,
            delayFn = { now += it },
            clockFn = { now }
        ).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "next_page",
                    description = "Click Next",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Next", requireClickable = true)),
                    expectedTextAfter = "Page 2",
                    maxRetries = 2,
                    timeoutMs = 600L,
                    pollIntervalMs = 100L,
                    milestoneOnSuccess = WorkflowStage.FINAL_VERIFIED
                )
            )
        )
        assertTrue(report.completed)
        assertEquals(2, clickAttempts)
        assertTrue(report.transitions.any { it.outcome.contains("Stale node detected", ignoreCase = true) })
    }

    // 6. Cancellation & mid-workflow disconnection / recovery
    @Test
    fun stateMachine_returnsCancelledAndDetectsMidRunDisconnectionAndRecovery() = runTest {
        val pkg = "org.example.app"
        var checks = 0
        var now = 0L
        val driver = ScriptedDriver(isConnected = true, currentScreen = simpleButtonScreen(pkg, "Go"))
        val cancelReport = UiAutomationStateMachine(
            driver,
            delayFn = { now += it },
            clockFn = { now }
        ).executeWorkflow(
            steps = listOf(
                UiAutomationStepSpec(
                    stepId = "s1",
                    description = "Wait",
                    action = UiAutomationAction.WaitForScreen(pkg, "NeverAppears"),
                    timeoutMs = 1_000L,
                    pollIntervalMs = 100L
                )
            ),
            isCancelled = { ++checks >= 3 }
        )
        assertFalse(cancelReport.completed)
        assertEquals(UiAutomationRunState.CANCELLED, cancelReport.finalState)

        // Mid-run disconnect
        val disconnectingDriver = ScriptedDriver(
            isConnected = true,
            currentScreen = simpleButtonScreen(pkg, "Go"),
            onClick = { _, _ ->
                isConnected = false
                lastActionError = "Service disconnected"
                false
            }
        )
        val disconnectReport = UiAutomationStateMachine(disconnectingDriver, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "s1",
                    description = "Click Go",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Go", requireClickable = true))
                )
            )
        )
        assertFalse(disconnectReport.completed)
        assertEquals(UiAutomationRunState.PAUSED_FOR_USER, disconnectReport.finalState)
        assertEquals(ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED, disconnectReport.manualInterventionReason)

        // Recovery after reconnect
        disconnectingDriver.isConnected = true
        disconnectingDriver.onClick = { _, _ ->
            disconnectingDriver.currentScreen = simpleTextScreen(pkg, "Done")
            true
        }
        val recoveredReport = UiAutomationStateMachine(disconnectingDriver, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "s1",
                    description = "Click Go",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Go", requireClickable = true)),
                    expectedTextAfter = "Done",
                    milestoneOnSuccess = WorkflowStage.FINAL_VERIFIED
                )
            )
        )
        assertTrue(recoveredReport.completed)
        assertEquals(WorkflowStage.FINAL_VERIFIED, recoveredReport.reachedStage)
    }

    // 7. Permission prompt detection pauses honestly
    @Test
    fun stateMachine_pausesOnSystemPermissionPrompt() = runTest {
        val permScreen = UiScreenSnapshot(
            packageName = "com.android.permissioncontroller",
            root = AccessibleNode(
                "r", "com.android.permissioncontroller",
                children = listOf(
                    AccessibleNode("t", "com.android.permissioncontroller", text = "Allow NOVA?"),
                    AccessibleNode("allow", "com.android.permissioncontroller", text = "Allow", isClickable = true),
                    AccessibleNode("deny", "com.android.permissioncontroller", text = "Don't allow", isClickable = true)
                )
            )
        )
        val driver = ScriptedDriver(isConnected = true, currentScreen = permScreen)
        val report = UiAutomationStateMachine(driver, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "s1",
                    description = "Click Allow",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Allow", requireClickable = true))
                )
            )
        )
        assertFalse(report.completed)
        assertEquals(UiAutomationRunState.PAUSED_FOR_USER, report.finalState)
        assertEquals(ManualInterventionReason.PERMISSION_REQUIRED, report.manualInterventionReason)
        assertTrue(driver.clickedIds.isEmpty())
    }

    // 8. CrossAppExecutionEngine strict accessibilityOnly mode (no Intent/ShareSheet/Shizuku substitution)
    @Test
    fun crossAppExecutionEngine_accessibilityOnlyNeverFallsBackToIntents() = runTest {
        var intentLaunched = false
        val disconnectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { false }
        )
        val engineDisconnected = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(),
            uiAutomationBridge = disconnectedBridge,
            intentLauncher = { _, _ ->
                intentLaunched = true
                Result.success(Unit)
            }
        )
        val blocked = engineDisconnected.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "Any App",
                body = "Hello",
                allowShareSheetFallback = true,
                accessibilityOnly = true,
                automationSteps = listOf(
                    UiAutomationStepSpec(
                        stepId = "step1",
                        description = "Click Send",
                        action = UiAutomationAction.Click(UiNodeSelector(exactText = "Send", requireClickable = true))
                    )
                )
            )
        )
        assertFalse(blocked.success)
        assertFalse(intentLaunched)
        assertEquals(ExecutionStrategy.ACCESSIBILITY_AUTOMATION, blocked.selectedStrategy)
        assertEquals(ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED, blocked.manualInterventionReason)

        // When connected, executes directly with ExecutionMethod.ACCESSIBILITY_SERVICE
        val pkg = "org.example.target"
        val driver = ScriptedDriver(
            isConnected = true,
            currentScreen = simpleButtonScreen(pkg, "Save"),
            onClick = { _, _ ->
                currentScreen = simpleTextScreen(pkg, "Saved")
                true
            }
        )
        val connectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val engineConnected = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(),
            uiAutomationBridge = connectedBridge,
            intentLauncher = { _, _ ->
                intentLaunched = true
                Result.success(Unit)
            },
            delayFn = {}
        )
        val ok = engineConnected.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetPackage = pkg,
                accessibilityOnly = true,
                automationSteps = listOf(
                    UiAutomationStepSpec(
                        stepId = "save_step",
                        description = "Tap Save",
                        action = UiAutomationAction.Click(UiNodeSelector(exactText = "Save", requireClickable = true)),
                        expectedTextAfter = "Saved",
                        milestoneOnSuccess = WorkflowStage.CONTENT_SAVED
                    )
                )
            )
        )
        assertTrue(ok.success)
        assertTrue(ok.verified)
        assertFalse(intentLaunched)
        assertEquals(ExecutionMethod.ACCESSIBILITY_SERVICE, ok.executionMethod)
        assertEquals(WorkflowStage.CONTENT_SAVED, ok.stage)
    }

    // 9. Bridge executeUiAction dispatches focus, ime_enter, home, recents, scroll, back
    @Test
    fun bridgeExecuteUiAction_dispatchesFullActionSetAndFailsOnNullRoot() = runTest {
        val pkg = "org.example.app"
        val snap = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "r", pkg,
                children = listOf(
                    AccessibleNode("inp", pkg, className = "android.widget.EditText", hintText = "Search", isEditable = true, isFocused = true, supportsSetText = true),
                    AccessibleNode("list", pkg, className = "androidx.recyclerview.widget.RecyclerView", isScrollable = true, supportsScrollForward = true, supportsScrollBackward = true)
                )
            )
        )
        val driver = ScriptedDriver(isConnected = true, currentScreen = snap)
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )

        assertTrue(bridge.executeUiAction(mapOf("action" to "focus", "hint_text" to "Search")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "ime_enter", "hint_text" to "Search")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "scroll_forward")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "scroll_backward")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "back")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "home")).success)
        assertTrue(bridge.executeUiAction(mapOf("action" to "recents")).success)
        assertEquals(listOf("inp"), driver.focusedIds)
        assertEquals(listOf("inp"), driver.imeEnterIds)
        assertEquals(1, driver.backCount)
        assertEquals(1, driver.homeCount)
        assertEquals(1, driver.recentsCount)

        // Null root must NOT falsely report success
        driver.currentScreen = null
        val failedInspect = bridge.executeUiAction(mapOf("action" to "inspect"))
        assertFalse(failedInspect.success)
        assertEquals(ToolErrorType.EXECUTION_FAILED, failedInspect.errorType)
    }

    // 10. CommandPlanner + ToolExecutionEngine agent integration
    @Test
    fun commandPlannerAndEngine_routeAndDispatchAccessibilityActions() = runTest {
        val pkg = "org.example.app"
        val driver = ScriptedDriver(
            isConnected = true,
            currentScreen = simpleButtonScreen(pkg, "Search"),
            onClick = { _, _ ->
                currentScreen = simpleTextScreen(pkg, "Search results")
                true
            }
        )
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val uiTool = UiAutomationTool(bridge)
        val engine = ToolExecutionEngine(
            handlers = listOf(uiTool),
            validator = DefaultToolValidator(),
            permissionManager = object : com.example.domain.tool.ToolPermissionManager {
                override fun checkMissingPermissions(definition: com.example.domain.model.ToolDefinition): List<String> = emptyList()
                override fun isPermissionGranted(permissionId: String): Boolean = true
                override fun getCapabilityNote(permissionId: String): String? = null
            },
            dispatcher = DefaultToolDispatcher(),
            activityRepository = object : com.example.domain.repository.ActivityRepository {
                override fun observeActivityLogs() = kotlinx.coroutines.flow.flowOf(emptyList<com.example.domain.model.ActivityLog>())
                override suspend fun log(entry: com.example.domain.model.ActivityLog) {}
                override suspend fun clearAll() {}
            }
        )
        val planner = CommandPlanner(engine)

        assertEquals(UiAutomationTool.TOOL_ID, planner.buildPlanFromCommand("run accessibility test").steps.first().toolId)
        assertEquals("test_settings_battery", planner.buildPlanFromCommand("settings battery test").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("inspect", planner.buildPlanFromCommand("inspect screen").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("scroll_forward", planner.buildPlanFromCommand("scroll down").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("scroll_backward", planner.buildPlanFromCommand("scroll up").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("back", planner.buildPlanFromCommand("go back").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("click", planner.buildPlanFromCommand("click Search").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })
        assertEquals("set_text", planner.buildPlanFromCommand("type Battery into Search").steps.first().argumentsJson.let { org.json.JSONObject(it).getString("action") })

        val execResult = engine.execute(
            com.example.domain.model.ToolExecutionRequest(
                toolId = UiAutomationTool.TOOL_ID,
                parameters = mapOf("action" to "click", "exact_text" to "Search"),
                requestedByConversationId = "test_conv",
                userConfirmed = true,
                context = ToolExecutionContext(conversationId = "test_conv", userConfirmed = true)
            )
        )
        assertTrue(execResult is com.example.domain.model.ToolExecutionResult.Succeeded)
        val out = (execResult as com.example.domain.model.ToolExecutionResult.Succeeded).output
        assertEquals("true", out[ExecutionMethod.VERIFIED_KEY])
        assertEquals(listOf("btn"), driver.clickedIds)
    }

    // 11. AccessibilitySelfTestRunner — PASS path (all 9 steps, no Battery Intent, no Shizuku/shell)
    @Test
    fun selfTestRunner_settingsSearchBattery_passesWithPureAccessibilityAndNoBatteryIntent() = runTest {
        val settingsPkg = "com.android.settings"
        val homeScreen = UiScreenSnapshot(
            settingsPkg,
            activityName = "com.android.settings.Settings",
            root = AccessibleNode(
                "root", settingsPkg,
                children = listOf(
                    AccessibleNode(
                        "search_bar", settingsPkg,
                        viewIdResourceName = "com.android.settings:id/search_action_bar",
                        text = "Search settings",
                        contentDescription = "Search settings",
                        isClickable = true,
                        supportsClick = true,
                        bounds = NodeBounds(40, 100, 1040, 220)
                    ),
                    AccessibleNode("net", settingsPkg, text = "Network & internet", isClickable = true)
                )
            )
        )
        val searchEmptyScreen = UiScreenSnapshot(
            settingsPkg,
            activityName = "com.android.settings.intelligence.SearchActivity",
            root = AccessibleNode(
                "root", settingsPkg,
                children = listOf(
                    AccessibleNode(
                        "search_edit", settingsPkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "com.android.settings:id/search_src_text",
                        text = "",
                        hintText = "Search settings",
                        isEditable = true,
                        supportsSetText = true,
                        bounds = NodeBounds(100, 100, 980, 200)
                    )
                )
            )
        )
        val searchResultsScreen = UiScreenSnapshot(
            settingsPkg,
            activityName = "com.android.settings.intelligence.SearchActivity",
            root = AccessibleNode(
                "root", settingsPkg,
                children = listOf(
                    AccessibleNode(
                        "search_edit", settingsPkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "com.android.settings:id/search_src_text",
                        text = "Battery",
                        hintText = "Search settings",
                        isEditable = true,
                        supportsSetText = true,
                        bounds = NodeBounds(100, 100, 980, 200)
                    ),
                    AccessibleNode(
                        "res_battery_row", settingsPkg,
                        className = "android.widget.LinearLayout",
                        text = "Battery",
                        isClickable = true,
                        supportsClick = true,
                        bounds = NodeBounds(0, 260, 1080, 400)
                    )
                )
            )
        )
        val batteryScreen = UiScreenSnapshot(
            settingsPkg,
            activityName = "com.android.settings.fuelgauge.PowerUsageSummary",
            root = AccessibleNode(
                "root", settingsPkg,
                children = listOf(
                    AccessibleNode("title", settingsPkg, text = "Battery"),
                    AccessibleNode("usage", settingsPkg, text = "Battery usage"),
                    AccessibleNode("pct", settingsPkg, text = "84%")
                )
            )
        )

        val launchedIntents = mutableListOf<Intent>()
        val driver = ScriptedDriver(
            isConnected = true,
            currentScreen = homeScreen,
            onClick = { id, _ ->
                when (id) {
                    "search_bar" -> { currentScreen = searchEmptyScreen; true }
                    "res_battery_row" -> { currentScreen = batteryScreen; true }
                    else -> false
                }
            },
            onSetText = { id, txt ->
                if (id == "search_edit" && txt == "Battery") {
                    currentScreen = searchResultsScreen
                    true
                } else false
            }
        )
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        var now = 0L
        val runner = AccessibilitySelfTestRunner(
            context = app,
            bridge = bridge,
            appLauncher = { _: Context, intent: Intent ->
                launchedIntents.add(intent)
                Result.success(settingsPkg)
            },
            delayFn = { now += it },
            clockFn = { now },
            waitTimeoutMs = 1_000L,
            pollIntervalMs = 100L
        )

        val report = runner.runSettingsBatteryTest()
        assertTrue("Expected self-test PASS, got: ${report.formatStepLog()}", report.passed)
        assertEquals(9, report.steps.size)
        assertTrue(report.steps.all { it.status == com.example.automation.SelfTestStepStatus.PASS })
        assertEquals(1, launchedIntents.size)
        val launchedAction = launchedIntents.first().action.orEmpty()
        assertFalse("Must never launch direct Battery Intent!", launchedAction.contains("BATTERY", ignoreCase = true))
        assertFalse("Must never launch Power Usage Intent!", launchedAction.contains("POWER_USAGE", ignoreCase = true))
        val evidence = report.toEvidenceMap()
        assertEquals("false", evidence["used_shizuku"])
        assertEquals("false", evidence["used_shell"])
        assertEquals("false", evidence["used_direct_battery_intent"])
        assertEquals(listOf("search_bar", "res_battery_row"), driver.clickedIds)
        assertEquals(listOf("search_edit" to "Battery"), driver.typedEntries)
    }

    // 12. AccessibilitySelfTestRunner — FAIL paths (stays on search box; service disconnected)
    @Test
    fun selfTestRunner_failsHonestlyWhenBatteryScreenDoesNotOpenOrServiceDisconnected() = runTest {
        // Case A: Service disconnected -> aborts at step 1, never launches Settings
        var launched = false
        val disconnectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { false }
        )
        val discReport = AccessibilitySelfTestRunner(
            context = app,
            bridge = disconnectedBridge,
            appLauncher = { _, _ -> launched = true; Result.success("com.android.settings") }
        ).runSettingsBatteryTest()
        assertFalse(discReport.passed)
        assertFalse(launched)
        assertEquals(1, discReport.steps.size)
        assertEquals(com.example.automation.SelfTestStepStatus.FAIL, discReport.steps.first().status)

        // Case B: Clicking "Battery" result never actually leaves search screen -> step 9 FAIL
        val settingsPkg = "com.android.settings"
        val home = UiScreenSnapshot(
            settingsPkg,
            root = AccessibleNode("r", settingsPkg, children = listOf(AccessibleNode("sb", settingsPkg, text = "Search settings", isClickable = true)))
        )
        val edit = UiScreenSnapshot(
            settingsPkg,
            root = AccessibleNode("r", settingsPkg, children = listOf(AccessibleNode("ed", settingsPkg, className = "android.widget.EditText", hintText = "Search settings", isEditable = true)))
        )
        val results = UiScreenSnapshot(
            settingsPkg,
            root = AccessibleNode(
                "r", settingsPkg,
                children = listOf(
                    AccessibleNode("ed", settingsPkg, className = "android.widget.EditText", text = "Battery", isEditable = true),
                    AccessibleNode("res", settingsPkg, text = "Battery", isClickable = true)
                )
            )
        )
        val driver = ScriptedDriver(
            isConnected = true,
            currentScreen = home,
            onClick = { id, _ ->
                if (id == "sb") currentScreen = edit
                true // Clicking "res" intentionally does NOT open Battery screen
            },
            onSetText = { _, _ ->
                currentScreen = results
                true
            }
        )
        val connectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        var now = 0L
        val stuckReport = AccessibilitySelfTestRunner(
            context = app,
            bridge = connectedBridge,
            appLauncher = { _, _ -> Result.success(settingsPkg) },
            delayFn = { now += it },
            clockFn = { now },
            waitTimeoutMs = 400L,
            pollIntervalMs = 100L
        ).runSettingsBatteryTest()
        assertFalse(stuckReport.passed)
        assertEquals(9, stuckReport.steps.last().number)
        assertEquals(com.example.automation.SelfTestStepStatus.FAIL, stuckReport.steps.last().status)
    }

    private fun simpleButtonScreen(
        pkg: String,
        label: String,
        bounds: NodeBounds = NodeBounds(10, 10, 200, 100)
    ) = UiScreenSnapshot(
        packageName = pkg,
        root = AccessibleNode(
            "root", pkg,
            children = listOf(
                AccessibleNode("btn", pkg, text = label, isClickable = true, supportsClick = true, bounds = bounds)
            )
        )
    )

    private fun simpleTextScreen(pkg: String, text: String) = UiScreenSnapshot(
        packageName = pkg,
        root = AccessibleNode(
            "root", pkg,
            children = listOf(AccessibleNode("txt", pkg, text = text))
        )
    )

    private class ScriptedDriver(
        override var isConnected: Boolean,
        var currentScreen: UiScreenSnapshot? = null,
        var onCapture: (() -> UiScreenSnapshot?)? = null,
        var onClick: ScriptedDriver.(String, UiScreenSnapshot?) -> Boolean = { _, _ -> true },
        var onSetText: ScriptedDriver.(String, String) -> Boolean = { _, _ -> true },
        var onTap: ScriptedDriver.(Int, Int) -> Boolean = { _, _ -> true }
    ) : UiAutomationDriver {
        override val driverLabel: String = "ScriptedTestDriver"
        override var lastActionError: String? = null

        val clickedIds = mutableListOf<String>()
        val typedEntries = mutableListOf<Pair<String, String>>()
        val tappedCoords = mutableListOf<Pair<Int, Int>>()
        val focusedIds = mutableListOf<String>()
        val imeEnterIds = mutableListOf<String>()
        var backCount = 0
        var homeCount = 0
        var recentsCount = 0

        override suspend fun captureScreen(): UiScreenSnapshot? =
            onCapture?.invoke() ?: currentScreen

        override suspend fun performClick(nodeId: String): Boolean {
            clickedIds.add(nodeId)
            return onClick(this, nodeId, currentScreen)
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean {
            typedEntries.add(nodeId to text)
            return onSetText(this, nodeId, text)
        }

        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true

        override suspend fun performBack(): Boolean {
            backCount++
            return true
        }

        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean {
            tappedCoords.add(x to y)
            return onTap(this, x, y)
        }

        override suspend fun performFocus(nodeId: String): Boolean {
            focusedIds.add(nodeId)
            return true
        }

        override suspend fun performImeEnter(nodeId: String): Boolean {
            imeEnterIds.add(nodeId)
            return true
        }

        override suspend fun performHome(): Boolean {
            homeCount++
            return true
        }

        override suspend fun performRecents(): Boolean {
            recentsCount++
            return true
        }
    }
}
