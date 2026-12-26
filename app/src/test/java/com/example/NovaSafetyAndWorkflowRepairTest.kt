package com.example

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.AgentStateManager
import com.example.agent.PlanValidationResult
import com.example.ai.AiProviderFactory
import com.example.ai.ToolCallProtocolAdapter
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.AppIntegrationAdapter
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CrossAppCapability
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppExecutionResult
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.ExecutionStrategy
import com.example.automation.ManualInterventionReason
import com.example.automation.MessagingIntegrationAdapter
import com.example.automation.NodeBounds
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.automation.WhatsAppSendState
import com.example.automation.WhatsAppSendWorkflow
import com.example.automation.WorkflowStage
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.ChatMessage
import com.example.domain.model.Conversation
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.MemoryRecord
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolOutcomeCategory
import com.example.domain.model.ToolResult
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.ToolHealthRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.shizuku.CapabilityAvailability
import com.example.shizuku.DeviceCapabilityManager
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuManager
import com.example.tools.CommandPlanner
import com.example.tools.ContactResolver
import com.example.tools.DefaultToolDispatcher
import com.example.tools.DeviceActionsTool
import com.example.tools.ToolExecutionEngine
import com.example.tools.UiAutomationTool
import com.example.tools.intelligence.ToolCapabilityHealthMonitor
import com.example.tools.intelligence.ToolCapabilityIndex
import com.example.tools.intelligence.ToolResultInterpreter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaSafetyAndWorkflowRepairTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    // ---------- Section A: Safety & Approval ----------

    @Test
    fun uiAutomation_requiresApprovalForConsequentialActionsAndTapCoordinates_butNotSafeActions() = runTest {
        val driver = FakeDriver()
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val engine = makeEngine(listOf(UiAutomationTool(bridge)))

        // Safe read-only & navigation actions
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "status")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "inspect")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "scroll_forward")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "back")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "home")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "recents")))
        assertFalse(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "click", "exact_text" to "Battery")))

        // Consequential actions & blind coordinate tap MUST require approval
        assertTrue(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "tap_coordinates", "x" to "100", "y" to "200")))
        assertTrue(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "click", "exact_text" to "Send")))
        assertTrue(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "click", "contains_text" to "Delete account")))
        assertTrue(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "click", "content_description" to "Buy now")))
        assertTrue(engine.requiresApproval(UiAutomationTool.TOOL_ID, mapOf("action" to "set_text", "text" to "Confirm transfer")))

        // Blanket bypass MUST be gone: unconfirmed consequential click returns NeedsConfirmation and does NOT click
        val res = engine.execute(
            ToolExecutionRequest(
                toolId = UiAutomationTool.TOOL_ID,
                parameters = mapOf("action" to "click", "exact_text" to "Delete"),
                requestedByConversationId = null,
                userConfirmed = false
            )
        )
        assertTrue("Expected NeedsConfirmation, got $res", res is ToolExecutionResult.NeedsConfirmation)
        assertEquals(0, driver.clickedNodeIds.size)
    }

    @Test
    fun approvalFingerprint_rejectsMutatedArguments() = runTest {
        val driver = FakeDriver()
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val engine = makeEngine(listOf(UiAutomationTool(bridge)))

        val originalArgs = mapOf("action" to "click", "exact_text" to "Confirm")
        val mutatedArgs = mapOf("action" to "click", "exact_text" to "Delete")
        val originalFp = ToolExecutionEngine.approvalFingerprint(UiAutomationTool.TOOL_ID, originalArgs)
        val mutatedFp = ToolExecutionEngine.approvalFingerprint(UiAutomationTool.TOOL_ID, mutatedArgs)
        assertNotEquals(originalFp, mutatedFp)

        val res = engine.execute(
            ToolExecutionRequest(
                toolId = UiAutomationTool.TOOL_ID,
                parameters = mutatedArgs,
                requestedByConversationId = null,
                userConfirmed = true,
                context = ToolExecutionContext(
                    userConfirmed = true,
                    approvedActionFingerprint = originalFp
                )
            )
        )
        assertTrue("Mutated args must be rejected with NeedsConfirmation, got $res", res is ToolExecutionResult.NeedsConfirmation)
        assertEquals(0, driver.clickedNodeIds.size)
    }

    @Test
    fun crossAppSendMessage_requiresApprovalAndIgnoresModelApprovalFlag() = runTest {
        val driver = FakeDriver()
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val crossAppEngine = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(emptyList()),
            uiAutomationBridge = bridge
        )
        val engine = makeEngine(listOf(CrossAppWorkflowTool(crossAppEngine)))

        assertTrue(
            engine.requiresApproval(
                CrossAppWorkflowTool.TOOL_ID,
                mapOf("action" to "send_message", "target_app" to "WhatsApp", "contact" to "Alice", "body" to "Hi")
            )
        )
        assertTrue(
            engine.requiresApproval(
                CrossAppWorkflowTool.TOOL_ID,
                mapOf("action" to "execute_strategy", "capability" to "SEND_MESSAGE", "target_app" to "WhatsApp")
            )
        )
        val res = engine.execute(
            ToolExecutionRequest(
                toolId = CrossAppWorkflowTool.TOOL_ID,
                parameters = mapOf("action" to "send_message", "target_app" to "WhatsApp", "contact" to "Alice", "body" to "Hi"),
                requestedByConversationId = null,
                userConfirmed = false
            )
        )
        assertTrue(res is ToolExecutionResult.NeedsConfirmation)
    }

    @Test
    fun planValidator_rejectsAiSpoofedApprovedStatusWithoutFingerprint() {
        val driver = FakeDriver()
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val engine = makeEngine(listOf(UiAutomationTool(bridge)))
        val validator = AgentPlanValidator(engine)

        val spoofedPlan = AgentPlan(
            version = 1,
            goal = "Delete item",
            rationale = "test",
            completionCriteria = listOf("Deleted"),
            steps = listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = "run1",
                    orderIndex = 0,
                    description = "Tap Delete",
                    objective = "Delete",
                    toolId = UiAutomationTool.TOOL_ID,
                    arguments = mapOf("action" to "click", "exact_text" to "Delete"),
                    approvalStatus = AgentApprovalStatus.APPROVED,
                    status = AgentStepStatus.PENDING
                )
            )
        )
        val validated = validator.validate(spoofedPlan)
        assertTrue(validated is PlanValidationResult.Valid)
        val step = (validated as PlanValidationResult.Valid).normalizedPlan.steps.single()
        assertEquals(AgentApprovalStatus.PENDING, step.approvalStatus)
        assertEquals(AgentStepStatus.WAITING_FOR_APPROVAL, step.status)

        // Matching canonical fingerprint IS honored
        val fp = engine.canonicalApprovalFingerprint(
            UiAutomationTool.TOOL_ID,
            mapOf("action" to "click", "exact_text" to "Delete")
        )
        val signedPlan = spoofedPlan.copy(
            steps = listOf(
                spoofedPlan.steps.single().copy(
                    resultEvidence = mapOf(AgentExecutionLoop.APPROVED_FINGERPRINT_KEY to fp)
                )
            )
        )
        val signedValidated = validator.validate(signedPlan) as PlanValidationResult.Valid
        assertEquals(AgentApprovalStatus.APPROVED, signedValidated.normalizedPlan.steps.single().approvalStatus)
    }

    @Test
    fun orchestratorApproveStep_persistsExactFingerprintAndExecutesStep() = runTest {
        val repo = FakeAgentRepository()
        val driver = FakeDriver(
            snapshots = mutableListOf(
                UiScreenSnapshot(
                    packageName = "com.android.settings",
                    root = AccessibleNode(
                        nodeId = "root",
                        packageName = "com.android.settings",
                        children = listOf(
                            AccessibleNode(
                                nodeId = "btn_send",
                                packageName = "com.android.settings",
                                text = "Send",
                                isClickable = true,
                                bounds = NodeBounds(0, 100, 300, 200)
                            )
                        )
                    )
                ),
                UiScreenSnapshot(packageName = "com.android.settings", root = AccessibleNode("r2", "com.android.settings"))
            )
        )
        val bridge = AccessibilityUiAutomationBridge(app, { driver }, { true }, { true })
        val engine = makeEngine(listOf(UiAutomationTool(bridge)))
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = repo,
            providerFactory = AiProviderFactory(),
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = FakeMemoryRepository(),
            conversationRepository = FakeConversationRepository(),
            activityRepository = FakeActivityRepository()
        )

        val run = AgentRun(
            id = "run_approve",
            goal = "Tap Send button",
            state = AgentTaskState.WAITING_FOR_APPROVAL,
            createdAt = 0L,
            updatedAt = 0L
        )
        repo.upsertRun(run)
        repo.upsertStep(
            AgentPlanStep(
                stepId = "s_send",
                runId = run.id,
                orderIndex = 0,
                description = "Tap Send",
                objective = "Send",
                toolId = UiAutomationTool.TOOL_ID,
                arguments = mapOf("action" to "click", "exact_text" to "Send"),
                approvalStatus = AgentApprovalStatus.PENDING,
                status = AgentStepStatus.WAITING_FOR_APPROVAL
            )
        )

        val afterApprove = orchestrator.approveStep(run.id, "s_send", AiProviderConfig(), null)
        assertNotNull(afterApprove)
        assertEquals(listOf("btn_send"), driver.clickedNodeIds)
    }

    // ---------- Section B: Permission Diagnosis & Capability Readiness ----------

    @Test
    fun accessibilityBridge_andCapabilityManager_distinguishEnabledDisconnectedFromPermissionDenied() = runTest {
        val shizuku = ShizukuManager(FakeShizukuBackend())
        val permRepo = FakePermissionRepository()

        // 1. Undeclared
        val undeclared = AccessibilityUiAutomationBridge(app, { null }, { false }, { false })
        val undeclaredRes = undeclared.executeUiAction(mapOf("action" to "click", "exact_text" to "OK"))
        assertEquals(ToolErrorType.UNSUPPORTED_OPERATION, undeclaredRes.errorType)
        val undeclaredCap = DeviceCapabilityManager(shizuku, permRepo, undeclared)
            .evaluateAll().first { it.id == "system_accessibility_automation" }
        assertEquals(CapabilityAvailability.RESTRICTED_BY_POLICY, undeclaredCap.availability)

        // 2. Declared, disabled in Settings -> PERMISSION_DENIED / REQUIRES_PERMISSION
        val disabled = AccessibilityUiAutomationBridge(app, { null }, { true }, { false })
        val disabledRes = disabled.executeUiAction(mapOf("action" to "click", "exact_text" to "OK"))
        assertEquals(ToolErrorType.PERMISSION_DENIED, disabledRes.errorType)
        val disabledCap = DeviceCapabilityManager(shizuku, permRepo, disabled)
            .evaluateAll().first { it.id == "system_accessibility_automation" }
        assertEquals(CapabilityAvailability.REQUIRES_PERMISSION, disabledCap.availability)

        // 3. Declared, enabled in Settings, NOT connected -> EXECUTION_FAILED (NOT PERMISSION_DENIED!)
        val enabledDisconnected = AccessibilityUiAutomationBridge(app, { null }, { true }, { true })
        val disconnRes = enabledDisconnected.executeUiAction(mapOf("action" to "click", "exact_text" to "OK"))
        assertEquals(ToolErrorType.EXECUTION_FAILED, disconnRes.errorType)
        val disconnCap = DeviceCapabilityManager(shizuku, permRepo, enabledDisconnected)
            .evaluateAll().first { it.id == "system_accessibility_automation" }
        assertNotEquals(CapabilityAvailability.REQUIRES_PERMISSION, disconnCap.availability)
        assertNotEquals(CapabilityAvailability.RESTRICTED_BY_POLICY, disconnCap.availability)
        assertTrue(disconnCap.availabilityReason.contains("binder", ignoreCase = true))

        // 4. Declared, enabled, connected -> AVAILABLE
        val connected = AccessibilityUiAutomationBridge(app, { FakeDriver(isConnected = true) }, { true }, { true })
        val connectedCap = DeviceCapabilityManager(shizuku, permRepo, connected)
            .evaluateAll().first { it.id == "system_accessibility_automation" }
        assertEquals(CapabilityAvailability.AVAILABLE, connectedCap.availability)
    }

    // ---------- Section C: CrossApp Workflow & Messaging ----------

    @Test
    fun crossAppWorkflowTool_rejectsInvalidCapability_andMissingAccessibilitySteps_andExecutesAutomationSteps() = runTest {
        val driver = FakeDriver(
            snapshots = mutableListOf(
                UiScreenSnapshot(
                    packageName = "com.android.settings",
                    root = AccessibleNode(
                        nodeId = "root",
                        packageName = "com.android.settings",
                        children = listOf(
                            AccessibleNode(
                                nodeId = "btn_battery",
                                packageName = "com.android.settings",
                                text = "Battery",
                                isClickable = true,
                                bounds = NodeBounds(0, 100, 300, 200)
                            )
                        )
                    )
                ),
                UiScreenSnapshot(
                    packageName = "com.android.settings",
                    root = AccessibleNode(
                        nodeId = "root",
                        packageName = "com.android.settings",
                        children = listOf(
                            AccessibleNode(
                                nodeId = "hdr",
                                packageName = "com.android.settings",
                                text = "Battery usage",
                                bounds = NodeBounds(0, 100, 300, 200)
                            )
                        )
                    )
                )
            )
        )
        val bridge = AccessibilityUiAutomationBridge(app, { driver }, { true }, { true })
        val crossAppEngine = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(emptyList()),
            uiAutomationBridge = bridge
        )
        val tool = CrossAppWorkflowTool(crossAppEngine)
        val ctx = ToolExecutionContext()

        // Invalid/missing capability must NOT silently fall back to OPEN_DESTINATION
        val missingCap = tool.execute(mapOf("action" to "execute_strategy"), ctx)
        assertFalse(missingCap.success)
        assertEquals(ToolErrorType.INVALID_ARGUMENTS, missingCap.errorType)

        val badCap = tool.execute(mapOf("action" to "execute_strategy", "capability" to "TELEPORT_APP"), ctx)
        assertFalse(badCap.success)
        assertEquals(ToolErrorType.INVALID_ARGUMENTS, badCap.errorType)

        // Malformed JSON rejected explicitly
        val badJson = tool.execute(
            mapOf("action" to "execute_strategy", "capability" to "OPEN_DESTINATION", "automation_steps_json" to "{not-json"),
            ctx
        )
        assertFalse(badJson.success)
        assertEquals(ToolErrorType.INVALID_ARGUMENTS, badJson.errorType)

        // accessibility_only=true with no steps returns INVALID_ARGUMENTS (does NOT blame Accessibility)
        val noSteps = tool.execute(
            mapOf("action" to "execute_strategy", "capability" to "OPEN_DESTINATION", "accessibility_only" to "true"),
            ctx
        )
        assertFalse(noSteps.success)
        assertEquals(ToolErrorType.INVALID_ARGUMENTS, noSteps.errorType)

        // Valid automation_steps_json reaches UiAutomationStateMachine and executes real driver click
        val stepsJson = """[{"action":"click","exact_text":"Battery","expected_text_after":"Battery usage"}]"""
        val ran = tool.execute(
            mapOf(
                "action" to "execute_strategy",
                "capability" to "OPEN_DESTINATION",
                "accessibility_only" to "true",
                "automation_steps_json" to stepsJson
            ),
            ctx
        )
        assertTrue("Expected automation steps to succeed, got $ran", ran.success)
        assertEquals(listOf("btn_battery"), driver.clickedNodeIds)
    }

    @Test
    fun messagingAdapter_blocksNonWhatsAppNonSmsTargets_insteadOfOpeningSms() = runTest {
        val launchedIntents = mutableListOf<Intent>()
        val adapter = MessagingIntegrationAdapter(
            contactResolver = ContactResolver(app),
            intentLauncher = { _, intent -> launchedIntents.add(intent); Result.success(Unit) }
        )

        val telegramRes = adapter.execute(
            request = CrossAppRequest(
                capability = CrossAppCapability.SEND_MESSAGE,
                targetAppQuery = "Telegram",
                targetContactOrAddress = "+15551234567",
                body = "Hello Telegram"
            ),
            context = app,
            uiDriver = null
        )
        assertFalse(telegramRes.success)
        assertEquals(ManualInterventionReason.UNSUPPORTED_APP_FLOW, telegramRes.manualInterventionReason)
        assertTrue("Must NOT launch SMS intent for Telegram", launchedIntents.isEmpty())

        val signalRes = adapter.execute(
            request = CrossAppRequest(
                capability = CrossAppCapability.SEND_MESSAGE,
                targetAppQuery = "Signal",
                targetContactOrAddress = "+15551234567",
                body = "Hello Signal"
            ),
            context = app,
            uiDriver = null
        )
        assertFalse(signalRes.success)
        assertTrue("Must NOT launch SMS intent for Signal", launchedIntents.isEmpty())
    }

    @Test
    fun commandPlanner_distinguishesExplicitWhatsAppSendFromComposeDraft() {
        val bridge = AccessibilityUiAutomationBridge(app, { null }, { true }, { false })
        val crossApp = CrossAppExecutionEngine(app, AppIntegrationRegistry(emptyList()), bridge)
        val engine = makeEngine(listOf(CrossAppWorkflowTool(crossApp), DeviceActionsTool(app, ContactResolver(app))))
        val planner = CommandPlanner(engine)

        val sendPlan = planner.buildPlanFromCommand("send whatsapp message to Alice saying Hello there")
        val sendStep = sendPlan.steps.first()
        assertEquals(CrossAppWorkflowTool.TOOL_ID, sendStep.toolId)
        val sendArgs = org.json.JSONObject(sendStep.argumentsJson)
        assertEquals("send_message", sendArgs.getString("action"))
        assertEquals("WhatsApp", sendArgs.getString("target_app"))
        assertEquals("Alice", sendArgs.getString("contact"))
        assertEquals("Hello there", sendArgs.getString("body"))

        val draftPlan = planner.buildPlanFromCommand("compose whatsapp message to Alice saying Hello draft")
        val draftStep = draftPlan.steps.first()
        assertEquals(DeviceActionsTool.TOOL_ID, draftStep.toolId)
        val draftArgs = org.json.JSONObject(draftStep.argumentsJson)
        assertEquals("compose_whatsapp", draftArgs.getString("action"))
    }

    // ---------- Section D: Safe WhatsApp Send Workflow ----------

    @Test
    fun whatsAppSendWorkflow_enforcesApproval_recipientVerification_exactText_singleTap_andUncertainNoRetry() = runTest {
        val dummyIntent = Intent(Intent.ACTION_VIEW)

        // 1. Unapproved -> WAITING_FOR_APPROVAL, never taps Send
        val unapprovedDriver = FakeDriver(snapshots = mutableListOf(whatsappScreen("Alice", "Hey", "com.whatsapp")))
        val wf = WhatsAppSendWorkflow(
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {},
            pollAttempts = 2,
            pollIntervalMs = 0L
        )
        val unapproved = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Hey",
            targetResolved = true, userApprovedForSend = false, uiDriver = unapprovedDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertEquals(WhatsAppSendState.WAITING_FOR_APPROVAL.name, unapproved.metadata["whatsapp_send_state"])
        assertFalse(unapproved.verified)
        assertEquals("false", unapproved.metadata[ExecutionMethod.MESSAGE_SENT_KEY])
        assertEquals(0, unapprovedDriver.clickedNodeIds.size)

        // 2. Approved + disconnected -> FAILED_BEFORE_SENDING
        val disconnDriver = FakeDriver(isConnected = false)
        val disconn = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Hey",
            targetResolved = true, userApprovedForSend = true, uiDriver = disconnDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertFalse(disconn.success)
        assertEquals(WhatsAppSendState.FAILED_BEFORE_SENDING.name, disconn.metadata["whatsapp_send_state"])
        assertEquals(0, disconnDriver.clickedNodeIds.size)

        // 3. Approved + wrong recipient header -> FAILED_BEFORE_SENDING, 0 clicks
        val wrongHeaderDriver = FakeDriver(snapshots = mutableListOf(whatsappScreen("Bob", "Hey", "com.whatsapp")))
        val wrongHeader = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Hey",
            targetResolved = true, userApprovedForSend = true, uiDriver = wrongHeaderDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertFalse(wrongHeader.success)
        assertEquals(WhatsAppSendState.FAILED_BEFORE_SENDING.name, wrongHeader.metadata["whatsapp_send_state"])
        assertEquals(0, wrongHeaderDriver.clickedNodeIds.size)

        // 4. Approved + verified recipient/text + Send click + bubble & cleared composer -> SEND_VERIFIED (1 click)
        val happyDriver = FakeDriver(
            snapshots = mutableListOf(
                whatsappScreen("Alice", "Hey Alice!", "com.whatsapp"),
                whatsappSentScreen("Alice", "Hey Alice!", "com.whatsapp")
            )
        )
        val sent = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Hey Alice!",
            targetResolved = true, userApprovedForSend = true, uiDriver = happyDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertTrue(sent.success)
        assertTrue(sent.verified)
        assertEquals(WorkflowStage.MESSAGE_SENT, sent.stage)
        assertEquals(WhatsAppSendState.SEND_VERIFIED.name, sent.metadata["whatsapp_send_state"])
        assertEquals("true", sent.metadata[ExecutionMethod.MESSAGE_SENT_KEY])
        assertEquals(listOf("wa_send"), happyDriver.clickedNodeIds)

        // 5. Approved + performClick returns false -> SEND_OUTCOME_UNCERTAIN, do_not_retry=true, 1 click only
        val uncertainClickDriver = FakeDriver(
            snapshots = mutableListOf(whatsappScreen("Alice", "Once only", "com.whatsapp")),
            clickResult = false
        )
        val uncertainClick = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Once only",
            targetResolved = true, userApprovedForSend = true, uiDriver = uncertainClickDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertFalse(uncertainClick.success)
        assertFalse(uncertainClick.verified)
        assertEquals(WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name, uncertainClick.metadata["whatsapp_send_state"])
        assertEquals("true", uncertainClick.metadata["do_not_retry"])
        assertEquals(1, uncertainClickDriver.clickedNodeIds.size)

        // 6. Approved + post-send missing bubble -> SEND_OUTCOME_UNCERTAIN, do_not_retry=true, 1 click only
        val missingBubbleDriver = FakeDriver(
            snapshots = mutableListOf(
                whatsappScreen("Alice", "Maybe sent", "com.whatsapp"),
                whatsappScreen("Alice", "Maybe sent", "com.whatsapp")
            )
        )
        val missingBubble = wf.execute(
            context = app, targetAppName = "WhatsApp", targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice", recipientAddress = "+15551234567", messageBody = "Maybe sent",
            targetResolved = true, userApprovedForSend = true, uiDriver = missingBubbleDriver,
            intent = dummyIntent, explicitComponent = null
        )
        assertFalse(missingBubble.success)
        assertFalse(missingBubble.verified)
        assertEquals(WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name, missingBubble.metadata["whatsapp_send_state"])
        assertEquals("true", missingBubble.metadata["do_not_retry"])
        assertEquals(1, missingBubbleDriver.clickedNodeIds.size)
    }

    @Test
    fun crossAppExecutionEngine_stopsImmediatelyOnSendOutcomeUncertain_withoutFallbackOrRetry() = runTest {
        var calls = 0
        val adapter = object : AppIntegrationAdapter {
            override val id = "uncertain_wa"
            override val displayName = "Uncertain WA"
            override val supportedCapabilities = setOf(CrossAppCapability.SEND_MESSAGE)
            override val priority = 1
            override fun canHandle(request: CrossAppRequest, context: android.content.Context) = true
            override suspend fun execute(
                request: CrossAppRequest,
                context: android.content.Context,
                uiDriver: UiAutomationDriver?
            ): CrossAppExecutionResult {
                calls++
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.CONTENT_COMPOSED,
                    selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                    executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                    executionMethodDetail = "uncertain",
                    targetAppName = "WhatsApp",
                    targetPackage = "com.whatsapp",
                    targetComponent = null,
                    chooserBypassed = true,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                    remainingUserAction = "Check WhatsApp manually",
                    verified = false,
                    summary = "Uncertain send",
                    metadata = mapOf(
                        "whatsapp_send_state" to WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name,
                        "do_not_retry" to "true"
                    )
                )
            }
        }
        var secondCalled = false
        val fallbackAdapter = object : AppIntegrationAdapter {
            override val id = "second_wa"
            override val displayName = "Second WA"
            override val supportedCapabilities = setOf(CrossAppCapability.SEND_MESSAGE)
            override val priority = 10
            override fun canHandle(request: CrossAppRequest, context: android.content.Context) = true
            override suspend fun execute(
                request: CrossAppRequest,
                context: android.content.Context,
                uiDriver: UiAutomationDriver?
            ): CrossAppExecutionResult {
                secondCalled = true
                error("Fallback adapter must NEVER run after SEND_OUTCOME_UNCERTAIN")
            }
        }
        val bridge = AccessibilityUiAutomationBridge(app, { FakeDriver(isConnected = true) }, { true }, { true })
        val crossApp = CrossAppExecutionEngine(app, AppIntegrationRegistry(listOf(adapter, fallbackAdapter)), bridge)
        val result = crossApp.execute(CrossAppRequest(CrossAppCapability.SEND_MESSAGE, targetAppQuery = "WhatsApp", body = "Hi"))
        assertEquals(1, calls)
        assertFalse(secondCalled)
        assertEquals(WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name, result.metadata["whatsapp_send_state"])
    }

    // ---------- Section E: Result Interpretation, Lifecycle & Budget ----------

    @Test
    fun toolResultInterpreter_andDispatcher_andHealthMonitor_stayTruthful() = runTest {
        val handoffHandler = object : ToolHandler {
            override val definition = ToolDefinition(
                id = "test_handoff", name = "Test Handoff", category = ToolCategory.SYSTEM_SETTINGS,
                description = "Handoff", status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList()
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext) =
                ToolResult(
                    toolId = "test_handoff",
                    success = true,
                    summary = "Opened composer.",
                    data = mapOf(ExecutionMethod.MESSAGE_SENT_KEY to "false"),
                    requiresUserAction = true
                )
        }
        val dispatched = DefaultToolDispatcher().dispatch(handoffHandler, emptyMap(), ToolExecutionContext())
        assertTrue(dispatched is ToolExecutionResult.Succeeded)
        val succ = dispatched as ToolExecutionResult.Succeeded
        assertEquals("true", succ.output[ExecutionMethod.REQUIRES_USER_INTERACTION_KEY])
        assertEquals("false", succ.output[ExecutionMethod.VERIFIED_KEY])

        val interpretedInteraction = ToolResultInterpreter.interpret("test_handoff", succ)
        assertEquals(ToolOutcomeCategory.REQUIRES_USER_INTERACTION, interpretedInteraction.category)
        assertFalse(interpretedInteraction.countsTowardHealthFailure)

        val unverifiedOnly = ToolExecutionResult.Succeeded(
            summary = "Launched app.",
            output = mapOf(ExecutionMethod.VERIFIED_KEY to "false")
        )
        val interpretedUnverified = ToolResultInterpreter.interpret("app_control", unverifiedOnly)
        assertEquals(ToolOutcomeCategory.UNVERIFIED_OR_HANDOFF, interpretedUnverified.category)
        assertFalse(interpretedUnverified.countsTowardHealthFailure)

        // Health monitor must NOT penalize reliability for unverified/handoff outcomes
        val healthRepo = FakeToolHealthRepository()
        val monitor = ToolCapabilityHealthMonitor(healthRepo)
        val before = monitor.recordOutcome("test_handoff", ToolExecutionResult.Succeeded("ok"), 10L)!!
        val after = monitor.recordOutcome("test_handoff", succ, 10L)!!
        assertEquals(before.failureCount, after.failureCount)
    }

    @Test
    fun agentExecutionLoop_mapsHandoffToWaitingForUser_andAvoidsBudgetDoubleCounting_andFinalizesCompleted() = runTest {
        val repo = FakeAgentRepository()
        val handoffTool = object : ToolHandler {
            override val definition = ToolDefinition(
                id = "fake_handoff", name = "Fake Handoff", category = ToolCategory.SYSTEM_SETTINGS,
                description = "Handoff", status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList(),
                requiresUserConfirmation = false
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext) =
                ToolResult(
                    toolId = "fake_handoff",
                    success = true,
                    summary = "Opened app for user confirmation.",
                    data = mapOf(
                        ExecutionMethod.VERIFIED_KEY to "false",
                        ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true",
                        ExecutionMethod.MESSAGE_SENT_KEY to "false"
                    ),
                    requiresUserAction = true
                )
        }
        val engine = makeEngine(listOf(handoffTool))
        val run = AgentRun(
            id = "run_handoff",
            goal = "Draft message",
            state = AgentTaskState.PLAN_READY,
            budgetLimits = AgentBudgetLimits(maxDurationMs = 100L),
            budgetUsage = AgentBudgetUsage(elapsedMs = 0L),
            createdAt = 0L,
            updatedAt = 0L
        )
        repo.upsertRun(run)
        repo.upsertStep(
            AgentPlanStep(
                stepId = "s1",
                runId = run.id,
                orderIndex = 0,
                description = "Open composer",
                objective = "Open",
                toolId = "fake_handoff"
            )
        )
        var fakeClock = 0L
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = AgentReplanner(
                AiProviderFactory(),
                engine,
                AgentPlanner(AiProviderFactory(), engine, CommandPlanner(engine)),
                AgentPlanValidator(engine)
            ),
            onAuditLog = { _, _, _, _, _ -> },
            clockFn = { fakeClock += 25L; fakeClock }
        )

        val finalRun = loop.runLoop(
            runId = run.id,
            config = AiProviderConfig(),
            apiKey = null,
            workingContextProvider = { "" },
            isPauseRequested = { false },
            isCancelRequested = { false }
        )
        assertNotNull(finalRun)
        assertEquals(AgentTaskState.WAITING_FOR_USER_INTERACTION, finalRun!!.state)
        assertFalse(finalRun.state.isTerminal)
        assertTrue(AgentStateManager.canTransition(AgentTaskState.WAITING_FOR_USER_INTERACTION, AgentTaskState.RUNNING))
        assertTrue(
            "Elapsed time must be linear (<= 200ms), not triangular: ${finalRun.budgetUsage.elapsedMs}",
            finalRun.budgetUsage.elapsedMs <= 200L
        )

        // Completed run at budget limit must still finalize instead of pausing
        val doneRun = AgentRun(
            id = "run_done_near_budget",
            goal = "Already finished",
            state = AgentTaskState.RUNNING,
            budgetLimits = AgentBudgetLimits(maxDurationMs = 100L),
            budgetUsage = AgentBudgetUsage(elapsedMs = 150L),
            createdAt = 0L,
            updatedAt = 0L
        )
        repo.upsertRun(doneRun)
        repo.upsertStep(
            AgentPlanStep(
                stepId = "sd1",
                runId = doneRun.id,
                orderIndex = 0,
                description = "Read battery",
                objective = "Read",
                toolId = "fake_handoff",
                status = AgentStepStatus.COMPLETED,
                verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS,
                resultSummary = "Battery 80%"
            )
        )
        val finalized = loop.runLoop(
            runId = doneRun.id,
            config = AiProviderConfig(),
            apiKey = null,
            workingContextProvider = { "" },
            isPauseRequested = { false },
            isCancelRequested = { false }
        )
        assertEquals(AgentTaskState.COMPLETED, finalized!!.state)
    }

    @Test
    fun modelMetadata_includesRiskApprovalPermissionsAndLiveUiAutomationInfo() {
        val bridge = AccessibilityUiAutomationBridge(app, { FakeDriver(isConnected = true) }, { true }, { true })
        val uiTool = UiAutomationTool(bridge)
        val formatted = ToolCallProtocolAdapter.formatToolDescription(uiTool.definition)
        assertTrue(formatted.contains("Risk:", ignoreCase = true))
        assertTrue(formatted.contains("Permissions:", ignoreCase = true))
        assertTrue(formatted.contains("Limits:", ignoreCase = true))

        val uiMeta = ToolCapabilityIndex.metadataFor(uiTool.definition)
        assertFalse(uiMeta.sideEffectsSummary.contains("Disabled in Creator Program", ignoreCase = true))
        assertTrue(uiMeta.capabilityTags.contains("touch"))

        val crossAppBridge = CrossAppExecutionEngine(app, AppIntegrationRegistry(emptyList()), bridge)
        val crossAppMeta = ToolCapabilityIndex.metadataFor(CrossAppWorkflowTool(crossAppBridge).definition)
        assertTrue(crossAppMeta.capabilityTags.contains("send_message"))
    }

    // ---------- Test Helpers ----------

    private fun whatsappScreen(contact: String, draftText: String, pkg: String): UiScreenSnapshot =
        UiScreenSnapshot(
            packageName = pkg,
            activityName = "com.whatsapp.Conversation",
            root = AccessibleNode(
                nodeId = "root",
                packageName = pkg,
                children = listOf(
                    AccessibleNode(
                        nodeId = "wa_header",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/conversation_contact_name",
                        text = contact,
                        bounds = NodeBounds(100, 60, 600, 140)
                    ),
                    AccessibleNode(
                        nodeId = "wa_entry",
                        packageName = pkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "$pkg:id/entry",
                        text = draftText,
                        hintText = "Message",
                        isEditable = true,
                        bounds = NodeBounds(40, 1800, 860, 1920)
                    ),
                    AccessibleNode(
                        nodeId = "wa_send",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/send",
                        contentDescription = "Send",
                        isClickable = true,
                        bounds = NodeBounds(880, 1800, 1020, 1920)
                    )
                )
            )
        )

    private fun whatsappSentScreen(contact: String, sentText: String, pkg: String): UiScreenSnapshot =
        UiScreenSnapshot(
            packageName = pkg,
            activityName = "com.whatsapp.Conversation",
            root = AccessibleNode(
                nodeId = "root",
                packageName = pkg,
                children = listOf(
                    AccessibleNode(
                        nodeId = "wa_header",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/conversation_contact_name",
                        text = contact,
                        bounds = NodeBounds(100, 60, 600, 140)
                    ),
                    AccessibleNode(
                        nodeId = "wa_bubble",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/message_text",
                        text = sentText,
                        bounds = NodeBounds(300, 1500, 950, 1600)
                    ),
                    AccessibleNode(
                        nodeId = "wa_entry",
                        packageName = pkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "$pkg:id/entry",
                        text = "",
                        hintText = "Message",
                        isEditable = true,
                        bounds = NodeBounds(40, 1800, 860, 1920)
                    )
                )
            )
        )

    private fun makeEngine(handlers: List<ToolHandler>): ToolExecutionEngine = ToolExecutionEngine(
        handlers = handlers,
        permissionManager = object : ToolPermissionManager {
            override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
            override fun isPermissionGranted(permissionId: String): Boolean = true
            override fun getCapabilityNote(permissionId: String): String? = null
        },
        dispatcher = DefaultToolDispatcher(),
        activityRepository = FakeActivityRepository()
    )

    private class FakeDriver(
        override var isConnected: Boolean = true,
        private val snapshots: MutableList<UiScreenSnapshot> = mutableListOf(),
        private val clickResult: Boolean = true
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeDriver"
        val clickedNodeIds = mutableListOf<String>()
        private var snapIdx = 0

        override suspend fun captureScreen(): UiScreenSnapshot? {
            if (!isConnected || snapshots.isEmpty()) return null
            val idx = snapIdx.coerceAtMost(snapshots.lastIndex)
            snapIdx++
            return snapshots[idx]
        }

        override suspend fun performClick(nodeId: String): Boolean {
            clickedNodeIds.add(nodeId)
            return clickResult
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean = true
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = true
    }

    private class FakeShizukuBackend : ShizukuBackend {
        override fun isPackageInstalled(): Boolean = false
        override fun pingBinder(): Boolean = false
        override fun isPreV11(): Boolean = false
        override fun getVersion(): Int? = null
        override fun getUid(): Int? = null
        override fun getSeLinuxContext(): String? = null
        override fun isPermissionGranted(): Boolean = false
        override fun shouldShowRequestPermissionRationale(): Boolean = false
        override fun requestPermission(requestCode: Int): Boolean = false
        override fun addBinderReceivedListenerSticky(onReceived: () -> Unit) {}
        override fun removeBinderReceivedListener(onReceived: () -> Unit) {}
        override fun addBinderDeadListener(onDead: () -> Unit) {}
        override fun removeBinderDeadListener(onDead: () -> Unit) {}
        override fun addRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) {}
        override fun removeRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) {}
        override fun readGlobalSetting(key: String): String? = null
        override fun readSecureSetting(key: String): String? = null
        override fun readSystemSetting(key: String): String? = null
        override fun getLaunchIntentPackageAvailable(): Boolean = false
    }

    private class FakePermissionRepository : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = emptyList()
    }

    private class FakeActivityRepository : ActivityRepository {
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = emptyFlow()
        override suspend fun log(entry: ActivityLog) {}
        override suspend fun clearAll() {}
    }

    private class FakeToolHealthRepository : ToolHealthRepository {
        private val map = linkedMapOf<String, ToolHealthRecord>()
        private val flow = MutableStateFlow<List<ToolHealthRecord>>(emptyList())
        override fun observeAllHealth(): Flow<List<ToolHealthRecord>> = flow
        override suspend fun getAllHealth(): List<ToolHealthRecord> = map.values.toList()
        override suspend fun getHealth(toolId: String): ToolHealthRecord? = map[toolId]
        override suspend fun upsertHealth(record: ToolHealthRecord) {
            map[record.toolId] = record
            flow.value = map.values.toList()
        }
        override suspend fun clearAll() {
            map.clear()
            flow.value = emptyList()
        }
    }

    private class FakeMemoryRepository : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = emptyFlow()
        override suspend fun upsertMemory(record: MemoryRecord) {}
        override suspend fun deleteMemory(id: String) {}
        override suspend fun deleteAllMemories() {}
    }

    private class FakeConversationRepository : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = emptyFlow()
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = emptyFlow()
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: com.example.domain.model.AiProviderType, modelId: String): Conversation =
            error("unused")
        override suspend fun updateConversationTitle(conversationId: String, title: String) {}
        override suspend fun updateConversationProvider(conversationId: String, providerType: com.example.domain.model.AiProviderType, modelId: String) {}
        override suspend fun upsertMessage(message: ChatMessage) {}
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {}
        override suspend fun deleteConversation(conversationId: String) {}
        override suspend fun deleteAllConversations() {}
    }

    private class FakeAgentRepository : AgentRepository {
        private val runs = linkedMapOf<String, AgentRun>()
        private val steps = linkedMapOf<String, MutableList<AgentPlanStep>>()
        private val events = mutableListOf<AgentEventRecord>()
        override fun observeRuns(): Flow<List<AgentRun>> = emptyFlow()
        override fun observeRun(runId: String): Flow<AgentRun?> = emptyFlow()
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> = emptyFlow()
        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> = emptyFlow()
        override suspend fun getRun(runId: String): AgentRun? = runs[runId]
        override suspend fun upsertRun(run: AgentRun) { runs[run.id] = run }
        override suspend fun deleteRun(runId: String) { runs.remove(runId); steps.remove(runId) }
        override suspend fun getSteps(runId: String): List<AgentPlanStep> = steps[runId].orEmpty().toList()
        override suspend fun upsertStep(step: AgentPlanStep) {
            val list = steps.getOrPut(step.runId) { mutableListOf() }
            val idx = list.indexOfFirst { it.stepId == step.stepId }
            if (idx >= 0) list[idx] = step else list.add(step)
        }
        override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
            steps.forEach { upsertStep(it) }
        }
        override suspend fun replaceSteps(runId: String, newSteps: List<AgentPlanStep>) {
            steps[runId] = newSteps.toMutableList()
        }
        override suspend fun appendEvent(event: AgentEventRecord) { events.add(event) }
        override suspend fun getEvents(runId: String): List<AgentEventRecord> = events.filter { it.runId == runId }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun clearAll() { runs.clear(); steps.clear(); events.clear() }
    }
}
