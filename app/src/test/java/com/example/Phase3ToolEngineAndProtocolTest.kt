package com.example

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.example.ai.ToolCallProtocolAdapter
import com.example.domain.model.ActivityLog
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.NotificationRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolCategory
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
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.tool.ToolHandler
import com.example.tools.BrowserControlTool
import com.example.tools.CommandPlanner
import com.example.tools.CompliantNotificationBridge
import com.example.tools.CompliantUiAutomationBridge
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DefaultToolValidator
import com.example.tools.DiagnosticsSnapshot
import com.example.tools.OptionalShizukuBridge
import com.example.tools.SafFileManagementTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3ToolEngineAndProtocolTest {

    private class FakeActivityRepository : ActivityRepository {
        val logs = mutableListOf<ActivityLog>()
        private val flow = MutableStateFlow<List<ActivityLog>>(emptyList())
        override fun observeActivityLogs(): Flow<List<ActivityLog>> = flow
        override suspend fun log(entry: ActivityLog) {
            logs.add(entry)
            flow.value = logs.toList()
        }
        override suspend fun clearAll() {
            logs.clear()
            flow.value = emptyList()
        }
    }

    private class FakePermissionRepository(
        private val grantedIds: Set<String> = emptySet()
    ) : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> =
            PermissionType.entries.map { type ->
                SystemPermissionState(
                    type = type,
                    title = type.name,
                    description = "",
                    rationale = "",
                    status = if (type.id in grantedIds) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                    targetPhase = "Phase 3",
                    checkedLive = true,
                    statusDetail = "fake:${type.id}"
                )
            }
    }

    private class FakeNotificationHistoryRepository : NotificationHistoryRepository {
        private val records = MutableStateFlow<List<NotificationRecord>>(emptyList())
        override fun observeNotifications(): Flow<List<NotificationRecord>> = records
        override suspend fun recordNotification(record: NotificationRecord) {
            records.value = listOf(record) + records.value
        }
        override suspend fun clearAll() {
            records.value = emptyList()
        }
    }

    private fun testHandler(
        id: String,
        risk: ToolRiskLevel = ToolRiskLevel.LOW,
        requiresConfirm: Boolean = false,
        perms: List<String> = emptyList(),
        params: List<ToolParameter> = emptyList(),
        timeoutMs: Long = 5_000L,
        block: suspend (Map<String, String>, ToolExecutionContext) -> ToolResult = { args, _ ->
            ToolResult(id, true, "OK:$id", args)
        }
    ): ToolHandler = object : ToolHandler {
        override val definition = ToolDefinition(
            id = id,
            name = "Tool $id",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Test handler $id",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = perms,
            requiresUserConfirmation = requiresConfirm,
            riskLevel = risk,
            parameters = params,
            timeoutMs = timeoutMs
        )

        override suspend fun execute(
            parameters: Map<String, String>,
            context: ToolExecutionContext
        ): ToolResult = block(parameters, context)
    }

    @Test
    fun validator_checksRequiredUnknownTypeEnumAndMaxLength() {
        val validator = DefaultToolValidator()
        val def = ToolDefinition(
            id = "sample",
            name = "Sample",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Test",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList(),
            parameters = listOf(
                ToolParameter("action", ToolParameterType.STRING, "act", required = true, enumValues = listOf("read", "write")),
                ToolParameter("count", ToolParameterType.INTEGER, "cnt", required = false),
                ToolParameter("flag", ToolParameterType.BOOLEAN, "flg", required = false),
                ToolParameter("mode", ToolParameterType.STRING, "mode", required = false, defaultValue = "fast")
            )
        )

        assertTrue(validator.validate(def, emptyMap()) is com.example.domain.tool.ToolValidationResult.Invalid)
        assertTrue(validator.validate(def, mapOf("action" to "read", "extra" to "1")) is com.example.domain.tool.ToolValidationResult.Invalid)
        assertTrue(validator.validate(def, mapOf("action" to "bad")) is com.example.domain.tool.ToolValidationResult.Invalid)
        assertTrue(validator.validate(def, mapOf("action" to "read", "count" to "abc")) is com.example.domain.tool.ToolValidationResult.Invalid)
        assertTrue(validator.validate(def, mapOf("action" to "read", "flag" to "maybe")) is com.example.domain.tool.ToolValidationResult.Invalid)
        assertTrue(validator.validate(def, mapOf("action" to "read", "mode" to "x".repeat(5000))) is com.example.domain.tool.ToolValidationResult.Invalid)

        val ok = validator.validate(def, mapOf("action" to "read", "count" to "3", "flag" to "true"))
        assertTrue(ok is com.example.domain.tool.ToolValidationResult.Valid)
        val sanitized = (ok as com.example.domain.tool.ToolValidationResult.Valid).sanitizedParameters
        assertEquals("fast", sanitized["mode"])
        assertEquals("3", sanitized["count"])
    }

    @Test
    fun engine_rejectsUnknownAndForbiddenShellTools() = runTest {
        val activity = FakeActivityRepository()
        val engine = ToolExecutionEngine(
            handlers = listOf(testHandler("safe_tool")),
            permissionManager = DefaultToolPermissionManager(FakePermissionRepository()),
            activityRepository = activity
        )

        listOf("shell", "exec", "bash", "adb", "eval", "unknown_xyz").forEach { id ->
            val res = engine.execute(ToolExecutionRequest(id, emptyMap(), null))
            assertTrue("Expected Denied for $id", res is ToolExecutionResult.Denied)
        }
        assertTrue(activity.logs.size >= 6)
    }

    @Test
    fun engine_gatesMissingPermissionsAndConfirmation() = runTest {
        val activity = FakeActivityRepository()
        val engine = ToolExecutionEngine(
            handlers = listOf(
                testHandler("needs_saf", perms = listOf("file_access")),
                testHandler("risky", risk = ToolRiskLevel.HIGH, requiresConfirm = true),
                testHandler(
                    id = "file_management",
                    risk = ToolRiskLevel.MODERATE,
                    requiresConfirm = false,
                    perms = listOf("file_access"),
                    params = listOf(ToolParameter("action", ToolParameterType.STRING, "op", true))
                )
            ),
            permissionManager = DefaultToolPermissionManager(FakePermissionRepository()),
            activityRepository = activity
        )

        val missing = engine.execute(ToolExecutionRequest("needs_saf", emptyMap(), null))
        assertTrue(missing is ToolExecutionResult.MissingPermission)

        val confirm = engine.execute(ToolExecutionRequest("risky", emptyMap(), null, userConfirmed = false))
        assertTrue(confirm is ToolExecutionResult.NeedsConfirmation)

        val allowed = engine.execute(ToolExecutionRequest("risky", emptyMap(), null, userConfirmed = true))
        assertTrue(allowed is ToolExecutionResult.Succeeded)

        assertTrue(engine.requiresApproval("file_management", mapOf("action" to "delete")))
        assertFalse(engine.requiresApproval("file_management", mapOf("action" to "list")))
    }

    @Test
    fun engine_handlesTimeoutCancellationAndRedactsSecretsInLogs() = runTest {
        val activity = FakeActivityRepository()
        val engine = ToolExecutionEngine(
            handlers = listOf(
                testHandler("slow_timeout", timeoutMs = 500L) { _, _ ->
                    delay(2_000L)
                    ToolResult("slow_timeout", true, "late")
                },
                testHandler("secret_echo", params = listOf(ToolParameter("note", ToolParameterType.STRING, "note", true))) { args, _ ->
                    ToolResult("secret_echo", true, "echoed ${args["note"]}")
                }
            ),
            permissionManager = DefaultToolPermissionManager(FakePermissionRepository()),
            activityRepository = activity
        )

        val timedOut = engine.execute(ToolExecutionRequest("slow_timeout", emptyMap(), null))
        assertTrue(timedOut is ToolExecutionResult.TimedOut)

        val secret = "sk-proj-1234567890abcdefghijklmnop"
        val res = engine.execute(ToolExecutionRequest("secret_echo", mapOf("note" to secret), null))
        assertTrue(res is ToolExecutionResult.Succeeded)
        val loggedDump = activity.logs.joinToString("\n") { "${it.description} ${it.errorDetail.orEmpty()}" }
        assertFalse("Secret must never appear in activity logs", loggedDump.contains(secret))

        val job = async {
            engine.execute(ToolExecutionRequest("slow_timeout", emptyMap(), null))
        }
        delay(50L)
        job.cancel(CancellationException("user stop"))
        val cancelledResult = runCatching { job.await() }.getOrNull()
        assertTrue(cancelledResult == null || cancelledResult is ToolExecutionResult.Cancelled)
    }

    @Test
    fun commandPlanner_buildsPlansAndRoundTripsArgsJson() {
        val engine = ToolExecutionEngine(
            handlers = listOf(
                testHandler("device_info", params = listOf(ToolParameter("section", ToolParameterType.STRING, "s", false))),
                testHandler("browser_control", params = listOf(
                    ToolParameter("action", ToolParameterType.STRING, "a", true),
                    ToolParameter("value", ToolParameterType.STRING, "v", true)
                )),
                testHandler("system_settings", params = listOf(ToolParameter("page", ToolParameterType.STRING, "p", true))),
                testHandler("media_control", params = listOf(
                    ToolParameter("action", ToolParameterType.STRING, "a", true),
                    ToolParameter("volume_percent", ToolParameterType.INTEGER, "vp", false)
                ))
            ),
            permissionManager = DefaultToolPermissionManager(FakePermissionRepository()),
            activityRepository = FakeActivityRepository()
        )
        val planner = CommandPlanner(engine)

        val multi = planner.buildPlanFromCommand("Check battery and open wifi settings")
        assertEquals(2, multi.steps.size)
        assertEquals(TaskStatus.AWAITING_APPROVAL, multi.task.status)

        val singleLow = planner.buildPlanFromCommand("Check battery")
        assertEquals(1, singleLow.steps.size)
        assertEquals(TaskStatus.READY, singleLow.task.status)

        val encoded = CommandPlanner.encodeArgsJson(mapOf("action" to "open_url", "value" to "https://example.com"))
        val decoded = CommandPlanner.decodeArgsJson(encoded)
        assertEquals("open_url", decoded["action"])
        assertEquals("https://example.com", decoded["value"])
    }

    @Test
    fun toolCallProtocolAdapter_encodesAndParsesOpenAiGeminiAndAnthropic() {
        val tools = listOf(
            ToolDefinition(
                id = "device_info",
                name = "Device Diagnostics",
                category = ToolCategory.DEVICE_INFORMATION,
                description = "Read battery and storage",
                status = ToolImplementationStatus.OPERATIONAL,
                requiredPermissionIds = emptyList(),
                parameters = listOf(
                    ToolParameter("section", ToolParameterType.STRING, "focus section", required = true, enumValues = listOf("all", "battery"))
                )
            )
        )
        val config = AiProviderConfig(providerType = AiProviderType.OPENAI, modelId = "gpt-4o-mini")
        val messages = listOf(ChatMessage("m1", "c1", ChatRole.USER, "Battery?", 1L))

        val openAiBody = ToolCallProtocolAdapter.buildOpenAiToolRequestBody(config, "gpt-4o-mini", messages, tools)
        assertTrue(openAiBody.contains("\"tools\""))
        assertTrue(openAiBody.contains("\"device_info\""))
        val openAiParsed = ToolCallProtocolAdapter.parseOpenAiResponse(
            """{"model":"gpt-4o-mini","choices":[{"message":{"content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"device_info","arguments":"{\"section\":\"battery\"}"}}]}}]}"""
        ).getOrThrow()
        assertEquals(1, openAiParsed.toolCalls.size)
        assertEquals("device_info", openAiParsed.toolCalls[0].toolId)
        assertEquals("battery", openAiParsed.toolCalls[0].arguments["section"])

        val geminiBody = ToolCallProtocolAdapter.buildGeminiToolRequestBody(config.copy(providerType = AiProviderType.GEMINI), messages, tools)
        assertTrue(geminiBody.contains("functionDeclarations"))
        val geminiParsed = ToolCallProtocolAdapter.parseGeminiResponse(
            """{"modelVersion":"gemini-2.5-flash","candidates":[{"content":{"parts":[{"functionCall":{"name":"device_info","args":{"section":"all"}}}]}}]}"""
        ).getOrThrow()
        assertEquals(1, geminiParsed.toolCalls.size)
        assertEquals("all", geminiParsed.toolCalls[0].arguments["section"])

        val anthropicBody = ToolCallProtocolAdapter.buildAnthropicToolRequestBody(config.copy(providerType = AiProviderType.ANTHROPIC), "claude-3-5-sonnet", messages, tools)
        assertTrue(anthropicBody.contains("input_schema"))
        val anthropicParsed = ToolCallProtocolAdapter.parseAnthropicResponse(
            """{"model":"claude-3-5-sonnet","content":[{"type":"text","text":"Checking battery"},{"type":"tool_use","id":"tu_1","name":"device_info","input":{"section":"battery"}}]}"""
        ).getOrThrow()
        assertEquals("Checking battery", anthropicParsed.text)
        assertEquals(1, anthropicParsed.toolCalls.size)
        assertEquals("tu_1", anthropicParsed.toolCalls[0].callId)
    }

    @Test
    fun browserUrlValidation_andSafNameSanitization_enforceSafety() {
        assertEquals("https://example.com", BrowserControlTool.validateHttpUrl("example.com"))
        assertEquals("http://example.org/docs", BrowserControlTool.validateHttpUrl("http://example.org/docs"))
        assertNull(BrowserControlTool.validateHttpUrl(""))
        assertNull(BrowserControlTool.validateHttpUrl("javascript:alert(1)"))
        assertNull(BrowserControlTool.validateHttpUrl("file:///etc/passwd"))
        assertNull(BrowserControlTool.validateHttpUrl("content://com.android.contacts"))

        assertEquals("notes.txt", SafFileManagementTool.sanitizeName("notes.txt"))
        assertNull(SafFileManagementTool.sanitizeName("../secret"))
        assertNull(SafFileManagementTool.sanitizeName("a/b"))
        assertNull(SafFileManagementTool.sanitizeName(""))
    }

    @Test
    fun diagnosticsSnapshot_neverReportsFakeZeroForMissingValues() {
        val snapshot = DiagnosticsSnapshot(
            batteryPercent = null,
            isCharging = null,
            batteryTempCelsius = null,
            availableStorageBytes = null,
            totalStorageBytes = null,
            availableMemoryBytes = null,
            totalMemoryBytes = null,
            deviceModel = "SM-G780F",
            manufacturer = "samsung",
            androidVersion = "13",
            sdkInt = 33,
            displayWidthPx = null,
            displayHeightPx = null,
            networkStatus = "Unavailable",
            wifiConnected = null,
            accessibilityStatus = "Compliant mode",
            notificationStatus = "Local NOVA alerts ready",
            shizukuStatus = "Not installed (optional)"
        )
        val map = snapshot.toFormattedMap()
        assertTrue(map["battery"]!!.contains("Unavailable"))
        assertEquals("Unavailable", map["storage"])
        assertEquals("Unavailable", map["memory"])
        assertEquals("Unavailable", map["display"])
        assertEquals("Unavailable", map["wifi"])
    }

    @Test
    fun compliantBridges_andSettingsMapping_reportHonestStates() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val uiBridge = CompliantUiAutomationBridge(ctx)
        assertFalse(uiBridge.isServiceDeclared)
        val inspect = uiBridge.inspectActiveUi(null)
        assertFalse(inspect.success)
        assertEquals(ToolErrorType.UNSUPPORTED_OPERATION, inspect.errorType)

        val notifBridge = CompliantNotificationBridge(ctx, FakeNotificationHistoryRepository())
        assertFalse(notifBridge.isListenerDeclared)

        val shizukuBridge = OptionalShizukuBridge(ctx)
        assertFalse(shizukuBridge.isInstalled)
        assertFalse(shizukuBridge.isAuthorized)

        val settingsTool = SystemSettingsTool(ctx)
        assertEquals(Settings.ACTION_WIFI_SETTINGS, settingsTool.resolveSettingsIntent("wifi")?.action)
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, settingsTool.resolveSettingsIntent("bluetooth")?.action)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, settingsTool.resolveSettingsIntent("accessibility")?.action)
        assertNotNull(settingsTool.resolveSettingsIntent("internet_panel"))
        assertNull(settingsTool.resolveSettingsIntent("nonexistent_page"))
    }
}
