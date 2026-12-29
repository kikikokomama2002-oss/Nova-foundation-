package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.example.automation.NovaAccessibilityService
import com.example.agent.AgentOrchestrator
import com.example.agent.control.CapabilityAssessment
import com.example.agent.control.CapabilityNegotiator
import com.example.agent.control.RuntimeCapabilitySnapshot
import com.example.agent.control.RuntimeCapabilityState
import com.example.ai.AiProviderFactory
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.tools.AppDiscoveryEngine
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CrossAppCapability
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.CrossAppRequest
import com.example.automation.CrossAppWorkflowTool
import com.example.automation.DirectShareComponentResolver
import com.example.automation.ExecutionStrategy
import com.example.automation.ManualInterventionReason
import com.example.automation.NodeBounds
import com.example.automation.NotesIntegrationAdapter
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.automation.WhatsAppSendState
import com.example.automation.WhatsAppSendWorkflow
import com.example.automation.WorkflowStage
import com.example.domain.ai.AiProvider
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.Conversation
import com.example.domain.model.MemoryRecord
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.UsageMetadata
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuManager
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaFinalActionRepairTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    private fun registerFakeApp(
        packageName: String,
        label: String,
        sendActivity: String? = null,
        createNoteActivity: String? = null
    ) {
        val pm = shadowOf(app.packageManager)
        val appInfo = ApplicationInfo().apply {
            this.packageName = packageName
            this.nonLocalizedLabel = label
            this.flags = 0
        }
        val pkgInfo = PackageInfo().apply {
            this.packageName = packageName
            this.applicationInfo = appInfo
        }
        pm.installPackage(pkgInfo)

        val mainName = "$packageName.MainActivity"
        val mainComp = ComponentName(packageName, mainName)
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                this.packageName = packageName
                this.name = mainName
                this.exported = true
                this.applicationInfo = appInfo
            }
        )
        pm.addIntentFilterForActivity(
            mainComp,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        )

        if (sendActivity != null) {
            val comp = ComponentName(packageName, sendActivity)
            val actInfo = ActivityInfo().apply {
                this.packageName = packageName
                this.name = sendActivity
                this.exported = true
                this.applicationInfo = appInfo
            }
            pm.addActivityIfNotPresent(comp)
            pm.addOrUpdateActivity(actInfo)
            val filter = IntentFilter(Intent.ACTION_SEND).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
            pm.addIntentFilterForActivity(comp, filter)
        }
        if (createNoteActivity != null) {
            val comp = ComponentName(packageName, createNoteActivity)
            val actInfo = ActivityInfo().apply {
                this.packageName = packageName
                this.name = createNoteActivity
                this.exported = true
                this.applicationInfo = appInfo
            }
            pm.addActivityIfNotPresent(comp)
            pm.addOrUpdateActivity(actInfo)
            val filter = IntentFilter(DirectShareComponentResolver.ACTION_CREATE_NOTE).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("text/plain")
            }
            pm.addIntentFilterForActivity(comp, filter)
        }
    }

    private class FakeDriver(
        override var isConnected: Boolean = true,
        private val snapshots: MutableList<UiScreenSnapshot> = mutableListOf(),
        private val clickResult: Boolean = true,
        private val backResult: Boolean = true
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeDriver"
        val clickedNodeIds = mutableListOf<String>()
        var backCount = 0
        var captureCount = 0
        private var snapIdx = 0

        override suspend fun captureScreen(): UiScreenSnapshot? {
            if (!isConnected || snapshots.isEmpty()) return null
            captureCount++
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
        override suspend fun performBack(): Boolean {
            backCount++
            return backResult
        }
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = true
    }

    private class FakeAiProvider(
        override val providerType: AiProviderType = AiProviderType.OPENAI,
        private val responses: MutableList<AiStreamEvent> = mutableListOf()
    ) : AiProvider {
        override suspend fun discoverModels(config: AiProviderConfig, apiKey: String?): ModelDiscoveryResult =
            ModelDiscoveryResult(success = true, models = emptyList())

        override suspend fun completeChat(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): AiStreamEvent = responses.removeFirstOrNull()
            ?: AiStreamEvent.Failed(AiChatError.MalformedResponse("No scripted AI response left"))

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

        override fun observeRuns(): Flow<List<AgentRun>> = runs.map { it.values.toList() }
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
        override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
            steps.forEach { upsertStep(it) }
        }
        override suspend fun replaceSteps(runId: String, newSteps: List<AgentPlanStep>) {
            steps.value = steps.value + (runId to newSteps.sortedBy { it.orderIndex })
        }
        override suspend fun appendEvent(event: AgentEventRecord) {
            events.value = events.value + (event.runId to (events.value[event.runId].orEmpty() + event))
        }
        override suspend fun deleteRun(runId: String) {
            runs.value = runs.value - runId
            steps.value = steps.value - runId
            events.value = events.value - runId
        }
        override suspend fun recoverInterruptedRuns(): Int = 0
        override suspend fun clearAll() {
            runs.value = emptyMap()
            steps.value = emptyMap()
            events.value = emptyMap()
        }
    }

    private class NoopActivityRepo : ActivityRepository {
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = emptyFlow()
        override suspend fun log(entry: ActivityLog) {}
        override suspend fun clearAll() {}
    }

    private class NoopMemoryRepo : MemoryRepository {
        override fun observeMemories(): Flow<List<MemoryRecord>> = emptyFlow()
        override suspend fun upsertMemory(record: MemoryRecord) {}
        override suspend fun deleteMemory(id: String) {}
        override suspend fun deleteAllMemories() {}
    }

    private class NoopConversationRepo : ConversationRepository {
        override fun observeConversations(): Flow<List<Conversation>> = emptyFlow()
        override fun observeMessages(conversationId: String): Flow<List<ChatMessage>> = emptyFlow()
        override suspend fun getMessagesSnapshot(conversationId: String): List<ChatMessage> = emptyList()
        override suspend fun createConversation(title: String, providerType: AiProviderType, modelId: String): Conversation =
            error("unused")
        override suspend fun updateConversationTitle(conversationId: String, title: String) {}
        override suspend fun updateConversationProvider(conversationId: String, providerType: AiProviderType, modelId: String) {}
        override suspend fun upsertMessage(message: ChatMessage) {}
        override suspend fun deleteMessagesAfter(conversationId: String, timestampExclusive: Long) {}
        override suspend fun deleteConversation(conversationId: String) {}
        override suspend fun deleteAllConversations() {}
    }

    private class DummyShizukuBackend : ShizukuBackend {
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

    private fun buildToolEngine(vararg tools: ToolHandler): ToolExecutionEngine {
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

    private fun makeCapSnapshot(a11yState: RuntimeCapabilityState, enabled: Boolean, connected: Boolean): RuntimeCapabilitySnapshot {
        val a11y = CapabilityAssessment(
            capabilityId = "accessibility",
            state = a11yState,
            permissionGranted = enabled || connected,
            serviceEnabled = enabled,
            serviceConnected = connected,
            backendExecutable = a11yState.isExecutable,
            summary = if (a11yState.isExecutable) "Connected" else "Disconnected",
            missingRequirement = if (a11yState.isExecutable) null else "Live NovaAccessibilityService binder"
        )
        val ok = CapabilityAssessment("ok", RuntimeCapabilityState.AVAILABLE, true, true, true, true, "OK")
        return RuntimeCapabilitySnapshot(a11y, ok, ok, ok, androidApiLevel = 33, capturedAtMs = 1_000L)
    }

    // 1. Orchestrator defers templated approval until prerequisite completes, then resolves before hashing
    @Test
    fun agentOrchestrator_defersTemplatedApproval_andResolvesBeforeHashing() = runTest {
        val executedArgs = mutableListOf<Map<String, String>>()
        val batteryTool = object : ToolHandler {
            override val definition = ToolDefinition(
                id = "device_info",
                name = "Device Info",
                category = ToolCategory.DEVICE_INFORMATION,
                description = "Read battery",
                status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList(),
                requiresUserConfirmation = false,
                riskLevel = ToolRiskLevel.LOW
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext) =
                ToolResult(
                    toolId = "device_info",
                    success = true,
                    summary = "Battery 82%",
                    data = mapOf("battery" to "82%")
                )
        }
        val sendTool = object : ToolHandler {
            override val definition = ToolDefinition(
                id = "cross_app_workflow",
                name = "Cross App",
                category = ToolCategory.ACCESSIBILITY,
                description = "Send message",
                status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList(),
                riskLevel = ToolRiskLevel.HIGH,
                requiresUserConfirmation = true,
                parameters = listOf(
                    com.example.domain.model.ToolParameter("action", com.example.domain.model.ToolParameterType.STRING, "Action", required = true),
                    com.example.domain.model.ToolParameter("contact", com.example.domain.model.ToolParameterType.STRING, "Contact", required = false),
                    com.example.domain.model.ToolParameter("body", com.example.domain.model.ToolParameterType.STRING, "Body", required = false)
                )
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult {
                executedArgs += parameters
                return ToolResult(
                    toolId = "cross_app_workflow",
                    success = true,
                    summary = "Sent message",
                    data = mapOf(
                        "verified" to "true",
                        "message_sent" to "true",
                        "workflow_stage_code" to "MESSAGE_SENT"
                    )
                )
            }
        }

        val planJson = """
            {
              "rationale": "Read battery then send message",
              "completion_criteria": ["Message sent"],
              "steps": [
                {"id": "s1", "description": "Check battery", "objective": "Read battery", "tool_id": "device_info", "arguments": {}, "risk": "LOW"},
                {"id": "s2", "description": "Send battery status", "objective": "Send WhatsApp", "tool_id": "cross_app_workflow", "arguments": {"action": "send_message", "contact": "Alice", "body": "Battery is {{battery}}"}, "depends_on": ["s1"], "risk": "HIGH", "requires_approval": true}
              ]
            }
        """.trimIndent()
        val ai = FakeAiProvider(
            responses = mutableListOf(
                AiStreamEvent.Completed(fullText = planJson, modelId = "gpt-4o", usage = UsageMetadata(10, 10, 20)),
                AiStreamEvent.Completed(fullText = "Done, sent battery 82%.", modelId = "gpt-4o", usage = UsageMetadata(10, 10, 20))
            )
        )
        val repo = InMemoryAgentRepo()
        val engine = buildToolEngine(batteryTool, sendTool)
        val factory = AiProviderFactory(openAiProvider = ai, geminiProvider = ai, anthropicProvider = ai)
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = repo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = NoopMemoryRepo(),
            conversationRepository = NoopConversationRepo(),
            activityRepository = NoopActivityRepo()
        )

        val initial = orchestrator.startGoal("Send my battery to Alice", AiProviderConfig(), "key")
        val afterStartSteps = repo.getSteps(initial.id)
        val debugInfo = "initial=${initial.state} stop=${initial.stopReason} steps=${afterStartSteps.map { "${it.stepId}:${it.toolId}:${it.status}:${it.approvalStatus}:${it.errorDetail}" }}"
        assertEquals(debugInfo, AgentTaskState.WAITING_FOR_APPROVAL, initial.state)
        assertEquals(debugInfo, AgentStepStatus.COMPLETED, afterStartSteps.first { it.stepId == "s1" }.status)
        assertEquals(debugInfo, AgentStepStatus.WAITING_FOR_APPROVAL, afterStartSteps.first { it.stepId == "s2" }.status)

        val afterApprove = orchestrator.approveStep(initial.id, "s2", AiProviderConfig(), "key")
        val finalSteps = repo.getSteps(initial.id)
        val s2Final = finalSteps.first { it.stepId == "s2" }
        assertEquals("Battery is 82%", s2Final.arguments["body"])
        assertEquals(1, executedArgs.size)
        assertEquals("Battery is 82%", executedArgs[0]["body"])
        assertEquals(AgentStepStatus.COMPLETED, s2Final.status)
        assertEquals(AgentTaskState.COMPLETED, afterApprove?.state)
    }

    // 2. CapabilityNegotiator maps cross_app_workflow UI actions to accessibility & resumeRun blocks
    @Test
    fun capabilityNegotiator_mapsCrossAppUiActionsToAccessibility_andResumeBlocksWhenDisconnected() = runTest {
        val disconnected = makeCapSnapshot(RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION, enabled = true, connected = false)

        assertEquals(
            "accessibility",
            disconnected.assessmentForTool("cross_app_workflow", mapOf("action" to "send_message"))?.capabilityId
        )
        assertEquals(
            "accessibility",
            disconnected.assessmentForTool(
                "cross_app_workflow",
                mapOf("action" to "execute_strategy", "capability" to "SEND_MESSAGE")
            )?.capabilityId
        )
        assertEquals(
            "accessibility",
            disconnected.assessmentForTool("cross_app_workflow", mapOf("accessibility_only" to "true"))?.capabilityId
        )
        assertEquals(
            "accessibility",
            disconnected.assessmentForTool("cross_app_workflow", mapOf("automation_steps_json" to "[{\"action\":\"click\"}]"))?.capabilityId
        )
        assertNull(
            disconnected.assessmentForTool("cross_app_workflow", mapOf("action" to "automation_status"))
        )

        var toolExecuted = false
        val sendTool = object : ToolHandler {
            override val definition = ToolDefinition(
                id = "cross_app_workflow",
                name = "Cross App",
                category = ToolCategory.ACCESSIBILITY,
                description = "Send message",
                status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList(),
                riskLevel = ToolRiskLevel.LOW
            )
            override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult {
                toolExecuted = true
                return ToolResult(toolId = "cross_app_workflow", success = true, summary = "should not run")
            }
        }
        val repo = InMemoryAgentRepo()
        val engine = buildToolEngine(sendTool)
        val ai = FakeAiProvider()
        val factory = AiProviderFactory(openAiProvider = ai, geminiProvider = ai, anthropicProvider = ai)
        val negotiator = object : CapabilityNegotiator {
            override fun assess(): RuntimeCapabilitySnapshot = disconnected
        }
        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = repo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = NoopMemoryRepo(),
            conversationRepository = NoopConversationRepo(),
            activityRepository = NoopActivityRepo(),
            capabilityNegotiator = negotiator
        )
        val run = AgentRun(
            id = "run_cap_block",
            goal = "Send message",
            state = AgentTaskState.PLAN_READY
        )
        repo.upsertRun(run)
        repo.replaceSteps(
            run.id,
            listOf(
                AgentPlanStep(
                    stepId = "s1",
                    runId = run.id,
                    orderIndex = 0,
                    description = "Send WhatsApp message",
                    objective = "Send",
                    toolId = "cross_app_workflow",
                    arguments = mapOf("action" to "send_message", "contact" to "Alice", "body" to "Hi"),
                    status = AgentStepStatus.PENDING
                )
            )
        )

        val resumed = orchestrator.resumeRun(run.id, AiProviderConfig(), "key")
        assertFalse(toolExecuted)
        assertTrue(resumed?.state != AgentTaskState.COMPLETED)
        assertEquals(AgentTaskState.FAILED, resumed?.state)
        assertEquals(
            "SERVICE_CONNECTION_DISCONNECTED",
            repo.getSteps(run.id).single().resultEvidence["cp_blocker_type"]
        )
    }

    // 3. NotesIntegrationAdapter: auto-save exit + cold launch polling + post-save polling + non-auto-save failure
    @Test
    fun notesIntegrationAdapter_handlesAutoSaveExitWithPolling_andFailsWhenNonAutoSaveMissingSave() = runTest {
        registerFakeApp(
            packageName = "com.samsung.android.app.notes",
            label = "Samsung Notes",
            sendActivity = "com.samsung.android.app.notes.ShareActivity",
            createNoteActivity = "com.samsung.android.app.notes.CreateNoteActivity"
        )
        val discovery = AppDiscoveryEngine(app)
        val launcherScreen = UiScreenSnapshot(
            packageName = "com.sec.android.app.launcher",
            activityName = "Launcher",
            root = AccessibleNode(nodeId = "l_root", packageName = "com.sec.android.app.launcher")
        )
        val editorScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "NoteEditorActivity",
            root = AccessibleNode(
                nodeId = "sn_root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "sn_nav_up",
                        packageName = "com.samsung.android.app.notes",
                        className = "android.widget.ImageButton",
                        contentDescription = "Navigate up",
                        isClickable = true,
                        bounds = NodeBounds(0, 80, 120, 200)
                    ),
                    AccessibleNode(
                        nodeId = "sn_body",
                        packageName = "com.samsung.android.app.notes",
                        className = "android.widget.EditText",
                        text = "Galaxy Check\nBattery 82%",
                        isEditable = true,
                        bounds = NodeBounds(40, 260, 1040, 1200)
                    )
                )
            )
        )
        val listScreen = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "NotesListActivity",
            root = AccessibleNode(
                nodeId = "sn_list_root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "sn_list_item",
                        packageName = "com.samsung.android.app.notes",
                        text = "Galaxy Check",
                        bounds = NodeBounds(40, 300, 1040, 440)
                    )
                )
            )
        )

        // 5 launcher frames (> old 4 polls), editor frame, 2 stale editor frames after exit (> old 1 poll), then list screen
        val samsungDriver = FakeDriver(
            snapshots = mutableListOf(
                launcherScreen, launcherScreen, launcherScreen, launcherScreen, launcherScreen,
                editorScreen,
                editorScreen, editorScreen,
                listScreen
            )
        )
        val adapter = NotesIntegrationAdapter(
            appDiscoveryEngine = discovery,
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {}
        )
        val saved = adapter.execute(
            request = CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "Galaxy Check",
                body = "Battery 82%"
            ),
            context = app,
            uiDriver = samsungDriver
        )
        assertTrue(saved.success)
        assertTrue(saved.verified)
        assertEquals(WorkflowStage.CONTENT_SAVED, saved.stage)
        assertEquals("autosave_exit", saved.metadata["save_mode"])
        assertEquals(listOf("sn_nav_up"), samsungDriver.clickedNodeIds)

        // Non-auto-save app with no Save button -> honest failure (success = false, verified = false)
        registerFakeApp(
            packageName = "org.example.anynotes",
            label = "Joplin Notes",
            sendActivity = "org.example.anynotes.ComposerActivity"
        )
        val joplinEditor = UiScreenSnapshot(
            packageName = "org.example.anynotes",
            activityName = "ComposerActivity",
            root = AccessibleNode(
                nodeId = "j_root",
                packageName = "org.example.anynotes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "j_body",
                        packageName = "org.example.anynotes",
                        className = "android.widget.EditText",
                        text = "Draft",
                        isEditable = true
                    )
                )
            )
        )
        val joplinResult = adapter.execute(
            request = CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Joplin Notes",
                title = "Draft",
                body = "Text"
            ),
            context = app,
            uiDriver = FakeDriver(snapshots = mutableListOf(joplinEditor))
        )
        assertFalse(joplinResult.success)
        assertFalse(joplinResult.verified)
        assertEquals(WorkflowStage.CONTENT_COMPOSED, joplinResult.stage)
        assertEquals(ManualInterventionReason.UNSUPPORTED_APP_FLOW, joplinResult.manualInterventionReason)
    }

    // 4. WhatsAppSendWorkflow: alternateRecipientName, tall-screen header, localized Send, CRLF normalization, disconnected reason
    @Test
    fun whatsAppSendWorkflow_matchesAlternateName_tallHeader_localizedSend_crlf_andDisconnectedReason() = runTest {
        val pkg = "com.whatsapp"
        val preSend = UiScreenSnapshot(
            packageName = pkg,
            activityName = "com.whatsapp.Conversation",
            root = AccessibleNode(
                nodeId = "root",
                packageName = pkg,
                bounds = NodeBounds(0, 0, 1080, 2400),
                children = listOf(
                    AccessibleNode(
                        nodeId = "wa_header",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/conversation_contact_name",
                        text = "Alice Smith",
                        bounds = NodeBounds(120, 500, 700, 570)
                    ),
                    AccessibleNode(
                        nodeId = "wa_entry",
                        packageName = pkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "$pkg:id/entry",
                        text = "Line 1\r\nLine 2  ",
                        isEditable = true,
                        bounds = NodeBounds(40, 2100, 860, 2240)
                    ),
                    AccessibleNode(
                        nodeId = "wa_send_es",
                        packageName = pkg,
                        className = "android.widget.ImageButton",
                        viewIdResourceName = "$pkg:id/send_btn",
                        contentDescription = "Enviar",
                        isClickable = true,
                        bounds = NodeBounds(900, 2100, 1040, 2240)
                    )
                )
            )
        )
        val postSend = UiScreenSnapshot(
            packageName = pkg,
            activityName = "com.whatsapp.Conversation",
            root = AccessibleNode(
                nodeId = "root",
                packageName = pkg,
                bounds = NodeBounds(0, 0, 1080, 2400),
                children = listOf(
                    AccessibleNode(
                        nodeId = "wa_header",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/conversation_contact_name",
                        text = "Alice Smith",
                        bounds = NodeBounds(120, 500, 700, 570)
                    ),
                    AccessibleNode(
                        nodeId = "wa_bubble",
                        packageName = pkg,
                        viewIdResourceName = "$pkg:id/message_text",
                        text = "Line 1\nLine 2",
                        bounds = NodeBounds(260, 1700, 1000, 1840)
                    ),
                    AccessibleNode(
                        nodeId = "wa_entry",
                        packageName = pkg,
                        className = "android.widget.EditText",
                        viewIdResourceName = "$pkg:id/entry",
                        text = "",
                        hintText = "Message",
                        isEditable = true,
                        bounds = NodeBounds(40, 2100, 860, 2240)
                    )
                )
            )
        )

        val driver = FakeDriver(snapshots = mutableListOf(preSend, postSend))
        val wf = WhatsAppSendWorkflow(
            intentLauncher = { _, _ -> Result.success(Unit) },
            delayFn = {},
            pollAttempts = 4,
            pollIntervalMs = 0L
        )
        val sent = wf.execute(
            context = app,
            targetAppName = "WhatsApp",
            targetPackage = pkg,
            recipientDisplayName = "Mom",
            recipientAddress = "+15551234567",
            messageBody = "Line 1\nLine 2",
            targetResolved = true,
            userApprovedForSend = true,
            uiDriver = driver,
            intent = Intent(Intent.ACTION_VIEW),
            explicitComponent = null,
            alternateRecipientName = "Alice Smith"
        )
        assertTrue(sent.success)
        assertTrue(sent.verified)
        assertEquals(WhatsAppSendState.SEND_VERIFIED.name, sent.metadata["whatsapp_send_state"])
        assertEquals(listOf("wa_send_es"), driver.clickedNodeIds)

        // When enabled in Settings but binder disconnected -> ACCESSIBILITY_DISCONNECTED
        val expectedComponent = "${app.packageName}/${NovaAccessibilityService::class.java.name}"
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, expectedComponent)
        Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        val disconn = wf.execute(
            context = app,
            targetAppName = "WhatsApp",
            targetPackage = pkg,
            recipientDisplayName = "Alice",
            recipientAddress = "+15551234567",
            messageBody = "Hi",
            targetResolved = true,
            userApprovedForSend = true,
            uiDriver = FakeDriver(isConnected = false),
            intent = Intent(Intent.ACTION_VIEW),
            explicitComponent = null
        )
        assertFalse(disconn.success)
        assertEquals(ManualInterventionReason.ACCESSIBILITY_DISCONNECTED, disconn.manualInterventionReason)
    }

    // 5. CrossAppWorkflowTool only marks FINAL_VERIFIED when verifying text or committing
    @Test
    fun crossAppWorkflowTool_gatesFinalVerifiedMilestoneOnCommitOrExpectedText() {
        val nextClick = CrossAppWorkflowTool.validateAutomationStepsJson(
            """[{"action":"click","exact_text":"Next"}]"""
        ).getOrThrow()
        assertEquals(WorkflowStage.DESTINATION_OPENED, nextClick.single().milestoneOnSuccess)

        val scrollStep = CrossAppWorkflowTool.validateAutomationStepsJson(
            """[{"action":"scroll_forward"}]"""
        ).getOrThrow()
        assertEquals(WorkflowStage.DESTINATION_OPENED, scrollStep.single().milestoneOnSuccess)

        val saveBtn = CrossAppWorkflowTool.validateAutomationStepsJson(
            """[{"action":"click","resource_id":"save_btn"}]"""
        ).getOrThrow()
        assertEquals(WorkflowStage.FINAL_VERIFIED, saveBtn.single().milestoneOnSuccess)

        val nextWithCheck = CrossAppWorkflowTool.validateAutomationStepsJson(
            """[{"action":"click","exact_text":"Next","expected_text_after":"Saved"}]"""
        ).getOrThrow()
        assertEquals(WorkflowStage.FINAL_VERIFIED, nextWithCheck.single().milestoneOnSuccess)
    }

    // 6. CrossAppExecutionEngine does not mask Accessibility failure with generic targeted share
    @Test
    fun crossAppExecutionEngine_preservesAccessibilityNotesFailureWithoutTargetedShareFallback() = runTest {
        registerFakeApp(
            packageName = "com.samsung.android.app.notes",
            label = "Samsung Notes",
            sendActivity = "com.samsung.android.app.notes.ShareActivity",
            createNoteActivity = "com.samsung.android.app.notes.CreateNoteActivity"
        )
        val launched = mutableListOf<Intent>()
        val discovery = AppDiscoveryEngine(app)
        val notesAdapter = NotesIntegrationAdapter(
            appDiscoveryEngine = discovery,
            intentLauncher = { _, intent ->
                launched += intent
                Result.success(Unit)
            },
            delayFn = {},
            editorPollAttempts = 2,
            editorPollIntervalMs = 0L
        )
        val emptyEditor = UiScreenSnapshot(
            packageName = "com.samsung.android.app.notes",
            activityName = "NoteEditorActivity",
            root = AccessibleNode(
                nodeId = "root",
                packageName = "com.samsung.android.app.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "editor",
                        packageName = "com.samsung.android.app.notes",
                        className = "android.widget.EditText",
                        text = "",
                        isEditable = true
                    )
                )
            )
        )
        val bridge = AccessibilityUiAutomationBridge(
            app,
            { FakeDriver(snapshots = mutableListOf(emptyEditor)) },
            { true },
            { true }
        )
        val shizukuManager = ShizukuManager(DummyShizukuBackend())
        val engine = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(listOf(notesAdapter)),
            uiAutomationBridge = bridge,
            shizukuManager = shizukuManager,
            appDiscoveryEngine = discovery,
            intentLauncher = { _, intent ->
                launched += intent
                Result.success(Unit)
            },
            delayFn = {}
        )

        val result = engine.execute(
            CrossAppRequest(
                capability = CrossAppCapability.CREATE_NOTE,
                targetAppQuery = "Samsung Notes",
                title = "MissingMarkerNote",
                body = "Unobserved body"
            )
        )

        assertFalse(result.success)
        assertFalse(result.verified)
        assertEquals(ExecutionStrategy.ACCESSIBILITY_AUTOMATION, result.selectedStrategy)
        assertEquals(1, launched.size)
        assertNotNull(result.errorDetail)
    }
}
