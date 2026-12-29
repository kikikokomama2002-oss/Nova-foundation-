package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.AgentResponseSynthesizer
import com.example.agent.AgentResultVerifier
import com.example.agent.control.AgentExecutionController
import com.example.agent.control.AndroidAgentObservation
import com.example.agent.control.CapabilityAssessment
import com.example.agent.control.CapabilityNegotiator
import com.example.agent.control.NovaRuntimeCapabilityNegotiator
import com.example.agent.control.NovaToolEngineMotor
import com.example.agent.control.ObservationProvider
import com.example.agent.control.RuntimeCapabilitySnapshot
import com.example.agent.control.RuntimeCapabilityState
import com.example.ai.AiProviderFactory
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CrossAppCapability
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.ManualInterventionReason
import com.example.automation.NovaAccessibilityService
import com.example.automation.UiAutomationAction
import com.example.automation.UiAutomationDriver
import com.example.automation.UiAutomationStepSpec
import com.example.automation.UiNodeSelector
import com.example.automation.UiScreenSnapshot
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.Conversation
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.StructuredGoal
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolCompatibilityStatus
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.tool.ToolHandler
import com.example.presentation.permissions.PermissionsViewModel
import com.example.reasoning.StrategyEvaluator
import com.example.shizuku.CapabilityAvailability
import com.example.shizuku.DeviceCapabilityManager
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuManager
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.ToolExecutionEngine
import com.example.tools.UiAutomationTool
import com.example.tools.intelligence.ToolCompatibilityResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaPermissionLoopAndExecutionAuditTest {

    private lateinit var app: Application
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun makeReplanner(engine: ToolExecutionEngine): AgentReplanner {
        val factory = AiProviderFactory()
        val planner = AgentPlanner(factory, engine, CommandPlanner(engine))
        val validator = AgentPlanValidator(engine)
        return AgentReplanner(factory, engine, planner, validator)
    }

    @Test
    fun enabledButDisconnectedAccessibility_agreesAcrossAllLayersWithoutClaimingMissingPermission() = runTest {
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val a11yPerm = SystemPermissionState(
            type = PermissionType.ACCESSIBILITY,
            title = "UI Automation",
            description = "Accessibility",
            rationale = "Optional",
            status = PermissionStatus.NOT_CONFIGURED,
            targetPhase = "Optional",
            checkedLive = true,
            statusDetail = "Registered and enabled in Settings, awaiting live binder connection.",
            settingsActionAvailable = true,
            settingsActionLabel = "Reconnect / Settings"
        )
        val permRepo = FakePermissionRepo(listOf(a11yPerm))
        val permManager = DefaultToolPermissionManager(permRepo)

        // 1. DefaultToolPermissionManager flags it as awaiting service connection
        assertTrue(permManager.isAwaitingServiceConnection("accessibility"))
        assertFalse(permManager.isPermissionGranted("accessibility"))

        // 2. ToolCompatibilityResolver returns REQUIRES_SYSTEM_SUPPORT, not REQUIRES_PERMISSION
        val uiDef = UiAutomationTool(bridge).definition
        val compat = ToolCompatibilityResolver(app, permManager).check(uiDef)
        assertEquals(ToolCompatibilityStatus.REQUIRES_SYSTEM_SUPPORT, compat.status)
        assertTrue(compat.missingPermissions.isEmpty())

        // 3. DeviceCapabilityManager returns AWAITING_CONNECTION (not UNSUPPORTED / REQUIRES_PERMISSION)
        val shizukuManager = ShizukuManager(FakeShizukuBackend(), scope = backgroundScope)
        val capMgr = DeviceCapabilityManager(shizukuManager, permRepo, uiAutomationBridge = bridge)
        val a11ySpec = capMgr.evaluateAll().first { it.id == "system_accessibility_automation" }
        assertEquals(CapabilityAvailability.AWAITING_CONNECTION, a11ySpec.availability)

        // 4. NovaRuntimeCapabilityNegotiator returns NEEDS_SERVICE_CONNECTION with permissionGranted = true
        val negotiator = NovaRuntimeCapabilityNegotiator(
            uiAutomationBridge = bridge,
            shizukuManager = shizukuManager,
            permissionRepository = permRepo
        )
        val assessed = negotiator.assess().accessibility
        assertEquals(RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION, assessed.state)
        assertTrue(assessed.permissionGranted)
        assertTrue(assessed.serviceEnabled)
        assertFalse(assessed.serviceConnected)

        // 5. StrategyEvaluator notes awaiting service connection, NOT "Missing permissions: accessibility"
        val (evals, _) = StrategyEvaluator().generateAndEvaluate(
            goal = StructuredGoal(
                rawGoal = "Tap send via accessibility",
                primaryObjective = "Tap send via accessibility"
            ),
            tools = listOf(uiDef),
            permissions = listOf(a11yPerm),
            memories = emptyList(),
            hasAiProviderKey = false
        )
        val note = evals.first().tradeoffNote
        assertFalse("Expected no 'Missing permissions' note, got: $note", note.contains("Missing permissions"))
        assertTrue("Expected awaiting-service note, got: $note", note.contains("awaiting live service connection", ignoreCase = true))

        // 6. CrossAppExecutionEngine reports ACCESSIBILITY_DISCONNECTED (not ACCESSIBILITY_NOT_ENABLED)
        val crossApp = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(),
            uiAutomationBridge = bridge,
            intentLauncher = { _, _ -> Result.success(Unit) }
        )
        val blocked = crossApp.execute(
            CrossAppRequest(
                capability = CrossAppCapability.SHARE_TEXT,
                targetAppQuery = "Any",
                body = "Hello",
                accessibilityOnly = true,
                automationSteps = listOf(
                    UiAutomationStepSpec(
                        stepId = "s1",
                        description = "Tap",
                        action = UiAutomationAction.Click(UiNodeSelector(exactText = "OK"))
                    )
                )
            )
        )
        assertEquals(ManualInterventionReason.ACCESSIBILITY_DISCONNECTED, blocked.manualInterventionReason)
    }

    @Test
    fun toolExecutionEngine_returnsExecutionFailedNotMissingPermissionWhenA11yAwaitingConnection() = runTest {
        val permRepo = FakePermissionRepo(
            listOf(
                SystemPermissionState(
                    type = PermissionType.ACCESSIBILITY,
                    title = "Accessibility",
                    description = "d",
                    rationale = "r",
                    status = PermissionStatus.NOT_CONFIGURED,
                    targetPhase = "Optional",
                    checkedLive = true,
                    statusDetail = "Enabled in Settings, awaiting live binder connection."
                )
            )
        )
        val handler = FakeToolHandler(
            id = "custom_a11y_tool",
            requiredPerms = listOf("accessibility")
        )
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(permRepo),
            handlers = listOf(handler)
        )
        val res = engine.execute(
            ToolExecutionRequest(
                toolId = "custom_a11y_tool",
                parameters = emptyMap(),
                requestedByConversationId = null,
                context = ToolExecutionContext(source = "TEST")
            )
        )
        assertTrue("Expected Failed (not MissingPermission), got $res", res is ToolExecutionResult.Failed)
        val failed = res as ToolExecutionResult.Failed
        assertEquals(ToolErrorType.EXECUTION_FAILED, failed.errorType)
        assertEquals(0, handler.invocations)
    }

    @Test
    fun toolExecutionEngine_allowsReadOnlyStatusAndCapabilitiesProbesWithoutPermissions() = runTest {
        val permRepo = FakePermissionRepo(
            listOf(
                SystemPermissionState(
                    type = PermissionType.SHIZUKU,
                    title = "Shizuku",
                    description = "d",
                    rationale = "r",
                    status = PermissionStatus.NOT_CONFIGURED,
                    targetPhase = "Optional",
                    checkedLive = true,
                    statusDetail = "Not authorized"
                )
            )
        )
        val shizukuEnv = FakeToolHandler(
            id = "shizuku_environment",
            requiredPerms = listOf("shizuku"),
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "action", required = false, defaultValue = "status")
            )
        )
        val crossApp = FakeToolHandler(
            id = CrossAppWorkflowTool.TOOL_ID,
            requiredPerms = listOf("accessibility"),
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "action", required = false, defaultValue = "automation_status")
            )
        )
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(permRepo),
            handlers = listOf(shizukuEnv, crossApp)
        )
        val r1 = engine.execute(ToolExecutionRequest(toolId = "shizuku_environment", parameters = mapOf("action" to "capabilities"), requestedByConversationId = null, context = ToolExecutionContext(source = "TEST")))
        val r2 = engine.execute(ToolExecutionRequest(toolId = CrossAppWorkflowTool.TOOL_ID, parameters = mapOf("action" to "automation_status"), requestedByConversationId = null, context = ToolExecutionContext(source = "TEST")))
        assertTrue("Expected shizuku capabilities probe to succeed, got $r1", r1 is ToolExecutionResult.Succeeded)
        assertTrue("Expected automation_status probe to succeed, got $r2", r2 is ToolExecutionResult.Succeeded)
    }

    @Test
    fun agentExecutionLoop_transientDisconnectedBinderRecoversWithinBoundedPollsAndCompletes() = runTest {
        var polls = 0
        var connected = false
        val driver = FakeConnectedDriver()
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = {
                polls++
                if (polls >= 3) connected = true
                if (connected) driver else null
            },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val permRepo = FakePermissionRepo(emptyList())
        val negotiator = NovaRuntimeCapabilityNegotiator(
            uiAutomationBridge = bridge,
            shizukuManager = null,
            permissionRepository = permRepo,
            delayFn = {},
            binderPollAttempts = 4,
            binderPollDelayMs = 1L
        )
        val a11yHandler = FakeToolHandler(
            id = "ui_automation",
            requiredPerms = listOf("accessibility"),
            extraOutput = mapOf(ExecutionMethod.VERIFIED_KEY to "true")
        )
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(permRepo),
            handlers = listOf(a11yHandler)
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("none") },
            motor = NovaToolEngineMotor(engine),
            capabilityNegotiator = negotiator,
            settleFn = {},
            hasLiveObservationProvider = false
        )
        val repo = FakeAgentRepo()
        val run = seedRun(repo, listOf(step("s1", "ui_automation", "Inspect screen", mapOf("action" to "inspect"))))
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = makeReplanner(engine),
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = {},
            controlPlaneController = controller
        )

        val finished = loop.runLoop(
            runId = run.id,
            config = AiProviderConfig(),
            apiKey = null,
            workingContextProvider = { "" },
            isPauseRequested = { false },
            isCancelRequested = { false }
        )!!
        assertEquals(
            "summary=${finished.finalReportSummary} ver=${finished.verificationStatus} steps=${repo.getSteps(run.id)} events=${repo.getEvents(run.id).map { it.eventType to it.message }}",
            AgentTaskState.COMPLETED,
            finished.state
        )
        assertEquals(1, a11yHandler.invocations)
        assertTrue(repo.getEvents(run.id).any { it.eventType == "SERVICE_RECOVERY_SUCCEEDED" })
        assertTrue(repo.getEvents(run.id).none { it.eventType.contains("WAITING_FOR_PERMISSION") })
    }

    @Test
    fun agentExecutionLoop_persistentDisconnectedBinderStopsTerminallyWithoutPermissionLoop() = runTest {
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val permRepo = FakePermissionRepo(emptyList())
        val negotiator = NovaRuntimeCapabilityNegotiator(
            uiAutomationBridge = bridge,
            shizukuManager = null,
            permissionRepository = permRepo,
            delayFn = {},
            binderPollAttempts = 3,
            binderPollDelayMs = 1L
        )
        val a11yHandler = FakeToolHandler(id = "ui_automation", requiredPerms = listOf("accessibility"))
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(permRepo),
            handlers = listOf(a11yHandler)
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("none") },
            motor = NovaToolEngineMotor(engine),
            capabilityNegotiator = negotiator,
            settleFn = {},
            hasLiveObservationProvider = false
        )
        val repo = FakeAgentRepo()
        val run = seedRun(repo, listOf(step("s1", "ui_automation", "Inspect screen", mapOf("action" to "inspect"))))
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = makeReplanner(engine),
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = {},
            controlPlaneController = controller
        )

        val finished = loop.runLoop(
            runId = run.id,
            config = AiProviderConfig(),
            apiKey = null,
            workingContextProvider = { "" },
            isPauseRequested = { false },
            isCancelRequested = { false }
        )!!
        assertEquals(AgentTaskState.FAILED, finished.state)
        assertNotEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, finished.verificationStatus)
        assertEquals(0, a11yHandler.invocations)
        val stepAfter = repo.getSteps(run.id).first()
        assertEquals("SERVICE_CONNECTION_DISCONNECTED", stepAfter.resultEvidence["cp_blocker_type"])
        assertTrue(finished.finalReportSummary.orEmpty().contains("Service disconnected"))
        assertFalse(finished.finalReportSummary.orEmpty().contains("Permission required"))
    }

    @Test
    fun orchestratorResumeRun_blocksResetWhilePermissionMissingThenResumesOnlyBlockedStepAfterGrant() = runTest {
        var safGranted = false
        val step1Handler = FakeToolHandler("device_info")
        val step2Handler = FakeToolHandler("file_management", requiredPerms = listOf("file_access"))
        val permRepo = FakeDynamicSafPermissionRepo { safGranted }
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(permRepo),
            handlers = listOf(step1Handler, step2Handler)
        )
        val dynamicNegotiator = object : CapabilityNegotiator {
            override fun assess(): RuntimeCapabilitySnapshot = snapshotWithSaf(safGranted)
        }
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("none") },
            motor = NovaToolEngineMotor(engine),
            capabilityNegotiator = dynamicNegotiator,
            settleFn = {},
            hasLiveObservationProvider = false
        )
        val repo = FakeAgentRepo()
        val run = seedRun(
            repo,
            listOf(
                step("s1", "device_info", "Check battery", orderIndex = 0),
                step("s2", "file_management", "List files", mapOf("action" to "list"), orderIndex = 1, dependsOn = listOf("s1"))
            )
        )
        val factory = AiProviderFactory()
        val planner = AgentPlanner(factory, engine, CommandPlanner(engine))
        val validator = AgentPlanValidator(engine)
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = AgentReplanner(factory, engine, planner, validator),
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = {},
            controlPlaneController = controller
        )
        val orchestrator = AgentOrchestrator(
            agentRepository = repo,
            planner = planner,
            validator = validator,
            executionLoop = loop,
            memoryRepository = FakeMemoryRepo(),
            conversationRepository = FakeConversationRepo(),
            activityRepository = FakeActivityRepo(),
            permissionRepository = permRepo,
            toolExecutionEngineRef = engine,
            controlPlaneController = controller
        )

        // First run: step 1 completes, step 2 pauses ONCE awaiting SAF permission
        val paused = loop.runLoop(run.id, AiProviderConfig(), null, { "" }, { false }, { false })!!
        assertEquals(AgentTaskState.PAUSED, paused.state)
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, paused.verificationStatus)
        assertEquals(1, step1Handler.invocations)
        assertEquals(0, step2Handler.invocations)

        // Resuming while SAF is STILL missing must NOT reset step 2 or re-run step 1
        val stillPaused = orchestrator.resumeRun(run.id, AiProviderConfig(), null)!!
        assertEquals(AgentTaskState.PAUSED, stillPaused.state)
        assertEquals(AgentStepStatus.FAILED, repo.getSteps(run.id).first { it.stepId == "s2" }.status)
        assertEquals(1, step1Handler.invocations)
        assertEquals(0, step2Handler.invocations)
        assertTrue(stillPaused.stopReason.orEmpty().contains("still unresolved", ignoreCase = true))

        // Grant SAF, resume: step 2 executes and completes, step 1 is NOT replayed!
        safGranted = true
        val done = orchestrator.resumeRun(run.id, AiProviderConfig(), null)!!
        assertEquals(AgentTaskState.COMPLETED, done.state)
        assertEquals(1, step1Handler.invocations)
        assertEquals(1, step2Handler.invocations)
    }

    @Test
    fun agentExecutionLoop_repeatedPermissionBlockerStopsTerminallyInsteadOfPausingAgain() = runTest {
        val safHandler = FakeToolHandler("file_management", requiredPerms = listOf("file_access"))
        val engine = ToolExecutionEngine(
            activityRepository = FakeActivityRepo(),
            permissionManager = DefaultToolPermissionManager(FakeDynamicSafPermissionRepo { false }),
            handlers = listOf(safHandler)
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("none") },
            motor = NovaToolEngineMotor(engine),
            capabilityNegotiator = object : CapabilityNegotiator {
                override fun assess(): RuntimeCapabilitySnapshot = snapshotWithSaf(false)
            },
            settleFn = {},
            hasLiveObservationProvider = false
        )
        val repo = FakeAgentRepo()
        val run = seedRun(repo, listOf(step("s1", "file_management", "List files", mapOf("action" to "list"))))
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = makeReplanner(engine),
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = {},
            controlPlaneController = controller
        )

        // First attempt pauses once
        val first = loop.runLoop(run.id, AiProviderConfig(), null, { "" }, { false }, { false })!!
        assertEquals(AgentTaskState.PAUSED, first.state)
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, first.verificationStatus)

        // Force step back to PENDING without clearing ledger blocker -> simulates repeated request
        repo.upsertStep(repo.getSteps(run.id).first().copy(status = AgentStepStatus.PENDING))
        val second = loop.runLoop(run.id, AiProviderConfig(), null, { "" }, { false }, { false })!!
        assertEquals(AgentTaskState.FAILED, second.state)
        assertEquals("REPEATED_PERMISSION_BLOCKER", repo.getSteps(run.id).first().resultEvidence["cp_blocker_type"])
        assertTrue(second.finalReportSummary.orEmpty().contains("not re-requested", ignoreCase = true))
    }

    @Test
    fun shizukuManager_deduplicatesRequestsWithinCooldownAndStopsAfterDenial() {
        var now = 1_000L
        val backend = FakeShizukuBackend(
            installed = true,
            binderAlive = true,
            version = 13,
            granted = false
        )
        val manager = ShizukuManager(backend = backend, clockFn = { now })
        manager.initialize()

        // First call dispatches prompt
        val (ok1, _) = manager.requestPermission()
        assertTrue(ok1)
        assertEquals(1, backend.permissionRequests)

        // Second call within cooldown is deduplicated
        now += 1_000L
        val (ok2, msg2) = manager.requestPermission()
        assertFalse(ok2)
        assertTrue(msg2.contains("already pending", ignoreCase = true))
        assertEquals(1, backend.permissionRequests)

        // Simulate user denying permission -> automatic retry blocked even after cooldown
        backend.emitPermissionResult(ShizukuManager.SHIZUKU_PERMISSION_REQUEST_CODE, false)
        now += 60_000L
        val (ok3, msg3) = manager.requestPermission()
        assertFalse(ok3)
        assertTrue(msg3.contains("previously denied", ignoreCase = true))
        assertEquals(1, backend.permissionRequests)

        // Explicit user-initiated retry IS allowed
        val (ok4, _) = manager.requestPermission(userInitiatedRetry = true)
        assertTrue(ok4)
        assertEquals(2, backend.permissionRequests)

        // Once authorized, never calls backend.requestPermission() again
        backend.granted = true
        val (ok5, msg5) = manager.requestPermission()
        assertTrue(ok5)
        assertTrue(msg5.contains("already authorized", ignoreCase = true))
        assertEquals(2, backend.permissionRequests)
    }

    @Test
    fun responseSynthesizer_neverHidesUnverifiedOutcomeBehindCompletedShortcut() {
        val run = AgentRun(
            id = "r1",
            goal = "Send message",
            state = AgentTaskState.PARTIALLY_COMPLETED,
            stopReason = null
        )
        val step = AgentPlanStep(
            stepId = "s1",
            runId = "r1",
            orderIndex = 0,
            description = "Compose message",
            objective = "Compose message",
            toolId = "device_actions",
            status = AgentStepStatus.COMPLETED,
            verificationStatus = AgentVerificationStatus.COMPLETED_UNVERIFIED,
            resultSummary = "Opened composer."
        )
        val report = AgentResultVerifier.verify(run, listOf(step))
        val text = AgentResponseSynthesizer.synthesize(run, listOf(step), report, AgentTaskState.PARTIALLY_COMPLETED)
        assertTrue("Expected unverified framing, got: $text", text.contains("Handoff / awaiting confirmation"))
    }

    @Test
    fun permissionsViewModel_updatesLiveWhenAccessibilityStateFlowChanges() = runTest {
        var checkCount = 0
        val flow = MutableStateFlow(NovaAccessibilityService.AccessibilityConnectionState.ENABLED_AWAITING_BINDER)
        val repo = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> {
                checkCount++
                val connected = flow.value == NovaAccessibilityService.AccessibilityConnectionState.CONNECTED
                return listOf(
                    SystemPermissionState(
                        type = PermissionType.ACCESSIBILITY,
                        title = "UI Automation",
                        description = "d",
                        rationale = "r",
                        status = if (connected) PermissionStatus.GRANTED else PermissionStatus.NOT_CONFIGURED,
                        targetPhase = "Optional",
                        checkedLive = true,
                        statusDetail = if (connected) "Connected" else "Awaiting binder"
                    )
                )
            }
        }
        val vm = PermissionsViewModel(permissionRepository = repo, accessibilityStateFlow = flow)
        assertEquals(PermissionStatus.NOT_CONFIGURED, vm.uiState.value.permissions.first().status)

        flow.value = NovaAccessibilityService.AccessibilityConnectionState.CONNECTED
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(PermissionStatus.GRANTED, vm.uiState.value.permissions.first().status)
        assertTrue(checkCount >= 2)
    }

    private fun snapshotWithSaf(hasSaf: Boolean): RuntimeCapabilitySnapshot {
        val ok = CapabilityAssessment("ok", RuntimeCapabilityState.AVAILABLE, true, true, true, true, "OK")
        val saf = CapabilityAssessment(
            capabilityId = "saf_storage",
            state = if (hasSaf) RuntimeCapabilityState.AVAILABLE else RuntimeCapabilityState.NEEDS_USER_PERMISSION,
            permissionGranted = hasSaf,
            serviceEnabled = hasSaf,
            serviceConnected = hasSaf,
            backendExecutable = hasSaf,
            summary = if (hasSaf) "SAF granted" else "SAF folder missing",
            missingRequirement = if (hasSaf) null else "SAF grant",
            setupAction = if (hasSaf) null else "Grant a folder in Permissions."
        )
        return RuntimeCapabilitySnapshot(ok, ok, saf, ok, 33)
    }

    private suspend fun seedRun(repo: FakeAgentRepo, steps: List<AgentPlanStep>): AgentRun {
        val run = AgentRun(
            id = "run_test",
            goal = "Test goal",
            state = AgentTaskState.PLAN_READY,
            budgetLimits = AgentBudgetLimits(maxIterations = 10, maxReplans = 0, maxRetriesPerStep = 0),
            completionCriteria = steps.map { it.description }
        )
        repo.upsertRun(run)
        steps.forEach { repo.upsertStep(it.copy(runId = run.id)) }
        return run
    }

    private fun step(
        id: String,
        toolId: String,
        desc: String,
        args: Map<String, String> = emptyMap(),
        orderIndex: Int = 0,
        dependsOn: List<String> = emptyList()
    ) = AgentPlanStep(
        stepId = id,
        runId = "run_test",
        orderIndex = orderIndex,
        description = desc,
        objective = desc,
        toolId = toolId,
        arguments = args,
        dependsOn = dependsOn,
        riskLevel = ToolRiskLevel.LOW,
        approvalStatus = AgentApprovalStatus.APPROVED,
        maxRetries = 0
    )

    private class FakeConnectedDriver : UiAutomationDriver {
        override val isConnected: Boolean = true
        override val driverLabel: String = "FakeDriver"
        override val lastActionError: String? = null
        override suspend fun captureScreen(): UiScreenSnapshot? = null
        override suspend fun performClick(nodeId: String): Boolean = false
        override suspend fun performSetText(nodeId: String, text: String): Boolean = false
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = false
        override suspend fun performBack(): Boolean = false
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = false
    }

    private class FakeToolHandler(
        id: String,
        requiredPerms: List<String> = emptyList(),
        parameters: List<ToolParameter> = emptyList(),
        private val extraOutput: Map<String, String> = emptyMap()
    ) : ToolHandler {
        var invocations = 0
        override val definition = ToolDefinition(
            id = id,
            name = id,
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Fake $id",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = requiredPerms,
            requiresUserConfirmation = false,
            riskLevel = ToolRiskLevel.LOW,
            parameters = parameters
        )

        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult {
            invocations++
            return ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Executed ${definition.id}",
                data = mapOf("result" to "ok", "tool" to definition.id) + extraOutput
            )
        }
    }

    private class FakePermissionRepo(private val list: List<SystemPermissionState>) : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = list
    }

    private class FakeDynamicSafPermissionRepo(private val grantedProvider: () -> Boolean) : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "SAF",
                description = "d",
                rationale = "r",
                status = if (grantedProvider()) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (grantedProvider()) "Granted" else "Missing SAF"
            )
        )
    }

    private class FakeShizukuBackend(
        var installed: Boolean = false,
        var binderAlive: Boolean = false,
        var version: Int = 13,
        var granted: Boolean = false
    ) : ShizukuBackend {
        var permissionRequests = 0
        private var permListener: ((Int, Boolean) -> Unit)? = null
        fun emitPermissionResult(code: Int, isGranted: Boolean) {
            granted = isGranted
            permListener?.invoke(code, isGranted)
        }
        override fun isPackageInstalled(): Boolean = installed
        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = version < 11
        override fun getVersion(): Int? = if (binderAlive) version else null
        override fun getUid(): Int? = if (binderAlive) 2000 else null
        override fun getSeLinuxContext(): String? = null
        override fun isPermissionGranted(): Boolean = granted
        override fun shouldShowRequestPermissionRationale(): Boolean = false
        override fun requestPermission(requestCode: Int): Boolean {
            permissionRequests++
            return true
        }
        override fun addBinderReceivedListenerSticky(onReceived: () -> Unit) = Unit
        override fun removeBinderReceivedListener(onReceived: () -> Unit) = Unit
        override fun addBinderDeadListener(onDead: () -> Unit) = Unit
        override fun removeBinderDeadListener(onDead: () -> Unit) = Unit
        override fun addRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) { permListener = listenerWrap(onResult) }
        override fun removeRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) { permListener = null }
        private fun listenerWrap(cb: (Int, Boolean) -> Unit): (Int, Boolean) -> Unit = cb
        override fun readGlobalSetting(key: String): String? = null
        override fun readSecureSetting(key: String): String? = null
        override fun readSystemSetting(key: String): String? = null
        override fun writeSystemSetting(key: String, value: String): Boolean = false
        override fun getLaunchIntentPackageAvailable(): Boolean = installed
    }

    private class FakeActivityRepo : ActivityRepository {
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(emptyList())
        override suspend fun log(entry: ActivityLog) = Unit
        override suspend fun clearAll() = Unit
    }

    private class FakeMemoryRepo : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = flowOf(emptyList())
        override suspend fun upsertMemory(record: MemoryRecord) = Unit
        override suspend fun deleteMemory(id: String) = Unit
        override suspend fun deleteAllMemories() = Unit
    }

    private class FakeConversationRepo : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = flowOf(emptyList())
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation =
            throw UnsupportedOperationException()
        override suspend fun updateConversationTitle(conversationId: String, title: String) = Unit
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) = Unit
        override suspend fun deleteConversation(conversationId: String) = Unit
        override suspend fun upsertMessage(message: ChatMessage) = Unit
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) = Unit
        override suspend fun deleteAllConversations() = Unit
    }

    private class FakeAgentRepo : AgentRepository {
        private val runs = linkedMapOf<String, AgentRun>()
        private val steps = linkedMapOf<String, MutableList<AgentPlanStep>>()
        private val events = linkedMapOf<String, MutableList<AgentEventRecord>>()
        private val runsFlow = MutableStateFlow<List<AgentRun>>(emptyList())
        private val stepsFlow = MutableStateFlow<Map<String, List<AgentPlanStep>>>(emptyMap())
        private val eventsFlow = MutableStateFlow<Map<String, List<AgentEventRecord>>>(emptyMap())

        override fun observeRuns(): Flow<List<AgentRun>> = runsFlow
        override fun observeRun(runId: String): Flow<AgentRun?> = runsFlow.map { list -> list.find { it.id == runId } }
        override suspend fun getRun(runId: String): AgentRun? = runs[runId]
        override suspend fun upsertRun(run: AgentRun) {
            runs[run.id] = run
            runsFlow.value = runs.values.toList()
        }
        override suspend fun deleteRun(runId: String) {
            runs.remove(runId)
            runsFlow.value = runs.values.toList()
        }
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> =
            stepsFlow.map { it[runId].orEmpty() }
        override suspend fun getSteps(runId: String): List<AgentPlanStep> =
            steps[runId]?.sortedBy { it.orderIndex }.orEmpty()
        override suspend fun upsertStep(step: AgentPlanStep) {
            val list = steps.getOrPut(step.runId) { mutableListOf() }
            list.removeAll { it.stepId == step.stepId }
            list.add(step)
            stepsFlow.value = steps.mapValues { (_, v) -> v.sortedBy { it.orderIndex } }
        }
        override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
            steps.forEach { upsertStep(it) }
        }
        override suspend fun replaceSteps(runId: String, newSteps: List<AgentPlanStep>) {
            steps[runId] = newSteps.toMutableList()
            stepsFlow.value = steps.mapValues { (_, v) -> v.sortedBy { it.orderIndex } }
        }
        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> =
            eventsFlow.map { it[runId].orEmpty() }
        override suspend fun getEvents(runId: String): List<AgentEventRecord> = events[runId].orEmpty()
        override suspend fun appendEvent(event: AgentEventRecord) {
            events.getOrPut(event.runId) { mutableListOf() }.add(event)
            eventsFlow.value = events.mapValues { (_, v) -> v.toList() }
        }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun clearAll() {
            runs.clear()
            steps.clear()
            events.clear()
            runsFlow.value = emptyList()
            stepsFlow.value = emptyMap()
            eventsFlow.value = emptyMap()
        }
    }
}
