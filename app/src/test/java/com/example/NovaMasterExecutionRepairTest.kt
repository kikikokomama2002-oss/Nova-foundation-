package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.AgentResultVerifier
import com.example.agent.PlanValidationResult
import com.example.agent.control.ActionDispatchState
import com.example.agent.control.ActionKind
import com.example.agent.control.ActionVerificationState
import com.example.agent.control.AdmissionVerdict
import com.example.agent.control.AgentExecutionController
import com.example.agent.control.AgentTaskVerifier
import com.example.agent.control.AndroidAgentObservation
import com.example.agent.control.ApprovalPolicyDecision
import com.example.agent.control.ControlPlaneProposal
import com.example.agent.control.ControlPlaneTaskState
import com.example.agent.control.FailureDeduplicator
import com.example.agent.control.FailureSeverity
import com.example.agent.control.LedgerActionEntry
import com.example.agent.control.MotorBackend
import com.example.agent.control.ObservationProvider
import com.example.agent.control.StructuredFailureEvent
import com.example.agent.control.TaskApprovalPolicy
import com.example.agent.control.TaskLedger
import com.example.automation.AccessibleNode
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.NodeBounds
import com.example.automation.NotesIntegrationAdapter
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.automation.WorkflowStage
import com.example.automation.CrossAppCapability
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.Conversation
import com.example.domain.model.MemoryRecord
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.tools.AppDiscoveryEngine
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolDispatcher
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaMasterExecutionRepairTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    // 1. Always-attached authoritative controller on AgentOrchestrator.createDefault
    @Test
    fun orchestrator_createDefault_alwaysAttachesControllerEvenWithoutObservationProvider() = runTest {
        val engine = buildEngine(emptyList())
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = FakeAgentRepository(),
            providerFactory = com.example.ai.AiProviderFactory(),
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = FakeMemoryRepository(),
            conversationRepository = FakeConversationRepository(),
            activityRepository = FakeActivityRepository(),
            observationProvider = null
        )
        assertNotNull(orchestrator.controlPlaneController)
    }

    // 2. Single authoritative dispatch through controller -> motor -> tool handler exactly once
    @Test
    fun executionLoop_dispatchesEachStepThroughControllerExactlyOnce() = runTest {
        val calls = AtomicInteger(0)
        val handler = simpleHandler("sys_read", ToolRiskLevel.LOW) {
            calls.incrementAndGet()
            ToolResult(
                toolId = "sys_read",
                success = true,
                summary = "Read ok",
                data = mapOf("battery" to "88%", "verified" to "true")
            )
        }
        val engine = buildEngine(listOf(handler))
        val repo = FakeAgentRepository()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("o1", "com.android.settings", "Battery 88%", 1_000L) },
            motor = com.example.agent.control.NovaToolEngineMotor(engine),
            clockFn = { 1_000L }
        )
        val loop = buildLoop(repo, engine, controller)
        val run = AgentRun(id = "r_single", goal = "Check battery", state = AgentTaskState.PLAN_READY)
        repo.upsertRun(run)
        repo.replaceSteps(
            run.id,
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = run.id,
                    orderIndex = 0,
                    description = "Read battery",
                    objective = "Check battery",
                    toolId = "sys_read",
                    expectedResult = "Battery percent",
                    riskLevel = ToolRiskLevel.LOW
                )
            )
        )
        val finished = loop.runLoop(run.id, AiProviderConfig(), null, { "" }, { false }, { false })
        assertEquals(AgentTaskState.COMPLETED, finished?.state)
        assertEquals(1, calls.get())
        val step = repo.getSteps(run.id).single()
        assertEquals("VERIFIED", step.resultEvidence["cp_verification_state"])
        assertEquals("DISPATCHED", step.resultEvidence["cp_dispatch_state"])
    }

    // 3. Verifier duplicate-branch regression: earlier unverified allowed action blocks COMPLETED_VERIFIED
    @Test
    fun taskVerifier_rejectsCompletedVerified_whenEarlierAllowedActionWasUnverified() {
        val ledger = TaskLedger("t_ver", "Complete task")
        ledger.setPlannedSteps(listOf("s1", "s2"), generation = 1, requiresFinalCommit = false)
        ledger.recordAction(
            LedgerActionEntry(
                taskId = "t_ver",
                stepId = "s1",
                proposalId = "a1",
                generation = 1,
                preObservationId = "obs1",
                postObservationId = "obs2",
                actionKind = ActionKind.OPEN_APP,
                actionSignature = "open:app_control",
                targetIdentity = "app_control",
                backend = MotorBackend.NATIVE_TOOL,
                admissionVerdict = AdmissionVerdict.ALLOW,
                admissionReason = "ok",
                dispatchState = ActionDispatchState.DISPATCHED,
                verificationState = ActionVerificationState.UNVERIFIED,
                verificationSummary = "Unverified open",
                mightHaveAlreadySucceeded = false,
                timestampMs = 1_000L
            )
        )
        ledger.recordAction(
            LedgerActionEntry(
                taskId = "t_ver",
                stepId = "s1",
                proposalId = "a2",
                generation = 1,
                preObservationId = "obs2",
                postObservationId = "obs3",
                actionKind = ActionKind.OPEN_APP,
                actionSignature = "open:app_control",
                targetIdentity = "app_control",
                backend = MotorBackend.NATIVE_TOOL,
                admissionVerdict = AdmissionVerdict.ALLOW,
                admissionReason = "ok",
                dispatchState = ActionDispatchState.DISPATCHED,
                verificationState = ActionVerificationState.VERIFIED,
                verificationSummary = "Verified open",
                mightHaveAlreadySucceeded = false,
                timestampMs = 1_100L
            )
        )
        ledger.recordAction(
            LedgerActionEntry(
                taskId = "t_ver",
                stepId = "s2",
                proposalId = "a3",
                generation = 1,
                preObservationId = "obs3",
                postObservationId = "obs4",
                actionKind = ActionKind.SYSTEM_READ,
                actionSignature = "read:device_info",
                targetIdentity = "device_info",
                backend = MotorBackend.NATIVE_TOOL,
                admissionVerdict = AdmissionVerdict.ALLOW,
                admissionReason = "ok",
                dispatchState = ActionDispatchState.DISPATCHED,
                verificationState = ActionVerificationState.VERIFIED,
                verificationSummary = "Verified read",
                mightHaveAlreadySucceeded = false,
                timestampMs = 1_200L
            )
        )
        ledger.markStepCompleted("s1", isFinalCommitStep = false, verified = true)
        ledger.markStepCompleted("s2", isFinalCommitStep = false, verified = true)
        val (taskState, verState) = AgentTaskVerifier.verifyTaskCompletion(ledger, finalCommitRequired = false)
        assertEquals(ControlPlaneTaskState.COMPLETED_UNVERIFIED, taskState)
        assertEquals(ActionVerificationState.UNVERIFIED, verState)
    }

    // 4. AgentResultVerifier honors cp_verification_state even when raw tool succeeded
    @Test
    fun resultVerifier_treatsCpVerificationUnverifiedAsCompletedUnverified() {
        val run = AgentRun(id = "r_rv", goal = "Save note", state = AgentTaskState.VERIFYING)
        val step = AgentPlanStep(
            stepId = "s1",
            runId = "r_rv",
            orderIndex = 0,
            description = "Compose note",
            objective = "Save note",
            toolId = "cross_app_workflow",
            status = AgentStepStatus.COMPLETED,
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS,
            resultEvidence = mapOf("cp_verification_state" to "UNVERIFIED")
        )
        val report = AgentResultVerifier.verify(run, listOf(step))
        assertEquals(AgentVerificationStatus.COMPLETED_UNVERIFIED, report.status)
    }

    // 5. Durable task approval policy: 3 ordinary steps run seamlessly, 4th sensitive step pauses once
    @Test
    fun durablePolicy_allowsThreeOrdinarySteps_andPausesOnceOnSensitiveCommit() = runTest {
        val executedOrder = mutableListOf<String>()
        val h1 = simpleHandler("obs_tool", ToolRiskLevel.LOW) {
            executedOrder += "s1"
            ToolResult("obs_tool", true, "Observed", mapOf("verified" to "true"))
        }
        val h2 = simpleHandler("read_tool", ToolRiskLevel.MODERATE) {
            executedOrder += "s2"
            ToolResult("read_tool", true, "Read", mapOf("verified" to "true"))
        }
        val h3 = simpleHandler("draft_tool", ToolRiskLevel.MODERATE) {
            executedOrder += "s3"
            ToolResult("draft_tool", true, "Drafted", mapOf("verified" to "true"))
        }
        val h4 = simpleHandler(
            id = "send_tool",
            risk = ToolRiskLevel.HIGH,
            requiresConfirm = true
        ) {
            executedOrder += "s4"
            ToolResult("send_tool", true, "Sent", mapOf("verified" to "true"))
        }
        val engine = buildEngine(listOf(h1, h2, h3, h4))
        val repo = FakeAgentRepository()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("o_pol", "com.example", "Ready", 1_000L) },
            motor = com.example.agent.control.NovaToolEngineMotor(engine),
            clockFn = { 1_000L }
        )
        val runId = "r_policy"
        controller.registerApprovalPolicy(
            TaskApprovalPolicy.defaultForTask(runId, "Draft and send summary", planVersion = 1, nowMs = 1_000L)
        )
        repo.upsertRun(AgentRun(id = runId, goal = "Draft and send summary", state = AgentTaskState.PLAN_READY))
        repo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep("s1", runId, 0, "Observe", objective = "Observe", toolId = "obs_tool", riskLevel = ToolRiskLevel.LOW, approvalStatus = AgentApprovalStatus.NOT_REQUIRED),
                AgentPlanStep("s2", runId, 1, "Read", objective = "Read", toolId = "read_tool", riskLevel = ToolRiskLevel.MODERATE, dependsOn = listOf("s1"), approvalStatus = AgentApprovalStatus.NOT_REQUIRED),
                AgentPlanStep("s3", runId, 2, "Draft", objective = "Draft", toolId = "draft_tool", riskLevel = ToolRiskLevel.MODERATE, dependsOn = listOf("s2"), approvalStatus = AgentApprovalStatus.NOT_REQUIRED),
                AgentPlanStep(
                    "s4", runId, 3, "Send message",
                    objective = "Send message",
                    toolId = "send_tool",
                    arguments = mapOf("recipient" to "Ahmed", "text" to "Hello"),
                    riskLevel = ToolRiskLevel.HIGH,
                    dependsOn = listOf("s3"),
                    approvalStatus = AgentApprovalStatus.PENDING
                )
            )
        )
        val loop = buildLoop(repo, engine, controller)
        val paused = loop.runLoop(runId, AiProviderConfig(), null, { "" }, { false }, { false })
        assertEquals(AgentTaskState.WAITING_FOR_APPROVAL, paused?.state)
        assertEquals(listOf("s1", "s2", "s3"), executedOrder)
        assertEquals(AgentStepStatus.WAITING_FOR_APPROVAL, repo.getSteps(runId).last().status)
    }

    // 6. Fingerprint binding & policy invalidation on objective/scope change/cancellation
    @Test
    fun durablePolicy_rejectsChangedFingerprint_objectiveChange_scopeExpansion_andCancellation() {
        val policy = TaskApprovalPolicy.defaultForTask("t1", "Check battery and notes", 1, nowMs = 1_000L)
            .withStepFingerprint("s_send", "fp_original")
        val changedProposal = ControlPlaneProposal(
            proposalId = "p1",
            taskId = "t1",
            stepId = "s_send",
            generation = 1,
            observationId = "o1",
            toolId = "send_tool",
            description = "Send SMS",
            arguments = mapOf("to" to "Mallory"),
            actionKind = ActionKind.SEND_COMMIT,
            isFinalCommit = true,
            riskLevel = ToolRiskLevel.HIGH,
            expectedOutcomeSummary = "Sent",
            approvedFingerprint = "fp_original",
            currentFingerprint = "fp_tampered"
        )
        assertTrue(policy.evaluate(changedProposal, "Check battery and notes", 1_100L) is ApprovalPolicyDecision.RequiresFreshConfirmation)
        assertTrue(policy.evaluate(changedProposal, "Send secret file", 1_100L) is ApprovalPolicyDecision.RequiresFreshConfirmation)
        assertFalse(policy.isValidForPlan("Check battery and notes", setOf(ActionKind.OBSERVE), ToolRiskLevel.HIGH, 1_100L))
        val cancelled = policy.withCancelled()
        assertTrue(cancelled.evaluate(changedProposal.copy(currentFingerprint = "fp_original"), "Check battery and notes", 1_100L) is ApprovalPolicyDecision.RequiresFreshConfirmation)
    }

    // 7. REOBSERVE bounded retry recovers cleanly when observation becomes available
    @Test
    fun executionLoop_reobservesAndSucceedsAfterTransientUnavailableObservation() = runTest {
        val obsCalls = AtomicInteger(0)
        val toolCalls = AtomicInteger(0)
        val handler = simpleHandler("ui_automation", ToolRiskLevel.MODERATE) {
            toolCalls.incrementAndGet()
            ToolResult("ui_automation", true, "Tapped", mapOf("verified" to "true", "ui_transitions_count" to "1"))
        }
        val engine = buildEngine(listOf(handler))
        val repo = FakeAgentRepository()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider {
                val n = obsCalls.incrementAndGet()
                if (n == 1) AndroidAgentObservation.unavailable("Transient frame drop")
                else obs("o_ok_$n", "com.sec.android.app.popupcalculator", "42", 1_000L + n)
            },
            motor = com.example.agent.control.NovaToolEngineMotor(engine),
            clockFn = { 1_050L }
        )
        val runId = "r_reobs"
        repo.upsertRun(AgentRun(id = runId, goal = "Tap UI control", state = AgentTaskState.PLAN_READY))
        repo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep(
                    stepId = "s_ui",
                    runId = runId,
                    orderIndex = 0,
                    description = "Tap result",
                    objective = "Tap UI control",
                    toolId = "ui_automation",
                    expectedResult = "Tapped",
                    riskLevel = ToolRiskLevel.MODERATE
                )
            )
        )
        val loop = buildLoop(repo, engine, controller)
        val finished = loop.runLoop(runId, AiProviderConfig(), null, { "" }, { false }, { false })
        assertEquals(AgentTaskState.COMPLETED, finished?.state)
        assertTrue("Expected at least 2 observation calls, got ${obsCalls.get()}", obsCalls.get() >= 2)
        assertEquals(1, toolCalls.get())
        assertTrue(repo.getEvents(runId).any { it.eventType == "REOBSERVE_RETRY" })
    }

    // 8. Replan generation sync, duplicate-plan guard, and preserved completion criteria
    @Test
    fun controller_syncsPlanGenerationWithoutStaleRejection_andBlocksDuplicatePlans() = runTest {
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("o1", "com.example", "ok", 1_000L) },
            motor = com.example.agent.control.NovaToolEngineMotor(buildEngine(emptyList())),
            clockFn = { 1_000L }
        )
        controller.syncPlanGeneration(
            taskId = "t_rep",
            objective = "Save note",
            planVersion = 1,
            stepIds = listOf("s1"),
            requiresFinalCommit = true,
            plannedActionKinds = setOf(ActionKind.SAVE_COMMIT),
            maxRiskLevel = ToolRiskLevel.MODERATE,
            maxIterations = 5,
            maxDurationMs = 10_000L
        )
        assertFalse(controller.recordPlanSignatureAndCheckDuplicate("t_rep", "cross_app_workflow:action=save"))
        assertTrue(controller.recordPlanSignatureAndCheckDuplicate("t_rep", "cross_app_workflow:action=save"))

        controller.syncPlanGeneration(
            taskId = "t_rep",
            objective = "Save note",
            planVersion = 2,
            stepIds = listOf("s2"),
            requiresFinalCommit = true,
            plannedActionKinds = setOf(ActionKind.SAVE_COMMIT),
            maxRiskLevel = ToolRiskLevel.MODERATE,
            maxIterations = 5,
            maxDurationMs = 10_000L
        )
        val decision = controller.admitAndObserve(
            taskId = "t_rep",
            objective = "Save note",
            proposal = ControlPlaneProposal(
                proposalId = "p_v2",
                taskId = "t_rep",
                stepId = "s2",
                generation = 2,
                observationId = null,
                toolId = "sys_read",
                description = "Read state",
                arguments = emptyMap(),
                actionKind = ActionKind.SYSTEM_READ,
                riskLevel = ToolRiskLevel.LOW,
                expectedOutcomeSummary = "Read"
            )
        ).decision
        assertEquals(AdmissionVerdict.ALLOW, decision.verdict)
    }

    // 9. Canonical schema formatting matches between Planner and Replanner
    @Test
    fun canonicalToolSchemaFormatter_includesNameTypeRequiredAndEnums() {
        val def = ToolDefinition(
            id = "note_tool",
            name = "Note Tool",
            description = "Creates a note",
            category = ToolCategory.APPLICATION_CONTROL,
            requiredPermissionIds = emptyList(),
            riskLevel = ToolRiskLevel.MODERATE,
            requiresUserConfirmation = false,
            status = ToolImplementationStatus.OPERATIONAL,
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "Action", required = true, enumValues = listOf("create", "update")),
                ToolParameter("title", ToolParameterType.STRING, "Title", required = false, defaultValue = "NOVA")
            )
        )
        val formatted = AgentPlanner.formatToolSchemaForPrompt(def)
        assertTrue(formatted.contains("note_tool (MODERATE)"))
        assertTrue(formatted.contains("action:string* enum=[create, update]"))
        assertTrue(formatted.contains("title:string default=\"NOVA\""))
    }

    // 10. PlanValidator rejects unknown fields with structured schema hints and invalid nested automation_steps_json
    @Test
    fun planValidator_rejectsUnknownParamsAndInvalidNestedAutomationStepsJson() {
        val crossAppDef = ToolDefinition(
            id = CrossAppWorkflowTool.TOOL_ID,
            name = "Cross-App Workflow",
            description = "Runs cross-app workflows",
            category = ToolCategory.APPLICATION_CONTROL,
            requiredPermissionIds = emptyList(),
            riskLevel = ToolRiskLevel.MODERATE,
            requiresUserConfirmation = false,
            status = ToolImplementationStatus.OPERATIONAL,
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "Action", required = true, enumValues = listOf("create_note_direct", "send_message")),
                ToolParameter("accessibility_only", ToolParameterType.BOOLEAN, "Only a11y", required = false),
                ToolParameter("automation_steps_json", ToolParameterType.STRING, "Steps JSON", required = false)
            )
        )
        val validator = AgentPlanValidator(buildEngine(listOf(simpleHandler(crossAppDef))))

        val unknownFieldPlan = AgentPlan(
            version = 1,
            goal = "Create note",
            rationale = "Test",
            completionCriteria = listOf("Saved"),
            steps = listOf(
                AgentPlanStep("s1", "r", 0, "Create note", objective = "Create note", toolId = CrossAppWorkflowTool.TOOL_ID, arguments = mapOf("action" to "create_note_direct", "bogus_note_field" to "123"))
            )
        )
        val badUnknown = validator.validate(unknownFieldPlan)
        assertTrue(badUnknown is PlanValidationResult.Invalid)
        val unknownMsg = (badUnknown as PlanValidationResult.Invalid).errors.joinToString()
        assertTrue(unknownMsg.contains("bogus_note_field"))
        assertTrue(unknownMsg.contains("expected=["))

        val badNestedPlan = AgentPlan(
            version = 1,
            goal = "Run a11y steps",
            rationale = "Test",
            completionCriteria = listOf("Done"),
            steps = listOf(
                AgentPlanStep(
                    "s1", "r", 0, "Run steps",
                    objective = "Run steps",
                    toolId = CrossAppWorkflowTool.TOOL_ID,
                    arguments = mapOf("action" to "create_note_direct", "automation_steps_json" to """[{"action":"click"}]""")
                )
            )
        )
        val badNested = validator.validate(badNestedPlan)
        assertTrue(badNested is PlanValidationResult.Invalid)
        assertTrue((badNested as PlanValidationResult.Invalid).errors.joinToString().contains("selector"))

        val missingStepsPlan = AgentPlan(
            version = 1,
            goal = "A11y only",
            rationale = "Test",
            completionCriteria = listOf("Done"),
            steps = listOf(
                AgentPlanStep(
                    "s1", "r", 0, "A11y only",
                    objective = "A11y only",
                    toolId = CrossAppWorkflowTool.TOOL_ID,
                    arguments = mapOf("action" to "create_note_direct", "accessibility_only" to "true")
                )
            )
        )
        val missingSteps = validator.validate(missingStepsPlan)
        assertTrue(missingSteps is PlanValidationResult.Invalid)
        assertTrue((missingSteps as PlanValidationResult.Invalid).errors.joinToString().contains("non-empty automation_steps_json"))
    }

    // 11. NotesIntegrationAdapter deterministic Save + independent persistence verification
    @Test
    fun notesAdapter_savesAndVerifiesPersistence_whenUniqueSaveControlAndPostSaveEvidencePresent() = runTest {
        registerFakeNotesApp()
        val editorScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "com.samsung.android.app.notes.NoteEditorActivity",
            root = AccessibleNode(
                nodeId = "root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "title_node",
                        packageName = "com.samsung.android.app.notes",
                        text = "NOVA Repair Note",
                        isVisible = true
                    ),
                    AccessibleNode(
                        nodeId = "save_btn",
                        packageName = "com.samsung.android.app.notes",
                        viewIdResourceName = "com.samsung.android.app.notes:id/menu_save",
                        text = "Save",
                        isClickable = true,
                        isEnabled = true,
                        isVisible = true
                    )
                )
            )
        )
        val listScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "com.samsung.android.app.notes.NoteListActivity",
            root = AccessibleNode(
                nodeId = "list_root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "saved_item",
                        packageName = "com.samsung.android.app.notes",
                        text = "NOVA Repair Note",
                        isVisible = true
                    )
                )
            )
        )
        val driver = FakeNotesDriver(mutableListOf(editorScreen, listScreen))
        val adapter = NotesIntegrationAdapter(
            appDiscoveryEngine = AppDiscoveryEngine(app),
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {},
            clockFn = { 1_000L }
        )
        val result = adapter.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "NOVA Repair Note",
                body = "Body text"
            ),
            app,
            driver
        )
        assertEquals(WorkflowStage.CONTENT_SAVED, result.stage)
        assertTrue(result.verified)
        assertFalse(result.manualInterventionRequired)
        assertEquals(listOf("save_btn"), driver.clickedIds)
    }

    // 12. NotesIntegrationAdapter never claims saved if Save button stays visible (and never double-taps)
    @Test
    fun notesAdapter_stopsAtCommitObservedUnverified_whenSaveControlRemainsVisible() = runTest {
        registerFakeNotesApp()
        val editorScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "com.samsung.android.app.notes.NoteEditorActivity",
            root = AccessibleNode(
                nodeId = "save_btn",
                packageName = "com.samsung.android.app.notes",
                text = "Save",
                isClickable = true,
                isEnabled = true,
                isVisible = true
            )
        )
        val driver = FakeNotesDriver(mutableListOf(editorScreen, editorScreen))
        val adapter = NotesIntegrationAdapter(
            appDiscoveryEngine = AppDiscoveryEngine(app),
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {},
            clockFn = { 1_000L }
        )
        val result = adapter.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "Unconfirmed Note",
                body = "Body"
            ),
            app,
            driver
        )
        assertEquals(WorkflowStage.COMMIT_ACTION_OBSERVED, result.stage)
        assertFalse(result.verified)
        assertTrue(result.manualInterventionRequired)
        assertEquals(1, driver.clickedIds.size)
    }

    // 13. NotesIntegrationAdapter refuses to guess when Save control is ambiguous
    @Test
    fun notesAdapter_refusesToClick_whenSaveControlsAreAmbiguous() = runTest {
        registerFakeNotesApp()
        val ambiguousScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "com.samsung.android.app.notes.NoteEditorActivity",
            root = AccessibleNode(
                nodeId = "root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode("s1", "com.samsung.android.app.notes", text = "Save", isClickable = true, isEnabled = true, isVisible = true),
                    AccessibleNode("s2", "com.samsung.android.app.notes", text = "Save", isClickable = true, isEnabled = true, isVisible = true)
                )
            )
        )
        val driver = FakeNotesDriver(mutableListOf(ambiguousScreen))
        val adapter = NotesIntegrationAdapter(
            appDiscoveryEngine = AppDiscoveryEngine(app),
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {},
            clockFn = { 1_000L }
        )
        val result = adapter.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "Ambiguous Note",
                body = "Body"
            ),
            app,
            driver
        )
        assertEquals(WorkflowStage.CONTENT_COMPOSED, result.stage)
        assertFalse(result.verified)
        assertTrue(driver.clickedIds.isEmpty())
    }

    // 14. StructuredFailureEvent deduplication & secret redaction
    @Test
    fun failureDeduplicator_deduplicatesIdenticalEvents_andRedactsSecrets() {
        val dedup = FailureDeduplicator()
        val ev1 = StructuredFailureEvent(
            taskId = "t1",
            stepId = "s1",
            toolCallId = "tc1",
            toolId = "cross_app_workflow",
            planVersion = 1,
            attemptNumber = 1,
            retryNumber = 0,
            replanGeneration = 1,
            category = AgentErrorCategory.INVALID_PLAN_OR_ARGS,
            retryEligible = false,
            recoveryResult = "FINAL_FAILURE",
            severity = FailureSeverity.ERROR,
            userMessage = "Failed with key sk-1234567890abcdef123456",
            diagnosticDetail = "Bearer supersecretvalue123456",
            timestampMs = 1_000L
        ).redacted()
        assertFalse(ev1.userMessage.contains("sk-1234567890abcdef123456"))
        assertTrue(dedup.recordAndShouldEmitToUi(ev1))
        assertFalse(dedup.recordAndShouldEmitToUi(ev1.copy(timestampMs = 2_000L)))
        assertTrue(dedup.recordAndShouldEmitToUi(ev1.copy(attemptNumber = 2, retryNumber = 1)))
        assertEquals(3, dedup.eventsForTask("t1").size)
    }

    // 15. No retry on INVALID_ARGUMENTS & cancellation halts subsequent steps cleanly
    @Test
    fun executionLoop_doesNotRetryInvalidArguments_andCancellationStopsSubsequentSteps() = runTest {
        val invalidCalls = AtomicInteger(0)
        val invalidHandler = simpleHandler("bad_args", ToolRiskLevel.LOW) {
            invalidCalls.incrementAndGet()
            ToolResult("bad_args", false, "Invalid args", errorType = ToolErrorType.INVALID_ARGUMENTS, errorMessage = "Bad field")
        }
        val engine = buildEngine(listOf(invalidHandler))
        val repo = FakeAgentRepository()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("o1", "com.example", "ok", 1_000L) },
            motor = com.example.agent.control.NovaToolEngineMotor(engine),
            clockFn = { 1_000L }
        )
        repo.upsertRun(AgentRun(id = "r_inv", goal = "Test invalid args", state = AgentTaskState.PLAN_READY))
        repo.replaceSteps(
            "r_inv",
            listOf(
                AgentPlanStep("s1", "r_inv", 0, "Bad step", objective = "Bad step", toolId = "bad_args", maxRetries = 3, riskLevel = ToolRiskLevel.LOW)
            )
        )
        val finished = buildLoop(repo, engine, controller).runLoop("r_inv", AiProviderConfig(), null, { "" }, { false }, { false })
        assertEquals(AgentTaskState.FAILED, finished?.state)
        assertEquals(1, invalidCalls.get())

        val step2Calls = AtomicInteger(0)
        val cancelEngine = buildEngine(
            listOf(
                simpleHandler("step1_ok", ToolRiskLevel.LOW) {
                    ToolResult("step1_ok", true, "Done", mapOf("verified" to "true"))
                },
                simpleHandler("step2_never", ToolRiskLevel.LOW) {
                    step2Calls.incrementAndGet()
                    ToolResult("step2_never", true, "Should not run", mapOf("verified" to "true"))
                }
            )
        )
        val cancelRepo = FakeAgentRepository()
        val cancelController = AgentExecutionController(
            observationProvider = ObservationProvider { obs("o2", "com.example", "ok", 1_000L) },
            motor = com.example.agent.control.NovaToolEngineMotor(cancelEngine),
            clockFn = { 1_000L }
        )
        var cancelledFlag = false
        cancelRepo.upsertRun(AgentRun(id = "r_can", goal = "Cancel test", state = AgentTaskState.PLAN_READY))
        cancelRepo.replaceSteps(
            "r_can",
            listOf(
                AgentPlanStep("s1", "r_can", 0, "Step 1", objective = "Step 1", toolId = "step1_ok", riskLevel = ToolRiskLevel.LOW),
                AgentPlanStep("s2", "r_can", 1, "Step 2", objective = "Step 2", toolId = "step2_never", dependsOn = listOf("s1"), riskLevel = ToolRiskLevel.LOW)
            )
        )
        cancelController.registerApprovalPolicy(TaskApprovalPolicy.defaultForTask("r_can", "Cancel test", 1, 1_000L))
        var iteration = 0
        val cancelFinished = buildLoop(cancelRepo, cancelEngine, cancelController).runLoop(
            runId = "r_can",
            config = AiProviderConfig(),
            apiKey = null,
            workingContextProvider = { "" },
            isPauseRequested = { false },
            isCancelRequested = {
                iteration++
                if (iteration >= 2) cancelledFlag = true
                cancelledFlag
            }
        )
        assertEquals(AgentTaskState.CANCELLED, cancelFinished?.state)
        assertEquals(0, step2Calls.get())
        assertTrue(cancelController.getApprovalPolicy("r_can")?.cancelled == true)
    }

    // ---------- Helpers ----------

    private fun registerFakeNotesApp() {
        val pkg = "com.samsung.android.app.notes"
        val pm = shadowOf(app.packageManager)
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            nonLocalizedLabel = "Samsung Notes"
            flags = 0
        }
        pm.installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = appInfo
        })
        val actName = "$pkg.NoteListActivity"
        val comp = ComponentName(pkg, actName)
        pm.addOrUpdateActivity(ActivityInfo().apply {
            packageName = pkg
            name = actName
            exported = true
            applicationInfo = appInfo
        })
        pm.addIntentFilterForActivity(
            comp,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )
        val sendComp = ComponentName(pkg, "$pkg.NoteEditorActivity")
        pm.addOrUpdateActivity(ActivityInfo().apply {
            packageName = pkg
            name = "$pkg.NoteEditorActivity"
            exported = true
            applicationInfo = appInfo
        })
        pm.addIntentFilterForActivity(
            sendComp,
            IntentFilter(Intent.ACTION_SEND).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
        )
    }

    private fun obs(id: String, pkg: String, text: String, capturedAt: Long) =
        AndroidAgentObservation.fromUiSnapshot(
            UiScreenSnapshot(
                packageName = pkg,
                activityName = "$pkg.MainActivity",
                root = AccessibleNode(
                    nodeId = "n1",
                    packageName = pkg,
                    text = text,
                    bounds = NodeBounds(10, 10, 100, 100),
                    isClickable = true,
                    isEnabled = true,
                    isVisible = true
                ),
                timestampMs = capturedAt
            ),
            observationId = id,
            nowMs = capturedAt
        )

    private fun simpleHandler(
        id: String,
        risk: ToolRiskLevel,
        requiresConfirm: Boolean = false,
        block: suspend (Map<String, String>) -> ToolResult
    ): ToolHandler = simpleHandler(
        ToolDefinition(
            id = id,
            name = id,
            description = "Test tool $id",
            category = ToolCategory.SYSTEM_SETTINGS,
            requiredPermissionIds = emptyList(),
            riskLevel = risk,
            requiresUserConfirmation = requiresConfirm,
            status = ToolImplementationStatus.OPERATIONAL,
            parameters = emptyList()
        ),
        block
    )

    private fun simpleHandler(
        def: ToolDefinition,
        block: suspend (Map<String, String>) -> ToolResult = { ToolResult(def.id, true, "ok") }
    ): ToolHandler = object : ToolHandler {
        override val definition: ToolDefinition = def
        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult =
            block(parameters)
    }

    private fun buildEngine(handlers: List<ToolHandler>): ToolExecutionEngine =
        ToolExecutionEngine(
            handlers = handlers,
            permissionManager = object : ToolPermissionManager {
                override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
                override fun isPermissionGranted(permissionId: String): Boolean = true
                override fun getCapabilityNote(permissionId: String): String? = null
            },
            activityRepository = FakeActivityRepository(),
            dispatcher = DefaultToolDispatcher()
        )

    private fun buildLoop(
        repo: FakeAgentRepository,
        engine: ToolExecutionEngine,
        controller: AgentExecutionController
    ): AgentExecutionLoop {
        val factory = com.example.ai.AiProviderFactory()
        val planner = AgentPlanner(factory, engine, CommandPlanner(engine))
        val validator = AgentPlanValidator(engine)
        return AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = AgentReplanner(factory, engine, planner, validator),
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = {},
            clockFn = { 1_000L },
            controlPlaneController = controller
        )
    }

    private class FakeNotesDriver(
        private val screens: MutableList<UiScreenSnapshot>
    ) : UiAutomationDriver {
        override val isConnected: Boolean = true
        override val driverLabel: String = "FakeNotesDriver"
        val clickedIds = mutableListOf<String>()
        private var idx = 0

        override suspend fun captureScreen(): UiScreenSnapshot? =
            screens.getOrNull(idx.coerceAtMost(screens.lastIndex))

        override suspend fun performClick(nodeId: String): Boolean {
            clickedIds += nodeId
            if (idx < screens.lastIndex) idx++
            return true
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean = true
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = true
    }

    private class FakeActivityRepository : ActivityRepository {
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = emptyFlow()
        override suspend fun log(entry: ActivityLog) {}
        override suspend fun clearAll() {}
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
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation = error("unused")
        override suspend fun updateConversationTitle(conversationId: String, title: String) {}
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) {}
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
        override suspend fun upsertSteps(steps: List<AgentPlanStep>) { steps.forEach { upsertStep(it) } }
        override suspend fun replaceSteps(runId: String, newSteps: List<AgentPlanStep>) { steps[runId] = newSteps.toMutableList() }
        override suspend fun appendEvent(event: AgentEventRecord) { events.add(event) }
        override suspend fun getEvents(runId: String): List<AgentEventRecord> = events.filter { it.runId == runId }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun clearAll() { runs.clear(); steps.clear(); events.clear() }
    }
}
