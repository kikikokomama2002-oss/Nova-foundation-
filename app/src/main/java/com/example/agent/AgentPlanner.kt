package com.example.agent

import com.example.ai.AiProviderFactory
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentPlanType
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.UsageMetadata
import com.example.tools.CommandPlanner
import com.example.tools.ToolExecutionEngine
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

sealed interface AgentPlanOutcome {
    data class Success(
        val plan: AgentPlan,
        val usage: UsageMetadata? = null,
        val usedAiProvider: Boolean = false
    ) : AgentPlanOutcome

    data class Failure(
        val error: ClassifiedAgentError,
        val rawDetail: String? = null
    ) : AgentPlanOutcome
}

/**
 * Provider-independent planner that turns a natural-language goal into a structured,
 * dependency-aware AgentPlan (or DIRECT_RESPONSE when no tools are needed) using the
 * configured AI provider or deterministic CommandPlanner fallback when offline.
 */
class AgentPlanner(
    private val providerFactory: AiProviderFactory,
    private val toolExecutionEngine: ToolExecutionEngine,
    private val commandPlanner: CommandPlanner
) {

    suspend fun createPlan(
        runId: String,
        goal: String,
        workingContext: String,
        config: AiProviderConfig,
        apiKey: String?,
        limits: AgentBudgetLimits,
        planVersion: Int = 1
    ): AgentPlanOutcome {
        // Explicit no-tool / pure arithmetic / general knowledge questions skip tool planning immediately.
        if (shouldAnswerDirectlyWithoutTools(goal)) {
            val directPlan = AgentPlan(
                version = planVersion,
                goal = goal,
                rationale = "Direct response requested; no Android tools required.",
                completionCriteria = listOf("Answer user request accurately without executing tools."),
                steps = emptyList(),
                usedFallbackPlanner = false,
                planType = AgentPlanType.DIRECT_RESPONSE
            )
            return AgentPlanOutcome.Success(plan = directPlan, usage = null, usedAiProvider = false)
        }

        val availableTools = toolExecutionEngine.listRegisteredTools()
            .filter { it.status == ToolImplementationStatus.OPERATIONAL || it.status == ToolImplementationStatus.REQUIRES_SETUP }

        val customProviderId = config.agentCustomProviderId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomProviderId?.takeIf { it.isNotBlank() }
        val customModelId = config.agentCustomModelId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomModelId?.takeIf { it.isNotBlank() }
        val customCfg = providerFactory.resolveCustomProviderConfig(customProviderId)
        val useCustom = customCfg != null && customCfg.isEnabled && !customModelId.isNullOrBlank()
        val needsKey = if (useCustom) {
            customCfg.authType != com.example.domain.model.CustomAuthType.NONE
        } else {
            config.providerType.supportsDirectApiKey
        }

        if (!useCustom && !config.providerType.supportsDirectApiKey) {
            return buildDeterministicFallback(runId, goal, planVersion, limits)
        }
        if (needsKey && apiKey.isNullOrBlank()) {
            return buildDeterministicFallback(runId, goal, planVersion, limits)
        }

        val relevantTools = selectRelevantTools(goal, availableTools)
        val prompt = buildPlanningPrompt(goal, workingContext, relevantTools, limits)
        val provider = if (useCustom) {
            providerFactory.getProviderForCustom(customCfg)
        } else {
            providerFactory.getProvider(config.providerType)
        }
        val planConfig = config.copy(
            modelId = if (useCustom) customModelId else config.modelId,
            streamingEnabled = false,
            systemPrompt = PLANNING_SYSTEM_PROMPT
        )
        val event = provider.completeChat(
            config = planConfig,
            apiKey = apiKey,
            messages = listOf(
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    conversationId = runId,
                    role = ChatRole.USER,
                    content = prompt,
                    timestamp = System.currentTimeMillis()
                )
            )
        )

        return when (event) {
            is AiStreamEvent.Completed -> {
                val parsed = parsePlanJson(
                    runId = runId,
                    goal = goal,
                    rawText = event.fullText,
                    planVersion = planVersion,
                    limits = limits
                )
                parsed.fold(
                    onSuccess = { plan ->
                        AgentPlanOutcome.Success(plan = plan, usage = event.usage, usedAiProvider = true)
                    },
                    onFailure = { firstErr ->
                        // Bounded 1-shot repair retry asking the provider for strict valid JSON only.
                        val repairPrompt = buildRepairPrompt(goal, event.fullText, firstErr.message)
                        val repairEvent = provider.completeChat(
                            config = planConfig,
                            apiKey = apiKey,
                            messages = listOf(
                                ChatMessage(
                                    id = UUID.randomUUID().toString(),
                                    conversationId = runId,
                                    role = ChatRole.USER,
                                    content = repairPrompt,
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                        )
                        val combinedUsage = mergeUsage(
                            event.usage,
                            (repairEvent as? AiStreamEvent.Completed)?.usage
                        )
                        if (repairEvent is AiStreamEvent.Completed) {
                            val repaired = parsePlanJson(
                                runId = runId,
                                goal = goal,
                                rawText = repairEvent.fullText,
                                planVersion = planVersion,
                                limits = limits
                            )
                            repaired.fold(
                                onSuccess = { plan ->
                                    return AgentPlanOutcome.Success(
                                        plan = plan,
                                        usage = combinedUsage,
                                        usedAiProvider = true
                                    )
                                },
                                onFailure = { /* fall through to safe direct-response recovery */ }
                            )
                        }
                        // If the model replied with plain prose answering a non-action request, recover cleanly.
                        val candidateText = (repairEvent as? AiStreamEvent.Completed)?.fullText?.trim()
                            ?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
                            ?: event.fullText.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
                        if (candidateText != null && !requiresDeviceAction(goal)) {
                            AgentPlanOutcome.Success(
                                plan = AgentPlan(
                                    version = planVersion,
                                    goal = goal,
                                    rationale = "Recovered plain-text provider reply as direct response (no tool action requested).",
                                    completionCriteria = listOf("Answer user request accurately without executing tools."),
                                    steps = emptyList(),
                                    usedFallbackPlanner = false,
                                    planType = AgentPlanType.DIRECT_RESPONSE,
                                    directResponseText = candidateText
                                ),
                                usage = combinedUsage,
                                usedAiProvider = true
                            )
                        } else {
                            AgentPlanOutcome.Failure(
                                error = AgentErrorClassifier.classifyAiError(
                                    AiChatError.MalformedResponse(firstErr.message ?: "Unparseable plan JSON.")
                                ),
                                rawDetail = event.fullText.take(300)
                            )
                        }
                    }
                )
            }
            is AiStreamEvent.Failed -> AgentPlanOutcome.Failure(
                error = AgentErrorClassifier.classifyAiError(event.error)
            )
            is AiStreamEvent.Cancelled -> AgentPlanOutcome.Failure(
                error = AgentErrorClassifier.classifyAiError(AiChatError.Cancelled)
            )
            is AiStreamEvent.Delta,
            is AiStreamEvent.ToolCallRequested -> AgentPlanOutcome.Failure(
                error = AgentErrorClassifier.classifyAiError(
                    AiChatError.MalformedResponse("Unexpected non-completion event while planning.")
                )
            )
        }
    }

    internal fun buildDeterministicFallback(
        runId: String,
        goal: String,
        planVersion: Int,
        limits: AgentBudgetLimits
    ): AgentPlanOutcome {
        if (shouldAnswerDirectlyWithoutTools(goal)) {
            return AgentPlanOutcome.Success(
                plan = AgentPlan(
                    version = planVersion,
                    goal = goal,
                    rationale = "Direct response requested; no Android tools required.",
                    completionCriteria = listOf("Answer directly without executing tools."),
                    steps = emptyList(),
                    usedFallbackPlanner = true,
                    planType = AgentPlanType.DIRECT_RESPONSE
                ),
                usage = null,
                usedAiProvider = false
            )
        }
        val bundle = commandPlanner.buildPlanFromCommand(goal)
        if (bundle.steps.isEmpty()) {
            return AgentPlanOutcome.Failure(
                error = ClassifiedAgentError(
                    category = com.example.domain.model.AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                    message = "No matching local tool steps could be planned offline for this goal. Configure an AI provider in AI Models or refine your request (e.g., battery, apps, browser, settings, media, SAF files).",
                    retryable = false,
                    shouldReplan = false
                )
            )
        }
        val steps = bundle.steps.take(limits.maxPlanSteps).mapIndexed { idx, step ->
            val args = CommandPlanner.decodeArgsJson(step.argumentsJson)
            AgentPlanStep(
                stepId = "step_${planVersion}_${idx + 1}",
                runId = runId,
                orderIndex = idx,
                description = "Execute ${step.toolName}: $args",
                objective = step.toolName,
                toolId = step.toolId,
                arguments = args,
                dependsOn = if (idx == 0) emptyList() else listOf("step_${planVersion}_$idx"),
                expectedResult = "Tool ${step.toolId} returns a successful execution result.",
                riskLevel = step.riskLevel,
                approvalStatus = if (step.requiresApproval) AgentApprovalStatus.PENDING else AgentApprovalStatus.NOT_REQUIRED,
                status = if (step.requiresApproval) AgentStepStatus.WAITING_FOR_APPROVAL else AgentStepStatus.PENDING,
                maxRetries = limits.maxRetriesPerStep,
                planVersion = planVersion
            )
        }
        val plan = AgentPlan(
            version = planVersion,
            goal = goal,
            rationale = "Planned locally using deterministic Phase 3 command matcher (no AI API key configured).",
            completionCriteria = steps.map { "${it.toolId} completes successfully with recorded evidence." },
            steps = steps,
            usedFallbackPlanner = true,
            planType = if (steps.size > 1) AgentPlanType.MULTI_STEP_WORKFLOW else AgentPlanType.TOOL_EXECUTION
        )
        return AgentPlanOutcome.Success(plan = plan, usage = null, usedAiProvider = false)
    }

    internal fun parsePlanJson(
        runId: String,
        goal: String,
        rawText: String,
        planVersion: Int,
        limits: AgentBudgetLimits
    ): Result<AgentPlan> = runCatching {
        val jsonText = extractJsonObject(rawText)
            ?: throw IllegalArgumentException("No JSON object found in AI planning response.")
        val root = JSONObject(jsonText)
        val rationale = root.optString("rationale", "AI-generated plan").trim()
        val rawPlanType = root.optString("plan_type", "").trim().uppercase()
        val directResponse = root.optString("direct_response", "").trim().takeIf { it.isNotEmpty() }
        val criteriaArr = root.optJSONArray("completion_criteria") ?: JSONArray()
        val criteria = buildList {
            for (i in 0 until criteriaArr.length()) {
                val c = criteriaArr.optString(i, "").trim()
                if (c.isNotEmpty()) add(c)
            }
        }
        val allowEmptyMissingSteps = rawPlanType == "DIRECT_RESPONSE" ||
            rawPlanType == "CLARIFICATION_REQUIRED" ||
            directResponse != null
        val stepsArr = root.optJSONArray("steps")
            ?: if (allowEmptyMissingSteps) JSONArray()
            else throw IllegalArgumentException("Plan JSON is missing required \"steps\" array.")
        val steps = mutableListOf<AgentPlanStep>()
        for (i in 0 until stepsArr.length()) {
            val item = stepsArr.getJSONObject(i)
            val stepId = item.optString("step_id", "").trim()
                .ifEmpty { item.optString("id", "").trim() }
                .ifEmpty { "step_${planVersion}_${i + 1}" }
            val toolId = item.optString("tool_id", "").trim()
            val description = item.optString("description", "").trim()
            val objective = item.optString("objective", description).trim()
            val expected = item.optString("expected_result", "Tool succeeds with verifiable output.").trim()
            val argsObj = item.optJSONObject("arguments") ?: JSONObject()
            val args = linkedMapOf<String, String>()
            val keys = argsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = argsObj.opt(k)
                if (v != null && v != JSONObject.NULL) args[k] = v.toString()
            }
            val depsArr = item.optJSONArray("depends_on") ?: JSONArray()
            val deps = buildList {
                for (d in 0 until depsArr.length()) {
                    val dep = depsArr.optString(d, "").trim()
                    if (dep.isNotEmpty()) add(dep)
                }
            }
            steps.add(
                AgentPlanStep(
                    stepId = stepId,
                    runId = runId,
                    orderIndex = i,
                    description = description,
                    objective = objective,
                    toolId = toolId,
                    arguments = args,
                    dependsOn = deps,
                    expectedResult = expected,
                    maxRetries = limits.maxRetriesPerStep,
                    planVersion = planVersion
                )
            )
        }
        val planType = when {
            rawPlanType == "DIRECT_RESPONSE" -> AgentPlanType.DIRECT_RESPONSE
            rawPlanType == "CLARIFICATION_REQUIRED" -> AgentPlanType.CLARIFICATION_REQUIRED
            steps.isEmpty() && directResponse != null -> AgentPlanType.DIRECT_RESPONSE
            steps.size > 1 -> AgentPlanType.MULTI_STEP_WORKFLOW
            else -> AgentPlanType.TOOL_EXECUTION
        }
        AgentPlan(
            version = planVersion,
            goal = goal,
            rationale = rationale,
            completionCriteria = criteria.ifEmpty {
                if (planType == AgentPlanType.DIRECT_RESPONSE) {
                    listOf("Answer user request accurately without executing tools.")
                } else {
                    steps.map { "${it.toolId} returns a successful result." }
                }
            },
            steps = steps,
            usedFallbackPlanner = false,
            planType = planType,
            directResponseText = directResponse
        )
    }

    companion object {
        internal const val PLANNING_SYSTEM_PROMPT =
            "You are NOVA's planning module. Output ONLY a single valid JSON object. " +
                "If the user's request can be answered directly without using any Android tool (e.g., general knowledge, explanations, math, writing, or explicit no-tool instructions), " +
                "set \"plan_type\":\"DIRECT_RESPONSE\", \"steps\":[], and optionally \"direct_response\":\"...\". " +
                "Otherwise set \"plan_type\":\"TOOL_EXECUTION\" (or \"MULTI_STEP_WORKFLOW\") using ONLY the provided tool IDs. Never invent tools, shell commands, or code execution. Do not wrap in commentary."

        private val EXPLICIT_NO_TOOL_REGEX = Regex(
            """\b(do not|don't|without)\s+(?:execute|use|call|run|invoke)\s+(?:any\s+)?tools?\b|\bno tools?\b""",
            RegexOption.IGNORE_CASE
        )
        private val FORMAT_DIRECTIVE_SUFFIX_REGEX = Regex(
            """(?:[.,;:\s]+(?:reply|respond|answer|output|return)\s+(?:with\s+)?(?:only|just|in)\b.*$|[.,;:\s]+(?:only\s+(?:the\s+)?(?:number|answer|json|result)|no\s+explanation|one\s+(?:word|sentence)\s+only)[.!\s]*$)""",
            RegexOption.IGNORE_CASE
        )
        private val PURE_ARITHMETIC_REGEX = Regex(
            """^(?:what\s+is\s+|calculate\s+|compute\s+|solve\s+|evaluate\s+)?[\d\s+\-−–*×xX/÷().%^=,]+(?:\s+equals?)?\??$""",
            RegexOption.IGNORE_CASE
        )
        private val GENERAL_KNOWLEDGE_REGEX = Regex(
            """^(?:explain|define|describe|what\s+is\s+(?:a|an|the\s+difference\s+between|the\s+capital\s+of)|how\s+does|why\s+does|compare|summarize\s+the\s+concept|tell\s+me\s+about|write\s+(?:a|an|some)|translate|draft\s+(?:a|an)|who\s+(?:is|was|invented|wrote)|when\s+(?:did|was))\b""",
            RegexOption.IGNORE_CASE
        )
        private val EXPLICIT_DEVICE_ACTION_REGEX = Regex(
            """\b(my\s+battery|battery\s+level|battery\s+percentage|check\s+battery|check\s+my\s+storage|check\s+storage|device\s+storage|device\s+ram|available\s+ram|my\s+files|in\s+my\s+folder|working\s+folder|open\s+the\s+app|launch\s+|create\s+a?\s*file|read\s+the\s+file|read\s+file|write\s+file|delete\s+file|rename\s+file|set\s+(?:an?\s+)?alarm|start\s+(?:a\s+)?timer|calendar\s+event|open\s+settings|wifi\s+settings|bluetooth\s+settings|compose\s+whatsapp|send\s+whatsapp|via\s+whatsapp|on\s+whatsapp|using\s+whatsapp|through\s+whatsapp|accessibility\s*(?:self[\s-]?)?test|shizuku|package\s+info|installed\s+apps|open\s+camera|open\s+maps|send\s+sms|send\s+email|dial\s+|create\s+(?:a\s+)?note|save\s+(?:a\s+)?note|write\s+(?:a\s+)?note|automation\s+status|share\s+.+\s+to\s+)\b""",
            RegexOption.IGNORE_CASE
        )

        fun requiresDeviceAction(goal: String): Boolean =
            EXPLICIT_DEVICE_ACTION_REGEX.containsMatchIn(goal.trim())

        fun shouldAnswerDirectlyWithoutTools(goal: String): Boolean {
            val trimmed = goal.trim()
            if (trimmed.isEmpty()) return false
            if (EXPLICIT_NO_TOOL_REGEX.containsMatchIn(trimmed)) return true
            val stripped = FORMAT_DIRECTIVE_SUFFIX_REGEX.replace(trimmed, "").trim()
            val candidate = stripped.ifEmpty { trimmed }
            if (PURE_ARITHMETIC_REGEX.matches(candidate) && candidate.any { it.isDigit() } && !requiresDeviceAction(trimmed)) {
                return true
            }
            if (GENERAL_KNOWLEDGE_REGEX.containsMatchIn(candidate) && !requiresDeviceAction(trimmed)) {
                return true
            }
            return false
        }

        internal fun extractJsonObject(raw: String): String? {
            if (raw.isBlank()) return null
            val candidateSource = extractMarkdownFenceContent(raw) ?: raw
            val extracted = findFirstBalancedJsonObject(candidateSource)
                ?: (if (candidateSource !== raw) findFirstBalancedJsonObject(raw) else null)
                ?: return null
            return stripTrailingCommas(extracted)
        }

        private fun extractMarkdownFenceContent(raw: String): String? {
            val fenceRegex = Regex("""```(?:json)?\s*([\s\S]*?)```""", RegexOption.IGNORE_CASE)
            return fenceRegex.findAll(raw)
                .map { it.groupValues[1].trim() }
                .firstOrNull { it.contains('{') && it.contains('}') }
        }

        private fun findFirstBalancedJsonObject(text: String): String? {
            var searchStart = 0
            while (searchStart < text.length) {
                val start = text.indexOf('{', searchStart)
                if (start < 0) return null
                var depth = 0
                var inString = false
                var escaped = false
                for (i in start until text.length) {
                    val ch = text[i]
                    if (inString) {
                        if (escaped) {
                            escaped = false
                        } else if (ch == '\\') {
                            escaped = true
                        } else if (ch == '"') {
                            inString = false
                        }
                    } else {
                        when (ch) {
                            '"' -> inString = true
                            '{' -> depth++
                            '}' -> {
                                depth--
                                if (depth == 0) {
                                    return text.substring(start, i + 1)
                                }
                            }
                        }
                    }
                }
                searchStart = start + 1
            }
            return null
        }

        private fun stripTrailingCommas(json: String): String {
            val out = StringBuilder(json.length)
            var inString = false
            var escaped = false
            var i = 0
            while (i < json.length) {
                val ch = json[i]
                if (inString) {
                    out.append(ch)
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    i++
                    continue
                }
                if (ch == '"') {
                    inString = true
                    out.append(ch)
                    i++
                    continue
                }
                if (ch == ',') {
                    var j = i + 1
                    while (j < json.length && json[j].isWhitespace()) j++
                    if (j < json.length && (json[j] == '}' || json[j] == ']')) {
                        i++
                        continue
                    }
                }
                out.append(ch)
                i++
            }
            return out.toString()
        }

        private fun buildRepairPrompt(goal: String, previousResponse: String, parseError: String?): String = buildString {
            appendLine("Your previous planning response could not be parsed as a valid JSON object.")
            if (!parseError.isNullOrBlank()) appendLine("Error: $parseError")
            appendLine("Goal: $goal")
            appendLine("Previous output excerpt: ${previousResponse.take(300)}")
            appendLine("Output ONLY one valid JSON object matching:")
            appendLine("""{"plan_type":"DIRECT_RESPONSE","rationale":"...","direct_response":"...","completion_criteria":["..."],"steps":[]}""")
            appendLine("OR plan_type TOOL_EXECUTION / MULTI_STEP_WORKFLOW with a valid steps array. Do not include markdown prose.")
        }

        private fun mergeUsage(a: UsageMetadata?, b: UsageMetadata?): UsageMetadata? {
            if (a == null) return b
            if (b == null) return a
            return UsageMetadata(
                inputTokens = if (a.inputTokens != null || b.inputTokens != null) (a.inputTokens ?: 0) + (b.inputTokens ?: 0) else null,
                outputTokens = if (a.outputTokens != null || b.outputTokens != null) (a.outputTokens ?: 0) + (b.outputTokens ?: 0) else null,
                totalTokens = if (a.totalTokens != null || b.totalTokens != null) (a.totalTokens ?: 0) + (b.totalTokens ?: 0) else null,
                isEstimated = a.isEstimated || b.isEstimated
            )
        }

        /**
         * Dynamically selects only tools relevant to the current goal so simple requests
         * avoid shipping the full device tool catalog on every planning request.
         * Falls back to the full list when the goal is broad/ambiguous or matches few terms.
         */
        internal fun selectRelevantTools(
            goal: String,
            allTools: List<ToolDefinition>
        ): List<ToolDefinition> {
            if (allTools.size <= 6) return allTools
            val lower = goal.lowercase()
            val keywords = AgentContextManager.extractKeywords(lower)
            if (keywords.isEmpty()) return allTools

            val scored = allTools.map { tool ->
                val text = "${tool.id} ${tool.name} ${tool.description} ${tool.category.name}".lowercase()
                val baseMatch = keywords.count { kw -> text.contains(kw) }
                val domainBoost = when {
                    tool.id == "cross_app_workflow" &&
                        Regex("""whatsapp|telegram|note|samsung notes|keep|notion|share|send|message""").containsMatchIn(lower) -> 3
                    tool.id == "ui_automation" &&
                        Regex("""tap|click|button|screen|scroll|search|type|accessibility|self[\s-]?test|whatsapp|send|save""").containsMatchIn(lower) -> 3
                    tool.id == "device_actions" &&
                        Regex("""alarm|timer|calendar|camera|dial|call|sms|email|maps|whatsapp|note""").containsMatchIn(lower) -> 2
                    tool.id == "device_diagnostics" &&
                        Regex("""battery|storage|ram|memory|network|wifi|device|status|diagnostic""").containsMatchIn(lower) -> 3
                    tool.id == "file_management" &&
                        Regex("""file|folder|document|pdf|txt|read|write|create|delete|rename|saf|export""").containsMatchIn(lower) -> 3
                    tool.id == "browser_control" &&
                        Regex("""http|url|website|browser|web|search|google|open link""").containsMatchIn(lower) -> 3
                    tool.id == "system_settings" &&
                        Regex("""setting|wifi|bluetooth|display|brightness|volume|dnd|airplane""").containsMatchIn(lower) -> 3
                    tool.id == "media_control" &&
                        Regex("""music|media|play|pause|next|previous|track|song|spotify""").containsMatchIn(lower) -> 3
                    tool.id == "app_control" &&
                        Regex("""open|launch|app|switch""").containsMatchIn(lower) -> 2
                    tool.id == "list_installed_apps" &&
                        Regex("""installed|list apps|what apps|find app""").containsMatchIn(lower) -> 3
                    tool.id == "clipboard" &&
                        Regex("""clipboard|copy|paste""").containsMatchIn(lower) -> 3
                    tool.id == "notifications" &&
                        Regex("""notif|alert|remind""").containsMatchIn(lower) -> 3
                    tool.id.startsWith("shizuku") &&
                        Regex("""shizuku|adb|root|package|uid|selinux""").containsMatchIn(lower) -> 3
                    else -> 0
                }
                tool to (baseMatch + domainBoost)
            }
            val matched = scored.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
            return if (matched.size in 1..10) matched else allTools
        }

        internal fun formatToolSchemaForPrompt(t: ToolDefinition): String {
            val params = t.parameters.joinToString(", ") { p ->
                val enums = if (p.enumValues.isNotEmpty()) " enum=${p.enumValues}" else ""
                val defaultNote = p.defaultValue?.let { " default=\"$it\"" }.orEmpty()
                "${p.name}:${p.type.jsonType}${if (p.required) "*" else ""}$enums$defaultNote"
            }
            return "- ${t.id} (${t.riskLevel.name}): ${t.description} | params=[$params]"
        }

        private fun buildPlanningPrompt(
            goal: String,
            workingContext: String,
            tools: List<ToolDefinition>,
            limits: AgentBudgetLimits
        ): String = buildString {
            appendLine("Create a minimal, safe plan (max ${limits.maxPlanSteps} steps). Use plan_type=\"DIRECT_RESPONSE\" with steps=[] if no tool is needed.")
            appendLine("Context:")
            appendLine(workingContext)
            appendLine("\nAvailable tools:")
            tools.forEach { t ->
                appendLine(formatToolSchemaForPrompt(t))
            }
            appendLine("\nCross-app workflows: prefer cross_app_workflow (create_note_direct / share_to_app / send_message) to bypass generic Share Sheets. In multi-step plans, pass prior step outputs using {{prev_results}}, {{battery}}, {{storage}}, {{memory}}, or {{step_1}}.")
            appendLine("UI automation & commit rules: (1) For UI search tasks, always complete open/focus search -> set_text -> activate Search button or ime_enter -> verify results (do not stop after set_text). (2) For explicit WhatsApp send requests, use cross_app_workflow action=\"send_message\" target_app=\"WhatsApp\" (never silently downgrade to SMS). (3) Never confuse drafting/opening/composing with completion: include the final commit step (Send/Save/Submit/Call) when authorized. (4) Never propose opening Accessibility Settings when Accessibility is already reported connected. (5) Never claim success without observed verification evidence.")
            appendLine("Respond ONLY with JSON in this exact format:")
            appendLine(
                """{"plan_type":"TOOL_EXECUTION","rationale":"...","direct_response":null,"completion_criteria":["..."],"steps":[{"step_id":"s1","description":"...","objective":"...","tool_id":"...","arguments":{},"depends_on":[],"expected_result":"..."}]}"""
            )
            appendLine("Goal: $goal")
        }
    }
}
