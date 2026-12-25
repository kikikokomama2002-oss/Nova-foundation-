package com.example

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentOrchestrator
import com.example.agent.AgentPlanOutcome
import com.example.agent.AgentPlanValidator
import com.example.agent.AgentPlanner
import com.example.agent.AgentReplanner
import com.example.agent.AgentResponseSynthesizer
import com.example.agent.AgentResultVerifier
import com.example.agent.PlanValidationResult
import com.example.ai.AiHttpSupport
import com.example.ai.AiProviderFactory
import com.example.ai.CustomEndpointSecurityValidator
import com.example.ai.CustomModelDiscoveryEngine
import com.example.ai.UniversalCustomProvider
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomActivityRepository
import com.example.data.repository.RoomAgentRepository
import com.example.data.repository.RoomConversationRepository
import com.example.data.repository.RoomCustomProviderRepository
import com.example.data.repository.RoomMemoryRepository
import com.example.domain.model.ActivityLog
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentPlanType
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.AppPreferences
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.NotificationRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.ProviderConnectionState
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.ai.AiProvider
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ToolHandler
import com.example.reasoning.GoalUnderstandingEngine
import com.example.scheduler.NotificationCoordinator
import com.example.security.CipherProvider
import com.example.security.SecureCredentialStore
import com.example.tools.AppControlTool
import com.example.tools.BrowserControlTool
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceActionIntentBuilder
import com.example.tools.DeviceActionsTool
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.NaturalDateTimeParser
import com.example.tools.SafFileManagementTool
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive regression test suite covering NOVA bug-fix and stabilization areas:
 * custom providers (Groq/Friendli-style OpenAI-compatible gateways), credential sanitization,
 * connection state semantics, Agent DIRECT_RESPONSE, approval gating, grounded synthesis,
 * false-positive tool routing, Calendar/Alarm/WhatsApp intents, and notification cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComprehensiveBugFixTest {

    private lateinit var ctx: Context
    private lateinit var db: NovaDatabase

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun fakeClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun readBody(request: Request): String {
        val buf = Buffer()
        request.body?.writeTo(buf)
        return buf.readUtf8()
    }

    private class ReversibleFakeCipher(var failDecrypt: Boolean = false) : CipherProvider {
        override val backendDescription: String = "TestCipher"
        override fun encrypt(plaintext: String): String = "enc:$plaintext"
        override fun decrypt(ciphertext: String): String? {
            if (failDecrypt) return null
            return ciphertext.removePrefix("enc:").takeIf { ciphertext.startsWith("enc:") }
        }
    }

    private fun buildStubTool(
        id: String,
        name: String,
        risk: ToolRiskLevel = ToolRiskLevel.LOW,
        params: List<ToolParameter> = listOf(ToolParameter("action", ToolParameterType.STRING, "action", false)),
        onExecute: suspend (Map<String, String>) -> ToolResult = {
            ToolResult(id, true, "Executed $id", mapOf("ok" to "true"))
        }
    ): ToolHandler = object : ToolHandler {
        override val definition = ToolDefinition(
            id = id,
            name = name,
            category = ToolCategory.DEVICE_INFORMATION,
            description = name,
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            requiresUserConfirmation = false,
            riskLevel = risk,
            parameters = params
        )
        override suspend fun execute(parameters: Map<String, String>, context: ToolExecutionContext): ToolResult =
            onExecute(parameters)
    }

    private val openPermissions = object : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "Working Folder",
                description = "SAF folder access",
                rationale = "Working folder",
                status = PermissionStatus.GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = "Granted"
            ),
            SystemPermissionState(
                type = PermissionType.POST_NOTIFICATIONS,
                title = "Notifications",
                description = "Post local alerts",
                rationale = "Notifications",
                status = PermissionStatus.GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = "Granted"
            )
        )
    }

    // --- 1. Credential Sanitization & Decryptability ---

    @Test
    fun secureCredentialStore_sanitizesBearerAndWhitespace_andChecksDecryptability() {
        val prefs = ctx.getSharedPreferences("test_creds_${System.nanoTime()}", Context.MODE_PRIVATE)
        val cipher = ReversibleFakeCipher()
        val store = SecureCredentialStore(prefs, cipher)

        assertTrue(store.saveApiKey(AiProviderType.GEMINI, "  Bearer AIzaSyTestKey12345\r\n  "))
        assertTrue(store.hasApiKey(AiProviderType.GEMINI))
        assertEquals("AIzaSyTestKey12345", store.getApiKey(AiProviderType.GEMINI))

        // Corrupt / undecryptable ciphertext must report hasApiKey == false
        cipher.failDecrypt = true
        assertFalse(store.hasApiKey(AiProviderType.GEMINI))
        assertNull(store.getApiKey(AiProviderType.GEMINI))
    }

    @Test
    fun applyAuthAndHeaders_neverDoublePrefixesBearer_andCustomHeaderCannotOverrideAuth() {
        val provider = CustomProviderConfig(
            id = "friendli",
            displayName = "Friendli",
            baseUrl = "https://api.friendli.ai/serverless/v1",
            protocol = CustomApiProtocol.OPENAI_COMPATIBLE,
            authType = CustomAuthType.BEARER_TOKEN,
            customHeaders = mapOf("Authorization" to "Bearer stale-override", "X-Custom" to "ok")
        )
        val reqBuilder = Request.Builder().url("https://api.friendli.ai/serverless/v1/chat/completions")
        CustomEndpointSecurityValidator.applyAuthAndHeaders(reqBuilder, provider, "Bearer flp_real_key_987")
        val built = reqBuilder.build()

        assertEquals("Bearer flp_real_key_987", built.header("Authorization"))
        assertEquals("ok", built.header("X-Custom"))
    }

    // --- 2. Connection State & Groq/Friendli Mock HTTP ---

    @Test
    fun customProviderConnectionState_distinguishesNotTestedConnectedFailed() {
        val fresh = CustomProviderConfig(
            id = "p1", displayName = "Fresh", baseUrl = "https://api.example.com/v1",
            protocol = CustomApiProtocol.OPENAI_COMPATIBLE, authType = CustomAuthType.BEARER_TOKEN
        )
        assertEquals(ProviderConnectionState.NOT_TESTED, fresh.connectionState)

        val connected = fresh.copy(lastTestStatus = ModelCompatibilityStatus.VERIFIED)
        assertEquals(ProviderConnectionState.CONNECTED, connected.connectionState)

        val failedWithError = fresh.copy(
            lastTestStatus = ModelCompatibilityStatus.UNKNOWN,
            lastTestError = "HTTP 401: Unauthorized"
        )
        assertEquals(ProviderConnectionState.FAILED, failedWithError.connectionState)

        val incompatible = fresh.copy(lastTestStatus = ModelCompatibilityStatus.INCOMPATIBLE)
        assertEquals(ProviderConnectionState.FAILED, incompatible.connectionState)
    }

    @Test
    fun groqCompatibleGateway_discovers11Models_andCompletesChat() = runTest {
        val groqProvider = CustomProviderConfig(
            id = "groq",
            displayName = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            protocol = CustomApiProtocol.OPENAI_COMPATIBLE,
            authType = CustomAuthType.BEARER_TOKEN
        )
        val modelsJson = (1..10).joinToString(",") { """{"id":"groq-model-$it"}""" } +
            """,{"id":"openai/gpt-oss-120b","context_length":131072}"""
        val client = fakeClient { req ->
            assertEquals("Bearer gsk_test_123456", req.header("Authorization"))
            when {
                req.url.toString() == "https://api.groq.com/openai/v1/models" ->
                    jsonResponse(req, 200, """{"data":[$modelsJson]}""")
                req.url.toString() == "https://api.groq.com/openai/v1/chat/completions" -> {
                    val sentBody = readBody(req)
                    assertEquals("openai/gpt-oss-120b", org.json.JSONObject(sentBody).getString("model"))
                    jsonResponse(
                        req, 200,
                        """{"choices":[{"message":{"role":"assistant","content":"GROQ CONNECTED"}}]}"""
                    )
                }
                else -> jsonResponse(req, 404, """{"error":"unexpected"}""")
            }
        }
        val report = CustomModelDiscoveryEngine(client).discoverModels(groqProvider, "gsk_test_123456")
        assertTrue(report.success)
        assertEquals(11, report.discoveredModels.size)

        val provider = UniversalCustomProvider(groqProvider, modelProfile = null, baseClient = client)
        val events = provider.streamChatCompletion(
            config = AiProviderConfig(modelId = "openai/gpt-oss-120b", streamingEnabled = false),
            apiKey = "gsk_test_123456",
            messages = listOf(ChatMessage("m1", "c1", ChatRole.USER, "ping", 1L))
        ).toList()
        val done = events.filterIsInstance<AiStreamEvent.Completed>().firstOrNull()
        assertNotNull("Expected Completed event, got: $events", done)
        assertEquals("GROQ CONNECTED", done!!.fullText)
    }

    @Test
    fun friendliCompatibleGateway_handles401WithoutSecretLeak_andPersistsModelAcrossSwitch() = runTest {
        val repo = RoomCustomProviderRepository(db.customProviderDao(), db.customModelDao())
        val friendli = CustomProviderConfig(
            id = "friendli",
            displayName = "Friendli",
            baseUrl = "https://api.friendli.ai/serverless/v1",
            protocol = CustomApiProtocol.OPENAI_COMPATIBLE,
            authType = CustomAuthType.BEARER_TOKEN
        )
        repo.upsertProvider(friendli)
        val manual = CustomModelEntry(
            id = "friendli::meta-llama/Llama-3.3-70B-Instruct",
            providerId = "friendli",
            modelId = "meta-llama/Llama-3.3-70B-Instruct",
            displayName = "Llama 3.3 70B"
        )
        repo.upsertModel(manual)
        assertEquals(1, repo.getModelsForProvider("friendli").size)

        val factory = AiProviderFactory(customProviderRepository = repo)
        factory.recordCustomProviderOutcome("friendli", manual.modelId, success = false, errorDetail = "HTTP 401")
        val updated = repo.getProvider("friendli")!!
        assertEquals(ProviderConnectionState.FAILED, updated.connectionState)
        assertEquals("HTTP 401", updated.lastTestError)

        val error = AiHttpSupport.mapHttpError(
            providerName = "Friendli",
            code = 401,
            rawMessage = "Invalid key flp_super_secret_token_999",
            modelId = manual.modelId,
            apiKeyUsed = "flp_super_secret_token_999"
        )
        assertTrue(error is AiChatError.InvalidCredentials)
        assertFalse(error.userMessage.contains("flp_super_secret_token_999"))
    }

    // --- 3. Cancellation Request Token Guard ---

    @Test
    fun requestTokenGuard_discardsLateEmissionAfterCancel() {
        val activeToken = AtomicLong(1L)
        val startedToken = activeToken.get()
        val applied = mutableListOf<String>()

        // Simulate user cancelling -> token advances
        activeToken.incrementAndGet()

        val lateChunk = "stale delta from cancelled request"
        if (startedToken == activeToken.get()) {
            applied.add(lateChunk)
        }
        assertTrue(applied.isEmpty())
    }

    // --- 4. Agent DIRECT_RESPONSE, Approval Gate & Grounded Synthesis ---

    @Test
    fun agentPlanner_emitsDirectResponse_forNoToolArithmeticAndKnowledgeQuestions() {
        val activityRepo = RoomActivityRepository(db.activityLogDao())
        val engine = ToolExecutionEngine(
            handlers = listOf(buildStubTool(DeviceDiagnosticsTool.TOOL_ID, "Diagnostics")),
            permissionManager = DefaultToolPermissionManager(openPermissions),
            activityRepository = activityRepo
        )
        val planner = CommandPlanner(engine)
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("Explain in one sentence what an API is. Do not execute any tools."))
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("Explain RAM vs storage"))
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("What is 17 * 23?"))
        assertTrue(planner.extractDeterministicProposals("Explain RAM vs storage").isEmpty())
        assertTrue(planner.extractDeterministicProposals("2 + 2").isEmpty())
        assertTrue(planner.extractDeterministicProposals("Explain in one sentence what an API is. Do not execute any tools.").isEmpty())
    }

    @Test
    fun agentOrchestrator_executesDirectResponseWithoutToolValidatorFailure() = runTest {
        val activityRepo = RoomActivityRepository(db.activityLogDao())
        val agentRepo = RoomAgentRepository(db.agentRunDao(), db.agentStepDao(), db.agentEventDao())
        val convRepo = RoomConversationRepository(db.conversationDao(), db.messageDao())
        val memRepo = RoomMemoryRepository(db.memoryDao())
        val toolCalls = AtomicInteger(0)
        val engine = ToolExecutionEngine(
            handlers = listOf(
                buildStubTool(DeviceDiagnosticsTool.TOOL_ID, "Diagnostics") {
                    toolCalls.incrementAndGet()
                    ToolResult(DeviceDiagnosticsTool.TOOL_ID, true, "Battery 80%")
                }
            ),
            permissionManager = DefaultToolPermissionManager(openPermissions),
            activityRepository = activityRepo
        )
        val fakeProvider = object : AiProvider {
            override val providerType = AiProviderType.OPENAI
            override fun streamChatCompletion(config: AiProviderConfig, apiKey: String?, messages: List<ChatMessage>) = flow {
                emit(AiStreamEvent.Completed("An API is a contract that lets two software systems communicate.", config.modelId))
            }
            override suspend fun completeChat(config: AiProviderConfig, apiKey: String?, messages: List<ChatMessage>) =
                AiStreamEvent.Completed("An API is a contract that lets two software systems communicate.", config.modelId)
            override suspend fun testConnection(config: AiProviderConfig, apiKey: String?) =
                com.example.domain.model.ConnectionTestResult(true, "OK", 10L)
            override suspend fun discoverModels(config: AiProviderConfig, apiKey: String?) =
                ModelDiscoveryResult(true, emptyList())
        }
        val factory = AiProviderFactory(openAiProvider = fakeProvider)
        val validator = AgentPlanValidator(engine)
        val directPlan = AgentPlan(
            version = 1,
            goal = "Explain in one sentence what an API is. Do not execute any tools.",
            rationale = "Direct response",
            completionCriteria = listOf("Answer directly."),
            steps = emptyList(),
            planType = AgentPlanType.DIRECT_RESPONSE
        )
        assertTrue(validator.validate(directPlan, AgentBudgetLimits()) is PlanValidationResult.Valid)

        val orchestrator = AgentOrchestrator.createDefault(
            agentRepository = agentRepo,
            providerFactory = factory,
            toolExecutionEngine = engine,
            commandPlanner = CommandPlanner(engine),
            memoryRepository = memRepo,
            conversationRepository = convRepo,
            activityRepository = activityRepo,
            permissionRepository = openPermissions
        )
        val run = orchestrator.startGoal(
            goal = "Explain in one sentence what an API is. Do not execute any tools.",
            config = AiProviderConfig(providerType = AiProviderType.OPENAI, modelId = "gpt-4o-mini"),
            apiKey = "sk-test-123"
        )
        assertEquals(AgentTaskState.COMPLETED, run.state)
        assertEquals("An API is a contract that lets two software systems communicate.", run.finalReportSummary)
        assertEquals(0, toolCalls.get())
    }

    @Test
    fun toolExecutionEngine_requiresApprovalForAllMutatingFileActions() {
        val activityRepo = RoomActivityRepository(db.activityLogDao())
        val engine = ToolExecutionEngine(
            handlers = listOf(
                buildStubTool(
                    id = SafFileManagementTool.TOOL_ID,
                    name = "File Management (SAF)",
                    risk = ToolRiskLevel.MODERATE
                ),
                buildStubTool(
                    id = DeviceActionsTool.TOOL_ID,
                    name = "Device Actions",
                    risk = ToolRiskLevel.MODERATE
                )
            ),
            permissionManager = DefaultToolPermissionManager(openPermissions),
            activityRepository = activityRepo
        )
        listOf("create_text", "write_text", "export", "create_folder", "rename", "copy", "delete").forEach { action ->
            assertTrue("Expected approval required for $action", engine.requiresApproval(SafFileManagementTool.TOOL_ID, mapOf("action" to action)))
        }
        assertFalse(engine.requiresApproval(SafFileManagementTool.TOOL_ID, mapOf("action" to "list")))
        assertFalse(engine.requiresApproval(SafFileManagementTool.TOOL_ID, mapOf("action" to "read_text")))
        assertTrue(engine.requiresApproval(DeviceActionsTool.TOOL_ID, mapOf("action" to "compose_whatsapp")))
    }

    @Test
    fun responseSynthesizer_returnsGroundedBatteryAndFileContents_notGenericWrapper() {
        val run = AgentRun(id = "r1", goal = "Check battery", state = AgentTaskState.COMPLETED)
        val batteryStep = AgentPlanStep(
            stepId = "s1", runId = "r1", orderIndex = 0, description = "Check battery",
            objective = "battery", toolId = DeviceDiagnosticsTool.TOOL_ID,
            status = AgentStepStatus.COMPLETED,
            resultEvidence = mapOf("battery_percent" to "74", "battery_status" to "Charging")
        )
        val batteryText = AgentResponseSynthesizer.synthesize(
            run, listOf(batteryStep),
            AgentVerificationReport(AgentVerificationStatus.VERIFIED_SUCCESS, "1/1", emptyMap(), listOf("s1"), emptyList(), emptyList(), emptyList()),
            AgentTaskState.COMPLETED
        )
        assertEquals("Battery: 74% (Charging)", batteryText)
        assertFalse(batteryText.contains("All 1/1 steps"))

        val readStep = AgentPlanStep(
            stepId = "s2", runId = "r1", orderIndex = 0, description = "Read note.txt",
            objective = "read", toolId = SafFileManagementTool.TOOL_ID,
            arguments = mapOf("action" to "read_text", "name" to "note.txt"),
            status = AgentStepStatus.COMPLETED,
            resultEvidence = mapOf("name" to "note.txt", "content" to "hello nova")
        )
        val readText = AgentResponseSynthesizer.synthesize(
            run, listOf(readStep),
            AgentVerificationReport(AgentVerificationStatus.VERIFIED_SUCCESS, "1/1", emptyMap(), listOf("s2"), emptyList(), emptyList(), emptyList()),
            AgentTaskState.COMPLETED
        )
        assertTrue(readText.contains("hello nova"))
        assertTrue(readText.contains("note.txt"))
    }

    // --- 5. Tool Routing Regressions ---

    @Test
    fun commandPlanner_routesBatteryFilesAndAppsAccurately_neverMisroutesFileToBrowser() {
        val activityRepo = RoomActivityRepository(db.activityLogDao())
        val engine = ToolExecutionEngine(
            handlers = listOf(
                buildStubTool(DeviceDiagnosticsTool.TOOL_ID, "Diagnostics"),
                buildStubTool(SafFileManagementTool.TOOL_ID, "File Management"),
                buildStubTool(BrowserControlTool.TOOL_ID, "Browser"),
                buildStubTool(AppControlTool.TOOL_ID, "App Control"),
                buildStubTool(DeviceActionsTool.TOOL_ID, "Device Actions")
            ),
            permissionManager = DefaultToolPermissionManager(openPermissions),
            activityRepository = activityRepo
        )
        val planner = CommandPlanner(engine)

        val battery = planner.extractDeterministicProposals("Check my battery level")
        assertEquals(listOf(DeviceDiagnosticsTool.TOOL_ID), battery.map { it.toolId })

        val readFile = planner.extractDeterministicProposals("Read the file notes.txt")
        assertEquals(listOf(SafFileManagementTool.TOOL_ID), readFile.map { it.toolId })
        assertEquals("read_text", readFile.first().arguments["action"])

        val createFile = planner.extractDeterministicProposals("Create a file named report.txt saying test body")
        assertEquals(listOf(SafFileManagementTool.TOOL_ID), createFile.map { it.toolId })
        assertEquals("create_text", createFile.first().arguments["action"])
        assertEquals("report.txt", createFile.first().arguments["name"])

        val searchFile = planner.extractDeterministicProposals("Search file report.txt")
        assertFalse(searchFile.any { it.toolId == BrowserControlTool.TOOL_ID })

        val launch = planner.extractDeterministicProposals("Open Samsung Notes")
        assertEquals(listOf(AppControlTool.TOOL_ID), launch.map { it.toolId })

        val goalTools = GoalUnderstandingEngine.inferMatchingTools("explain ram vs storage", engine.listRegisteredTools())
        assertTrue(goalTools.isEmpty())
    }

    // --- 6. Calendar Date/Time, Alarm Permission & WhatsApp Compose ---

    @Test
    fun naturalDateTimeParser_andCalendarIntent_setLocalBeginAndEndTimes() {
        val refCal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 23, 14, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val parsed = NaturalDateTimeParser.parse("Team Sync tomorrow at 10 AM", referenceMillis = refCal.timeInMillis)
        assertNotNull(parsed)
        val range = parsed!!
        val startCal = Calendar.getInstance().apply { timeInMillis = range.startMillis }
        assertEquals(2026, startCal.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, startCal.get(Calendar.MONTH))
        assertEquals(24, startCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(10, startCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, startCal.get(Calendar.MINUTE))
        assertEquals(range.startMillis + 3600_000L, range.endMillis)

        val result = DeviceActionIntentBuilder.build(
            "add_calendar_event",
            mapOf(
                "title" to "Team Sync",
                "begin_time_ms" to range.startMillis.toString(),
                "end_time_ms" to range.endMillis.toString()
            )
        ).getOrThrow()
        assertEquals(Intent.ACTION_INSERT, result.first.action)
        assertEquals(range.startMillis, result.first.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1L))
        assertEquals(range.endMillis, result.first.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1L))
    }

    @Test
    fun alarmAndWhatsappIntents_areSafeAndHonest() {
        val alarm = DeviceActionIntentBuilder.build("create_alarm", mapOf("hour" to "7", "minute" to "30")).getOrThrow()
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.first.action)
        assertEquals(7, alarm.first.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(30, alarm.first.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))

        val whatsapp = DeviceActionIntentBuilder.build(
            "compose_whatsapp",
            mapOf("target" to "+15551234567", "body" to "On my way")
        ).getOrThrow()
        assertEquals(Intent.ACTION_VIEW, whatsapp.first.action)
        assertTrue(whatsapp.first.data.toString().startsWith("https://api.whatsapp.com/send?phone=15551234567"))
        assertTrue(whatsapp.second.contains("not sent automatically", ignoreCase = true))
    }

    // --- 7. Notification Lifecycle Cleanup ---

    @Test
    fun notificationCoordinator_cancelsApprovalNotificationWithDeterministicTag() = runTest {
        val posted = mutableListOf<Pair<String?, Int?>>()
        val cancelled = mutableListOf<Pair<String?, Int>>()
        val bridge = object : NotificationBridge {
            override val isListenerDeclared = false
            override val isListenerConnected = false
            override val canPostLocalNotifications = true
            override val statusSummary = "Ready"
            override suspend fun postLocalNotification(
                title: String,
                body: String,
                channelId: String,
                tag: String?,
                notificationId: Int?
            ): ToolResult {
                posted.add(tag to notificationId)
                return ToolResult("notifications", true, "Posted")
            }
            override suspend fun cancelNotification(tag: String?, notificationId: Int): Boolean {
                cancelled.add(tag to notificationId)
                return true
            }
            override suspend fun listAvailableNotifications(redactSensitive: Boolean) = emptyList<NotificationRecord>()
        }
        val prefs = object : PreferencesRepository {
            private val state = MutableStateFlow(AppPreferences(notificationsEnabled = true))
            override val preferencesFlow: Flow<AppPreferences> = state
            override suspend fun updateThemeMode(mode: com.example.domain.model.AppThemeMode) = Unit
            override suspend fun updateLanguage(language: com.example.domain.model.AppLanguage) = Unit
            override suspend fun updateNotificationsEnabled(enabled: Boolean) { state.value = state.value.copy(notificationsEnabled = enabled) }
            override suspend fun updateSaveConversationHistory(enabled: Boolean) = Unit
            override suspend fun updatePrivacyRedactLogs(enabled: Boolean) = Unit
            override suspend fun updateAiConfig(config: AiProviderConfig) = Unit
            override suspend fun updateVoiceSettings(settings: com.example.domain.model.VoiceSettings) = Unit
        }
        val coordinator = NotificationCoordinator(bridge, prefs)
        assertTrue(coordinator.notifyApprovalNeeded("Create report.txt", "Approval required", "run-abc-123"))
        assertTrue(coordinator.cancelApprovalNotification("run-abc-123"))
        assertEquals(1, posted.size)
        assertEquals(1, cancelled.size)
        assertEquals(posted.first().first, cancelled.first().first)
        assertEquals(posted.first().second, cancelled.first().second)
    }
}
