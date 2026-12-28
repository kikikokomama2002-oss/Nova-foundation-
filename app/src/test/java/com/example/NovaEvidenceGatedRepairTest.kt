package com.example

import android.app.Application
import android.content.Intent
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentErrorClassifier
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentResultVerifier
import com.example.agent.control.ActionDispatchState
import com.example.agent.control.ActionKind
import com.example.agent.control.ActionVerificationState
import com.example.agent.control.AgentExecutionController
import com.example.agent.control.AgentTaskVerifier
import com.example.agent.control.AndroidAgentObservation
import com.example.agent.control.ClaimStepResult
import com.example.agent.control.ControlPlaneProposal
import com.example.agent.control.DurableExecutionState
import com.example.agent.control.ExecutionDispatchGateway
import com.example.agent.control.InMemoryExecutionJournalRepository
import com.example.agent.control.MotorBackend
import com.example.agent.control.MotorDispatchResult
import com.example.agent.control.NovaToolEngineMotor
import com.example.agent.control.ObservationProvider
import com.example.agent.control.PersistedNoProgressState
import com.example.agent.control.RoomExecutionJournalRepository
import com.example.ai.AiProviderFactory
import com.example.app.NovaAppContainer
import com.example.automation.AccessibilitySelfTestReport
import com.example.automation.AccessibilitySelfTestRunner
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.tools.AppDiscoveryEngine
import com.example.automation.NodeBounds
import com.example.automation.NotesIntegrationAdapter
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.automation.WhatsAppSendState
import com.example.automation.WhatsAppSendWorkflow
import com.example.data.local.NovaDatabase
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.ChatMessage
import com.example.domain.model.Conversation
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.MemoryRecord
import com.example.domain.model.NovaTask
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ToolStepStatus
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.TaskRepository
import com.example.domain.repository.ToolExecutionRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.presentation.tasks.TasksViewModel
import com.example.presentation.tools.ToolsViewModel
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaEvidenceGatedRepairTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var app: Application

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        app = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun gatewayDispatch_recordsClaim_andBlocksSensitiveWithoutExplicitConsent() = runTest {
        val calls = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("safe_read", ToolRiskLevel.LOW) {
                    calls.incrementAndGet()
                    ToolResult("safe_read", true, "Read OK", mapOf("value" to "42"))
                },
                fakeHandler("cross_app_workflow", ToolRiskLevel.HIGH, requiresConfirm = true) {
                    calls.incrementAndGet()
                    ToolResult("cross_app_workflow", true, "Sent", mapOf("verified" to "false"))
                }
            )
        )
        val journal = InMemoryExecutionJournalRepository()
        val mutex = Mutex()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = mutex,
            journalRepository = journal,
            hasLiveObservationProvider = false
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, mutex)

        val blocked = gateway.dispatchToolAction(
            request = ToolExecutionRequest(
                toolId = "cross_app_workflow",
                parameters = mapOf("action" to "send_message", "body" to "Hello"),
                requestedByConversationId = null,
                userConfirmed = false,
                context = ToolExecutionContext(source = "CHAT_MANUAL_TOOL")
            ),
            sourceTag = ExecutionDispatchGateway.SOURCE_CHAT_MANUAL,
            taskId = "t_chat_1",
            stepId = "s_send"
        )
        assertTrue(blocked is ToolExecutionResult.NeedsConfirmation)
        assertEquals(0, calls.get())

        val ok = gateway.dispatchToolAction(
            request = ToolExecutionRequest(
                toolId = "safe_read",
                parameters = emptyMap(),
                requestedByConversationId = null,
                userConfirmed = false,
                context = ToolExecutionContext(source = ExecutionDispatchGateway.SOURCE_CHAT_AUTO_LOW_RISK)
            ),
            sourceTag = ExecutionDispatchGateway.SOURCE_CHAT_AUTO_LOW_RISK,
            taskId = "t_chat_2",
            stepId = "s_read"
        )
        assertTrue(ok is ToolExecutionResult.Succeeded)
        assertEquals(1, calls.get())
        val claims = journal.getClaimsForTask("t_chat_2")
        assertEquals(1, claims.size)
        assertEquals(ExecutionDispatchGateway.SOURCE_CHAT_AUTO_LOW_RISK, claims.first().sourceTag)
    }

    @Test
    fun toolsViewModel_usesGateway_andFailsClosedWhenGatewayMissing() = runTest {
        val calls = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("safe_read", ToolRiskLevel.LOW) {
                    calls.incrementAndGet()
                    ToolResult("safe_read", true, "Read OK", mapOf("value" to "7"))
                }
            )
        )
        val prefs = FakePreferencesRepository()
        val permRepo = FakePermissionRepository()

        val noGatewayVm = ToolsViewModel(engine, permRepo, prefs, dispatchGateway = null)
        noGatewayVm.openRunDialog(engine.findTool("safe_read")!!)
        noGatewayVm.executeActiveTool(userConfirmed = false)
        advanceUntilIdle()
        assertEquals(0, calls.get())
        assertTrue(noGatewayVm.uiState.value.lastResult is ToolExecutionResult.Failed)

        val journal = InMemoryExecutionJournalRepository()
        val mutex = Mutex()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = mutex,
            journalRepository = journal
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, mutex)
        val vm = ToolsViewModel(engine, permRepo, prefs, dispatchGateway = gateway)
        vm.openRunDialog(engine.findTool("safe_read")!!)
        vm.executeActiveTool(userConfirmed = false)
        advanceUntilIdle()
        assertEquals(1, calls.get())
        assertTrue(vm.uiState.value.lastResult is ToolExecutionResult.Succeeded)
    }

    @Test
    fun tasksViewModel_nullControllerFallback_doesNotBypassGateway() = runTest {
        val calls = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("safe_read", ToolRiskLevel.LOW) {
                    calls.incrementAndGet()
                    ToolResult("safe_read", true, "Done", mapOf("ok" to "true"))
                }
            )
        )
        val taskRepo = FakeTaskRepository()
        val stepRepo = FakeToolExecutionRepository()
        val task = NovaTask(
            id = "task_1",
            title = "Read check",
            description = "Check",
            status = TaskStatus.AWAITING_APPROVAL,
            category = "GENERAL",
            createdAt = 1L,
            updatedAt = 1L
        )
        val step = ToolExecutionStep(
            id = "st_1",
            taskId = "task_1",
            stepIndex = 0,
            toolId = "safe_read",
            toolName = "Safe Read",
            argumentsJson = "{}",
            riskLevel = ToolRiskLevel.LOW,
            requiresApproval = false,
            status = ToolStepStatus.PENDING
        )
        taskRepo.upsertTask(task)
        stepRepo.upsertSteps(listOf(step))

        val blockedVm = TasksViewModel(
            taskRepository = taskRepo,
            toolExecutionRepository = stepRepo,
            toolExecutionEngine = engine,
            agentOrchestrator = null,
            dispatchGateway = null
        )
        blockedVm.approveAndExecuteTask("task_1")
        advanceUntilIdle()
        assertEquals(0, calls.get())

        taskRepo.upsertTask(task)
        stepRepo.upsertSteps(listOf(step))
        val journal = InMemoryExecutionJournalRepository()
        val mutex = Mutex()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = mutex,
            journalRepository = journal
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, mutex)
        val vm = TasksViewModel(
            taskRepository = taskRepo,
            toolExecutionRepository = stepRepo,
            toolExecutionEngine = engine,
            agentOrchestrator = null,
            dispatchGateway = gateway
        )
        vm.approveAndExecuteTask("task_1")
        advanceUntilIdle()
        assertEquals(1, calls.get())
        assertTrue(journal.getClaimsForTask("task_1").any { it.sourceTag == ExecutionDispatchGateway.SOURCE_TASKS_QUEUE })
    }

    @Test
    fun settingsSelfTest_usesGatewaySerializedDiagnosticPolicy() = runTest {
        val journal = InMemoryExecutionJournalRepository()
        val mutex = Mutex()
        val engine = fakeEngine(emptyList())
        val bridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { false },
            enabledChecker = { false },
            selfTestRunnerProvider = {
                AccessibilitySelfTestRunner(
                    context = app,
                    bridge = AccessibilityUiAutomationBridge(app, { null }, { false }, { false }),
                    delayFn = {}
                )
            }
        )
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = mutex,
            journalRepository = journal
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, mutex, uiAutomationBridge = bridge)

        val report: AccessibilitySelfTestReport = gateway.runAccessibilitySelfTest()
        assertFalse(report.passed)
        assertTrue(report.summary.isNotBlank())
        assertFalse(mutex.isLocked)
    }

    @Test
    fun productionContainer_wiresSharedGatewayAndJournal() {
        val container = NovaAppContainer(app)
        assertNotNull(container.executionDispatchGateway)
        assertNotNull(container.agentOrchestrator.controlPlaneController)
        assertTrue(container.agentOrchestrator.controlPlaneController === container.executionDispatchGateway.controller)
        assertTrue(container.executionJournalRepository is RoomExecutionJournalRepository)
        assertNotNull(container.agentOrchestrator.controlPlaneController?.journalRepository)
    }

    @Test
    fun concurrentEntryPoints_cannotOverlapUnderSharedDispatchMutex() = runTest {
        val inFlight = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)

        val engine = fakeEngine(
            listOf(
                fakeHandler("slow_ui", ToolRiskLevel.LOW) {
                    val now = inFlight.incrementAndGet()
                    maxObservedConcurrency.accumulateAndGet(now, ::maxOf)
                    delay(40L)
                    inFlight.decrementAndGet()
                    ToolResult("slow_ui", true, "OK", mapOf("verified" to "true"))
                }
            )
        )
        val sharedMutex = Mutex()
        val journal = InMemoryExecutionJournalRepository()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = sharedMutex,
            journalRepository = journal,
            settleFn = {},
            hasLiveObservationProvider = false
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, sharedMutex)

        val a = async {
            gateway.dispatchToolAction(
                request = ToolExecutionRequest("slow_ui", emptyMap(), requestedByConversationId = null, context = ToolExecutionContext(source = "CHAT_MANUAL_TOOL")),
                sourceTag = ExecutionDispatchGateway.SOURCE_CHAT_MANUAL,
                taskId = "conc_1",
                stepId = "s1"
            )
        }
        val b = async {
            controller.executeAuthoritativeStep(
                taskId = "conc_2",
                objective = "Step 2",
                proposal = ControlPlaneProposal(
                    proposalId = "p2",
                    taskId = "conc_2",
                    stepId = "s2",
                    generation = 1,
                    observationId = null,
                    toolId = "slow_ui",
                    description = "Slow UI 2",
                    actionKind = ActionKind.SYSTEM_READ,
                    requiresObservation = false
                ),
                executionContext = ToolExecutionContext(source = "AGENT_CONTROLLER"),
                settleDelayMs = 0L
            )
        }
        a.await()
        b.await()
        assertEquals(1, maxObservedConcurrency.get())
    }

    @Test
    fun doubleApproval_producesOneDispatch_andPersistsExplicitGrant() = runTest {
        val dispatchCount = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("cross_app_workflow", ToolRiskLevel.HIGH, requiresConfirm = true) {
                    dispatchCount.incrementAndGet()
                    ToolResult(
                        "cross_app_workflow",
                        true,
                        "Saved note",
                        mapOf(
                            "verified" to "true",
                            "workflow_stage_code" to "CONTENT_SAVED",
                            "ui_transitions_count" to "2",
                            "persistence_evidence" to "note_saved"
                        )
                    )
                }
            )
        )
        val agentRepo = FakeAgentRepository()
        val journal = InMemoryExecutionJournalRepository()
        val orchestrator = createTestOrchestrator(engine, agentRepo, journal)
        val runId = "run_dbl_approve"
        agentRepo.upsertRun(
            AgentRun(
                id = runId,
                goal = "Save note",
                state = AgentTaskState.WAITING_FOR_APPROVAL,
                planVersion = 1,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        agentRepo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = runId,
                    orderIndex = 0,
                    description = "Save note",
                    objective = "Save note",
                    toolId = "cross_app_workflow",
                    arguments = mapOf("action" to "create_note_direct", "body" to "hello"),
                    expectedResult = "Note saved",
                    riskLevel = ToolRiskLevel.HIGH,
                    approvalStatus = AgentApprovalStatus.PENDING,
                    status = AgentStepStatus.WAITING_FOR_APPROVAL,
                    planVersion = 1
                )
            )
        )

        orchestrator.approveStep(runId, "s1", AiProviderConfig(), apiKey = null)
        orchestrator.approveStep(runId, "s1", AiProviderConfig(), apiKey = null)

        assertEquals(1, dispatchCount.get())
        val grants = journal.getGrantsForTask(runId)
        assertEquals(1, grants.size)
        assertTrue(grants.first().explicitUserConsent)
        assertTrue(grants.first().expiresAtMs > grants.first().createdAtMs)
    }

    @Test
    fun approvalOfUncertainCommit_reconcilesInsteadOfRedispatching() = runTest {
        val dispatchCount = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("cross_app_workflow", ToolRiskLevel.HIGH, requiresConfirm = true) {
                    dispatchCount.incrementAndGet()
                    ToolResult("cross_app_workflow", true, "Sent", mapOf("verified" to "true"))
                }
            )
        )
        val agentRepo = FakeAgentRepository()
        val journal = InMemoryExecutionJournalRepository()
        val orchestrator = createTestOrchestrator(engine, agentRepo, journal)
        val runId = "run_uncertain_approve"
        agentRepo.upsertRun(
            AgentRun(
                id = runId,
                goal = "Send message",
                state = AgentTaskState.WAITING_FOR_APPROVAL,
                planVersion = 1,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        agentRepo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep(
                    stepId = "s_send",
                    runId = runId,
                    orderIndex = 0,
                    description = "Send WhatsApp message",
                    objective = "Send",
                    toolId = "cross_app_workflow",
                    arguments = mapOf("action" to "send_message", "body" to "hi"),
                    expectedResult = "Message sent",
                    riskLevel = ToolRiskLevel.HIGH,
                    approvalStatus = AgentApprovalStatus.PENDING,
                    status = AgentStepStatus.WAITING_FOR_APPROVAL,
                    planVersion = 1
                )
            )
        )
        val claim = journal.claimStepAtomically(
            taskId = runId,
            stepId = "s_send",
            planVersion = 1,
            sourceTag = "AGENT_CONTROLLER",
            actionKind = ActionKind.SEND_COMMIT,
            toolId = "cross_app_workflow",
            argFingerprint = "fp",
            targetIdentity = "Alice",
            approvalGrantId = null,
            preObservationId = "obs_1",
            isFinalCommit = true,
            nowMs = 10L
        )
        val claimId = (claim as ClaimStepResult.Claimed).claim.claimId
        journal.transitionClaim(claimId, DurableExecutionState.ADMITTED, DurableExecutionState.DISPATCHED, nowMs = 11L)

        val result = orchestrator.approveStep(runId, "s_send", AiProviderConfig(), apiKey = null)
        assertEquals(0, dispatchCount.get())
        assertEquals(AgentTaskState.WAITING_FOR_USER_INTERACTION, result?.state)
        assertEquals(DurableExecutionState.UNCERTAIN.name, journal.getClaimsForTask(runId).first().state)
        assertTrue(journal.getClaimsForTask(runId).first().doNotRetry)
    }

    @Test
    fun timeoutOnFinalCommit_isNotRetryable() {
        val timedOut = AgentErrorClassifier.classifyToolResult(
            result = ToolExecutionResult.TimedOut("cross_app_workflow", 10_000L),
            attempt = 0,
            isFinalCommit = true
        )
        assertFalse(timedOut.retryable)

        val failedTimeout = AgentErrorClassifier.classifyToolResult(
            result = ToolExecutionResult.Failed("Timeout", ToolErrorType.TIMEOUT),
            attempt = 0,
            isFinalCommit = true
        )
        assertFalse(failedTimeout.retryable)
    }

    @Test
    fun uncertainVerification_doesNotCompleteStep_andBlocksDependents() = runTest {
        val dependentExecuted = AtomicInteger(0)
        val engine = fakeEngine(
            listOf(
                fakeHandler("cross_app_workflow", ToolRiskLevel.HIGH, requiresConfirm = true) {
                    ToolResult(
                        "cross_app_workflow",
                        true,
                        "Send tap uncertain",
                        mapOf(
                            ExecutionMethod.MESSAGE_SENT_KEY to "uncertain",
                            "verified" to "false",
                            "do_not_retry" to "true"
                        )
                    )
                },
                fakeHandler("safe_follow_up", ToolRiskLevel.LOW) {
                    dependentExecuted.incrementAndGet()
                    ToolResult("safe_follow_up", true, "Follow up ran", mapOf("ok" to "true"))
                }
            )
        )
        val agentRepo = FakeAgentRepository()
        val journal = InMemoryExecutionJournalRepository()
        val runId = "run_uncertain_dep"
        val fp = engine.canonicalApprovalFingerprint("cross_app_workflow", mapOf("action" to "send_message", "body" to "yo"))
        agentRepo.upsertRun(
            AgentRun(
                id = runId,
                goal = "Send and follow up",
                state = AgentTaskState.PLAN_READY,
                planVersion = 1,
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        agentRepo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = runId,
                    orderIndex = 0,
                    description = "Send message",
                    objective = "Send",
                    toolId = "cross_app_workflow",
                    arguments = mapOf("action" to "send_message", "body" to "yo"),
                    expectedResult = "Sent",
                    riskLevel = ToolRiskLevel.HIGH,
                    approvalStatus = AgentApprovalStatus.APPROVED,
                    status = AgentStepStatus.PENDING,
                    resultEvidence = mapOf(AgentExecutionLoop.APPROVED_FINGERPRINT_KEY to fp),
                    planVersion = 1
                ),
                AgentPlanStep(
                    stepId = "s2",
                    runId = runId,
                    orderIndex = 1,
                    description = "Follow up",
                    objective = "Follow up",
                    toolId = "safe_follow_up",
                    dependsOn = listOf("s1"),
                    expectedResult = "Done",
                    riskLevel = ToolRiskLevel.LOW,
                    status = AgentStepStatus.PENDING,
                    planVersion = 1
                )
            )
        )

        val orchestrator = createTestOrchestrator(engine, agentRepo, journal)
        val result = orchestrator.resumeRun(runId, AiProviderConfig(), apiKey = null)

        assertEquals(0, dependentExecuted.get())
        assertEquals(AgentTaskState.WAITING_FOR_USER_INTERACTION, result?.state)
        val step1 = agentRepo.getSteps(runId).first { it.stepId == "s1" }
        assertEquals(AgentStepStatus.UNCERTAIN_AFTER_RESTART, step1.status)
        assertEquals(AgentVerificationStatus.UNVERIFIABLE, step1.verificationStatus)
    }

    @Test
    fun nonEmptyToolOutput_cannotIndependentlyVerifyFinalCommit() {
        val proposal = ControlPlaneProposal(
            proposalId = "p_fc",
            taskId = "t_fc",
            stepId = "s_fc",
            generation = 1,
            observationId = "obs_1",
            toolId = "file_management",
            description = "Write file",
            arguments = mapOf("action" to "write_text", "name" to "note.txt"),
            actionKind = ActionKind.FILE_WRITE,
            isFinalCommit = true
        )
        val dispatch = MotorDispatchResult(
            dispatchState = ActionDispatchState.DISPATCHED,
            backend = MotorBackend.NATIVE_TOOL,
            executedActionSummary = "Wrote file",
            mightHaveAlreadySucceeded = true,
            evidence = mapOf("result" to "ok", "file" to "note.txt")
        )
        val obs = AndroidAgentObservation.unavailable("none", 10L)
        val outcome = AgentTaskVerifier.verifyAction(proposal, dispatch, obs, obs, appSettled = true, nowMs = 20L)
        assertEquals(ActionVerificationState.UNVERIFIED, outcome.state)
        assertFalse(outcome.finalCommitVerified)
    }

    @Test
    fun completionCriteria_canFail_andBeUnverifiable() {
        val run = AgentRun(
            id = "r_crit",
            goal = "Verify criteria",
            state = AgentTaskState.VERIFYING,
            planVersion = 1,
            completionCriteria = listOf("crit_fail", "crit_missing"),
            createdAt = 1L,
            updatedAt = 1L
        )
        val verifiedStep = AgentPlanStep(
            stepId = "s1",
            runId = run.id,
            orderIndex = 0,
            description = "Check status",
            objective = "Check",
            toolId = "device_info",
            expectedResult = "OK",
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Checked",
            resultEvidence = mapOf("ok" to "true"),
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS,
            planVersion = 1
        )
        val failedReport = AgentResultVerifier.verify(
            run = run,
            steps = listOf(verifiedStep),
            criterionEvaluators = mapOf(
                "crit_fail" to AgentResultVerifier.CriterionEvaluator { _, _ -> AgentResultVerifier.CriterionEvaluation.FAILED }
            )
        )
        assertEquals(AgentVerificationStatus.FAILED, failedReport.status)
        assertEquals(false, failedReport.criteriaResults["crit_fail"])
        assertEquals(false, failedReport.criteriaResults["crit_missing"])

        val unvReport = AgentResultVerifier.verify(
            run = run.copy(completionCriteria = listOf("crit_missing")),
            steps = listOf(verifiedStep),
            criterionEvaluators = mapOf(
                "other_criterion" to AgentResultVerifier.CriterionEvaluator { _, _ -> AgentResultVerifier.CriterionEvaluation.SATISFIED }
            )
        )
        assertEquals(AgentVerificationStatus.UNVERIFIABLE, unvReport.status)
        assertEquals(false, unvReport.criteriaResults["crit_missing"])
    }

    @Test
    fun samsungNotes_unsavedText_neverSatisfiesSavedPersistenceCheck() {
        val adapter = NotesIntegrationAdapter(
            appDiscoveryEngine = AppDiscoveryEngine(app)
        )
        val pre = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "EditorActivity",
            root = AccessibleNode(
                "r0",
                "com.samsung.android.app.notes",
                "FrameLayout",
                children = listOf(
                    AccessibleNode(
                        "save",
                        "com.samsung.android.app.notes",
                        "Button",
                        text = "Save",
                        isClickable = true,
                        isEnabled = true,
                        isVisible = true
                    )
                )
            )
        )
        val postUnsaved = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "EditorActivity",
            root = AccessibleNode(
                "r1",
                "com.samsung.android.app.notes",
                "FrameLayout",
                children = listOf(
                    AccessibleNode("status", "com.samsung.android.app.notes", "TextView", text = "Unsaved changes", isVisible = true)
                )
            )
        )
        val checkUnsaved = adapter.evaluateNoteSavePersistence(pre, postUnsaved, "save", "marker_xyz")
        assertFalse(checkUnsaved.verified)
        assertTrue(checkUnsaved.evidence.contains("Negative save status", ignoreCase = true))

        val postNotSaved = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "EditorActivity",
            root = AccessibleNode(
                "r2",
                "com.samsung.android.app.notes",
                "FrameLayout",
                children = listOf(
                    AccessibleNode("status2", "com.samsung.android.app.notes", "TextView", text = "Note not saved", isVisible = true)
                )
            )
        )
        assertFalse(adapter.evaluateNoteSavePersistence(pre, postNotSaved, "save", "marker_xyz").verified)
    }

    @Test
    fun whatsApp_preExistingIdenticalBubble_doesNotSatisfyNewSendVerification() = runTest {
        val body = "Hello Alice"
        val preWithExisting = waScreen("Alice", composerText = body, existingBubbles = listOf(body))
        val postStillOnlyOne = waScreen("Alice", composerText = "", existingBubbles = listOf(body))
        val wf = WhatsAppSendWorkflow(intentLauncher = { _, _ -> Result.success(Unit) }, delayFn = {}, pollAttempts = 2, pollIntervalMs = 0L)

        val driver = MutableSnapDriver(mutableListOf(preWithExisting, postStillOnlyOne, postStillOnlyOne))
        val res = wf.execute(
            context = app,
            targetAppName = "WhatsApp",
            targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice",
            recipientAddress = "+15551234567",
            messageBody = body,
            targetResolved = true,
            userApprovedForSend = true,
            uiDriver = driver,
            intent = Intent(Intent.ACTION_VIEW),
            explicitComponent = null
        )
        assertFalse(res.verified)
        assertEquals(WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name, res.metadata["whatsapp_send_state"])
        assertEquals("uncertain", res.metadata[ExecutionMethod.MESSAGE_SENT_KEY])
        assertEquals("true", res.metadata["do_not_retry"])
        assertEquals(1, driver.clickedNodeIds.size)

        val postWithTwo = waScreen("Alice", composerText = "", existingBubbles = listOf(body, body))
        val okDriver = MutableSnapDriver(mutableListOf(preWithExisting, postWithTwo))
        val okRes = wf.execute(
            context = app,
            targetAppName = "WhatsApp",
            targetPackage = "com.whatsapp",
            recipientDisplayName = "Alice",
            recipientAddress = "+15551234567",
            messageBody = body,
            targetResolved = true,
            userApprovedForSend = true,
            uiDriver = okDriver,
            intent = Intent(Intent.ACTION_VIEW),
            explicitComponent = null
        )
        assertTrue(okRes.verified)
        assertEquals(WhatsAppSendState.SEND_VERIFIED.name, okRes.metadata["whatsapp_send_state"])
        assertTrue(okRes.summary.contains("delivery ticks are not verified", ignoreCase = true))
    }

    @Test
    fun roomMigration_10_to_11_preservesDataAndAddsJournalTables() = runTest {
        val dbName = "test_v10_to_v11_${System.nanoTime()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(app)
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
        val rawDb = helper.writableDatabase
        NovaDatabase.MIGRATION_1_2.migrate(rawDb)
        NovaDatabase.MIGRATION_2_3.migrate(rawDb)
        NovaDatabase.MIGRATION_3_4.migrate(rawDb)
        NovaDatabase.MIGRATION_4_5.migrate(rawDb)
        NovaDatabase.MIGRATION_5_6.migrate(rawDb)
        NovaDatabase.MIGRATION_6_7.migrate(rawDb)
        NovaDatabase.MIGRATION_7_8.migrate(rawDb)
        NovaDatabase.MIGRATION_8_9.migrate(rawDb)
        NovaDatabase.MIGRATION_9_10.migrate(rawDb)

        rawDb.execSQL("INSERT INTO conversations (id, title, providerType, modelId, createdAt, updatedAt, lastMessagePreview) VALUES ('conv_10', 'V10 Chat', 'GEMINI', 'gemini', 100, 200, 'hi')")
        rawDb.execSQL("INSERT INTO tasks (id, title, description, status, category, createdAt, updatedAt, isDemoData, errorDetail) VALUES ('task_10', 'Existing Task', 'Desc', 'AWAITING_APPROVAL', 'GENERAL', 100, 200, 0, NULL)")
        rawDb.execSQL("INSERT INTO agent_runs (id, goal, state, planVersion, planRationale, completionCriteriaJson, currentStepIndex, maxPlanSteps, maxIterations, maxRetriesPerStep, maxReplans, maxDurationMs, maxAiRequests, maxTotalTokens, maxEstimatedCostUsd, iterationsUsed, replansUsed, aiRequestsUsed, tokensUsed, estimatedCostUsd, elapsedMs, providerType, modelId, verificationStatus, finalReportSummary, stopReason, sourceConversationId, recoveredAfterRestart, createdAt, updatedAt) VALUES ('run_10', 'Goal 10', 'PAUSED', 1, 'Rat', '[]', 0, 6, 12, 1, 2, 120000, 10, 50000, 1.0, 1, 0, 1, 100, 0.01, 500, 'GEMINI', 'gemini', 'UNVERIFIED', NULL, NULL, 'conv_10', 0, 100, 200)")
        rawDb.execSQL("INSERT INTO scheduled_tasks (id, title, goalOrCommand, triggerType, status, intervalMinutes, initialDelayMinutes, requiresUnmeteredNetwork, requiresCharging, requiresBatteryNotLow, requiresApprovalBeforeExecution, dedupKey, workRequestId, nextRunAt, lastRunAt, lastRunSummary, lastError, lastAgentRunId, runCount, failureCount, createdAt, updatedAt) VALUES ('sched_10', 'Morning', 'Check', 'PERIODIC', 'SCHEDULED', 60, 0, 0, 0, 1, 0, 'morning_check', NULL, 99999, NULL, NULL, NULL, 'run_10', 1, 0, 100, 200)")
        rawDb.execSQL("PRAGMA user_version = 10")
        rawDb.close()

        val migrated = Room.databaseBuilder(app, NovaDatabase::class.java, dbName)
            .addMigrations(*NovaDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        assertEquals("conv_10", migrated.conversationDao().getConversation("conv_10")?.id)
        assertEquals("task_10", migrated.taskDao().getTask("task_10")?.id)
        assertEquals("run_10", migrated.agentRunDao().getRun("run_10")?.id)
        assertEquals("run_10", migrated.scheduledTaskDao().getById("sched_10")?.lastAgentRunId)

        val journal = RoomExecutionJournalRepository(
            migrated.executionClaimDao(),
            migrated.approvalGrantDao(),
            migrated.executionNoProgressDao()
        )
        val c1 = journal.claimStepAtomically("run_10", "s1", 1, "AGENT", ActionKind.SYSTEM_READ, "device_info", "fp1", "sys", null, "obs_1", false, 300L)
        assertTrue(c1 is ClaimStepResult.Claimed)
        val cDup = journal.claimStepAtomically("run_10", "s1", 1, "AGENT", ActionKind.SYSTEM_READ, "device_info", "fp1", "sys", null, "obs_1", false, 301L)
        assertTrue(cDup is ClaimStepResult.AlreadyExists)
        journal.saveNoProgressState(PersistedNoProgressState("run_10", consecutiveFailures = 2, lastStepErrorSignatures = mapOf("s1" to "err_sig"), updatedAtMs = 400L))
        assertEquals(2, journal.getNoProgressState("run_10")?.consecutiveFailures)

        migrated.close()
        app.deleteDatabase(dbName)
    }

    @Test
    fun startupRecovery_reconcilesDispatchedClaims_andBudgetExtensionAppliesImmediately() = runTest {
        val engine = fakeEngine(
            listOf(fakeHandler("safe_read", ToolRiskLevel.LOW) { ToolResult("safe_read", true, "OK", mapOf("v" to "1")) })
        )
        val journal = InMemoryExecutionJournalRepository()
        val claim = journal.claimStepAtomically(
            taskId = "r_crash",
            stepId = "s_commit",
            planVersion = 1,
            sourceTag = "AGENT_CONTROLLER",
            actionKind = ActionKind.SEND_COMMIT,
            toolId = "cross_app_workflow",
            argFingerprint = "fp",
            targetIdentity = "Alice",
            approvalGrantId = null,
            preObservationId = "obs_pre",
            isFinalCommit = true,
            nowMs = 1L
        )
        val id = (claim as ClaimStepResult.Claimed).claim.claimId
        journal.transitionClaim(id, DurableExecutionState.ADMITTED, DurableExecutionState.DISPATCHED, nowMs = 2L)

        val mutex = Mutex()
        val controller = AgentExecutionController(
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            motor = NovaToolEngineMotor(engine),
            executionMutex = mutex,
            journalRepository = journal
        )
        val gateway = ExecutionDispatchGateway(engine, controller, journal, mutex)
        assertEquals(1, gateway.reconcileOnStartup())
        val after = journal.getClaimsForTask("r_crash").single()
        assertEquals(DurableExecutionState.UNCERTAIN.name, after.state)
        assertTrue(after.doNotRetry)

        val agentRepo = FakeAgentRepository()
        val runId = "r_budget"
        agentRepo.upsertRun(
            AgentRun(
                id = runId,
                goal = "Read data",
                state = AgentTaskState.PAUSED,
                planVersion = 1,
                budgetLimits = AgentBudgetLimits(maxIterations = 1, maxAiRequests = 1),
                budgetUsage = AgentBudgetUsage(iterationsUsed = 1, aiRequestsUsed = 1),
                createdAt = 1L,
                updatedAt = 1L
            )
        )
        agentRepo.replaceSteps(
            runId,
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = runId,
                    orderIndex = 0,
                    description = "Read",
                    objective = "Read",
                    toolId = "safe_read",
                    expectedResult = "Done",
                    riskLevel = ToolRiskLevel.LOW,
                    status = AgentStepStatus.PENDING,
                    planVersion = 1
                )
            )
        )
        val orchestrator = createTestOrchestrator(engine, agentRepo, journal)
        val extended = orchestrator.extendBudgetAndResume(runId, AiProviderConfig(), apiKey = null)
        assertNotNull(extended)
        assertTrue(extended!!.budgetLimits.maxIterations > 1)
    }

    private fun waScreen(contact: String, composerText: String, existingBubbles: List<String>): UiScreenSnapshot {
        val children = mutableListOf<AccessibleNode>()
        children += AccessibleNode(
            nodeId = "hdr",
            packageName = "com.whatsapp",
            className = "android.widget.TextView",
            viewIdResourceName = "com.whatsapp:id/conversation_contact_name",
            text = contact,
            isVisible = true
        )
        existingBubbles.forEachIndexed { idx, txt ->
            children += AccessibleNode(
                nodeId = "b_$idx",
                packageName = "com.whatsapp",
                className = "android.widget.TextView",
                viewIdResourceName = "com.whatsapp:id/message_text",
                text = txt,
                bounds = NodeBounds(10, 100 + idx * 80, 400, 160 + idx * 80),
                isVisible = true
            )
        }
        children += AccessibleNode(
            nodeId = "entry",
            packageName = "com.whatsapp",
            className = "android.widget.EditText",
            viewIdResourceName = "com.whatsapp:id/entry",
            text = composerText,
            hintText = "Message",
            isEditable = true,
            isVisible = true
        )
        children += AccessibleNode(
            nodeId = "send_btn",
            packageName = "com.whatsapp",
            className = "android.widget.ImageButton",
            viewIdResourceName = "com.whatsapp:id/send",
            contentDescription = "Send",
            isClickable = true,
            isEnabled = true,
            isVisible = true
        )
        return UiScreenSnapshot(
            packageName = "com.whatsapp",
            activityName = "com.whatsapp.Conversation",
            root = AccessibleNode("root", "com.whatsapp", "FrameLayout", isVisible = true, children = children)
        )
    }

    private class MutableSnapDriver(
        private val snaps: MutableList<UiScreenSnapshot>,
        override val isConnected: Boolean = true
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeWA"
        override var lastActionError: String? = null
        val clickedNodeIds = mutableListOf<String>()
        private var idx = 0
        override suspend fun captureScreen(): UiScreenSnapshot? =
            snaps.getOrNull(idx.coerceAtMost(snaps.lastIndex))?.also { if (idx < snaps.lastIndex) idx++ }
        override suspend fun performClick(nodeId: String): Boolean {
            clickedNodeIds += nodeId
            return true
        }
        override suspend fun performSetText(nodeId: String, text: String): Boolean = true
        override suspend fun performFocus(nodeId: String): Boolean = true
        override suspend fun performImeEnter(nodeId: String): Boolean = true
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performHome(): Boolean = true
        override suspend fun performRecents(): Boolean = true
    }

    private fun createTestOrchestrator(
        engine: ToolExecutionEngine,
        agentRepo: FakeAgentRepository,
        journal: InMemoryExecutionJournalRepository
    ): AgentOrchestrator {
        val convRepo = FakeConversationRepository()
        val memRepo = FakeMemoryRepository()
        val actRepo = FakeActivityRepository()
        val factory = AiProviderFactory()
        val planner = CommandPlanner(engine)
        return AgentOrchestrator.createDefault(
            agentRepository = agentRepo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = planner,
            memoryRepository = memRepo,
            conversationRepository = convRepo,
            activityRepository = actRepo,
            observationProvider = ObservationProvider { AndroidAgentObservation.unavailable("test") },
            journalRepository = journal
        )
    }

    private fun fakeEngine(handlers: List<ToolHandler>): ToolExecutionEngine =
        ToolExecutionEngine(
            handlers = handlers,
            permissionManager = object : ToolPermissionManager {
                override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
                override fun isPermissionGranted(permissionId: String): Boolean = true
                override fun getCapabilityNote(permissionId: String): String? = null
            },
            activityRepository = FakeActivityRepository()
        )

    private fun fakeHandler(
        id: String,
        risk: ToolRiskLevel,
        requiresConfirm: Boolean = false,
        block: suspend (Map<String, String>) -> ToolResult
    ): ToolHandler = object : ToolHandler {
        override val definition = ToolDefinition(
            id = id,
            name = id,
            description = id,
            category = ToolCategory.DEVICE_INFORMATION,
            requiredPermissionIds = emptyList(),
            riskLevel = risk,
            requiresUserConfirmation = requiresConfirm,
            status = ToolImplementationStatus.OPERATIONAL,
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "action", false),
                ToolParameter("body", ToolParameterType.STRING, "body", false),
                ToolParameter("name", ToolParameterType.STRING, "name", false)
            )
        )
        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult = block(parameters)
    }

    private class FakeActivityRepository : ActivityRepository {
        private val logs = MutableStateFlow<List<ActivityLog>>(emptyList())
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = logs
        override suspend fun log(entry: ActivityLog) { logs.value = logs.value + entry }
        override suspend fun clearAll() { logs.value = emptyList() }
    }

    private class FakePreferencesRepository : PreferencesRepository {
        override val preferencesFlow: Flow<AppPreferences> = flowOf(AppPreferences())
        override suspend fun updateThemeMode(mode: AppThemeMode) = Unit
        override suspend fun updateLanguage(language: AppLanguage) = Unit
        override suspend fun updateNotificationsEnabled(enabled: Boolean) = Unit
        override suspend fun updateSaveConversationHistory(enabled: Boolean) = Unit
        override suspend fun updatePrivacyRedactLogs(enabled: Boolean) = Unit
        override suspend fun updateAiConfig(config: AiProviderConfig) = Unit
        override suspend fun updateVoiceSettings(settings: VoiceSettings) = Unit
    }

    private class FakePermissionRepository : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = emptyList()
    }

    private class FakeTaskRepository : TaskRepository {
        private val state = MutableStateFlow<List<NovaTask>>(emptyList())
        override fun observeTasks(): Flow<List<NovaTask>> = state
        override suspend fun getTask(taskId: String): NovaTask? = state.value.find { it.id == taskId }
        override suspend fun upsertTask(task: NovaTask) {
            state.value = state.value.filterNot { it.id == task.id } + task
        }
        override suspend fun updateTaskStatus(taskId: String, status: TaskStatus, errorDetail: String?) {
            state.value = state.value.map { if (it.id == taskId) it.copy(status = status, errorDetail = errorDetail) else it }
        }
        override suspend fun deleteTask(taskId: String) {
            state.value = state.value.filterNot { it.id == taskId }
        }
    }

    private class FakeToolExecutionRepository : ToolExecutionRepository {
        private val steps = MutableStateFlow<List<ToolExecutionStep>>(emptyList())
        override fun observeStepsForTask(taskId: String): Flow<List<ToolExecutionStep>> =
            steps.map { list -> list.filter { it.taskId == taskId } }
        override suspend fun getStepsForTask(taskId: String): List<ToolExecutionStep> =
            steps.value.filter { it.taskId == taskId }
        override suspend fun upsertStep(step: ToolExecutionStep) {
            steps.value = steps.value.filterNot { it.id == step.id } + step
        }
        override suspend fun upsertSteps(newSteps: List<ToolExecutionStep>) {
            val ids = newSteps.map { it.id }.toSet()
            steps.value = steps.value.filterNot { it.id in ids } + newSteps
        }
        override suspend fun deleteStepsForTask(taskId: String) {
            steps.value = steps.value.filterNot { it.taskId == taskId }
        }
        override suspend fun clearAll() { steps.value = emptyList() }
    }

    private class FakeAgentRepository : AgentRepository {
        private val runs = MutableStateFlow<List<AgentRun>>(emptyList())
        private val steps = mutableMapOf<String, MutableStateFlow<List<AgentPlanStep>>>()
        private val events = mutableMapOf<String, MutableStateFlow<List<AgentEventRecord>>>()
        override fun observeRuns(): Flow<List<AgentRun>> = runs
        override fun observeRun(runId: String): Flow<AgentRun?> = runs.map { l -> l.find { it.id == runId } }
        override suspend fun getRun(runId: String): AgentRun? = runs.value.find { it.id == runId }
        override suspend fun upsertRun(run: AgentRun) {
            runs.value = runs.value.filterNot { it.id == run.id } + run
        }
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> =
            steps.getOrPut(runId) { MutableStateFlow(emptyList()) }
        override suspend fun getSteps(runId: String): List<AgentPlanStep> =
            steps.getOrPut(runId) { MutableStateFlow(emptyList()) }.value
        override suspend fun upsertStep(step: AgentPlanStep) {
            val entry = steps.entries.firstOrNull { (_, flow) -> flow.value.any { it.stepId == step.stepId } }
                ?: steps.entries.singleOrNull()
            if (entry != null) {
                val updated = entry.value.value.filterNot { it.stepId == step.stepId } + step
                entry.value.value = updated.sortedBy { it.orderIndex }
            }
        }
        override suspend fun upsertSteps(newSteps: List<AgentPlanStep>) {
            newSteps.forEach { upsertStep(it) }
        }
        override suspend fun replaceSteps(runId: String, newSteps: List<AgentPlanStep>) {
            steps.getOrPut(runId) { MutableStateFlow(emptyList()) }.value = newSteps
        }
        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> =
            events.getOrPut(runId) { MutableStateFlow(emptyList()) }
        override suspend fun getEvents(runId: String): List<AgentEventRecord> =
            events.getOrPut(runId) { MutableStateFlow(emptyList()) }.value
        override suspend fun appendEvent(event: AgentEventRecord) {
            val f = events.getOrPut(event.runId) { MutableStateFlow(emptyList()) }
            f.value = f.value + event
        }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun deleteRun(runId: String) { runs.value = runs.value.filterNot { it.id == runId } }
        override suspend fun clearAll() { runs.value = emptyList(); steps.clear(); events.clear() }
    }

    private class FakeConversationRepository : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = flowOf(emptyList())
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation =
            Conversation("c", title, providerType, modelId, 1L, 1L)
        override suspend fun updateConversationTitle(conversationId: String, title: String) = Unit
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) = Unit
        override suspend fun upsertMessage(message: ChatMessage) = Unit
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) = Unit
        override suspend fun deleteConversation(conversationId: String) = Unit
        override suspend fun deleteAllConversations() = Unit
    }

    private class FakeMemoryRepository : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = flowOf(emptyList())
        override suspend fun upsertMemory(record: MemoryRecord) = Unit
        override suspend fun deleteMemory(id: String) = Unit
        override suspend fun deleteAllMemories() = Unit
    }
}
