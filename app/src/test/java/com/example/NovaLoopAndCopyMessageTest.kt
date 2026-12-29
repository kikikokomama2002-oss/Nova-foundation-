package com.example

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentBudgetManager
import com.example.agent.AgentErrorClassifier
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentResponseSynthesizer
import com.example.agent.AgentResultVerifier
import com.example.agent.BudgetCheckResult
import com.example.agent.control.ActionDispatchState
import com.example.agent.control.ActionKind
import com.example.agent.control.ActionVerificationState
import com.example.agent.control.AdmissionContext
import com.example.agent.control.AdmissionVerdict
import com.example.agent.control.AgentActionAdmission
import com.example.agent.control.CapabilityAssessment
import com.example.agent.control.CapabilityNegotiator
import com.example.agent.control.ControlPlaneProposal
import com.example.agent.control.ControlPlaneTaskState
import com.example.agent.control.LedgerActionEntry
import com.example.agent.control.MotorBackend
import com.example.agent.control.RuntimeCapabilitySnapshot
import com.example.agent.control.RuntimeCapabilityState
import com.example.agent.control.TaskLedger
import com.example.ai.AiProviderFactory
import com.example.app.NovaAppContainer
import com.example.domain.ai.AiProvider
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.Conversation
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MessageDeliveryState
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.UsageMetadata
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.presentation.chat.ChatScreen
import com.example.presentation.chat.ChatViewModel
import com.example.presentation.chat.buildCopyableMessageText
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaLoopAndCopyMessageTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private class FakeAiProvider(
        override val providerType: AiProviderType = AiProviderType.OPENAI,
        private val responses: MutableList<AiStreamEvent> = mutableListOf()
    ) : AiProvider {
        var callCount = 0

        override suspend fun discoverModels(config: AiProviderConfig, apiKey: String?): ModelDiscoveryResult =
            ModelDiscoveryResult(success = true, models = emptyList())

        override suspend fun completeChat(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): AiStreamEvent {
            callCount++
            return if (responses.isNotEmpty()) responses.removeAt(0)
            else AiStreamEvent.Failed(AiChatError.MalformedResponse("No scripted AI response left"))
        }

        override fun streamChatCompletion(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): Flow<AiStreamEvent> = flowOf(AiStreamEvent.Failed(AiChatError.MalformedResponse("unused")))

        override suspend fun testConnection(config: AiProviderConfig, apiKey: String?): ConnectionTestResult =
            ConnectionTestResult(success = true, message = "ok")
    }

    private class InMemoryAgentRepo : AgentRepository {
        val runs = MutableStateFlow<Map<String, AgentRun>>(emptyMap())
        val steps = MutableStateFlow<Map<String, List<AgentPlanStep>>>(emptyMap())
        val events = MutableStateFlow<Map<String, List<AgentEventRecord>>>(emptyMap())

        override fun observeRuns(): Flow<List<AgentRun>> = runs.map { it.values.sortedByDescending { r -> r.updatedAt } }
        override fun observeRun(runId: String): Flow<AgentRun?> = runs.map { it[runId] }
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> =
            steps.map { it[runId].orEmpty().sortedBy { s -> s.orderIndex } }
        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> = events.map { it[runId].orEmpty() }
        override suspend fun getRun(runId: String): AgentRun? = runs.value[runId]
        override suspend fun getSteps(runId: String): List<AgentPlanStep> =
            steps.value[runId].orEmpty().sortedBy { it.orderIndex }
        override suspend fun getEvents(runId: String): List<AgentEventRecord> = events.value[runId].orEmpty()
        override suspend fun upsertRun(run: AgentRun) { runs.value = runs.value + (run.id to run) }
        override suspend fun upsertStep(step: AgentPlanStep) {
            val current = steps.value[step.runId].orEmpty().filterNot { it.stepId == step.stepId } + step
            steps.value = steps.value + (step.runId to current.sortedBy { it.orderIndex })
        }
        override suspend fun replaceSteps(runId: String, steps: List<AgentPlanStep>) {
            this.steps.value = this.steps.value + (runId to steps.sortedBy { it.orderIndex })
        }
        override suspend fun appendEvent(event: AgentEventRecord) {
            events.value = events.value + (event.runId to (events.value[event.runId].orEmpty() + event))
        }
        override suspend fun deleteRun(runId: String) {
            runs.value = runs.value - runId
            steps.value = steps.value - runId
            events.value = events.value - runId
        }
        override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
            steps.forEach { upsertStep(it) }
        }
        override suspend fun clearAll() {
            runs.value = emptyMap()
            steps.value = emptyMap()
            events.value = emptyMap()
        }
        override suspend fun recoverInterruptedRuns(): Int = 0
    }

    private class NoopActivityRepo : ActivityRepository {
        val logs = mutableListOf<ActivityLog>()
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(logs)
        override suspend fun log(entry: ActivityLog) { logs.add(entry) }
        override suspend fun clearAll() { logs.clear() }
    }

    private class NoopMemoryRepo : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = flowOf(emptyList())
        override suspend fun upsertMemory(record: MemoryRecord) = Unit
        override suspend fun deleteMemory(id: String) = Unit
        override suspend fun deleteAllMemories() = Unit
    }

    private class NoopConversationRepo : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = flowOf(emptyList())
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation =
            Conversation("c1", title, providerType, modelId, 0L, 0L)
        override suspend fun updateConversationTitle(conversationId: String, title: String) = Unit
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) = Unit
        override suspend fun upsertMessage(message: ChatMessage) = Unit
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) = Unit
        override suspend fun deleteConversation(conversationId: String) = Unit
        override suspend fun deleteAllConversations() = Unit
    }

    private class ScriptedTool(
        override val definition: ToolDefinition,
        private val action: suspend (Map<String, String>) -> ToolResult
    ) : ToolHandler {
        var executions = 0
        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult {
            executions++
            return action(parameters)
        }
    }

    private fun simpleToolDef(
        id: String,
        name: String,
        category: ToolCategory = ToolCategory.DEVICE_INFORMATION,
        description: String = "Test tool"
    ) = ToolDefinition(
        id = id,
        name = name,
        category = category,
        description = description,
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.LOW,
        requiresUserConfirmation = false
    )

    private fun buildEngine(vararg tools: ToolHandler): ToolExecutionEngine {
        val perm = object : ToolPermissionManager {
            override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
            override fun isPermissionGranted(permissionId: String): Boolean = true
            override fun getCapabilityNote(permissionId: String): String? = null
        }
        return ToolExecutionEngine(
            handlers = tools.toList(),
            permissionManager = perm,
            activityRepository = NoopActivityRepo()
        )
    }

    private fun buildHarness(
        aiProvider: FakeAiProvider,
        engine: ToolExecutionEngine,
        capabilityNegotiator: CapabilityNegotiator? = null
    ): Pair<AgentOrchestrator, InMemoryAgentRepo> {
        val repo = InMemoryAgentRepo()
        val factory = AiProviderFactory(openAiProvider = aiProvider, geminiProvider = aiProvider, anthropicProvider = aiProvider)
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = repo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = NoopMemoryRepo(),
            conversationRepository = NoopConversationRepo(),
            activityRepository = NoopActivityRepo(),
            capabilityNegotiator = capabilityNegotiator
        )
        return orchestrator to repo
    }

    private fun makeCapSnapshot(a11yState: RuntimeCapabilityState, a11yEnabled: Boolean, a11yConnected: Boolean): RuntimeCapabilitySnapshot {
        val executable = a11yState.isExecutable
        val a11y = CapabilityAssessment(
            capabilityId = "accessibility",
            state = a11yState,
            permissionGranted = a11yEnabled || a11yConnected,
            serviceEnabled = a11yEnabled,
            serviceConnected = a11yConnected,
            backendExecutable = executable,
            summary = if (executable) "Accessibility connected."
            else if (a11yEnabled && !a11yConnected) "Enabled in Android Accessibility Settings, but live binder is not connected yet."
            else "Accessibility permission is disabled.",
            missingRequirement = if (executable) null else "Live NovaAccessibilityService binder connection",
            setupAction = if (executable) null else "Open Android Settings → Accessibility and toggle \"NOVA UI Automation\" off and back on."
        )
        val ok = CapabilityAssessment("ok", RuntimeCapabilityState.AVAILABLE, true, true, true, true, "OK")
        return RuntimeCapabilitySnapshot(a11y, ok, ok, ok, androidApiLevel = 33, capturedAtMs = 1_000L)
    }

    private fun completedAi(text: String, inputTokens: Int, outputTokens: Int): AiStreamEvent.Completed =
        AiStreamEvent.Completed(
            fullText = text,
            modelId = "gpt-4o",
            usage = UsageMetadata(inputTokens, outputTokens, inputTokens + outputTokens)
        )

    @Test
    fun `agent stops after repeated identical failures without looping or replanning`() = runTest {
        val failTool = ScriptedTool(
            simpleToolDef("flaky_tool", "Flaky Tool", ToolCategory.SYSTEM_SETTINGS, "Always returns identical failure")
        ) {
            ToolResult(
                toolId = "flaky_tool",
                success = false,
                summary = "Failed",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "Target button is disabled"
            )
        }
        val planJson = """{"rationale":"run flaky","completion_criteria":["done"],"steps":[{"id":"s1","description":"Tap disabled button","objective":"tap","tool_id":"flaky_tool","arguments":{},"risk":"LOW"}]}"""
        val ai = FakeAiProvider(responses = mutableListOf(completedAi(planJson, 50, 50)))
        val (orchestrator, repo) = buildHarness(ai, buildEngine(failTool))

        val run = orchestrator.startGoal(
            goal = "Tap disabled button",
            config = AiProviderConfig(),
            apiKey = "test-key",
            limits = AgentBudgetLimits(maxIterations = 10, maxRetriesPerStep = 5, maxReplans = 3)
        )

        assertEquals(AgentTaskState.FAILED, run.state)
        assertEquals(2, failTool.executions) // Initial attempt + 1 retry -> stopped on repeated identical failure
        assertEquals(1, ai.callCount) // Zero wasteful replans
        assertNotNull(run.finalReportSummary)
        assertTrue(run.finalReportSummary!!.contains("Target button is disabled"))
        assertTrue(repo.events.value[run.id].orEmpty().any { it.eventType == "STEP_FAILED" })
    }

    @Test
    fun `agent does not repeatedly request same permission or replan on permission blocker`() = runTest {
        val permTool = ScriptedTool(
            simpleToolDef("ui_automation", "UI Automation", ToolCategory.ACCESSIBILITY, "Needs Accessibility")
        ) {
            ToolResult(
                toolId = "ui_automation",
                success = false,
                summary = "Permission missing",
                errorType = ToolErrorType.PERMISSION_DENIED,
                errorMessage = "Accessibility not connected"
            )
        }
        val capNegotiator = object : CapabilityNegotiator {
            override fun assess(): RuntimeCapabilitySnapshot =
                makeCapSnapshot(RuntimeCapabilityState.NEEDS_USER_PERMISSION, a11yEnabled = false, a11yConnected = false)
        }
        val planJson = """{"rationale":"tap send","completion_criteria":["sent"],"steps":[{"id":"s1","description":"Click Send in WhatsApp","objective":"click","tool_id":"ui_automation","arguments":{"action":"click","text":"Send"},"risk":"LOW"}]}"""
        val ai = FakeAiProvider(responses = mutableListOf(completedAi(planJson, 40, 40)))
        val (orchestrator, _) = buildHarness(ai, buildEngine(permTool), capNegotiator)

        val run = orchestrator.startGoal("Click Send in WhatsApp", AiProviderConfig(), "test-key")

        assertEquals(AgentTaskState.PAUSED, run.state)
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, run.verificationStatus)
        assertEquals(0, permTool.executions)
        assertEquals(1, ai.callCount) // No replanning burned on permission blocker!
        assertTrue(run.finalReportSummary!!.contains("Accessibility permission is disabled"))
        assertTrue(run.finalReportSummary!!.contains("What you need to do:"))

        // Verify classifier never marks MissingPermission/PERMISSION_DENIED/UNSUPPORTED as shouldReplan
        assertFalse(AgentErrorClassifier.classifyToolResult(ToolExecutionResult.MissingPermission("ui_automation", listOf("A11Y"), "missing")).shouldReplan)
        assertFalse(AgentErrorClassifier.classifyToolResult(ToolExecutionResult.Failed("denied", ToolErrorType.PERMISSION_DENIED)).shouldReplan)
        assertFalse(AgentErrorClassifier.classifyToolResult(ToolExecutionResult.Failed("unsupported", ToolErrorType.UNSUPPORTED_OPERATION)).shouldReplan)

        // Verify admission marks second permission request on the same ledger as repeated
        val ledger = TaskLedger("t_perm", "Tap Send", createdAtMs = 1_000L)
        val admission = AgentActionAdmission()
        val proposal = ControlPlaneProposal("p1", "t_perm", "s1", 1, null, "ui_automation", "Click Send", mapOf("action" to "click"), actionKind = ActionKind.SUBMIT_COMMIT)
        val first = admission.evaluate(proposal, AdmissionContext("t_perm", ControlPlaneTaskState.OBSERVING, 1, null, capNegotiator.assess(), ledger, 0, 10, 0, 60_000L, 1_000L))
        val second = admission.evaluate(proposal, AdmissionContext("t_perm", ControlPlaneTaskState.OBSERVING, 1, null, capNegotiator.assess(), ledger, 0, 10, 0, 60_000L, 1_100L))
        assertEquals(AdmissionVerdict.BLOCKED_BY_CAPABILITY, first.verdict)
        assertEquals("false", first.metadata["repeated_permission_request"])
        assertEquals(AdmissionVerdict.BLOCKED_BY_CAPABILITY, second.verdict)
        assertEquals("true", second.metadata["repeated_permission_request"])
    }

    @Test
    fun `agent stops when no meaningful progress is possible via consecutive failures or duplicate plan`() = runTest {
        // Part A: Admission consecutive-failure loop guard
        val ledger = TaskLedger("t_loop", "Complete workflow", createdAtMs = 1_000L)
        val admission = AgentActionAdmission(maxIdenticalAttempts = 5, maxConsecutiveFailures = 3, maxConsecutiveIdenticalCalls = 2)
        repeat(3) { idx ->
            ledger.recordAction(
                LedgerActionEntry(
                    taskId = "t_loop",
                    stepId = "s$idx",
                    proposalId = "p$idx",
                    generation = 1,
                    preObservationId = "obs_$idx",
                    postObservationId = "obs_${idx}_post",
                    actionKind = ActionKind.NAVIGATE,
                    actionSignature = "sig_$idx",
                    targetIdentity = "btn_$idx",
                    backend = MotorBackend.ACCESSIBILITY_NODE,
                    admissionVerdict = AdmissionVerdict.ALLOW,
                    admissionReason = "ok",
                    dispatchState = ActionDispatchState.DISPATCHED,
                    verificationState = ActionVerificationState.FAILED,
                    verificationSummary = "No change",
                    mightHaveAlreadySucceeded = false,
                    timestampMs = 1_000L + idx * 100L
                )
            )
        }
        val proposal = ControlPlaneProposal("p4", "t_loop", "s4", 1, null, "device_info", "Try again", emptyMap(), actionKind = ActionKind.SYSTEM_READ)
        val decision = admission.evaluate(proposal, AdmissionContext("t_loop", ControlPlaneTaskState.OBSERVING, 1, null, null, ledger, 3, 10, 500L, 60_000L, 1_500L))
        assertTrue(decision.loopDetected)
        assertEquals("consecutive_failure_limit", decision.ruleId)

        // Part B: Duplicate replan rejected immediately without re-executing
        val notFoundTool = ScriptedTool(
            simpleToolDef("finder", "Finder", ToolCategory.DEVICE_INFORMATION, "Finds element")
        ) {
            ToolResult(
                toolId = "finder",
                success = false,
                summary = "Not found",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Element not found"
            )
        }
        val samePlanJson = """{"rationale":"find","completion_criteria":["found"],"steps":[{"id":"s1","description":"Find button","objective":"find","tool_id":"finder","arguments":{"target":"save"},"risk":"LOW"}]}"""
        val ai = FakeAiProvider(
            responses = mutableListOf(
                completedAi(samePlanJson, 30, 30),
                completedAi(samePlanJson, 30, 30)
            )
        )
        val (orchestrator, repo) = buildHarness(ai, buildEngine(notFoundTool))
        val run = orchestrator.startGoal("Find save button", AiProviderConfig(), "test-key")

        assertEquals(AgentTaskState.FAILED, run.state)
        assertEquals(1, notFoundTool.executions) // Did NOT replay the duplicate plan
        assertTrue(repo.events.value[run.id].orEmpty().any { it.eventType == "REPLAN_REJECTED_DUPLICATE" })
        assertTrue(run.stopReason!!.contains("same plan", ignoreCase = true))
    }

    @Test
    fun `blocked task generates one clear user-facing explanation covering completed blocked reason and next step`() = runTest {
        val okStep = AgentPlanStep(
            stepId = "s1",
            runId = "r_blk",
            orderIndex = 0,
            description = "Open Messages",
            objective = "Launch",
            toolId = "app_control",
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Opened Messages app",
            resultEvidence = mapOf("target_package" to "com.google.android.apps.messaging", "verified" to "true"),
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS
        )
        val blockedStep = AgentPlanStep(
            stepId = "s2",
            runId = "r_blk",
            orderIndex = 1,
            description = "Click Send button",
            objective = "Send",
            toolId = "ui_automation",
            status = AgentStepStatus.FAILED,
            errorDetail = "Accessibility service enabled but live binder is not connected.",
            verificationStatus = AgentVerificationStatus.WAITING_FOR_PERMISSION
        )
        val remainingStep = AgentPlanStep(
            stepId = "s3",
            runId = "r_blk",
            orderIndex = 2,
            description = "Confirm message sent",
            objective = "Verify",
            toolId = "ui_automation",
            status = AgentStepStatus.PENDING
        )
        val run = AgentRun(
            id = "r_blk",
            goal = "Send message",
            state = AgentTaskState.PAUSED,
            stopReason = "Accessibility service enabled but live binder is not connected."
        )
        val report = AgentResultVerifier.verify(run, listOf(okStep, blockedStep, remainingStep))
        val msg = AgentResponseSynthesizer.synthesize(run, listOf(okStep, blockedStep, remainingStep), report, AgentTaskState.PAUSED)

        assertTrue(msg.contains("Confirmed results:"))
        assertTrue(msg.contains("Opened Messages app"))
        assertTrue(msg.contains("Failed / blocked:"))
        assertTrue(msg.contains("Permission required"))
        assertTrue(msg.contains("Not completed yet:"))
        assertTrue(msg.contains("Confirm message sent"))
        assertTrue(msg.contains("live binder is not connected"))
        assertTrue(msg.contains("What you need to do:"))
    }

    @Test
    fun `task is never falsely marked completed when blocked failed budget-exhausted or unverified`() = runTest {
        val run = AgentRun(id = "r_honest", goal = "Send WhatsApp", state = AgentTaskState.VERIFYING)
        val unverifiedHandoff = AgentPlanStep(
            stepId = "s1",
            runId = "r_honest",
            orderIndex = 0,
            description = "Compose WhatsApp message",
            objective = "Compose",
            toolId = "device_actions",
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Opened draft in WhatsApp",
            resultEvidence = mapOf("message_composed" to "true", "message_sent" to "false", "verified" to "false"),
            verificationStatus = AgentVerificationStatus.COMPLETED_UNVERIFIED
        )
        val handoffReport = AgentResultVerifier.verify(run, listOf(unverifiedHandoff))
        assertEquals(AgentVerificationStatus.COMPLETED_UNVERIFIED, handoffReport.status)

        val blockedStep = unverifiedHandoff.copy(
            stepId = "s2",
            status = AgentStepStatus.FAILED,
            verificationStatus = AgentVerificationStatus.WAITING_FOR_PERMISSION,
            errorDetail = "Missing permission"
        )
        val blockedReport = AgentResultVerifier.verify(run, listOf(blockedStep))
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, blockedReport.status)
    }

    @Test
    fun `token exhaustion stops safely accounts for failed replan tokens and preserves completed state`() = runTest {
        // Off-by-one boundary check: equal to limit MUST be exhausted!
        val limits = AgentBudgetLimits(maxAiRequests = 2, maxTotalTokens = 100, maxEstimatedCostUsd = 0.10)
        assertTrue(AgentBudgetManager.checkBeforeIteration(limits, AgentBudgetUsage(tokensUsed = 100)) is BudgetCheckResult.Exhausted)
        assertTrue(AgentBudgetManager.checkBeforeIteration(limits, AgentBudgetUsage(aiRequestsUsed = 2)) is BudgetCheckResult.Exhausted)
        assertTrue(AgentBudgetManager.checkBeforeIteration(limits, AgentBudgetUsage(estimatedCostUsd = 0.10)) is BudgetCheckResult.Exhausted)

        val step1 = ScriptedTool(
            simpleToolDef("step_one", "Step One", ToolCategory.DEVICE_INFORMATION, "Read info")
        ) {
            ToolResult("step_one", success = true, summary = "Read battery 80%", data = mapOf("battery" to "80%", "verified" to "true"))
        }
        val step2 = ScriptedTool(
            simpleToolDef("step_two", "Step Two", ToolCategory.DEVICE_INFORMATION, "Missing target")
        ) {
            ToolResult("step_two", success = false, summary = "Missing", errorType = ToolErrorType.TARGET_NOT_FOUND, errorMessage = "Element missing")
        }
        val initialPlan = """{"rationale":"two steps","completion_criteria":["done"],"steps":[{"id":"s1","description":"Read info","objective":"read","tool_id":"step_one","arguments":{},"risk":"LOW"},{"id":"s2","description":"Find target","objective":"find","tool_id":"step_two","arguments":{},"depends_on":["s1"],"risk":"LOW"}]}"""
        // Malformed replan that STILL burns 70 tokens -> total 50 + 70 = 120 >= 100!
        val ai = FakeAiProvider(
            responses = mutableListOf(
                completedAi(initialPlan, 25, 25),
                completedAi("not valid json {{{", 35, 35)
            )
        )
        val (orchestrator, repo) = buildHarness(ai, buildEngine(step1, step2))
        val run = orchestrator.startGoal(
            goal = "Read info and find target",
            config = AiProviderConfig(),
            apiKey = "test-key",
            limits = AgentBudgetLimits(maxAiRequests = 4, maxTotalTokens = 100, maxReplans = 2)
        )

        assertEquals(AgentTaskState.PAUSED, run.state)
        assertEquals(120, run.budgetUsage.tokensUsed) // Malformed replan tokens were NOT dropped!
        assertEquals(1, step1.executions)
        assertTrue(repo.getSteps(run.id).first { it.stepId == "s1" }.status == AgentStepStatus.COMPLETED)
        assertTrue(run.finalReportSummary!!.contains("token", ignoreCase = true))
        assertTrue(run.finalReportSummary!!.contains("What you need to do:"))
    }

    @Test
    fun `newly granted permission allows safe resumption without replaying completed actions`() = runTest {
        var a11yGranted = false
        val capNegotiator = object : CapabilityNegotiator {
            override fun assess(): RuntimeCapabilitySnapshot =
                if (a11yGranted) makeCapSnapshot(RuntimeCapabilityState.AVAILABLE_WITH_LIMITATIONS, a11yEnabled = true, a11yConnected = true)
                else makeCapSnapshot(RuntimeCapabilityState.NEEDS_USER_PERMISSION, a11yEnabled = false, a11yConnected = false)
        }
        val readTool = ScriptedTool(
            simpleToolDef("device_info", "Device Info", ToolCategory.DEVICE_INFORMATION, "Reads device info")
        ) {
            ToolResult("device_info", success = true, summary = "Battery 74%", data = mapOf("battery" to "74%", "verified" to "true"))
        }
        val uiTool = ScriptedTool(
            simpleToolDef("ui_automation", "UI Automation", ToolCategory.ACCESSIBILITY, "Clicks button")
        ) {
            ToolResult("ui_automation", success = true, summary = "Clicked Confirm", data = mapOf("verified" to "true", "ui_transitions_count" to "1"))
        }
        val planJson = """{"rationale":"check then click","completion_criteria":["clicked"],"steps":[{"id":"s1","description":"Read device info","objective":"read","tool_id":"device_info","arguments":{},"risk":"LOW"},{"id":"s2","description":"Tap Confirm","objective":"click","tool_id":"ui_automation","arguments":{"action":"click","text":"Confirm"},"depends_on":["s1"],"risk":"LOW"}]}"""
        val ai = FakeAiProvider(responses = mutableListOf(completedAi(planJson, 30, 30)))
        val (orchestrator, repo) = buildHarness(ai, buildEngine(readTool, uiTool), capNegotiator)

        val paused = orchestrator.startGoal("Read device info then tap Confirm", AiProviderConfig(), "test-key")
        assertEquals(AgentTaskState.PAUSED, paused.state)
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, paused.verificationStatus)
        assertEquals(1, readTool.executions)
        assertEquals(0, uiTool.executions)
        assertEquals(AgentStepStatus.COMPLETED, repo.getSteps(paused.id).first { it.stepId == "s1" }.status)

        // User grants Accessibility permission and resumes
        a11yGranted = true
        val resumed = orchestrator.resumeRun(paused.id, AiProviderConfig(), "test-key")!!
        assertEquals(AgentTaskState.COMPLETED, resumed.state)
        assertEquals(1, readTool.executions) // Step 1 was NOT replayed!
        assertEquals(1, uiTool.executions) // Step 2 executed cleanly once!
    }

    @Test
    fun `copy message excludes hidden internal metadata and preserves full long formatting`() {
        val shortMsg = ChatMessage(
            id = "m_meta",
            conversationId = "c1",
            role = ChatRole.ASSISTANT,
            content = """
                <thought>internal secret reasoning that must never be copied</thought>
                Confirmed results:
                • Battery: 84%
                cp_observation_pre: obs_12345
                cp_dispatch_state: DISPATCHED
                _approved_fingerprint=abcdef
                execution_source: AGENT_CONTROLLER
                What you need to do: None.
            """.trimIndent(),
            modelUsed = "gpt-4o",
            providerUsed = AiProviderType.OPENAI,
            timestamp = 1_700_000_000_000L
        )
        val cleaned = buildCopyableMessageText(shortMsg)
        assertTrue(cleaned.contains("Confirmed results:\n• Battery: 84%"))
        assertTrue(cleaned.contains("What you need to do: None."))
        assertFalse(cleaned.contains("internal secret reasoning"))
        assertFalse(cleaned.contains("cp_observation_pre"))
        assertFalse(cleaned.contains("cp_dispatch_state"))
        assertFalse(cleaned.contains("_approved_fingerprint"))
        assertFalse(cleaned.contains("execution_source"))
        assertFalse(cleaned.contains("gpt-4o"))

        // Long multi-paragraph message (4,500+ characters) is copied completely without truncation
        val longBody = (1..45).joinToString("\n\n") { idx ->
            "Paragraph $idx: Detailed execution outcome with exact values — item_$idx = verified_${idx * 10} and line formatting preserved."
        }
        assertTrue(longBody.length > 4_000)
        val longMsg = ChatMessage(
            id = "m_long",
            conversationId = "c1",
            role = ChatRole.ASSISTANT,
            content = longBody,
            timestamp = 1_700_000_001_000L
        )
        assertEquals(longBody, buildCopyableMessageText(longMsg))
    }

    @Test
    fun `copy button on normal and blocker agent messages copies full text and shows Copied confirmation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = NovaAppContainer(context)
        val longBlockerText = (1..12).joinToString("\n") { i ->
            "Line $i: Detailed blocker explanation explaining why step $i could not finish automatically."
        }
        val snackbarHostState = SnackbarHostState()
        val vm = ChatViewModel(
            conversationRepository = container.conversationRepository,
            preferencesRepository = container.preferencesRepository,
            credentialRepository = container.credentialRepository,
            activityRepository = container.activityRepository,
            usageRepository = container.usageRepository,
            providerFactory = AiProviderFactory()
        )
        runBlocking {
            val conv = container.conversationRepository.createConversation("Copy Test", AiProviderType.OPENAI, "gpt-4o")
            container.conversationRepository.upsertMessage(
                ChatMessage(
                    id = "msg_normal",
                    conversationId = conv.id,
                    role = ChatRole.ASSISTANT,
                    content = "Hello from NOVA.\nEverything is ready.",
                    deliveryState = MessageDeliveryState.SENT,
                    timestamp = 1_000L
                )
            )
            container.conversationRepository.upsertMessage(
                ChatMessage(
                    id = "msg_error",
                    conversationId = conv.id,
                    role = ChatRole.ASSISTANT,
                    content = longBlockerText,
                    errorMessage = "Accessibility service binder disconnected.",
                    deliveryState = MessageDeliveryState.ERROR,
                    timestamp = 2_000L
                )
            )
            vm.selectConversation(conv.id)
        }

        composeTestRule.setContent {
            NovaTheme {
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { _ ->
                    ChatScreen(
                        viewModel = vm,
                        initialDraft = null,
                        snackbarHostState = snackbarHostState,
                        onOpenAiModels = {}
                    )
                }
            }
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            vm.uiState.value.messages.size == 2
        }
        composeTestRule.waitForIdle()

        // Copy normal Agent message (scroll list to it since LazyColumn auto-scrolls to newest item)
        composeTestRule.onNodeWithTag("chat_message_list")
            .performScrollToNode(hasTestTag("chat_copy_message_msg_normal"))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("chat_copy_message_msg_normal").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals(
            "Hello from NOVA.\nEverything is ready.",
            clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
        )
        composeTestRule.onNodeWithTag("chat_copy_message_msg_normal").assertTextContains("Copied")
        composeTestRule.onAllNodesWithText("Copied").assertCountEquals(2) // inline button + snackbar

        // Copy long blocker/error Agent message
        composeTestRule.onNodeWithTag("chat_message_list")
            .performScrollToNode(hasTestTag("chat_copy_message_msg_error"))
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("chat_copy_message_msg_error").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        val copiedError = clipboard?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(copiedError.contains("Line 1: Detailed blocker explanation"))
        assertTrue(copiedError.contains("Line 12: Detailed blocker explanation"))
        assertTrue(copiedError.contains("Accessibility service binder disconnected."))
    }
}
