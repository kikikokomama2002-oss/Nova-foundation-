package com.example

import com.example.agent.AgentBudgetManager
import com.example.agent.AgentContextManager
import com.example.agent.AgentErrorClassifier
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.AgentResultVerifier
import com.example.agent.AgentStateManager
import com.example.agent.BudgetCheckResult
import com.example.agent.PlanValidationResult
import com.example.ai.AiProviderFactory
import com.example.domain.ai.AiProvider
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlan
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
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.UsageMetadata
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4AgentOrchestrationTest {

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
            else AiStreamEvent.Failed(AiChatError.MalformedResponse("No scripted response left"))
        }

        override fun streamChatCompletion(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): Flow<AiStreamEvent> = flowOf(AiStreamEvent.Failed(AiChatError.MalformedResponse("unused")))

        override suspend fun testConnection(config: AiProviderConfig, apiKey: String?): ConnectionTestResult =
            ConnectionTestResult(success = true, message = "ok")
    }

    private class InMemoryAgentRepository : AgentRepository {
        val runs = MutableStateFlow<Map<String, AgentRun>>(emptyMap())
        val steps = MutableStateFlow<Map<String, List<AgentPlanStep>>>(emptyMap())
        val events = MutableStateFlow<Map<String, List<AgentEventRecord>>>(emptyMap())

        override fun observeRuns(): Flow<List<AgentRun>> =
            runs.map { it.values.sortedByDescending { r -> r.updatedAt } }

        override fun observeRun(runId: String): Flow<AgentRun?> = runs.map { it[runId] }
        override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> =
            steps.map { it[runId].orEmpty().sortedBy { s -> s.orderIndex } }

        override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> =
            events.map { it[runId].orEmpty() }

        override suspend fun getRun(runId: String): AgentRun? = runs.value[runId]
        override suspend fun getSteps(runId: String): List<AgentPlanStep> =
            steps.value[runId].orEmpty().sortedBy { it.orderIndex }

        override suspend fun getEvents(runId: String): List<AgentEventRecord> =
            events.value[runId].orEmpty()

        override suspend fun upsertRun(run: AgentRun) {
            runs.value = runs.value + (run.id to run)
        }

        override suspend fun upsertStep(step: AgentPlanStep) {
            val existing = steps.value[step.runId].orEmpty().filterNot { it.stepId == step.stepId }
            steps.value = steps.value + (step.runId to (existing + step).sortedBy { it.orderIndex })
        }

        override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
            steps.forEach { upsertStep(it) }
        }

        override suspend fun replaceSteps(runId: String, steps: List<AgentPlanStep>) {
            this.steps.value = this.steps.value + (runId to steps.sortedBy { it.orderIndex })
        }

        override suspend fun appendEvent(event: AgentEventRecord) {
            val existing = events.value[event.runId].orEmpty()
            events.value = events.value + (event.runId to (existing + event))
        }

        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun deleteRun(runId: String) {
            runs.value = runs.value - runId
            steps.value = steps.value - runId
            events.value = events.value - runId
        }

        override suspend fun clearAll() {
            runs.value = emptyMap()
            steps.value = emptyMap()
            events.value = emptyMap()
        }
    }

    private class FakeActivityRepository : ActivityRepository {
        val logs = mutableListOf<ActivityLog>()
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(logs)
        override suspend fun log(entry: ActivityLog) { logs.add(entry) }
        override suspend fun clearAll() { logs.clear() }
    }

    private class FakeMemoryRepository(private val items: List<MemoryRecord> = emptyList()) : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = flowOf(items)
        override suspend fun upsertMemory(record: MemoryRecord) {}
        override suspend fun deleteMemory(id: String) {}
        override suspend fun deleteAllMemories() {}
    }

    private class FakeConversationRepository : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = flowOf(emptyList())
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = flowOf(emptyList())
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation =
            Conversation("c1", title, providerType, modelId, 0L, 0L)
        override suspend fun updateConversationTitle(conversationId: String, title: String) {}
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) {}
        override suspend fun upsertMessage(message: ChatMessage) {}
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {}
        override suspend fun deleteConversation(conversationId: String) {}
        override suspend fun deleteAllConversations() {}
    }

    private class ScriptedTool(
        override val definition: ToolDefinition,
        private val onExecute: suspend (Map<String, String>, ToolExecutionContext) -> ToolResult
    ) : ToolHandler {
        var executions = 0
        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult {
            executions++
            return onExecute(parameters, context)
        }
    }

    private val openPermissions = object : ToolPermissionManager {
        override fun checkMissingPermissions(definition: ToolDefinition): List<String> = emptyList()
        override fun isPermissionGranted(permissionId: String): Boolean = true
        override fun getCapabilityNote(permissionId: String): String? = null
    }

    private fun readTool(id: String = "device_info") = ToolDefinition(
        id = id,
        name = "Device Diagnostics",
        category = ToolCategory.DEVICE_INFORMATION,
        description = "Read device metrics",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.LOW,
        requiresUserConfirmation = false,
        parameters = listOf(
            ToolParameter("section", ToolParameterType.STRING, "section", required = false, defaultValue = "all")
        )
    )

    private fun highRiskTool(id: String = "saf_file_manage") = ToolDefinition(
        id = id,
        name = "SAF File Manage",
        category = ToolCategory.FILE_MANAGEMENT,
        description = "Manage granted SAF files",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.HIGH,
        requiresUserConfirmation = true,
        parameters = listOf(
            ToolParameter("action", ToolParameterType.STRING, "action", required = true, enumValues = listOf("list", "delete")),
            ToolParameter("target", ToolParameterType.STRING, "target", required = false)
        )
    )

    private fun buildTestHarness(
        provider: FakeAiProvider,
        tools: List<ToolHandler>,
        memories: List<MemoryRecord> = emptyList(),
        clockFn: () -> Long = { System.currentTimeMillis() }
    ): Triple<AgentOrchestrator, InMemoryAgentRepository, ToolExecutionEngine> {
        val repo = InMemoryAgentRepository()
        val activity = FakeActivityRepository()
        val engine = ToolExecutionEngine(
            handlers = tools,
            permissionManager = openPermissions,
            activityRepository = activity
        )
        val factory = AiProviderFactory(openAiProvider = provider, geminiProvider = provider, anthropicProvider = provider)
        val cmdPlanner = CommandPlanner(engine)
        val planner = AgentPlanner(factory, engine, cmdPlanner)
        val validator = AgentPlanValidator(engine)
        val replanner = AgentReplanner(factory, engine, planner, validator)
        val loop = AgentExecutionLoop(
            agentRepository = repo,
            toolExecutionEngine = engine,
            replanner = replanner,
            onAuditLog = { _, _, _, _, _ -> },
            backoffDelayFn = { /* instant in tests */ },
            clockFn = clockFn
        )
        val orchestrator = AgentOrchestrator(
            agentRepository = repo,
            planner = planner,
            validator = validator,
            executionLoop = loop,
            memoryRepository = FakeMemoryRepository(memories),
            conversationRepository = FakeConversationRepository(),
            activityRepository = activity
        )
        return Triple(orchestrator, repo, engine)
    }

    @Test
    fun stateManager_allowsValidTransitionsAndBlocksPostTerminalRestart() {
        assertTrue(AgentStateManager.canTransition(AgentTaskState.CREATED, AgentTaskState.PLANNING))
        assertTrue(AgentStateManager.canTransition(AgentTaskState.RUNNING, AgentTaskState.VERIFYING))
        assertTrue(AgentStateManager.canTransition(AgentTaskState.VERIFYING, AgentTaskState.COMPLETED))
        assertFalse(AgentStateManager.canTransition(AgentTaskState.COMPLETED, AgentTaskState.RUNNING))
        assertFalse(AgentStateManager.canTransition(AgentTaskState.CANCELLED, AgentTaskState.RUNNING))
        assertFalse(AgentStateManager.canTransition(AgentTaskState.PARTIALLY_COMPLETED, AgentTaskState.PLANNING))
    }

    @Test
    fun planner_parsesFencedJsonAndRejectsMalformedJson() {
        val engine = ToolExecutionEngine(
            handlers = listOf(ScriptedTool(readTool()) { _, _ -> ToolResult("device_info", true, "ok") }),
            permissionManager = openPermissions,
            activityRepository = FakeActivityRepository()
        )
        val planner = AgentPlanner(AiProviderFactory(), engine, CommandPlanner(engine))
        val fenced = """
            ```json
            {"rationale":"Check phone","completion_criteria":["battery checked"],"steps":[{"step_id":"s1","description":"Read battery","objective":"Inspect","tool_id":"device_info","arguments":{"section":"battery"},"depends_on":[],"expected_result":"level"}]}
            ```
        """.trimIndent()
        val ok = planner.parsePlanJson("r1", "Check battery", fenced, 1, AgentBudgetLimits())
        assertTrue(ok.isSuccess)
        assertEquals(1, ok.getOrThrow().steps.size)
        assertEquals("battery", ok.getOrThrow().steps.first().arguments["section"])

        val bad = planner.parsePlanJson("r1", "Check battery", "not json at all", 1, AgentBudgetLimits())
        assertTrue(bad.isFailure)

        val missingSteps = planner.parsePlanJson("r1", "Check battery", """{"rationale":"oops"}""", 1, AgentBudgetLimits())
        assertTrue(missingSteps.isFailure)
    }

    @Test
    fun planValidator_rejectsForbiddenUnknownCyclesInvalidArgsAndEnforcesApproval() {
        val engine = ToolExecutionEngine(
            handlers = listOf(
                ScriptedTool(readTool("device_info")) { _, _ -> ToolResult("device_info", true, "ok") },
                ScriptedTool(highRiskTool("saf_file_manage")) { _, _ -> ToolResult("saf_file_manage", true, "deleted") }
            ),
            permissionManager = openPermissions,
            activityRepository = FakeActivityRepository()
        )
        val validator = AgentPlanValidator(engine)

        // Forbidden shell tool
        val shellPlan = AgentPlan(
            version = 1, goal = "Run shell", rationale = "", completionCriteria = emptyList(),
            steps = listOf(AgentPlanStep("s1", "r1", 0, "Exec", "Exec", "exec_shell"))
        )
        assertTrue(validator.validate(shellPlan) is PlanValidationResult.Invalid)

        // Unknown tool
        val unknownPlan = AgentPlan(
            version = 1, goal = "Magic", rationale = "", completionCriteria = emptyList(),
            steps = listOf(AgentPlanStep("s1", "r1", 0, "Hack", "Hack", "nonexistent_tool"))
        )
        assertTrue(validator.validate(unknownPlan) is PlanValidationResult.Invalid)

        // Dependency cycle
        val cyclePlan = AgentPlan(
            version = 1, goal = "Loop", rationale = "", completionCriteria = emptyList(),
            steps = listOf(
                AgentPlanStep("s1", "r1", 0, "A", "A", "device_info", dependsOn = listOf("s2")),
                AgentPlanStep("s2", "r1", 1, "B", "B", "device_info", dependsOn = listOf("s1"))
            )
        )
        assertTrue(validator.validate(cyclePlan) is PlanValidationResult.Invalid)

        // Budget maxPlanSteps exceeded
        val tooMany = AgentPlan(
            version = 1, goal = "Many", rationale = "", completionCriteria = emptyList(),
            steps = (1..4).map { AgentPlanStep("s$it", "r1", it - 1, "Step $it", "Step $it", "device_info") }
        )
        assertTrue(validator.validate(tooMany, AgentBudgetLimits(maxPlanSteps = 3)) is PlanValidationResult.Invalid)

        // Duplicate step IDs & invalid enum arg
        val dupPlan = AgentPlan(
            version = 1, goal = "Dup", rationale = "", completionCriteria = emptyList(),
            steps = listOf(
                AgentPlanStep("s1", "r1", 0, "A", "A", "saf_file_manage", arguments = mapOf("action" to "wipe_all")),
                AgentPlanStep("s1", "r1", 1, "B", "B", "device_info")
            )
        )
        val dupResult = validator.validate(dupPlan)
        assertTrue(dupResult is PlanValidationResult.Invalid)

        // Authoritative risk & approval recalculation (cannot downgrade HIGH risk)
        val downgradeAttempt = AgentPlan(
            version = 1, goal = "Delete file", rationale = "", completionCriteria = emptyList(),
            steps = listOf(
                AgentPlanStep(
                    stepId = "s1", runId = "r1", orderIndex = 0, description = "Delete old note",
                    objective = "Delete", toolId = "saf_file_manage",
                    arguments = mapOf("action" to "delete", "target" to "old.txt"),
                    riskLevel = ToolRiskLevel.LOW, // spoofed low risk!
                    approvalStatus = AgentApprovalStatus.NOT_REQUIRED // spoofed auto-approval!
                )
            )
        )
        val validated = validator.validate(downgradeAttempt) as PlanValidationResult.Valid
        val step = validated.normalizedPlan.steps.first()
        assertEquals(ToolRiskLevel.HIGH, step.riskLevel)
        assertEquals(AgentApprovalStatus.PENDING, step.approvalStatus)
        assertEquals(AgentStepStatus.WAITING_FOR_APPROVAL, step.status)

        // Topological ordering places dependency before dependent
        val unordered = AgentPlan(
            version = 1, goal = "Order", rationale = "", completionCriteria = emptyList(),
            steps = listOf(
                AgentPlanStep("s2", "r1", 0, "Second", "Second", "device_info", dependsOn = listOf("s1")),
                AgentPlanStep("s1", "r1", 1, "First", "First", "device_info")
            )
        )
        val ordered = (validator.validate(unordered) as PlanValidationResult.Valid).normalizedPlan.steps
        assertEquals(listOf("s1", "s2"), ordered.map { it.stepId })
    }

    @Test
    fun orchestrator_executesMultiStepPlanInDependencyOrderAndVerifiesEvidence() = runTest {
        val callOrder = mutableListOf<String>()
        val tool = ScriptedTool(readTool("device_info")) { params, _ ->
            val sec = params["section"].orEmpty()
            callOrder.add(sec)
            ToolResult("device_info", true, "Read $sec OK", data = mapOf("section" to sec, "value" to "82%"))
        }
        val provider = FakeAiProvider(
            responses = mutableListOf(
                AiStreamEvent.Completed(
                    fullText = """
                        {"rationale":"Inspect battery then storage","completion_criteria":["battery checked","storage checked"],"steps":[
                            {"step_id":"s2","description":"Check storage","objective":"Storage","tool_id":"device_info","arguments":{"section":"storage"},"depends_on":["s1"],"expected_result":"free space"},
                            {"step_id":"s1","description":"Check battery","objective":"Battery","tool_id":"device_info","arguments":{"section":"battery"},"depends_on":[],"expected_result":"level"}
                        ]}
                    """.trimIndent(),
                    usage = UsageMetadata(inputTokens = 100, outputTokens = 80, totalTokens = 180),
                    modelId = "gpt-4.1-mini"
                )
            )
        )
        val (orchestrator, repo, _) = buildTestHarness(provider, listOf(tool))
        val run = orchestrator.startGoal(
            goal = "Check battery and storage",
            config = AiProviderConfig(),
            apiKey = "test-key"
        )

        assertEquals(AgentTaskState.COMPLETED, run.state)
        assertEquals(AgentVerificationStatus.VERIFIED_SUCCESS, run.verificationStatus)
        assertEquals(listOf("battery", "storage"), callOrder)
        assertEquals(180, run.budgetUsage.tokensUsed)
        assertEquals(1, run.budgetUsage.aiRequestsUsed)
        assertTrue(run.finalReportSummary!!.contains("Read battery OK"))
        assertTrue(run.finalReportSummary.contains("Read storage OK"))
        assertEquals(2, repo.getSteps(run.id).count { it.status == AgentStepStatus.COMPLETED })
    }

    @Test
    fun executionLoop_retriesTransientFailureThenSucceeds_andNeverRetriesCredentials() = runTest {
        var attempts = 0
        val flakyTool = ScriptedTool(readTool("device_info")) { _, _ ->
            attempts++
            if (attempts == 1) {
                ToolResult("device_info", false, "Temporary glitch", errorType = ToolErrorType.EXECUTION_FAILED, errorMessage = "Transient error")
            } else {
                ToolResult("device_info", true, "Recovered cleanly", data = mapOf("ok" to "true"))
            }
        }
        val provider = FakeAiProvider(
            responses = mutableListOf(
                AiStreamEvent.Completed(
                    fullText = """{"rationale":"Check","completion_criteria":["done"],"steps":[{"step_id":"s1","description":"Check device","objective":"Check","tool_id":"device_info","arguments":{"section":"battery"},"depends_on":[]}]}""",
                    modelId = "gpt-4.1-mini"
                )
            )
        )
        val (orchestrator, repo, _) = buildTestHarness(provider, listOf(flakyTool))
        val run = orchestrator.startGoal("Check battery", AiProviderConfig(), "test-key")

        assertEquals(AgentTaskState.COMPLETED, run.state)
        assertEquals(2, attempts)
        assertEquals(1, repo.getSteps(run.id).first().retryCount)

        // Error classifier never retries invalid credentials, quota, or missing permission
        assertFalse(AgentErrorClassifier.classifyAiError(AiChatError.InvalidCredentials("OpenAI")).retryable)
        assertFalse(AgentErrorClassifier.classifyAiError(AiChatError.BillingQuotaExceeded("Quota exceeded")).retryable)
        assertFalse(AgentErrorClassifier.classifyToolResult(ToolExecutionResult.MissingPermission("t", listOf("p"), "denied")).retryable)
        assertEquals(AgentErrorCategory.INVALID_CREDENTIALS, AgentErrorClassifier.classifyAiError(AiChatError.Unauthorized("OpenAI")).category)
    }

    @Test
    fun executionLoop_replansAfterRecoverableFailureAndPreservesCompletedSteps() = runTest {
        val batteryTool = ScriptedTool(readTool("device_info")) { _, _ ->
            ToolResult("device_info", true, "Battery 91%", data = mapOf("level" to "91%"))
        }
        val missingToolDef = readTool("file_probe").copy(id = "file_probe", name = "File Probe")
        val missingTool = ScriptedTool(missingToolDef) { _, _ ->
            ToolResult("file_probe", false, "Not found", errorType = ToolErrorType.TARGET_NOT_FOUND, errorMessage = "Folder missing")
        }
        val provider = FakeAiProvider(
            responses = mutableListOf(
                // Initial plan: s1 succeeds, s2 fails with TARGET_NOT_FOUND (triggers replan)
                AiStreamEvent.Completed(
                    fullText = """
                        {"rationale":"Initial","completion_criteria":["battery","fallback"],"steps":[
                            {"step_id":"s1","description":"Read battery","objective":"Battery","tool_id":"device_info","arguments":{"section":"battery"},"depends_on":[]},
                            {"step_id":"s2","description":"Probe file","objective":"Probe","tool_id":"file_probe","arguments":{"section":"all"},"depends_on":["s1"]}
                        ]}
                    """.trimIndent(),
                    usage = UsageMetadata(10, 10, 20),
                    modelId = "gpt-4.1-mini"
                ),
                // Replan replaces failed s2 with safe device_info storage check
                AiStreamEvent.Completed(
                    fullText = """
                        {"rationale":"Fallback to storage check","completion_criteria":["battery","storage"],"steps":[
                            {"step_id":"s3","description":"Read storage instead","objective":"Storage","tool_id":"device_info","arguments":{"section":"storage"},"depends_on":["s1"]}
                        ]}
                    """.trimIndent(),
                    usage = UsageMetadata(15, 15, 30),
                    modelId = "gpt-4.1-mini"
                )
            )
        )
        val (orchestrator, repo, _) = buildTestHarness(provider, listOf(batteryTool, missingTool))
        val run = orchestrator.startGoal("Inspect battery and files", AiProviderConfig(), "test-key")

        assertEquals(AgentTaskState.COMPLETED, run.state)
        assertEquals(2, run.planVersion)
        assertEquals(1, run.budgetUsage.replansUsed)
        assertEquals(50, run.budgetUsage.tokensUsed)
        val finalSteps = repo.getSteps(run.id)
        assertEquals(listOf("s1", "s3"), finalSteps.map { it.stepId })
        assertEquals("91%", finalSteps.first { it.stepId == "s1" }.resultEvidence["level"])
        assertEquals(1, batteryTool.executions - 1) // battery ran once, storage ran once
    }

    @Test
    fun approvalGating_pausesOnHighRisk_runsOnApprove_stopsCleanlyOnDeny() = runTest {
        val highTool = ScriptedTool(highRiskTool("saf_file_manage")) { _, ctx ->
            assertTrue("Must require userConfirmed=true", ctx.userConfirmed)
            ToolResult("saf_file_manage", true, "Deleted old.txt", data = mapOf("deleted" to "old.txt", "verified" to "true"))
        }
        val provider = FakeAiProvider(
            responses = mutableListOf(
                AiStreamEvent.Completed(
                    fullText = """{"rationale":"Cleanup","completion_criteria":["deleted"],"steps":[{"step_id":"s1","description":"Delete old file","objective":"Delete","tool_id":"saf_file_manage","arguments":{"action":"delete","target":"old.txt"},"depends_on":[]}]}""",
                    modelId = "gpt-4.1-mini"
                ),
                AiStreamEvent.Completed(
                    fullText = """{"rationale":"Cleanup 2","completion_criteria":["deleted"],"steps":[{"step_id":"s1","description":"Delete temp file","objective":"Delete","tool_id":"saf_file_manage","arguments":{"action":"delete","target":"temp.txt"},"depends_on":[]}]}""",
                    modelId = "gpt-4.1-mini"
                )
            )
        )
        val (orchestrator, _, _) = buildTestHarness(provider, listOf(highTool))

        // Approve path
        val waiting = orchestrator.startGoal("Delete old.txt", AiProviderConfig(), "test-key")
        assertEquals(AgentTaskState.WAITING_FOR_APPROVAL, waiting.state)
        assertEquals(0, highTool.executions)

        val approved = orchestrator.approveStep(waiting.id, "s1", AiProviderConfig(), "test-key")!!
        assertEquals(AgentTaskState.COMPLETED, approved.state)
        assertEquals(1, highTool.executions)

        // Deny path
        val waiting2 = orchestrator.startGoal("Delete temp.txt", AiProviderConfig(), "test-key")
        assertEquals(AgentTaskState.WAITING_FOR_APPROVAL, waiting2.state)
        val denied = orchestrator.denyStep(waiting2.id, "s1")!!
        assertEquals(AgentTaskState.CANCELLED, denied.state)
        assertEquals(1, highTool.executions) // did NOT execute
    }

    @Test
    fun budgetLimits_stopSafelyAndAllowBoundedExtension() {
        val limits = AgentBudgetLimits(maxIterations = 2, maxReplans = 1, maxAiRequests = 2, maxTotalTokens = 100)
        assertTrue(AgentBudgetManager.checkBeforeIteration(limits, AgentBudgetUsage(iterationsUsed = 2)) is BudgetCheckResult.Exhausted)
        assertTrue(AgentBudgetManager.checkBeforeAiRequest(limits, AgentBudgetUsage(tokensUsed = 120)) is BudgetCheckResult.Exhausted)
        assertFalse(AgentBudgetManager.canReplan(replansUsed = 1, limits = limits))
        val extended = limits.extended()
        assertTrue(extended.maxIterations > limits.maxIterations)
        assertTrue(extended.maxIterations <= AgentBudgetLimits.HARD_MAX_ITERATIONS)
    }

    @Test
    fun resultVerifier_neverClaimsSuccessWithoutToolEvidence() {
        val run = AgentRun(
            id = "r1", goal = "Check battery", state = AgentTaskState.VERIFYING,
            completionCriteria = listOf("battery level verified")
        )
        val noOutputStep = AgentPlanStep(
            stepId = "s1", runId = "r1", orderIndex = 0, description = "Read battery",
            objective = "Read", toolId = "device_info", status = AgentStepStatus.COMPLETED,
            resultSummary = null, resultEvidence = emptyMap()
        )
        val unverifiable = AgentResultVerifier.verify(run, listOf(noOutputStep))
        assertEquals(AgentVerificationStatus.UNVERIFIABLE, unverifiable.status)

        val failedStep = noOutputStep.copy(status = AgentStepStatus.FAILED, errorDetail = "Timeout")
        val partial = AgentResultVerifier.verify(
            run,
            listOf(
                noOutputStep.copy(resultSummary = "Battery 80%", resultEvidence = mapOf("level" to "80")),
                failedStep.copy(stepId = "s2")
            )
        )
        assertEquals(AgentVerificationStatus.PARTIAL, partial.status)
        val report = AgentResultVerifier.buildFinalReport(run, listOf(noOutputStep.copy(resultSummary = "Battery 80%"), failedStep.copy(stepId = "s2")), partial, AgentTaskState.PARTIALLY_COMPLETED)
        assertTrue(report.toDisplayText().contains("Completed:"))
        assertTrue(report.toDisplayText().contains("Failed / Blocked:"))
    }

    @Test
    fun contextManager_selectsRelevantMemoriesAndExcludesSecretsAndDemoData() {
        val memories = listOf(
            MemoryRecord("m1", "Battery preference", "Warn me below 25% battery", MemoryCategory.PREFERENCE, 1, 1),
            MemoryRecord("m2", "API key backup", "sk-live-secret1234567890", MemoryCategory.CONSTRAINT, 1, 1),
            MemoryRecord("m3", "Cooking recipe", "Pasta with basil", MemoryCategory.PROFILE, 1, 1),
            MemoryRecord("m4", "Demo battery tip", "Battery demo record", MemoryCategory.DEVICE, 1, 1, isDemoData = true)
        )
        val selected = AgentContextManager.selectRelevantMemories("Check phone battery status", memories)
        assertEquals(listOf("m1"), selected.map { it.id })

        val compact = AgentContextManager.buildCompactWorkingContext(
            goal = "Check battery with key sk-proj-99999999999999",
            recentMessages = listOf(ChatMessage("c1", "conv", ChatRole.USER, "Check battery", 1)),
            relevantMemories = selected,
            completedSteps = emptyList(),
            maxChars = 300
        )
        assertFalse(compact.contains("sk-proj-99999999999999"))
        assertTrue(compact.length <= 320)
    }

    @Test
    fun orchestrator_handlesProviderFailureWithoutCorruptingState() = runTest {
        val provider = FakeAiProvider(
            responses = mutableListOf(
                AiStreamEvent.Failed(AiChatError.InvalidCredentials("OpenAI"))
            )
        )
        val (orchestrator, repo, _) = buildTestHarness(provider, listOf(ScriptedTool(readTool()) { _, _ -> ToolResult("device_info", true, "ok") }))
        val run = orchestrator.startGoal("Check battery", AiProviderConfig(), "bad-key")

        assertEquals(AgentTaskState.FAILED, run.state)
        assertNotNull(run.finalReportSummary)
        assertTrue(repo.getEvents(run.id).any { it.eventType == "PLAN_FAILED" })
    }
}
