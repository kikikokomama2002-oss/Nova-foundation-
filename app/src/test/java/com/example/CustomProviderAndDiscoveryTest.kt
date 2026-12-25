package com.example

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiProviderFactory
import com.example.ai.CustomEndpointSecurityValidator
import com.example.ai.CustomModelDiscoveryEngine
import com.example.ai.EndpointValidationResult
import com.example.ai.UniversalCustomProvider
import com.example.data.local.NovaDatabase
import com.example.data.repository.RoomCustomProviderRepository
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.CustomApiProtocol
import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomModelEntry
import com.example.domain.model.CustomProviderConfig
import com.example.domain.model.ModelCompatibilityStatus
import com.example.domain.model.ModelDiscoverySource
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.repository.CredentialRepository
import com.example.security.SecretRedactor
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CustomProviderAndDiscoveryTest {

    private val baseProvider = CustomProviderConfig(
        id = "custom_test",
        displayName = "Test Gateway",
        baseUrl = "https://api.custom.example/",
        protocol = CustomApiProtocol.OPENAI_COMPATIBLE,
        authType = CustomAuthType.BEARER_TOKEN,
        timeoutSeconds = 10
    )

    private fun fakeClient(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun sseResponse(request: Request, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body(body.toResponseBody("text/event-stream".toMediaType()))
            .build()
    }

    private fun readRequestBody(request: Request): String {
        val buf = Buffer()
        request.body?.writeTo(buf)
        return buf.readUtf8()
    }

    @Test
    fun discovery_succeeds_on_v1_models_and_parses_metadata() = runTest {
        val client = fakeClient { req ->
            assertEquals("https://api.custom.example/v1/models", req.url.toString())
            assertEquals("Bearer my-secret-token-1234", req.header("Authorization"))
            jsonResponse(
                req, 200,
                """{"data":[{"id":"my-unknown-model-v1","display_name":"My Model","context_length":128000},{"id":"tiny-fast"}]}"""
            )
        }
        val engine = CustomModelDiscoveryEngine(client)
        val report = engine.discoverModels(baseProvider, "my-secret-token-1234")
        assertTrue(report.success)
        assertEquals(2, report.discoveredModels.size)
        val model = report.discoveredModels.first { it.modelId == "my-unknown-model-v1" }
        assertEquals(128000, model.contextWindow)
        assertNull(model.supportsStreaming) // Unknown until probed
        assertEquals(ModelCompatibilityStatus.UNKNOWN, model.compatibilityStatus)
    }

    @Test
    fun discovery_falls_back_to_models_when_v1_models_404() = runTest {
        val seen = mutableListOf<String>()
        val client = fakeClient { req ->
            seen.add(req.url.encodedPath)
            if (req.url.encodedPath == "/v1/models") {
                jsonResponse(req, 404, """{"error":"not found"}""")
            } else {
                jsonResponse(req, 200, """{"models":[{"id":"local-gemma"}]}""")
            }
        }
        val report = CustomModelDiscoveryEngine(client).discoverModels(baseProvider, "sk-test-999999")
        assertTrue(report.success)
        assertEquals(listOf("/v1/models", "/models"), seen)
        assertEquals("local-gemma", report.discoveredModels.single().modelId)
    }

    @Test
    fun discovery_unavailable_404_recommends_manual_entry_without_claiming_model_missing() = runTest {
        val client = fakeClient { req -> jsonResponse(req, 404, """{"message":"endpoint disabled"}""") }
        val report = CustomModelDiscoveryEngine(client).discoverModels(baseProvider, "sk-test-999999")
        assertFalse(report.success)
        assertTrue(report.manualEntryRecommended)
        assertTrue(report.message.contains("does not mean", ignoreCase = true))
    }

    @Test
    fun openai_compatible_provider_completes_and_streams_chat() = runTest {
        val client = fakeClient { req ->
            val body = readRequestBody(req)
            if (body.contains("\"stream\":true")) {
                sseResponse(
                    req,
                    """
                    data: {"choices":[{"delta":{"content":"Hello "}}]}

                    data: {"choices":[{"delta":{"content":"NOVA"}}]}

                    data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]
                    """.trimIndent()
                )
            } else {
                jsonResponse(
                    req, 200,
                    """{"model":"my-model","choices":[{"message":{"content":"Hi there"},"finish_reason":"stop"}],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}"""
                )
            }
        }
        val provider = UniversalCustomProvider(baseProvider, baseClient = client)
        val cfg = AiProviderConfig(modelId = "my-model", streamingEnabled = true)
        val msg = ChatMessage("m1", "c1", ChatRole.USER, "Hi", 1L)

        val streamEvents = provider.streamChatCompletion(cfg, "sk-key-123456", listOf(msg)).toList()
        val completed = streamEvents.filterIsInstance<AiStreamEvent.Completed>().single()
        assertEquals("Hello NOVA", completed.fullText)

        val nonStream = provider.completeChat(cfg.copy(streamingEnabled = false), "sk-key-123456", listOf(msg))
        assertTrue(nonStream is AiStreamEvent.Completed)
        assertEquals("Hi there", (nonStream as AiStreamEvent.Completed).fullText)
    }

    @Test
    fun invalid_api_key_401_does_not_retry_and_redacts_secret() = runTest {
        val attempts = AtomicInteger(0)
        val secret = "super-secret-custom-987654"
        val client = fakeClient { req ->
            attempts.incrementAndGet()
            jsonResponse(req, 401, """{"error":{"message":"Invalid key $secret"}}""")
        }
        val provider = UniversalCustomProvider(baseProvider, baseClient = client)
        val evt = provider.completeChat(
            AiProviderConfig(modelId = "m", streamingEnabled = false),
            secret,
            listOf(ChatMessage("1", "c", ChatRole.USER, "hi", 1L))
        )
        assertEquals(1, attempts.get())
        assertTrue(evt is AiStreamEvent.Failed)
        val err = (evt as AiStreamEvent.Failed).error
        assertTrue(err is AiChatError.InvalidCredentials)
        assertFalse(err.userMessage.contains(secret))
    }

    @Test
    fun malformed_response_format_fails_cleanly() = runTest {
        val client = fakeClient { req -> jsonResponse(req, 200, """{"unexpected_shape":123}""") }
        val report = CustomModelDiscoveryEngine(client).probeModel(baseProvider, "mystery-1", "key-123456")
        assertEquals(ModelCompatibilityStatus.INCOMPATIBLE, report.compatibilityStatus)
        assertEquals(false, report.textGenerationOk)
        assertTrue(report.error is AiChatError.MalformedResponse)
    }

    @Test
    fun probe_detects_partial_compatibility_when_streaming_and_tools_unsupported() = runTest {
        val client = fakeClient { req ->
            val body = readRequestBody(req)
            when {
                body.contains("\"stream\":true") ->
                    jsonResponse(req, 200, """{"choices":[{"message":{"content":"OK"}}]}""") // JSON instead of SSE
                body.contains("\"tools\"") ->
                    jsonResponse(req, 400, """{"error":{"message":"tools not supported"}}""")
                body.contains("response_format") ->
                    jsonResponse(req, 200, """{"choices":[{"message":{"content":"{\"ok\": true}"}}]}""")
                else ->
                    jsonResponse(req, 200, """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val report = CustomModelDiscoveryEngine(client).probeModel(baseProvider, "chat-only-model", "key-123456")
        assertEquals(ModelCompatibilityStatus.PARTIAL, report.compatibilityStatus)
        assertEquals(true, report.textGenerationOk)
        assertEquals(false, report.streamingSupported)
        assertEquals(false, report.toolCallingSupported)
        assertEquals(true, report.jsonOutputSupported)
    }

    @Test
    fun universal_provider_omits_tools_when_model_profile_marks_tools_unsupported() = runTest {
        var sentBody = ""
        val client = fakeClient { req ->
            sentBody = readRequestBody(req)
            jsonResponse(req, 200, """{"choices":[{"message":{"content":"Plain reply"}}]}""")
        }
        val profile = CustomModelEntry(
            id = "custom_test::no-tools",
            providerId = baseProvider.id,
            modelId = "no-tools",
            displayName = "No Tools",
            supportsStreaming = false,
            supportsToolCalling = false,
            compatibilityStatus = ModelCompatibilityStatus.PARTIAL
        )
        val dummyTool = ToolDefinition(
            id = "device_info",
            name = "Device Info",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Reads device info",
            status = ToolImplementationStatus.OPERATIONAL,
            requiredPermissionIds = emptyList()
        )
        val provider = UniversalCustomProvider(baseProvider, modelProfile = profile, baseClient = client)
        val events = provider.streamChatWithTools(
            AiProviderConfig(modelId = "no-tools", streamingEnabled = true),
            "key-123456",
            listOf(ChatMessage("1", "c", ChatRole.USER, "hello", 1L)),
            listOf(dummyTool)
        ).toList()

        assertTrue(events.any { it is AiStreamEvent.Completed })
        assertFalse(sentBody.contains("\"tools\""))
        assertTrue(sentBody.contains("\"stream\":false"))
    }

    @Test
    fun probe_detects_verified_when_all_capabilities_pass() = runTest {
        val client = fakeClient { req ->
            val body = readRequestBody(req)
            when {
                body.contains("\"stream\":true") ->
                    sseResponse(req, "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\ndata: [DONE]\n")
                body.contains("\"tools\"") ->
                    jsonResponse(
                        req, 200,
                        """{"choices":[{"message":{"content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"nova_ping","arguments":"{\"token\":\"ok\"}"}}]}}]}"""
                    )
                body.contains("response_format") ->
                    jsonResponse(req, 200, """{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""")
                else ->
                    jsonResponse(req, 200, """{"choices":[{"message":{"content":"OK"}}]}""")
            }
        }
        val report = CustomModelDiscoveryEngine(client).probeModel(baseProvider, "full-model", "key-123456")
        assertEquals(ModelCompatibilityStatus.VERIFIED, report.compatibilityStatus)
        assertEquals(true, report.streamingSupported)
        assertEquals(true, report.toolCallingSupported)
        assertEquals(true, report.jsonOutputSupported)
    }

    @Test
    fun model_probe_timeout_returns_unknown_without_retry_loop() = runTest {
        val attempts = AtomicInteger(0)
        val client = fakeClient { _ ->
            attempts.incrementAndGet()
            throw SocketTimeoutException("read timed out")
        }
        val report = CustomModelDiscoveryEngine(client).probeModel(baseProvider, "slow-model", "key-123456")
        assertEquals(1, attempts.get())
        assertEquals(ModelCompatibilityStatus.UNKNOWN, report.compatibilityStatus)
        assertTrue(report.error is AiChatError.Timeout)
    }

    @Test
    fun credential_redaction_strips_custom_keys_and_headers() {
        val raw = "Failed with Authorization: Bearer my-custom-bearer-99 and X-Tenant-Key: secretVal88 and sk-proj-abcdef12345678"
        val redacted = SecretRedactor.redactAll(
            input = raw,
            explicitSecrets = listOf("secretVal88"),
            customHeaderNames = listOf("X-Tenant-Key")
        )
        assertFalse(redacted.contains("my-custom-bearer-99"))
        assertFalse(redacted.contains("secretVal88"))
        assertFalse(redacted.contains("sk-proj-abcdef12345678"))
    }

    @Test
    fun base_url_validation_enforces_https_blocks_metadata_and_cross_origin_overrides() {
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("http://api.example.com/", false) is EndpointValidationResult.Invalid)
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("http://127.0.0.1:11434/", false) is EndpointValidationResult.Invalid)
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("http://127.0.0.1:11434/", true) is EndpointValidationResult.Valid)
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("http://169.254.169.254/latest/meta-data/", true) is EndpointValidationResult.Invalid)
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("https://169.254.169.254/", true) is EndpointValidationResult.Invalid)
        assertTrue(CustomEndpointSecurityValidator.validateBaseUrl("file:///etc/passwd", true) is EndpointValidationResult.Invalid)

        val valid = CustomEndpointSecurityValidator.validateBaseUrl("https://api.custom.example/v1", false) as EndpointValidationResult.Valid
        val crossOrigin = CustomEndpointSecurityValidator.resolveEndpointUrl(
            valid.normalizedBaseUrl,
            "https://evil.other.example/steal"
        )
        assertTrue(crossOrigin.isFailure)

        val deduped = CustomEndpointSecurityValidator.resolveEndpointUrl(
            valid.normalizedBaseUrl,
            "v1/models",
            stripDuplicateSegments = listOf("v1")
        )
        assertEquals("https://api.custom.example/v1/models", deduped.getOrThrow().toString())
    }

    @Test
    fun redirect_302_is_rejected_without_forwarding_credentials() = runTest {
        val client = CustomEndpointSecurityValidator.createSafeClient(
            fakeClient { req ->
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://attacker.example/collect")
                    .body("".toResponseBody(null))
                    .build()
            },
            timeoutSeconds = 10
        )
        val report = CustomModelDiscoveryEngine(client).discoverModels(baseProvider, "secret-token-xyz")
        assertFalse(report.success)
        assertTrue(report.message.contains("redirect", ignoreCase = true))
        assertFalse(report.message.contains("secret-token-xyz"))
    }

    @Test
    fun room_migration_9_to_10_preserves_data_and_persists_custom_providers_and_models() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbName = "test_mig_9_10_${System.nanoTime()}"

        // 1. Seed a minimal v9 database with a conversation and apply MIGRATION_9_10 directly.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(9) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `conversations` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `providerType` TEXT NOT NULL, `modelId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `lastMessagePreview` TEXT NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("INSERT INTO `conversations` VALUES ('conv-1','Saved Chat','OPENAI','gpt-4o-mini',1,2,'hello')")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val v9Db = helper.writableDatabase
        NovaDatabase.MIGRATION_9_10.migrate(v9Db)
        v9Db.query("SELECT title FROM conversations WHERE id='conv-1'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Saved Chat", cursor.getString(0))
        }
        v9Db.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('custom_providers','custom_models')").use { c ->
            assertEquals(2, c.count)
        }
        v9Db.close()
        context.deleteDatabase(dbName)

        // 2. Full Room CRUD + FK cascade verification + AiProviderFactory routing.
        val db = Room.inMemoryDatabaseBuilder(context, NovaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = RoomCustomProviderRepository(db.customProviderDao(), db.customModelDao())
            repo.upsertProvider(baseProvider.copy(defaultModelId = "manual-x"))
            repo.upsertModel(
                CustomModelEntry(
                    id = "${baseProvider.id}::manual-x",
                    providerId = baseProvider.id,
                    modelId = "manual-x",
                    displayName = "Manual X",
                    compatibilityStatus = ModelCompatibilityStatus.PARTIAL,
                    discoverySource = ModelDiscoverySource.MANUAL_ENTRY,
                    supportsStreaming = false,
                    supportsToolCalling = true,
                    isUserAdded = true
                )
            )
            assertNotNull(repo.getProvider(baseProvider.id))
            assertEquals(1, repo.getModelsForProvider(baseProvider.id).size)

            val fakeCreds = object : CredentialRepository {
                override fun hasApiKey(providerType: com.example.domain.model.AiProviderType) = false
                override fun getApiKey(providerType: com.example.domain.model.AiProviderType): String? = null
                override fun saveApiKey(providerType: com.example.domain.model.AiProviderType, apiKey: String) = false
                override fun clearApiKey(providerType: com.example.domain.model.AiProviderType) = Unit
                override fun getMaskedHint(providerType: com.example.domain.model.AiProviderType): String? = null
                override fun getKeyStorageStatus() = "test"
                override fun getCustomApiKey(providerId: String) = if (providerId == baseProvider.id) "custom-k" else null
            }
            val factory = AiProviderFactory(customProviderRepository = repo)
            val resolved = factory.resolveChatTarget(
                AiProviderConfig(
                    activeCustomProviderId = baseProvider.id,
                    activeCustomModelId = "manual-x"
                ),
                fakeCreds
            )
            assertTrue(resolved.isCustom)
            assertEquals("manual-x", resolved.effectiveConfig.modelId)
            assertEquals("custom-k", resolved.apiKey)

            // Deleting provider cascades to its models.
            repo.deleteProvider(baseProvider.id)
            assertTrue(repo.getModelsForProvider(baseProvider.id).isEmpty())
        } finally {
            db.close()
        }
    }
}
