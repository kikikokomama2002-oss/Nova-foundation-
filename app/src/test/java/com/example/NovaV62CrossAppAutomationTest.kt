package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentResponseSynthesizer
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CalendarAlarmIntegrationAdapter
import com.example.automation.CrossAppCapability
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.DirectShareComponentResolver
import com.example.automation.DirectShareTargetAdapter
import com.example.automation.ExecutionStrategy
import com.example.automation.GenericAppLaunchAdapter
import com.example.automation.ManualInterventionReason
import com.example.automation.MessagingIntegrationAdapter
import com.example.automation.NodeBounds
import com.example.automation.NotesIntegrationAdapter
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
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolExecutionResult
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuEnhancedBridge
import com.example.shizuku.ShizukuManager
import com.example.tools.AppDiscoveryEngine
import com.example.tools.AppResolver
import com.example.tools.CommandPlanner
import com.example.tools.ContactResolver
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaV62CrossAppAutomationTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    // ---------- Helpers ----------

    private fun registerFakeApp(
        packageName: String,
        label: String,
        launcherActivity: String = "$packageName.MainActivity",
        sendActivity: String? = null,
        createNoteActivity: String? = null
    ) {
        val pm = shadowOf(app.packageManager)
        val appInfo = ApplicationInfo().apply {
            this.packageName = packageName
            nonLocalizedLabel = label
            flags = 0
        }
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = appInfo
        }
        pm.installPackage(pkgInfo)

        val mainComp = ComponentName(packageName, launcherActivity)
        val mainAct = ActivityInfo().apply {
            this.packageName = packageName
            name = launcherActivity
            exported = true
            applicationInfo = appInfo
        }
        pm.addOrUpdateActivity(mainAct)
        pm.addIntentFilterForActivity(
            mainComp,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )

        if (sendActivity != null) {
            val sendComp = ComponentName(packageName, sendActivity)
            pm.addOrUpdateActivity(
                ActivityInfo().apply {
                    this.packageName = packageName
                    name = sendActivity
                    exported = true
                    applicationInfo = appInfo
                }
            )
            pm.addIntentFilterForActivity(
                sendComp,
                IntentFilter(Intent.ACTION_SEND).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addDataType("text/plain")
                }
            )
        }

        if (createNoteActivity != null) {
            val noteComp = ComponentName(packageName, createNoteActivity)
            pm.addOrUpdateActivity(
                ActivityInfo().apply {
                    this.packageName = packageName
                    name = createNoteActivity
                    exported = true
                    applicationInfo = appInfo
                }
            )
            pm.addIntentFilterForActivity(
                noteComp,
                IntentFilter(DirectShareComponentResolver.ACTION_CREATE_NOTE).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addDataType("text/plain")
                }
            )
        }
    }

    private class FakeUiDriver(
        override var isConnected: Boolean = true,
        private val screens: MutableList<UiScreenSnapshot>,
        private val onClickFn: (String) -> Boolean = { true },
        private val onSetTextFn: (String, String) -> Boolean = { _, _ -> true },
        private val onScrollFn: (String, Boolean) -> Boolean = { _, _ -> true },
        private val onBackFn: () -> Boolean = { true },
        private val onTapCoordsFn: (Int, Int) -> Boolean = { _, _ -> true }
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeTestDriver"
        val clickedNodeIds = mutableListOf<String>()
        val enteredTexts = mutableListOf<Pair<String, String>>()
        val tappedCoords = mutableListOf<Pair<Int, Int>>()
        var screenIndex = 0

        override suspend fun captureScreen(): UiScreenSnapshot? {
            if (screens.isEmpty()) return null
            val idx = screenIndex.coerceAtMost(screens.lastIndex)
            return screens[idx]
        }

        override suspend fun performClick(nodeId: String): Boolean {
            clickedNodeIds.add(nodeId)
            val ok = onClickFn(nodeId)
            if (ok && screenIndex < screens.lastIndex) screenIndex++
            return ok
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean {
            enteredTexts.add(nodeId to text)
            val ok = onSetTextFn(nodeId, text)
            if (ok && screenIndex < screens.lastIndex) screenIndex++
            return ok
        }

        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean {
            val ok = onScrollFn(nodeId, forward)
            if (ok && screenIndex < screens.lastIndex) screenIndex++
            return ok
        }

        override suspend fun performBack(): Boolean = onBackFn()

        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean {
            tappedCoords.add(x to y)
            val ok = onTapCoordsFn(x, y)
            if (ok && screenIndex < screens.lastIndex) screenIndex++
            return ok
        }
    }

    private fun buildTestEngine(
        driver: UiAutomationDriver? = null,
        shizukuAuthorized: Boolean = false,
        launchedIntents: MutableList<Intent> = mutableListOf()
    ): CrossAppExecutionEngine {
        val launcher: (android.content.Context, Intent) -> Result<Unit> = { _, intent ->
            launchedIntents.add(intent)
            Result.success(Unit)
        }
        val discovery = AppDiscoveryEngine(app)
        val registry = AppIntegrationRegistry(
            listOf(
                CalendarAlarmIntegrationAdapter(launcher),
                NotesIntegrationAdapter(discovery, launcher, delayFn = {}),
                MessagingIntegrationAdapter(ContactResolver(app), launcher),
                DirectShareTargetAdapter(discovery, launcher),
                GenericAppLaunchAdapter(discovery, launcher)
            )
        )
        val fakeShizuku = TestShizukuBackend(
            installed = shizukuAuthorized,
            binderAlive = shizukuAuthorized,
            permissionGranted = shizukuAuthorized
        )
        val shizukuManager = ShizukuManager(fakeShizuku).also {
            if (shizukuAuthorized) it.refreshStatus()
        }
        val bridge = AccessibilityUiAutomationBridge(app, driverProvider = { driver })
        return CrossAppExecutionEngine(
            context = app,
            integrationRegistry = registry,
            uiAutomationBridge = bridge,
            shizukuManager = shizukuManager,
            appDiscoveryEngine = discovery,
            intentLauncher = launcher,
            delayFn = {}
        )
    }

    // ---------- 1. Direct ComponentName & Share Sheet Bypass ----------

    @Test
    fun notesAdapter_bypassesShareSheetWithExplicitCreateNoteComponent() = runTest {
        registerFakeApp(
            packageName = "com.samsung.android.app.notes",
            label = "Samsung Notes",
            sendActivity = "com.samsung.android.app.notes.ShareActivity",
            createNoteActivity = "com.samsung.android.app.notes.CreateNoteActivity"
        )
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "Device Status",
                body = "Battery: 82%\nStorage: 64 GB free"
            )
        )

        assertTrue(result.success)
        assertTrue(result.chooserBypassed)
        assertEquals(WorkflowStage.CONTENT_COMPOSED, result.stage)
        assertFalse(result.verified)
        assertTrue(result.manualInterventionRequired)
        assertEquals(ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED, result.manualInterventionReason)
        assertEquals(1, launched.size)
        assertNotEquals(Intent.ACTION_CHOOSER, launched[0].action)
        assertEquals(DirectShareComponentResolver.ACTION_CREATE_NOTE, launched[0].action)
        assertEquals(
            ComponentName("com.samsung.android.app.notes", "com.samsung.android.app.notes.CreateNoteActivity"),
            launched[0].component
        )
    }

    @Test
    fun notesAdapter_bypassesShareSheetForArbitraryThirdPartyAppViaActionSend() = runTest {
        registerFakeApp(
            packageName = "org.example.anynotes",
            label = "Joplin Notes",
            sendActivity = "org.example.anynotes.ComposerActivity"
        )
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Joplin Notes",
                title = "Summary",
                body = "Hello from NOVA"
            )
        )

        assertTrue(result.success)
        assertTrue(result.chooserBypassed)
        assertEquals(Intent.ACTION_SEND, launched[0].action)
        assertEquals(
            ComponentName("org.example.anynotes", "org.example.anynotes.ComposerActivity"),
            launched[0].component
        )
    }

    @Test
    fun directShareAdapter_bypassesShareSheetForArbitraryApp() = runTest {
        registerFakeApp(
            packageName = "org.telegram.messenger",
            label = "Telegram",
            sendActivity = "org.telegram.ui.LaunchActivity"
        )
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "Telegram",
                body = "Test payload"
            )
        )

        assertTrue(result.success)
        assertTrue(result.chooserBypassed)
        assertEquals(ExecutionStrategy.TARGETED_INTENT, result.selectedStrategy)
        assertEquals(WorkflowStage.CONTENT_COMPOSED, result.stage)
        assertEquals(
            ComponentName("org.telegram.messenger", "org.telegram.ui.LaunchActivity"),
            launched[0].component
        )
    }

    @Test
    fun notesAdapter_detectsAmbiguousAppsInsteadOfGuessing() = runTest {
        registerFakeApp("com.app.notes.one", "Alpha Notes", sendActivity = "com.app.notes.one.Share")
        registerFakeApp("com.app.notes.two", "Beta Notes", sendActivity = "com.app.notes.two.Share")
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "notes",
                body = "Should not guess"
            )
        )

        assertFalse(result.success)
        assertEquals(WorkflowStage.BLOCKED, result.stage)
        assertEquals(ManualInterventionReason.AMBIGUOUS_TARGET, result.manualInterventionReason)
        assertTrue(launched.isEmpty())
    }

    @Test
    fun calendarAlarmAdapter_prefersNativeApiStrategy() = runTest {
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_ALARM,
                title = "Standup",
                extras = mapOf("hour" to "9", "minute" to "30")
            )
        )

        assertTrue(result.success)
        assertEquals(ExecutionStrategy.NATIVE_API, result.selectedStrategy)
        assertEquals(WorkflowStage.DESTINATION_OPENED, result.stage)
        assertFalse(result.verified)
        assertEquals(1, launched.size)
    }

    @Test
    fun lastResortShareSheet_onlyOpensWhenExplicitlyAllowed() = runTest {
        val launched = mutableListOf<Intent>()
        val engine = buildTestEngine(launchedIntents = launched)

        val blocked = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "NonExistentAppXYZ",
                body = "Hello",
                allowShareSheetFallback = false
            )
        )
        assertFalse(blocked.success)
        assertEquals(WorkflowStage.BLOCKED, blocked.stage)
        assertTrue(launched.isEmpty())

        val allowed = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "NonExistentAppXYZ",
                body = "Hello",
                allowShareSheetFallback = true
            )
        )
        assertTrue(allowed.success)
        assertEquals(ExecutionStrategy.USER_HANDOFF, allowed.selectedStrategy)
        assertFalse(allowed.chooserBypassed)
        assertEquals(Intent.ACTION_CHOOSER, launched[0].action)
    }

    // ---------- 2. Shizuku & Accessibility Bridge Honesty ----------

    @Test
    fun shizukuEnhancedMode_neverClaimsUniversalUiAutomation() = runTest {
        val engine = buildTestEngine(driver = null, shizukuAuthorized = true)
        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "MissingApp",
                body = "Test",
                allowShareSheetFallback = false
            )
        )

        assertFalse(result.success)
        val shizukuAttempt = result.strategyAttempts.first { it.strategy == ExecutionStrategy.SHIZUKU_ENHANCED }
        assertFalse(shizukuAttempt.succeeded)
        assertTrue(shizukuAttempt.reason.contains("does not provide universal", ignoreCase = true))
    }

    @Test
    fun accessibilityBridge_reportsUndeclaredAndDisconnectedHonestly() = runTest {
        val realBridge = AccessibilityUiAutomationBridge(app, driverProvider = { null })
        assertTrue(realBridge.isServiceDeclared)
        assertFalse(realBridge.isServiceConnected)

        val undeclaredBridge = AccessibilityUiAutomationBridge(
            app,
            driverProvider = { null },
            declaredChecker = { false },
            enabledChecker = { false }
        )
        assertFalse(undeclaredBridge.isServiceDeclared)
        assertFalse(undeclaredBridge.isServiceConnected)

        val res = undeclaredBridge.inspectActiveUi(null)
        assertFalse(res.success)
        assertEquals("false", res.data["service_connected"])
        assertEquals("false", res.data["service_declared"])
    }

    @Test
    fun accessibilityBridge_inspectsLiveTreeWhenDriverConnected() = runTest {
        val snap = UiScreenSnapshot(
            packageName = "org.example.notes",
            root = AccessibleNode(
                nodeId = "root",
                packageName = "org.example.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "btn_save",
                        packageName = "org.example.notes",
                        text = "Save",
                        viewIdResourceName = "org.example.notes:id/action_save",
                        isClickable = true
                    )
                )
            )
        )
        val bridge = AccessibilityUiAutomationBridge(app, driverProvider = { FakeUiDriver(screens = mutableListOf(snap)) })
        assertTrue(bridge.isServiceConnected)
        val res = bridge.inspectActiveUi(null)
        assertTrue(res.success)
        assertEquals("true", res.data["service_connected"])
        assertTrue(res.data["preview_nodes"].orEmpty().contains("Save"))
    }

    // ---------- 3. Semantic UI Element Finder ----------

    @Test
    fun uiElementFinder_prefersResourceIdAndContextualNearLabelAndDetectsAmbiguity() {
        val root = AccessibleNode(
            nodeId = "root",
            packageName = "com.test.app",
            children = listOf(
                AccessibleNode("lbl_title", "com.test.app", text = "Title", bounds = NodeBounds(0, 0, 200, 50)),
                AccessibleNode("ed_title", "com.test.app", className = "EditText", isEditable = true, bounds = NodeBounds(0, 60, 400, 120)),
                AccessibleNode("lbl_body", "com.test.app", text = "Body", bounds = NodeBounds(0, 300, 200, 350)),
                AccessibleNode("ed_body", "com.test.app", className = "EditText", isEditable = true, bounds = NodeBounds(0, 360, 400, 500)),
                AccessibleNode("btn_dup1", "com.test.app", text = "OK", isClickable = true),
                AccessibleNode("btn_dup2", "com.test.app", text = "OK", isClickable = true),
                AccessibleNode("btn_save", "com.test.app", text = "Save note", contentDescription = "Save note", viewIdResourceName = "com.test.app:id/save_btn", isClickable = true),
                AccessibleNode("list", "com.test.app", className = "RecyclerView", isScrollable = true)
            )
        )
        val snap = UiScreenSnapshot("com.test.app", root = root)

        val saveMatch = UiElementFinder.find(snap, UiNodeSelector(resourceIdSuffix = "save_btn", requireClickable = true))
        assertTrue(saveMatch is UiNodeMatchResult.Matched)
        assertEquals("btn_save", (saveMatch as UiNodeMatchResult.Matched).candidate.node.nodeId)

        val bodyMatch = UiElementFinder.find(snap, UiNodeSelector(requireEditable = true, nearLabel = "Body"))
        assertTrue(bodyMatch is UiNodeMatchResult.Matched)
        assertEquals("ed_body", (bodyMatch as UiNodeMatchResult.Matched).candidate.node.nodeId)

        val dupMatch = UiElementFinder.find(snap, UiNodeSelector(exactText = "OK", requireClickable = true))
        assertTrue(dupMatch is UiNodeMatchResult.Ambiguous)

        assertEquals("list", UiElementFinder.findFirstScrollable(snap)?.nodeId)
    }

    // ---------- 4. UI Automation State Machine ----------

    @Test
    fun stateMachine_completesFullNoteWorkflowAndVerifiesContentSaved() = runTest {
        val pkg = "org.example.notes"
        val screen1 = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "r1", pkg,
                children = listOf(
                    AccessibleNode("input_body", pkg, className = "EditText", viewIdResourceName = "$pkg:id/note_body", isEditable = true)
                )
            )
        )
        val screen2 = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "r2", pkg,
                children = listOf(
                    AccessibleNode("input_body", pkg, className = "EditText", viewIdResourceName = "$pkg:id/note_body", text = "Battery 82%", isEditable = true),
                    AccessibleNode("btn_save", pkg, text = "Save", isClickable = true)
                )
            )
        )
        val screen3 = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "r3", pkg,
                children = listOf(
                    AccessibleNode("toast_saved", pkg, text = "Note saved")
                )
            )
        )
        val driver = FakeUiDriver(screens = mutableListOf(screen1, screen2, screen3))
        val machine = UiAutomationStateMachine(driver, delayFn = {})

        val report = machine.executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "type_body",
                    description = "Enter note text",
                    action = UiAutomationAction.SetText(UiNodeSelector(resourceIdSuffix = "note_body", requireEditable = true), "Battery 82%"),
                    expectedPackageBefore = pkg,
                    expectedPackageAfter = pkg,
                    milestoneOnSuccess = WorkflowStage.CONTENT_COMPOSED
                ),
                UiAutomationStepSpec(
                    stepId = "tap_save",
                    description = "Tap Save button",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Save", requireClickable = true)),
                    expectedPackageBefore = pkg,
                    expectedPackageAfter = pkg,
                    expectedTextAfter = "Note saved",
                    milestoneOnSuccess = WorkflowStage.CONTENT_SAVED
                )
            )
        )

        assertTrue(report.completed)
        assertEquals(UiAutomationRunState.COMPLETED, report.finalState)
        assertEquals(WorkflowStage.CONTENT_SAVED, report.reachedStage)
        assertEquals(listOf("type_body", "tap_save"), report.completedStepIds)
        assertEquals(listOf("input_body" to "Battery 82%"), driver.enteredTexts)
        assertEquals(listOf("btn_save"), driver.clickedNodeIds)
        assertFalse(report.usedCoordinateFallback)
    }

    @Test
    fun stateMachine_dismissesUnexpectedOverlayDialogAndContinues() = runTest {
        val pkg = "org.example.notes"
        val dialogScreen = UiScreenSnapshot(
            pkg,
            root = AccessibleNode(
                "dlg", pkg, className = "android.app.AlertDialog",
                children = listOf(
                    AccessibleNode("msg", pkg, text = "Try cloud sync?"),
                    AccessibleNode("btn_later", pkg, text = "Not now", isClickable = true)
                )
            )
        )
        val realScreen = UiScreenSnapshot(
            pkg,
            root = AccessibleNode("r", pkg, children = listOf(AccessibleNode("btn_save", pkg, text = "Save", isClickable = true)))
        )
        val savedScreen = UiScreenSnapshot(
            pkg,
            root = AccessibleNode("r2", pkg, children = listOf(AccessibleNode("ok", pkg, text = "Saved")))
        )
        val driver = FakeUiDriver(screens = mutableListOf(dialogScreen, realScreen, savedScreen))
        val machine = UiAutomationStateMachine(driver, delayFn = {})

        val report = machine.executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "save",
                    description = "Tap Save",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Save", requireClickable = true)),
                    expectedPackageBefore = pkg,
                    expectedTextBefore = "Save",
                    expectedPackageAfter = pkg,
                    expectedTextAfter = "Saved",
                    milestoneOnSuccess = WorkflowStage.CONTENT_SAVED
                )
            )
        )

        assertTrue(report.completed)
        assertEquals(listOf("btn_later", "btn_save"), driver.clickedNodeIds)
        assertEquals(WorkflowStage.CONTENT_SAVED, report.reachedStage)
    }

    @Test
    fun stateMachine_pausesImmediatelyOnSystemPermissionPrompt() = runTest {
        val permScreen = UiScreenSnapshot(
            "com.android.permissioncontroller",
            root = AccessibleNode(
                "p", "com.android.permissioncontroller",
                children = listOf(
                    AccessibleNode("a", "com.android.permissioncontroller", text = "Allow", isClickable = true),
                    AccessibleNode("d", "com.android.permissioncontroller", text = "Don't allow", isClickable = true)
                )
            )
        )
        val driver = FakeUiDriver(screens = mutableListOf(permScreen))
        val report = UiAutomationStateMachine(driver, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "s1",
                    description = "Click next",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Next")),
                    expectedPackageBefore = "org.example.notes"
                )
            )
        )

        assertFalse(report.completed)
        assertEquals(UiAutomationRunState.PAUSED_FOR_USER, report.finalState)
        assertEquals(ManualInterventionReason.PERMISSION_REQUIRED, report.manualInterventionReason)
        assertTrue(driver.clickedNodeIds.isEmpty())
    }

    @Test
    fun stateMachine_handlesMissingElementTimeoutAndCancellationAndCoordinateFallback() = runTest {
        var fakeTime = 0L
        val emptyScreen = UiScreenSnapshot("org.example.notes", root = AccessibleNode("r", "org.example.notes"))
        val driver = FakeUiDriver(screens = mutableListOf(emptyScreen))
        val timeoutReport = UiAutomationStateMachine(
            driver = driver,
            delayFn = { fakeTime += 250L },
            clockFn = { fakeTime }
        ).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "missing",
                    description = "Find nonexistent button",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "DoesNotExist")),
                    timeoutMs = 300L,
                    pollIntervalMs = 100L,
                    maxRetries = 1
                )
            )
        )
        assertFalse(timeoutReport.completed)
        assertEquals(UiAutomationRunState.FAILED, timeoutReport.finalState)
        assertTrue(timeoutReport.manualInterventionRequired)

        // Cancellation returns CANCELLED honestly with partial progress
        val cancelReport = UiAutomationStateMachine(driver, delayFn = {}).executeWorkflow(
            steps = listOf(
                UiAutomationStepSpec("s1", "Tap", UiAutomationAction.TapCoordinatesFallback(100, 200, "test"))
            ),
            isCancelled = { true }
        )
        assertEquals(UiAutomationRunState.CANCELLED, cancelReport.finalState)

        // Coordinate fallback sets usedCoordinateFallback = true
        val fallbackReport = UiAutomationStateMachine(driver, delayFn = {}).executeWorkflow(
            steps = listOf(
                UiAutomationStepSpec(
                    "coord",
                    "Fallback tap",
                    UiAutomationAction.TapCoordinatesFallback(120, 340, "Custom canvas button"),
                    milestoneOnSuccess = WorkflowStage.DESTINATION_OPENED
                )
            )
        )
        assertTrue(fallbackReport.completed)
        assertTrue(fallbackReport.usedCoordinateFallback)
        assertEquals(listOf(120 to 340), driver.tappedCoords)
    }

    @Test
    fun notesAdapter_withConnectedUiDriver_completesAndVerifiesSaved() = runTest {
        registerFakeApp(
            packageName = "com.samsung.android.app.notes",
            label = "Samsung Notes",
            createNoteActivity = "com.samsung.android.app.notes.CreateNoteActivity"
        )
        val pkg = "com.samsung.android.app.notes"
        val driver = FakeUiDriver(
            screens = mutableListOf(
                UiScreenSnapshot(pkg, root = AccessibleNode("r1", pkg, children = listOf(AccessibleNode("save", pkg, text = "Save", isClickable = true)))),
                UiScreenSnapshot(pkg, root = AccessibleNode("r2", pkg, children = listOf(AccessibleNode("done", pkg, text = "Note saved"))))
            )
        )
        val engine = buildTestEngine(driver = driver)
        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "Status",
                body = "Battery: 90%",
                automationSteps = listOf(
                    UiAutomationStepSpec(
                        stepId = "save_note",
                        description = "Save note",
                        action = UiAutomationAction.Click(UiNodeSelector(exactText = "Save", requireClickable = true)),
                        expectedPackageBefore = pkg,
                        expectedPackageAfter = pkg,
                        expectedTextAfter = "Note saved",
                        milestoneOnSuccess = WorkflowStage.CONTENT_SAVED
                    )
                )
            )
        )

        assertTrue(result.success)
        assertTrue(result.verified)
        assertTrue(result.chooserBypassed)
        assertEquals(WorkflowStage.CONTENT_SAVED, result.stage)
        assertEquals(ExecutionStrategy.ACCESSIBILITY_AUTOMATION, result.selectedStrategy)
    }

    // ---------- 5. Multi-Step Interpolation, Planner & Synthesizer ----------

    @Test
    fun agentExecutionLoop_interpolatesPrevResultsAndSpecificMetrics() {
        val step1 = AgentPlanStep(
            stepId = "step_1_1",
            runId = "r1",
            orderIndex = 0,
            description = "Device info",
            objective = "Read battery and storage",
            toolId = "device_info",
            arguments = mapOf("section" to "all"),
            status = AgentStepStatus.COMPLETED,
            resultEvidence = mapOf(
                "device" to "Pixel Test",
                "android" to "Android 16",
                "battery" to "74% (Discharging)",
                "storage" to "51.2 GB free of 128.0 GB",
                "memory" to "4.1 GB free of 8.0 GB"
            )
        )

        val resolved = AgentExecutionLoop.resolveArgumentTemplates(
            rawArgs = mapOf(
                "action" to "create_note_direct",
                "target_app" to "Samsung Notes",
                "body" to "{{prev_results}}",
                "title" to "Battery {{battery}}"
            ),
            completedSteps = listOf(step1)
        )

        assertTrue(resolved["body"].orEmpty().contains("74% (Discharging)"))
        assertTrue(resolved["body"].orEmpty().contains("51.2 GB free of 128.0 GB"))
        assertEquals("Battery 74% (Discharging)", resolved["title"])
    }

    @Test
    fun classifyStepVerificationStatus_distinguishesContentComposedFromContentSaved() {
        val composed = ToolExecutionResult.Succeeded(
            summary = "Opened app directly.",
            output = mapOf(
                "workflow_stage_code" to WorkflowStage.CONTENT_COMPOSED.name,
                "verified" to "false",
                ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true"
            )
        )
        assertEquals(
            AgentVerificationStatus.WAITING_FOR_USER_INTERACTION,
            AgentExecutionLoop.classifyStepVerificationStatus(CrossAppWorkflowTool.TOOL_ID, composed)
        )

        val saved = ToolExecutionResult.Succeeded(
            summary = "Saved note.",
            output = mapOf(
                "workflow_stage_code" to WorkflowStage.CONTENT_SAVED.name,
                "verified" to "true",
                ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "false"
            )
        )
        assertEquals(
            AgentVerificationStatus.VERIFIED_SUCCESS,
            AgentExecutionLoop.classifyStepVerificationStatus(CrossAppWorkflowTool.TOOL_ID, saved)
        )
    }

    @Test
    fun commandPlanner_routesCompoundCrossAppNoteAndDirectShareAndAutomationStatus() {
        val fakePermRepo = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = emptyList()
        }
        val fakeActivityRepo = object : ActivityRepository {
            override fun observeActivityLogs(): Flow<List<com.example.domain.model.ActivityLog>> = flowOf(emptyList())
            override suspend fun log(entry: com.example.domain.model.ActivityLog) {}
            override suspend fun clearAll() {}
        }
        val fakeNotifRepo = object : NotificationHistoryRepository {
            override fun observeNotifications(): Flow<List<com.example.domain.model.NotificationRecord>> = flowOf(emptyList())
            override suspend fun recordNotification(record: com.example.domain.model.NotificationRecord) {}
            override suspend fun clearAll() {}
        }
        val shizukuMgr = ShizukuManager(TestShizukuBackend(false, false, false))
        val toolEngine = ToolExecutionEngine(
            handlers = listOf(
                DeviceDiagnosticsTool(
                    app,
                    AccessibilityUiAutomationBridge(app),
                    com.example.tools.CompliantNotificationBridge(app, fakeNotifRepo),
                    ShizukuEnhancedBridge(app, shizukuMgr)
                ),
                CrossAppWorkflowTool(buildTestEngine())
            ),
            permissionManager = DefaultToolPermissionManager(fakePermRepo),
            activityRepository = fakeActivityRepo
        )
        val planner = CommandPlanner(toolEngine, AppResolver(app))

        val compound = planner.extractDeterministicProposals(
            "Check my battery and storage, then create a note in Samsung Notes containing the results"
        )
        assertEquals(2, compound.size)
        assertEquals(DeviceDiagnosticsTool.TOOL_ID, compound[0].toolId)
        assertEquals(CrossAppWorkflowTool.TOOL_ID, compound[1].toolId)
        assertEquals("create_note_direct", compound[1].arguments["action"])
        assertEquals("Samsung Notes", compound[1].arguments["target_app"])
        assertEquals("{{prev_results}}", compound[1].arguments["body"])

        val share = planner.extractDeterministicProposals("Share Hello NOVA to Telegram")
        assertEquals(1, share.size)
        assertEquals(CrossAppWorkflowTool.TOOL_ID, share[0].toolId)
        assertEquals("share_to_app", share[0].arguments["action"])
        assertEquals("Telegram", share[0].arguments["target_app"])
        assertEquals("Hello NOVA", share[0].arguments["body"])

        val status = planner.extractDeterministicProposals("Show automation status")
        assertEquals(1, status.size)
        assertEquals("automation_status", status[0].arguments["action"])
    }

    @Test
    fun synthesizer_reportsCrossAppStageChooserBypassAndManualInterventionHonestly() {
        val run = AgentRun(
            id = "run_1",
            goal = "Create note in Samsung Notes",
            state = AgentTaskState.COMPLETED,
            createdAt = 1L,
            updatedAt = 2L
        )
        val step = AgentPlanStep(
            stepId = "s1",
            runId = "run_1",
            orderIndex = 0,
            description = "Create note",
            objective = "Create note",
            toolId = CrossAppWorkflowTool.TOOL_ID,
            arguments = mapOf("action" to "create_note_direct"),
            status = AgentStepStatus.COMPLETED,
            verificationStatus = AgentVerificationStatus.WAITING_FOR_USER_INTERACTION,
            resultSummary = "Opened Samsung Notes directly with the prepared note (Share Sheet bypassed).",
            resultEvidence = mapOf(
                "action" to "create_note_direct",
                "strategy_selected" to ExecutionStrategy.APP_INTEGRATION.label,
                "target_app" to "Samsung Notes",
                "target_package" to "com.samsung.android.app.notes",
                "target_component" to "com.samsung.android.app.notes/.CreateNoteActivity",
                "chooser_bypassed" to "true",
                "workflow_stage" to WorkflowStage.CONTENT_COMPOSED.label,
                "manual_intervention_required" to "true",
                "manual_intervention_reason" to ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED.label,
                ExecutionMethod.REMAINING_ACTION_KEY to "Tap Save inside Samsung Notes.",
                ExecutionMethod.EVIDENCE_KEY to "Direct CREATE_NOTE ComponentName"
            )
        )
        val report = AgentVerificationReport(
            status = AgentVerificationStatus.WAITING_FOR_USER_INTERACTION,
            summary = "Waiting for user action inside Samsung Notes.",
            criteriaResults = emptyMap(),
            completedStepIds = listOf("s1"),
            failedStepIds = emptyList(),
            remainingStepIds = emptyList(),
            unverifiedStepIds = listOf("s1")
        )

        val output = AgentResponseSynthesizer.synthesize(run, listOf(step), report, AgentTaskState.COMPLETED)
        assertTrue(output.contains("Share Sheet bypassed: Yes"))
        assertTrue(output.contains("Stage reached: Content Composed"))
        assertTrue(output.contains("Manual intervention required: Yes"))
        assertTrue(output.contains("AccessibilityService not declared or enabled"))
        assertTrue(output.contains("Remaining action: Tap Save inside Samsung Notes."))
        assertTrue(output.contains("Source: Direct CREATE_NOTE ComponentName"))
        assertNotNull(output)
    }

    private class TestShizukuBackend(
        private val installed: Boolean,
        private val binderAlive: Boolean,
        private val permissionGranted: Boolean
    ) : ShizukuBackend {
        override fun isPackageInstalled(): Boolean = installed
        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = false
        override fun getVersion(): Int? = if (binderAlive) 13 else null
        override fun getUid(): Int? = if (binderAlive) 2000 else null
        override fun getSeLinuxContext(): String? = if (binderAlive) "u:r:shell:s0" else null
        override fun isPermissionGranted(): Boolean = permissionGranted
        override fun shouldShowRequestPermissionRationale(): Boolean = false
        override fun requestPermission(requestCode: Int): Boolean = false
        override fun addBinderReceivedListenerSticky(onReceived: () -> Unit) {
            if (binderAlive) onReceived()
        }
        override fun removeBinderReceivedListener(onReceived: () -> Unit) {}
        override fun addBinderDeadListener(onDead: () -> Unit) {}
        override fun removeBinderDeadListener(onDead: () -> Unit) {}
        override fun addRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit) {}
        override fun removeRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit) {}
        override fun readGlobalSetting(key: String): String? = null
        override fun readSecureSetting(key: String): String? = null
        override fun readSystemSetting(key: String): String? = null
        override fun getLaunchIntentPackageAvailable(): Boolean = installed
    }
}
