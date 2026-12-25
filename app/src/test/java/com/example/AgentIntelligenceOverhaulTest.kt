package com.example

import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentPlanOutcome
import com.example.agent.AgentPlanner
import com.example.agent.AgentResultVerifier
import com.example.ai.AiProviderFactory
import com.example.domain.ai.AiProvider
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentPlanType
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ConnectionTestResult
import com.example.domain.model.ActivityLog
import com.example.domain.model.ModelDiscoveryResult
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolExecutionResult
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PermissionRepository
import com.example.tools.CommandPlanner
import com.example.tools.DefaultToolPermissionManager
import com.example.tools.DeviceActionIntentBuilder
import com.example.tools.NaturalDateTimeParser
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentIntelligenceOverhaulTest {

    private class FakeSequenceProvider(private val replies: MutableList<String>) : AiProvider {
        override val providerType: AiProviderType = AiProviderType.OPENAI
        override suspend fun completeChat(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): AiStreamEvent {
            val text = if (replies.isNotEmpty()) replies.removeAt(0) else ""
            return AiStreamEvent.Completed(fullText = text, modelId = config.modelId)
        }
        override fun streamChatCompletion(
            config: AiProviderConfig,
            apiKey: String?,
            messages: List<ChatMessage>
        ): Flow<AiStreamEvent> = flowOf()
        override suspend fun discoverModels(
            config: AiProviderConfig,
            apiKey: String?
        ): ModelDiscoveryResult = ModelDiscoveryResult(success = true)
        override suspend fun testConnection(
            config: AiProviderConfig,
            apiKey: String?
        ): ConnectionTestResult = ConnectionTestResult(success = true, message = "OK")
    }

    @Test
    fun shouldAnswerDirectlyWithoutTools_handlesUnicodeMathAndFormatDirectives() {
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("Calculate 17 × 23. Reply with only the number."))
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("144 ÷ 12? Answer with just the result."))
        assertTrue(AgentPlanner.shouldAnswerDirectlyWithoutTools("Explain quantum entanglement in one sentence."))
        assertFalse(AgentPlanner.shouldAnswerDirectlyWithoutTools("Check my battery level"))
        assertFalse(AgentPlanner.shouldAnswerDirectlyWithoutTools("Create a file called notes.txt in my working folder"))
        assertFalse(AgentPlanner.shouldAnswerDirectlyWithoutTools("Set an alarm for 7:00 AM"))
    }

    @Test
    fun extractJsonObject_handlesFencesProseTrailingBracesAndTrailingCommas() {
        val raw = """
            Here is the plan you asked for:
            ```json
            {
              "plan_type": "DIRECT_RESPONSE",
              "rationale": "Simple math {17 x 23}",
              "direct_response": "391",
              "completion_criteria": ["Return 391",],
              "steps": [],
            }
            ```
            Note: {not part of json}
        """.trimIndent()
        val extracted = AgentPlanner.extractJsonObject(raw)
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("\"direct_response\": \"391\""))
        assertFalse(extracted.contains("not part of json"))
        assertFalse(extracted.contains(",]"))
    }

    @Test
    fun createPlan_retriesRepairOnceAndFallsBackToDirectResponseForPlainText() = runBlocking {
        val fakePerms = object : PermissionRepository {
            override fun checkAllPermissions(): List<SystemPermissionState> = emptyList()
        }
        val fakeActivity = object : ActivityRepository {
            override fun observeActivityLogs(): Flow<List<ActivityLog>> = flowOf(emptyList())
            override suspend fun log(entry: ActivityLog) {}
            override suspend fun clearAll() {}
        }
        val emptyEngine = ToolExecutionEngine(
            handlers = emptyList(),
            permissionManager = DefaultToolPermissionManager(fakePerms),
            activityRepository = fakeActivity
        )
        val cmdPlanner = CommandPlanner(emptyEngine)

        // Case 1: First reply malformed, second reply repaired valid JSON
        val repairProvider = FakeSequenceProvider(
            mutableListOf(
                "Sure, I can answer that shortly!",
                """{"plan_type":"DIRECT_RESPONSE","rationale":"Direct","direct_response":"Paris","steps":[]}"""
            )
        )
        val planner1 = AgentPlanner(
            providerFactory = AiProviderFactory(openAiProvider = repairProvider),
            toolExecutionEngine = emptyEngine,
            commandPlanner = cmdPlanner
        )
        val repaired = planner1.createPlan(
            runId = "r1",
            goal = "Capital of France?",
            workingContext = "",
            config = AiProviderConfig(providerType = AiProviderType.OPENAI),
            apiKey = "sk-test",
            limits = AgentBudgetLimits()
        )
        assertTrue(repaired is AgentPlanOutcome.Success)
        assertEquals(AgentPlanType.DIRECT_RESPONSE, (repaired as AgentPlanOutcome.Success).plan.planType)
        assertEquals("Paris", repaired.plan.directResponseText)

        // Case 2: Both replies are plain text (non-action question) -> safe DIRECT_RESPONSE recovery
        val plainProvider = FakeSequenceProvider(
            mutableListOf(
                "The answer is 42.",
                "42"
            )
        )
        val planner2 = AgentPlanner(
            providerFactory = AiProviderFactory(openAiProvider = plainProvider),
            toolExecutionEngine = emptyEngine,
            commandPlanner = cmdPlanner
        )
        val recovered = planner2.createPlan(
            runId = "r2",
            goal = "Meaning of life?",
            workingContext = "",
            config = AiProviderConfig(providerType = AiProviderType.OPENAI),
            apiKey = "sk-test",
            limits = AgentBudgetLimits()
        )
        assertTrue(recovered is AgentPlanOutcome.Success)
        assertEquals(AgentPlanType.DIRECT_RESPONSE, (recovered as AgentPlanOutcome.Success).plan.planType)
        assertEquals("42", recovered.plan.directResponseText)
    }

    @Test
    fun verification_honestlyMarksIntentHandoffsAsCompletedUnverified() {
        val intentResult = ToolExecutionResult.Succeeded(
            summary = "Opened alarm editor.",
            output = mapOf("action" to "create_alarm")
        )
        assertEquals(
            AgentVerificationStatus.COMPLETED_UNVERIFIED,
            AgentExecutionLoop.classifyStepVerificationStatus("device_actions", intentResult)
        )

        val verifiedFileResult = ToolExecutionResult.Succeeded(
            summary = "Saved note.",
            output = mapOf("action" to "create_text", "verified" to "true")
        )
        assertEquals(
            AgentVerificationStatus.VERIFIED_SUCCESS,
            AgentExecutionLoop.classifyStepVerificationStatus("file_management", verifiedFileResult)
        )

        val unverifiedFileResult = ToolExecutionResult.Succeeded(
            summary = "Saved note.",
            output = mapOf("action" to "create_text")
        )
        assertEquals(
            AgentVerificationStatus.COMPLETED_UNVERIFIED,
            AgentExecutionLoop.classifyStepVerificationStatus("file_management", unverifiedFileResult)
        )

        val run = AgentRun(
            id = "run1",
            goal = "Set alarm for 7 AM",
            state = AgentTaskState.VERIFYING,
            completionCriteria = listOf("Open Clock alarm editor")
        )
        val step = AgentPlanStep(
            stepId = "s1",
            runId = "run1",
            orderIndex = 0,
            description = "Open alarm editor",
            objective = "alarm",
            toolId = "device_actions",
            arguments = emptyMap(),
            expectedResult = "Alarm editor opened",
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Opened alarm editor.",
            verificationStatus = AgentVerificationStatus.COMPLETED_UNVERIFIED
        )
        val report = AgentResultVerifier.verify(run, listOf(step))
        assertEquals(AgentVerificationStatus.COMPLETED_UNVERIFIED, report.status)
    }

    @Test
    fun naturalDateTimeParser_nextWeekday_advancesToFollowingWeek() {
        // Sunday Dec 27, 2026
        val refCal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 27, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nextMon = NaturalDateTimeParser.parse("next monday at 9 AM", referenceMillis = refCal.timeInMillis)
        assertNotNull(nextMon)
        val startCal = Calendar.getInstance().apply { timeInMillis = nextMon!!.startMillis }
        assertEquals(2027, startCal.get(Calendar.YEAR))
        assertEquals(Calendar.JANUARY, startCal.get(Calendar.MONTH))
        assertEquals(4, startCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(9, startCal.get(Calendar.HOUR_OF_DAY))
    }

    @Test
    fun whatsappCompose_byNameHonestlyNotesSharePicker() {
        val built = DeviceActionIntentBuilder.build(
            "compose_whatsapp",
            mapOf("target" to "Sarah", "body" to "Hello")
        ).getOrThrow()
        assertTrue(built.second.contains("requires a phone number", ignoreCase = true))
        assertTrue(built.second.contains("not sent automatically", ignoreCase = true))
    }
}
