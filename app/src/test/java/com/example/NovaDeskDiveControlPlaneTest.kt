package com.example

import com.example.agent.AgentErrorClassifier
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.control.ActionDispatchState
import com.example.agent.control.ActionKind
import com.example.agent.control.ActionVerificationState
import com.example.agent.control.AdmissionContext
import com.example.agent.control.AdmissionVerdict
import com.example.agent.control.AgentActionAdmission
import com.example.agent.control.AgentExecutionController
import com.example.agent.control.AgentTaskVerifier
import com.example.agent.control.AndroidAgentMotor
import com.example.agent.control.AndroidAgentObservation
import com.example.agent.control.CapabilityAssessment
import com.example.agent.control.CapabilityNegotiator
import com.example.agent.control.ControlPlaneProposal
import com.example.agent.control.ControlPlaneTaskState
import com.example.agent.control.ControllerProposalSource
import com.example.agent.control.MotorBackend
import com.example.agent.control.MotorDispatchResult
import com.example.agent.control.ObservationProvider
import com.example.agent.control.RuntimeCapabilitySnapshot
import com.example.agent.control.RuntimeCapabilityState
import com.example.agent.control.TaskLedger
import com.example.automation.AccessibleNode
import com.example.automation.NodeBounds
import com.example.automation.UiScreenSnapshot
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ActivityLog
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.tools.DefaultToolDispatcher
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaDeskDiveControlPlaneTest {

    private fun obs(
        id: String,
        pkg: String = "com.whatsapp",
        text: String = "Ahmed",
        capturedAt: Long = 1_000L,
        nodeId: String = "n1",
        clickable: Boolean = true,
        editable: Boolean = false
    ): AndroidAgentObservation {
        val snap = UiScreenSnapshot(
            packageName = pkg,
            activityName = "$pkg.MainActivity",
            root = AccessibleNode(
                nodeId = nodeId,
                packageName = pkg,
                className = if (editable) "android.widget.EditText" else "android.widget.Button",
                text = text,
                bounds = NodeBounds(10, 10, 100, 100),
                isClickable = clickable,
                isEditable = editable,
                isEnabled = true,
                isVisible = true
            ),
            timestampMs = capturedAt
        )
        return AndroidAgentObservation.fromUiSnapshot(snap, observationId = id, nowMs = capturedAt)
    }

    private fun caps(
        a11yState: RuntimeCapabilityState = RuntimeCapabilityState.AVAILABLE_WITH_LIMITATIONS,
        shizukuState: RuntimeCapabilityState = RuntimeCapabilityState.UNSUPPORTED
    ) = RuntimeCapabilitySnapshot(
        accessibility = CapabilityAssessment(
            capabilityId = "accessibility",
            state = a11yState,
            permissionGranted = a11yState.isExecutable || a11yState == RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION,
            serviceEnabled = a11yState.isExecutable || a11yState == RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION,
            serviceConnected = a11yState.isExecutable,
            backendExecutable = a11yState.isExecutable,
            summary = "a11y=${a11yState.name}",
            setupAction = if (!a11yState.isExecutable) "Enable Accessibility" else null
        ),
        shizuku = CapabilityAssessment(
            capabilityId = "shizuku",
            state = shizukuState,
            permissionGranted = shizukuState.isExecutable,
            serviceEnabled = shizukuState.isExecutable,
            serviceConnected = shizukuState.isExecutable,
            backendExecutable = shizukuState.isExecutable,
            summary = "shizuku=${shizukuState.name}"
        ),
        safStorage = CapabilityAssessment("saf_storage", RuntimeCapabilityState.AVAILABLE, true, true, true, true, "ok"),
        notifications = CapabilityAssessment("post_notifications", RuntimeCapabilityState.AVAILABLE, true, true, true, true, "ok"),
        androidApiLevel = 33,
        capturedAtMs = 1_000L
    )

    @Test
    fun plannerProposal_isNotTreatedAsExecution_whenRejectedByAdmission() = runTest {
        var dispatchedCount = 0
        val motor = object : AndroidAgentMotor {
            override suspend fun dispatch(proposal: ControlPlaneProposal, observation: AndroidAgentObservation?, executionContext: ToolExecutionContext): MotorDispatchResult {
                dispatchedCount++
                return MotorDispatchResult(ActionDispatchState.DISPATCHED, MotorBackend.ACCESSIBILITY_NODE, "clicked")
            }
        }
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("obs_1", pkg = "com.whatsapp") },
            motor = motor,
            capabilityNegotiator = object : CapabilityNegotiator { override fun assess() = caps() },
            settleFn = {},
            clockFn = { 1_500L }
        )
        val result = controller.runAutonomousTask(
            objective = "Run forbidden shell command",
            proposalSource = object : ControllerProposalSource {
                override suspend fun nextProposal(taskId: String, generation: Int, observation: AndroidAgentObservation, ledger: TaskLedger): ControlPlaneProposal {
                    return ControlPlaneProposal("p1", taskId, "s1", generation, observation.observationId, "exec_shell", "run shell")
                }
            }
        )
        assertEquals(0, dispatchedCount)
        assertEquals(ControlPlaneTaskState.BLOCKED, result.finalState)
        assertEquals(0, result.completedSteps)
    }

    @Test
    fun staleObservation_andChangedObservationId_cannotAuthorizeActions() {
        val admission = AgentActionAdmission(observationMaxAgeMs = 5_000L)
        val ledger = TaskLedger("t1", "tap send", createdAtMs = 1_000L)
        val proposal = ControlPlaneProposal(
            proposalId = "p1",
            taskId = "t1",
            stepId = "s1",
            generation = 1,
            observationId = "obs_old",
            toolId = "ui_automation",
            description = "Tap button",
            arguments = mapOf("action" to "click", "exact_text" to "OK"),
            requiresObservation = true
        )

        val staleObs = obs("obs_old", capturedAt = 1_000L)
        val staleDecision = admission.evaluate(
            proposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, staleObs, caps(), ledger, 0, 10, 0, 60_000L, nowMs = 10_000L)
        )
        assertEquals(AdmissionVerdict.REOBSERVE, staleDecision.verdict)
        assertEquals("observation_stale", staleDecision.ruleId)

        val freshDifferentObs = obs("obs_new", capturedAt = 9_500L)
        val mismatchDecision = admission.evaluate(
            proposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, freshDifferentObs, caps(), ledger, 0, 10, 0, 60_000L, nowMs = 10_000L)
        )
        assertEquals(AdmissionVerdict.REOBSERVE, mismatchDecision.verdict)
        assertEquals("observation_id_mismatch", mismatchDecision.ruleId)

        val wrongGenProposal = proposal.copy(generation = 0, observationId = "obs_new")
        val genDecision = admission.evaluate(
            wrongGenProposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, freshDifferentObs, caps(), ledger, 0, 10, 0, 60_000L, nowMs = 10_000L)
        )
        assertEquals(AdmissionVerdict.REJECT, genDecision.verdict)
        assertEquals("stale_generation", genDecision.ruleId)
    }

    @Test
    fun wrongForegroundPackage_blocksActionWithReplan() {
        val admission = AgentActionAdmission()
        val ledger = TaskLedger("t1", "send whatsapp", createdAtMs = 1_000L)
        val currentObs = obs("obs_1", pkg = "com.android.settings", capturedAt = 2_000L)
        val proposal = ControlPlaneProposal(
            proposalId = "p1",
            taskId = "t1",
            stepId = "s1",
            generation = 1,
            observationId = "obs_1",
            toolId = "ui_automation",
            description = "Tap Send in WhatsApp",
            arguments = mapOf("action" to "click", "exact_text" to "Send"),
            targetPackage = "com.whatsapp",
            requiresObservation = true
        )
        val decision = admission.evaluate(
            proposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, currentObs, caps(), ledger, 0, 10, 0, 60_000L, nowMs = 2_100L)
        )
        assertEquals(AdmissionVerdict.REPLAN, decision.verdict)
        assertEquals("wrong_foreground_package", decision.ruleId)
    }

    @Test
    fun successfulAccessibilityDispatch_withoutExpectedState_isNotVerified() {
        val pre = obs("obs_1", pkg = "com.whatsapp", text = "Send")
        val post = obs("obs_2", pkg = "com.whatsapp", text = "Send")
        val proposal = ControlPlaneProposal(
            proposalId = "p1",
            taskId = "t1",
            stepId = "s1",
            generation = 1,
            observationId = "obs_1",
            toolId = "ui_automation",
            description = "Tap Send",
            arguments = mapOf("action" to "click", "exact_text" to "Send"),
            isFinalCommit = true,
            expectedTextAfter = "Message sent"
        )
        val dispatch = MotorDispatchResult(
            dispatchState = ActionDispatchState.DISPATCHED,
            backend = MotorBackend.ACCESSIBILITY_NODE,
            executedActionSummary = "Dispatched click on Send"
        )
        val ver = AgentTaskVerifier.verifyAction(proposal, dispatch, pre, post, appSettled = true, nowMs = 2_000L)
        assertEquals(ActionVerificationState.UNVERIFIED, ver.state)
        assertFalse(ver.finalCommitVerified)
        assertTrue(ver.actionDispatched)
        assertFalse(ver.expectedStateObserved)
    }

    @Test
    fun partialTextComposition_andMissingSendCommit_neverCompleteMessagingTask() = runTest {
        val pre = obs("obs_1", pkg = "com.whatsapp", text = "I'll be late", editable = true)
        val proposal = ControlPlaneProposal(
            proposalId = "p1",
            taskId = "t1",
            stepId = "s1",
            generation = 1,
            observationId = "obs_1",
            toolId = "device_actions",
            description = "Compose WhatsApp message",
            arguments = mapOf("action" to "compose_whatsapp", "target" to "Ahmed", "body" to "I'll be late"),
            actionKind = ActionKind.COMPOSE_DRAFT
        )
        val dispatch = MotorDispatchResult(
            dispatchState = ActionDispatchState.DISPATCHED,
            backend = MotorBackend.INTENT_HANDOFF,
            executedActionSummary = "Opened draft in WhatsApp",
            evidence = mapOf(ExecutionMethod.MESSAGE_SENT_KEY to "false")
        )
        val ver = AgentTaskVerifier.verifyAction(proposal, dispatch, pre, pre, appSettled = true, nowMs = 2_000L)
        assertEquals(ActionVerificationState.UNVERIFIED, ver.state)
        assertFalse(ver.finalCommitVerified)
        assertTrue(ver.requiresUserAction)

        // Missing Send commit produces PARTIAL even when prep step completed
        val ledger = TaskLedger("t1", "Send WhatsApp to Ahmed saying I'll be late", createdAtMs = 1_000L)
        ledger.setPlannedSteps(listOf("s1"), 1, requiresFinalCommit = true)
        ledger.recordAction(
            com.example.agent.control.LedgerActionEntry(
                "t1", "s1", "p1", 1, "obs_1", "obs_2", ActionKind.OPEN_APP, "open", "WhatsApp",
                MotorBackend.INTENT_HANDOFF, AdmissionVerdict.ALLOW, "ok",
                ActionDispatchState.DISPATCHED, ActionVerificationState.VERIFIED, "opened", true, 1_500L
            )
        )
        ledger.markStepCompleted("s1", isFinalCommitStep = false, verified = true)
        val (taskState, verState) = AgentTaskVerifier.verifyTaskCompletion(ledger, finalCommitRequired = true)
        assertEquals(ControlPlaneTaskState.PARTIAL, taskState)
        assertEquals(ActionVerificationState.UNVERIFIED, verState)
    }

    @Test
    fun dispatchedSendAction_reobservesAndVerifies_whenApproved() = runTest {
        var obsIdx = 0
        val observations = listOf(
            obs("obs_pre", pkg = "com.whatsapp", text = "I'll be late", capturedAt = 1_000L),
            obs("obs_post", pkg = "com.whatsapp", text = "Delivered I'll be late", capturedAt = 1_300L)
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { observations[(obsIdx++).coerceAtMost(observations.lastIndex)] },
            motor = object : AndroidAgentMotor {
                override suspend fun dispatch(proposal: ControlPlaneProposal, observation: AndroidAgentObservation?, executionContext: ToolExecutionContext): MotorDispatchResult {
                    return MotorDispatchResult(
                        dispatchState = ActionDispatchState.DISPATCHED,
                        backend = MotorBackend.CROSS_APP_ADAPTER,
                        executedActionSummary = "Sent message to Ahmed",
                        evidence = mapOf(
                            "workflow_stage_code" to "MESSAGE_SENT",
                            ExecutionMethod.VERIFIED_KEY to "true",
                            ExecutionMethod.MESSAGE_SENT_KEY to "true"
                        )
                    )
                }
            },
            capabilityNegotiator = object : CapabilityNegotiator { override fun assess() = caps() },
            settleFn = {},
            clockFn = { 1_300L }
        )

        val proposal = ControlPlaneProposal(
            proposalId = "p_send",
            taskId = "t_send",
            stepId = "s_send",
            generation = 1,
            observationId = "obs_pre",
            toolId = "cross_app_workflow",
            description = "Send WhatsApp message to Ahmed",
            arguments = mapOf("action" to "send_message", "target_app" to "WhatsApp", "contact" to "Ahmed", "body" to "I'll be late"),
            actionKind = ActionKind.SEND_COMMIT,
            isFinalCommit = true,
            requiresUserConfirmation = true,
            currentFingerprint = "fp_exact_ahmed_late"
        )

        // First call pauses for confirmation (WAITING_FOR_USER != completed!)
        val paused = controller.runAutonomousTask(
            objective = "Send WhatsApp to Ahmed",
            taskId = "t_send",
            requiresFinalCommit = true,
            proposalSource = object : ControllerProposalSource {
                override suspend fun nextProposal(taskId: String, generation: Int, observation: AndroidAgentObservation, ledger: TaskLedger): ControlPlaneProposal? {
                    return if (ledger.getCompletedStepIds().isEmpty()) proposal else null
                }
            }
        )
        assertEquals(ControlPlaneTaskState.WAITING_FOR_USER, paused.finalState)
        assertFalse(paused.finalState.isTerminal)
        assertEquals(AgentTaskState.WAITING_FOR_USER_INTERACTION, paused.finalState.toPersistedTaskState())

        // User approves exact fingerprint -> resume succeeds & verifies with pre/post observation lineage
        controller.recordUserConfirmation("t_send", "s_send", approved = true, fingerprint = "fp_exact_ahmed_late")
        val done = controller.runAutonomousTask(
            objective = "Send WhatsApp to Ahmed",
            taskId = "t_send",
            requiresFinalCommit = true,
            proposalSource = object : ControllerProposalSource {
                override suspend fun nextProposal(taskId: String, generation: Int, observation: AndroidAgentObservation, ledger: TaskLedger): ControlPlaneProposal? {
                    return if (ledger.getCompletedStepIds().isEmpty()) proposal.copy(observationId = observation.observationId) else null
                }
            }
        )
        assertEquals("state=${done.finalState} summary=${done.summary}\n${done.diagnosticsTrace}", ControlPlaneTaskState.COMPLETED_VERIFIED, done.finalState)
        assertTrue(done.finalCommitVerified)
        assertEquals("obs_post", done.latestObservationId)
        assertTrue(done.diagnosticsTrace.contains("obs=obs_pre->obs_post") || done.diagnosticsTrace.contains("obs=obs_post->obs_post"))
    }

    @Test
    fun completedUnverified_neverBecomesCompletedVerified() {
        assertNotEquals(ControlPlaneTaskState.COMPLETED_VERIFIED, ControlPlaneTaskState.COMPLETED_UNVERIFIED)
        assertEquals(AgentTaskState.PARTIALLY_COMPLETED, ControlPlaneTaskState.COMPLETED_UNVERIFIED.toPersistedTaskState())
        assertEquals(AgentVerificationStatus.COMPLETED_UNVERIFIED, ControlPlaneTaskState.COMPLETED_UNVERIFIED.toVerificationStatus())

        val ledger = TaskLedger("t1", "open app", createdAtMs = 1_000L)
        ledger.setPlannedSteps(listOf("s1"), 1, requiresFinalCommit = false)
        ledger.recordAction(
            com.example.agent.control.LedgerActionEntry(
                "t1", "s1", "p1", 1, "obs_1", "obs_2", ActionKind.OPEN_APP, "open", "Notes",
                MotorBackend.INTENT_HANDOFF, AdmissionVerdict.ALLOW, "ok",
                ActionDispatchState.DISPATCHED, ActionVerificationState.UNVERIFIED, "opened", true, 1_500L
            )
        )
        ledger.markStepCompleted("s1", isFinalCommitStep = false, verified = false)
        val (state, ver) = AgentTaskVerifier.verifyTaskCompletion(ledger, finalCommitRequired = false)
        assertEquals(ControlPlaneTaskState.COMPLETED_UNVERIFIED, state)
        assertEquals(ActionVerificationState.UNVERIFIED, ver)
    }

    @Test
    fun cancellation_andHumanTakeover_stopFutureActionsAndReleaseInputs() = runTest {
        var released = false
        var dispatched = 0
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("obs_1") },
            motor = object : AndroidAgentMotor {
                override suspend fun dispatch(proposal: ControlPlaneProposal, observation: AndroidAgentObservation?, executionContext: ToolExecutionContext): MotorDispatchResult {
                    dispatched++
                    return MotorDispatchResult(ActionDispatchState.DISPATCHED, MotorBackend.NATIVE_TOOL, "ok")
                }
                override suspend fun releaseHeldInputs() { released = true }
            },
            settleFn = {},
            clockFn = { 1_000L }
        )

        val proposal = ControlPlaneProposal("p1", "t_cancel", "s1", 1, "obs_1", "device_diagnostics", "check battery")
        // Trigger human takeover on first proposal before dispatch
        val resultTakeover = controller.runAutonomousTask(
            objective = "takeover test",
            taskId = "t_cancel",
            proposalSource = object : ControllerProposalSource {
                override suspend fun nextProposal(taskId: String, generation: Int, observation: AndroidAgentObservation, ledger: TaskLedger): ControlPlaneProposal {
                    controller.requestPause(taskId, humanTakeover = true)
                    return proposal
                }
            }
        )
        assertEquals(0, dispatched)
        assertEquals(ControlPlaneTaskState.PAUSED, resultTakeover.finalState)
        assertTrue(controller.requestCancel("t_cancel"))
        assertTrue(released)
    }

    @Test
    fun repeatedActions_andUncertainCommit_triggerLoopAndNoRetryGuards() {
        val admission = AgentActionAdmission(maxIdenticalAttempts = 2)
        val ledger = TaskLedger("t1", "tap disabled button", createdAtMs = 1_000L)
        val tapProposal = ControlPlaneProposal(
            "p1", "t1", "s1", 1, "obs_1", "ui_automation", "Tap Next",
            arguments = mapOf("action" to "click", "exact_text" to "Next"),
            requiresObservation = true
        )
        repeat(2) {
            ledger.recordAction(
                com.example.agent.control.LedgerActionEntry(
                    "t1", "s1", "p_$it", 1, "obs_1", "obs_1", tapProposal.actionKind, tapProposal.actionSignature(),
                    "Next", MotorBackend.ACCESSIBILITY_NODE, AdmissionVerdict.ALLOW, "ok",
                    ActionDispatchState.DISPATCHED, ActionVerificationState.FAILED, "no change", false, 1_000L + it
                )
            )
        }
        val loopDecision = admission.evaluate(
            tapProposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, obs("obs_1"), caps(), ledger, 2, 10, 0, 60_000L, 1_500L)
        )
        assertEquals(AdmissionVerdict.REPLAN, loopDecision.verdict)
        assertTrue(loopDecision.loopDetected)

        // Uncertain final commit (e.g., WhatsApp Send) must NEVER be retried
        val sendProposal = ControlPlaneProposal(
            "p_send", "t1", "s2", 1, "obs_1", "cross_app_workflow", "Send msg",
            arguments = mapOf("action" to "send_message", "contact" to "Ahmed", "body" to "hi"),
            actionKind = ActionKind.SEND_COMMIT,
            isFinalCommit = true,
            currentFingerprint = "fp1",
            approvedFingerprint = "fp1"
        )
        ledger.recordAction(
            com.example.agent.control.LedgerActionEntry(
                "t1", "s2", "p_send_0", 1, "obs_1", "obs_2", sendProposal.actionKind, sendProposal.actionSignature(),
                "Ahmed", MotorBackend.CROSS_APP_ADAPTER, AdmissionVerdict.ALLOW, "ok",
                ActionDispatchState.UNCERTAIN, ActionVerificationState.UNCERTAIN, "uncertain", true, 1_600L
            )
        )
        val noRetryDecision = admission.evaluate(
            sendProposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, obs("obs_2"), caps(), ledger, 3, 10, 0, 60_000L, 1_700L)
        )
        assertEquals(AdmissionVerdict.BLOCKED_BY_POLICY, noRetryDecision.verdict)
        assertEquals("no_retry_uncertain_commit", noRetryDecision.ruleId)
    }

    @Test
    fun capabilityNegotiation_blocksDisconnectedAccessibility_accurately() {
        val admission = AgentActionAdmission()
        val ledger = TaskLedger("t1", "click button", createdAtMs = 1_000L)
        val proposal = ControlPlaneProposal(
            "p1", "t1", "s1", 1, "obs_1", "ui_automation", "Click Search",
            arguments = mapOf("action" to "click", "exact_text" to "Search"),
            requiresObservation = true
        )
        val disconnectedCaps = caps(a11yState = RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION)
        val decision = admission.evaluate(
            proposal,
            AdmissionContext("t1", ControlPlaneTaskState.OBSERVING, 1, obs("obs_1"), disconnectedCaps, ledger, 0, 10, 0, 60_000L, 1_100L)
        )
        assertEquals(AdmissionVerdict.BLOCKED_BY_CAPABILITY, decision.verdict)
        assertEquals("NEEDS_SERVICE_CONNECTION", decision.metadata["capability_state"])
    }

    @Test
    fun plannerSelectRelevantTools_andExecutionMethodAccessibility_andErrorDiagnostics() {
        val allTools = listOf(
            toolDef("device_diagnostics", "Battery and storage"),
            toolDef("cross_app_workflow", "Cross-app WhatsApp send"),
            toolDef("ui_automation", "Click and search on screen"),
            toolDef("file_management", "SAF folder files"),
            toolDef("media_control", "Music playback"),
            toolDef("browser_control", "Open web URLs"),
            toolDef("clipboard", "Copy paste clipboard"),
            toolDef("notifications", "Local notifications"),
            toolDef("shizuku_environment", "Shizuku ADB root")
        )
        val filtered = AgentPlanner.selectRelevantTools("Check my battery level", allTools)
        assertTrue(filtered.any { it.id == "device_diagnostics" })
        assertTrue(filtered.size < allTools.size)

        assertEquals(
            ExecutionMethod.ACCESSIBILITY_SERVICE,
            ExecutionMethod.fromEvidence("NovaAccessibilityService (Live Node Tree)")
        )

        val err401 = AgentErrorClassifier.classifyAiError(AiChatError.Unauthorized("HTTP 401 invalid key"))
        val err429 = AgentErrorClassifier.classifyAiError(AiChatError.RateLimited("HTTP 429 rate limited"))
        assertTrue(err401.message.contains("401") || err401.message.contains("Unauthorized", ignoreCase = true) || !err401.retryable)
        assertTrue(err429.retryable)
    }

    @Test
    fun taskLedger_redactsSecretsInExportedTrace() {
        val ledger = TaskLedger("t_sec", "Send key sk-supersecret12345678", createdAtMs = 1_000L)
        ledger.recordTransition(ControlPlaneTaskState.FAILED, "Bearer secret_token_abc", 1_100L)
        val trace = ledger.exportTrace()
        assertFalse(trace.contains("sk-supersecret12345678"))
        assertFalse(trace.contains("secret_token_abc"))
    }

    @Test
    fun agentExecutionLoop_integratesControlPlaneLineageIntoStepEvidence() = runTest {
        val repo = InMemoryAgentRepo()
        val fakeTool = object : ToolHandler {
            override val definition = toolDef("device_diagnostics", "Diagnostics")
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult =
                ToolResult(
                    toolId = "device_diagnostics",
                    success = true,
                    summary = "Battery 82%",
                    data = mapOf("battery" to "82%", ExecutionMethod.VERIFIED_KEY to "true")
                )
        }
        val engine = ToolExecutionEngine(
            handlers = listOf(fakeTool),
            permissionManager = object : ToolPermissionManager {
                override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
                override fun isPermissionGranted(permissionId: String): Boolean = true
                override fun getCapabilityNote(permissionId: String): String? = null
            },
            dispatcher = DefaultToolDispatcher(),
            activityRepository = object : ActivityRepository {
                override fun observeActivityLogs(): Flow<List<ActivityLog>> = emptyFlow()
                override suspend fun log(entry: ActivityLog) {}
                override suspend fun clearAll() {}
            }
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { obs("obs_loop_1", pkg = "com.aistudio.novaai.kqvtxm", text = "Battery") },
            motor = com.example.agent.control.NovaToolEngineMotor(engine),
            capabilityNegotiator = object : CapabilityNegotiator { override fun assess() = caps() },
            settleFn = {},
            clockFn = { 2_000L }
        )
        val run = AgentRun(id = "r1", goal = "Check battery", state = AgentTaskState.PLAN_READY)
        repo.upsertRun(run)
        repo.replaceSteps(
            "r1",
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = "r1",
                    orderIndex = 0,
                    description = "Read battery",
                    objective = "Battery",
                    toolId = "device_diagnostics",
                    arguments = mapOf("metric" to "battery"),
                    approvalStatus = AgentApprovalStatus.NOT_REQUIRED,
                    status = AgentStepStatus.PENDING
                )
            )
        )
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = AgentReplanner(
                providerFactory = com.example.ai.AiProviderFactory(),
                toolExecutionEngine = engine,
                planPlanner = AgentPlanner(
                    providerFactory = com.example.ai.AiProviderFactory(),
                    toolExecutionEngine = engine,
                    commandPlanner = com.example.tools.CommandPlanner(engine)
                ),
                planValidator = com.example.agent.AgentPlanValidator(engine)
            ),
            onAuditLog = { _, _, _, _, _ -> },
            controlPlaneController = controller
        )
        val finished = loop.runLoop("r1", AiProviderConfig(), null, { "" }, { false }, { false })
        assertNotNull(finished)
        assertEquals(AgentTaskState.COMPLETED, finished?.state)
        val step = repo.getSteps("r1").first()
        assertEquals("obs_loop_1", step.resultEvidence["cp_observation_pre"])
        assertEquals("obs_loop_1", step.resultEvidence["cp_observation_post"])
        assertEquals("DISPATCHED", step.resultEvidence["cp_dispatch_state"])
        assertEquals("VERIFIED", step.resultEvidence["cp_verification_state"])
        assertEquals("NATIVE_TOOL", step.resultEvidence["cp_backend"])
        assertNotNull(controller.exportDiagnosticsTrace("r1"))
    }

    private fun toolDef(id: String, desc: String) = ToolDefinition(
        id = id,
        name = id,
        description = desc,
        category = ToolCategory.SYSTEM_SETTINGS,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.LOW,
        requiresUserConfirmation = false,
        status = ToolImplementationStatus.OPERATIONAL,
        parameters = emptyList()
    )

    private class InMemoryAgentRepo : AgentRepository {
        private val runs = mutableMapOf<String, AgentRun>()
        private val steps = mutableMapOf<String, MutableList<AgentPlanStep>>()
        private val events = mutableListOf<AgentEventRecord>()
        override fun observeRuns(): Flow<List<AgentRun>> = emptyFlow()
        override fun observeRun(runId: String): Flow<AgentRun?> = emptyFlow()
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> = emptyFlow()
        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> = emptyFlow()
        override suspend fun getRun(runId: String): AgentRun? = runs[runId]
        override suspend fun getSteps(runId: String): List<AgentPlanStep> = steps[runId].orEmpty()
        override suspend fun getEvents(runId: String): List<AgentEventRecord> = events.filter { it.runId == runId }
        override suspend fun upsertRun(run: AgentRun) { runs[run.id] = run }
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
        override suspend fun deleteRun(runId: String) { runs.remove(runId); steps.remove(runId) }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun clearAll() { runs.clear(); steps.clear(); events.clear() }
    }
}
