package com.example

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiHttpSupport
import com.example.ai.AnthropicProvider
import com.example.ai.GeminiProvider
import com.example.ai.OpenAiProvider
import com.example.ai.OpenAiResponseParser
import com.example.ai.ToolCallProtocolAdapter
import com.example.domain.ai.ContextWindowTrimmer
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ModelAvailabilityStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolRiskLevel
import com.example.reasoning.GoalUnderstandingEngine
import com.example.tools.AppControlTool
import com.example.tools.AppDiscoveryEngine
import com.example.tools.AppDiscoveryMatcher
import com.example.tools.AppMatchResult
import com.example.tools.AppResolver
import com.example.tools.BrowserControlTool
import com.example.tools.ClipboardTool
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceActionIntentBuilder
import com.example.tools.DeviceActionsTool
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.DiscoveredApp
import com.example.tools.ListInstalledAppsTool
import com.example.tools.MediaControlTool
import com.example.tools.SafFileManagementTool
import com.example.tools.SystemSettingsTool
import com.example.tools.ToolExecutionEngine
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.model.ActivityLog
import com.example.domain.model.PermissionStatus
import com.example.domain.model.SystemPermissionState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpgradeRegressionTest {

    private val zeroParamTool = ToolDefinition(
        id = "shizuku_status",
        name = "Shizuku Status",
        category = ToolCategory.SHIZUKU,
        description = "Checks Shizuku status",
        status = ToolImplementationStatus.RESTRICTED_BY_POLICY,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.LOW,
        parameters = emptyList()
    )

    private val oneParamTool = ToolDefinition(
        id = "device_info",
        name = "Device Diagnostics",
        category = ToolCategory.DEVICE_INFORMATION,
        description = "Device info",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter("section", ToolParameterType.STRING, "Focus section", required = false)
        )
    )

    private fun msg(role: ChatRole, content: String, idx: Long = 0L) = ChatMessage(
        id = "m_$idx",
        conversationId = "c1",
        role = role,
        content = content,
        timestamp = idx
    )

    @Test
    fun geminiToolRequestMergesTurnsStripsLeadingModelAndOmitsEmptyParameters() {
        val history = listOf(
            msg(ChatRole.ASSISTANT, "Stale greeting", 1),
            msg(ChatRole.USER, "First user line", 2),
            msg(ChatRole.USER, "Second user line", 3),
            msg(ChatRole.ASSISTANT, "Model answer", 4),
            msg(ChatRole.USER, "Follow-up", 5)
        )
        val json = ToolCallProtocolAdapter.buildGeminiToolRequestBody(
            config = AiProviderConfig(providerType = AiProviderType.GEMINI, systemPrompt = "Sys"),
            messages = history,
            tools = listOf(zeroParamTool, oneParamTool)
        )
        val root = JSONObject(json)
        assertTrue(root.has("system_instruction"))
        val contents = root.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        assertEquals(2, contents.getJSONObject(0).getJSONArray("parts").length())
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals("user", contents.getJSONObject(2).getString("role"))

        val decls = root.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertFalse("Gemini must omit parameters for 0-param tool", decls.getJSONObject(0).has("parameters"))
        assertTrue("Gemini must keep parameters for non-empty tool", decls.getJSONObject(1).has("parameters"))
    }

    @Test
    fun anthropicToolRequestMergesTurnsAndStripsLeadingAssistant() {
        val history = listOf(
            msg(ChatRole.ASSISTANT, "Old assistant", 1),
            msg(ChatRole.USER, "Hi", 2),
            msg(ChatRole.USER, "More context", 3),
            msg(ChatRole.ASSISTANT, "Sure", 4),
            msg(ChatRole.USER, "Go ahead", 5)
        )
        val json = ToolCallProtocolAdapter.buildAnthropicToolRequestBody(
            config = AiProviderConfig(providerType = AiProviderType.ANTHROPIC),
            modelId = "claude-sonnet-4-20250514",
            messages = history,
            tools = listOf(oneParamTool)
        )
        val msgs = JSONObject(json).getJSONArray("messages")
        assertEquals(3, msgs.length())
        assertEquals("user", msgs.getJSONObject(0).getString("role"))
        assertTrue(msgs.getJSONObject(0).getString("content").contains("More context"))
        assertEquals("assistant", msgs.getJSONObject(1).getString("role"))
        assertEquals("user", msgs.getJSONObject(2).getString("role"))
    }

    @Test
    fun openAiReasoningModelsUseMaxCompletionTokensAndOmitStreamOptions() {
        val toolJson = ToolCallProtocolAdapter.buildOpenAiToolRequestBody(
            config = AiProviderConfig(providerType = AiProviderType.OPENAI, maxOutputTokens = 512),
            modelId = "o3-mini",
            messages = listOf(msg(ChatRole.USER, "Plan my day", 1)),
            tools = listOf(oneParamTool)
        )
        val toolRoot = JSONObject(toolJson)
        assertEquals(512, toolRoot.getInt("max_completion_tokens"))
        assertFalse(toolRoot.has("max_tokens"))

        val provider = OpenAiProvider()
        val streamJson = provider.buildRequestPayload(
            config = AiProviderConfig(providerType = AiProviderType.OPENAI, maxOutputTokens = 1024, streamingEnabled = true),
            modelId = "gpt-5-mini",
            messages = listOf(msg(ChatRole.USER, "Hello", 1))
        )
        val streamRoot = JSONObject(streamJson)
        assertEquals(1024, streamRoot.getInt("max_completion_tokens"))
        assertFalse(streamRoot.has("max_tokens"))
        assertFalse(streamRoot.has("stream_options"))
    }

    @Test
    fun providersBlockEmptyHistoryAndInvalidModelIdBeforeHttp() = runBlocking {
        val hits = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            hits.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }).build()

        val openAi = OpenAiProvider(client = client, retryDelayMs = 1L)
        val gemini = GeminiProvider(client = client, retryDelayMs = 1L)
        val anthropic = AnthropicProvider(client = client, retryDelayMs = 1L)

        val e1 = openAi.streamChatCompletion(
            AiProviderConfig(providerType = AiProviderType.OPENAI, modelId = "gpt-4o-mini"),
            "sk-test-12345",
            emptyList()
        ).toList().single()
        val e2 = gemini.streamChatCompletion(
            AiProviderConfig(providerType = AiProviderType.GEMINI, modelId = "bad model id"),
            "AIza-test-12345",
            listOf(msg(ChatRole.USER, "Hi", 1))
        ).toList().single()
        val e3 = anthropic.streamChatCompletion(
            AiProviderConfig(providerType = AiProviderType.ANTHROPIC, modelId = "claude-3-5-sonnet-latest"),
            "sk-ant-test-12345",
            listOf(msg(ChatRole.ASSISTANT, "Orphan assistant", 1))
        ).toList().single()

        assertTrue(e1 is AiStreamEvent.Failed && e1.error is AiChatError.InvalidRequest)
        assertTrue(e2 is AiStreamEvent.Failed && e2.error is AiChatError.InvalidRequest)
        assertTrue(e3 is AiStreamEvent.Failed && e3.error is AiChatError.InvalidRequest)
        assertEquals(0, hits.get())
    }

    @Test
    fun retryLogicRetries408AndHonorsNoRetryOn400AndFreeTierQuota429() = runBlocking {
        // 408 -> 200 should retry once
        val hits408 = AtomicInteger(0)
        val c408 = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val n = hits408.incrementAndGet()
            val code = if (n == 1) 408 else 200
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Timeout")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }).build()
        val req = Request.Builder().url("https://example.com/test").build()
        AiHttpSupport.executeWithBoundedRetry(c408, req, initialDelayMs = 1L, jitterProvider = { 0L }).use {
            assertEquals(200, it.code)
        }
        assertEquals(2, hits408.get())

        // 400 must never retry
        val hits400 = AtomicInteger(0)
        val c400 = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            hits400.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .body("""{"message":"bad field"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }).build()
        AiHttpSupport.executeWithBoundedRetry(c400, req, initialDelayMs = 1L, jitterProvider = { 0L }).use {
            assertEquals(400, it.code)
        }
        assertEquals(1, hits400.get())

        // 429 with free_tier limit: 0 must NOT retry
        val hitsQuota = AtomicInteger(0)
        val cQuota = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            hitsQuota.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .body("""{"error":{"message":"Quota exceeded for free_tier, limit: 0"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }).build()
        AiHttpSupport.executeWithBoundedRetry(cQuota, req, initialDelayMs = 1L, jitterProvider = { 0L }).use {
            assertEquals(429, it.code)
        }
        assertEquals(1, hitsQuota.get())
    }

    @Test
    fun fallbackErrorParserAndOpenAiNonChatModelFlaggingWork() {
        assertEquals("bad param", AiHttpSupport.extractFallbackErrorMessage("""{"detail":"bad param"}"""))
        assertEquals("plain failure", AiHttpSupport.extractFallbackErrorMessage("plain failure"))
        assertTrue(AiHttpSupport.extractFallbackErrorMessage("<html><body>502</body></html>")!!.contains("HTML"))

        val modelsJson = """
            {"data":[
              {"id":"gpt-4o-mini"},
              {"id":"whisper-1"},
              {"id":"text-embedding-3-small"},
              {"id":"dall-e-3"}
            ]}
        """.trimIndent()
        val parsed = OpenAiResponseParser().parseModelsList(modelsJson).getOrThrow().associateBy { it.modelId }
        assertEquals(ModelAvailabilityStatus.AVAILABLE, parsed["gpt-4o-mini"]?.availabilityStatus)
        assertNull(parsed["gpt-4o-mini"]?.supportsTextGeneration)
        assertEquals(false, parsed["whisper-1"]?.supportsTextGeneration)
        assertEquals(ModelAvailabilityStatus.UNKNOWN, parsed["whisper-1"]?.availabilityStatus)
        assertEquals(false, parsed["text-embedding-3-small"]?.supportsTextGeneration)
        assertEquals(false, parsed["dall-e-3"]?.supportsTextGeneration)
    }

    @Test
    fun contextWindowTrimmerPreservesToolResultSystemMessagesAsUserContext() {
        val raw = listOf(
            msg(ChatRole.USER, "Check battery", 1),
            msg(ChatRole.SYSTEM, "Tool result [device_info]: Battery 85%", 2),
            msg(ChatRole.SYSTEM, "Unrelated system note", 3)
        )
        val prepared = ContextWindowTrimmer.prepareMessagesForProvider(raw, maxMessages = 10)
        assertEquals(2, prepared.size)
        assertEquals(ChatRole.USER, prepared[0].role)
        assertEquals(ChatRole.USER, prepared[1].role)
        assertTrue(prepared[1].content.contains("Tool result [device_info]"))
    }

    @Test
    fun appDiscoveryEngineFindsSamsungNotesWithoutCategoryDefault() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shadowPm = shadowOf(context.packageManager)

        val pkgName = "com.samsung.android.app.notes"
        val appInfo = ApplicationInfo().apply {
            packageName = pkgName
            name = "Samsung Notes"
            nonLocalizedLabel = "Samsung Notes"
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkgName
            applicationInfo = appInfo
        }
        shadowPm.installPackage(pkgInfo)

        val resolveInfo = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = pkgName
                name = "$pkgName.MainActivity"
                exported = true
                nonLocalizedLabel = "Samsung Notes"
                applicationInfo = appInfo
            }
        }
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        shadowPm.addResolveInfoForIntent(launcherIntent, resolveInfo)

        val engine = AppDiscoveryEngine(context)
        val resolved = engine.resolve("Samsung Notes")
        assertTrue("Samsung Notes must be discovered without CATEGORY_DEFAULT", resolved is AppMatchResult.Exact)
        assertEquals(pkgName, (resolved as AppMatchResult.Exact).app.packageName)

        // Typo tolerance & natural language query
        assertTrue(engine.resolve("samsng note") is AppMatchResult.Exact)
        assertTrue(engine.resolve("find my notes app") is AppMatchResult.Exact)
    }

    @Test
    fun appDiscoveryMatcherDetectsAmbiguityAndNotFoundSuggestions() {
        val apps = listOf(
            DiscoveredApp("Samsung Notes", "com.samsung.android.app.notes", true, semanticTags = setOf("notes")),
            DiscoveredApp("Google Keep Notes", "com.google.android.keep", true, semanticTags = setOf("notes")),
            DiscoveredApp("Spotify", "com.spotify.music", true, semanticTags = setOf("music"))
        )
        val amb = AppDiscoveryMatcher.match("notes", apps)
        assertTrue(amb is AppMatchResult.Ambiguous)
        assertEquals(2, (amb as AppMatchResult.Ambiguous).candidates.size)

        val exact = AppDiscoveryMatcher.match("spotfy", apps)
        assertTrue(exact is AppMatchResult.Exact)
        assertEquals("com.spotify.music", (exact as AppMatchResult.Exact).app.packageName)

        val missing = AppDiscoveryMatcher.match("CompletelyNonexistentAppXYZ", apps)
        assertTrue(missing is AppMatchResult.NotFound)
    }

    @Test
    fun safToolWithoutGrantGuidesUserToToolsSettingsPermissions() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val emptySaf = object : SafGrantRepository {
            override fun getPersistedTreeUris(): List<String> = emptyList()
            override fun persistTreeUri(uriString: String) {}
            override fun revokeTreeUri(uriString: String) {}
            override fun hasValidGrant(): Boolean = false
        }
        val tool = SafFileManagementTool(context, emptySaf)
        val res = tool.execute(mapOf("action" to "list"), ToolExecutionContext(source = "TEST"))
        assertFalse(res.success)
        assertEquals(ToolErrorType.PERMISSION_DENIED, res.errorType)
        assertTrue(res.errorMessage.orEmpty().contains("Tools"))
        assertTrue(res.errorMessage.orEmpty().contains("Settings"))
    }

    @Test
    fun deviceActionIntentBuilderCoversSafeAndroidActions() {
        val alarm = DeviceActionIntentBuilder.build("create_alarm", mapOf("hour" to "7", "minute" to "30", "title" to "Gym")).getOrThrow()
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarm.first.action)
        assertEquals(7, alarm.first.getIntExtra(AlarmClock.EXTRA_HOUR, -1))
        assertEquals(30, alarm.first.getIntExtra(AlarmClock.EXTRA_MINUTES, -1))

        val timer = DeviceActionIntentBuilder.build("start_timer", mapOf("seconds" to "120")).getOrThrow()
        assertEquals(AlarmClock.ACTION_SET_TIMER, timer.first.action)
        assertEquals(120, timer.first.getIntExtra(AlarmClock.EXTRA_LENGTH, -1))

        val cal = DeviceActionIntentBuilder.build("add_calendar_event", mapOf("title" to "Standup")).getOrThrow()
        assertEquals(Intent.ACTION_INSERT, cal.first.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, cal.first.data)

        val email = DeviceActionIntentBuilder.build("compose_email", mapOf("target" to "a@b.com", "title" to "Hi")).getOrThrow()
        assertEquals(Intent.ACTION_SENDTO, email.first.action)
        assertEquals("mailto:", email.first.data.toString())

        val sms = DeviceActionIntentBuilder.build("compose_sms", mapOf("target" to "+15551234", "body" to "Hey")).getOrThrow()
        assertEquals("smsto:+15551234", sms.first.data.toString())

        val dial = DeviceActionIntentBuilder.build("dial_number", mapOf("target" to "555-0100")).getOrThrow()
        assertEquals(Intent.ACTION_DIAL, dial.first.action)
        assertEquals("tel:5550100", dial.first.data.toString())

        val cam = DeviceActionIntentBuilder.build("open_camera", emptyMap()).getOrThrow()
        assertEquals(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, cam.first.action)

        val maps = DeviceActionIntentBuilder.build("open_maps", mapOf("target" to "Seattle")).getOrThrow()
        assertTrue(maps.first.data.toString().startsWith("geo:0,0?q="))

        val share = DeviceActionIntentBuilder.build("share_text", mapOf("body" to "Hello world")).getOrThrow()
        assertEquals(Intent.ACTION_CHOOSER, share.first.action)

        val note = DeviceActionIntentBuilder.build("create_note", mapOf("title" to "Idea", "body" to "Build NOVA")).getOrThrow()
        assertEquals(Intent.ACTION_CHOOSER, note.first.action)

        assertTrue(DeviceActionIntentBuilder.build("create_alarm", mapOf("hour" to "25")).isFailure)
        assertTrue(DeviceActionIntentBuilder.build("dial_number", emptyMap()).isFailure)
    }

    @Test
    fun passiveRootStatusDoesNotExecuteShellCommands() {
        assertTrue(DeviceDiagnosticsTool.detectPassiveRootStatus("release-keys") { false }.contains("non-rooted"))
        assertTrue(DeviceDiagnosticsTool.detectPassiveRootStatus("test-keys") { false }.contains("Test-keys"))
        assertTrue(DeviceDiagnosticsTool.detectPassiveRootStatus("release-keys") { it == "/system/bin/su" }.contains("never executes su"))
    }

    @Test
    fun commandPlannerAndGoalEngineRouteNewIntents() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val emptySaf = object : SafGrantRepository {
            override fun getPersistedTreeUris(): List<String> = emptyList()
            override fun persistTreeUri(uriString: String) {}
            override fun revokeTreeUri(uriString: String) {}
            override fun hasValidGrant(): Boolean = false
        }
        val fakePerms = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = emptyList()
        }
        val fakeActivity = object : ActivityRepository {
            override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(emptyList())
            override suspend fun log(entry: ActivityLog) {}
            override suspend fun clearAll() {}
        }
        val engine = ToolExecutionEngine(
            handlers = listOf(
                AppControlTool(context, AppResolver(context)),
                ListInstalledAppsTool(AppResolver(context)),
                BrowserControlTool(context),
                SystemSettingsTool(context),
                DeviceActionsTool(context),
                MediaControlTool(context),
                SafFileManagementTool(context, emptySaf),
                ClipboardTool(context)
            ),
            permissionManager = DefaultToolPermissionManager(fakePerms),
            activityRepository = fakeActivity
        )
        val planner = CommandPlanner(engine)

        assertEquals(DeviceActionsTool.TOOL_ID, planner.buildPlanFromCommand("Set alarm for 7:30 am").steps.first().toolId)
        assertEquals(DeviceActionsTool.TOOL_ID, planner.buildPlanFromCommand("Set a timer for 5 minutes").steps.first().toolId)
        assertEquals("300", CommandPlanner.decodeArgsJson(planner.buildPlanFromCommand("Set a timer for 5 minutes").steps.first().argumentsJson)["seconds"])
        assertEquals(DeviceActionsTool.TOOL_ID, planner.buildPlanFromCommand("Navigate to Space Needle").steps.first().toolId)
        assertEquals(SystemSettingsTool.TOOL_ID, planner.buildPlanFromCommand("Go to wifi settings").steps.first().toolId)
        assertEquals(AppControlTool.TOOL_ID, planner.buildPlanFromCommand("Find my notes app").steps.first().toolId)

        val orgSteps = planner.buildPlanFromCommand("Organize my project").steps
        assertEquals(2, orgSteps.size)
        assertEquals(SafFileManagementTool.TOOL_ID, orgSteps[0].toolId)

        val goal = GoalUnderstandingEngine.analyze(
            rawGoal = "Set an alarm for 6 am",
            tools = engine.getToolCatalogue()
        )
        assertTrue(goal.requiredCapabilities.contains("tool:device_actions"))
    }
}
