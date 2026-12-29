package com.example.automation

import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.tool.ToolHandler

/**
 * Exposes NOVA's CrossAppExecutionEngine to the Agent planner and ToolExecutionEngine.
 * Supports arbitrary installed apps via dynamic resolution and explicit ComponentName
 * targeting to bypass generic Android Share Sheets whenever possible.
 */
class CrossAppWorkflowTool(
    private val engine: CrossAppExecutionEngine
) : ToolHandler {

    override val definition: ToolDefinition = ToolDefinition(
        id = TOOL_ID,
        name = "Cross-App Workflow",
        description = "Executes cross-application tasks (create notes directly, share text to a specific app without Share Sheet chooser, open destinations, or check UI automation status) using the best available strategy.",
        category = ToolCategory.APPLICATION_CONTROL,
        requiredPermissionIds = emptyList(),
        riskLevel = ToolRiskLevel.MODERATE,
        requiresUserConfirmation = false,
        status = ToolImplementationStatus.OPERATIONAL,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                required = true,
                description = "Cross-app action to run.",
                enumValues = listOf(
                    "create_note_direct",
                    "share_to_app",
                    "send_message",
                    "execute_strategy",
                    "test_settings_battery",
                    "list_strategies",
                    "automation_status"
                )
            ),
            ToolParameter(
                name = "target_app",
                type = ToolParameterType.STRING,
                required = false,
                description = "Installed app name or semantic category (e.g., Samsung Notes, Keep, Notion, Telegram)."
            ),
            ToolParameter(
                name = "target_package",
                type = ToolParameterType.STRING,
                required = false,
                description = "Exact Android package name when already known."
            ),
            ToolParameter(
                name = "contact",
                type = ToolParameterType.STRING,
                required = false,
                description = "Contact name, phone number, or email address for messaging/email workflows."
            ),
            ToolParameter(
                name = "title",
                type = ToolParameterType.STRING,
                required = false,
                description = "Note title, email subject, or event title."
            ),
            ToolParameter(
                name = "body",
                type = ToolParameterType.STRING,
                required = false,
                description = "Text payload or note body. Supports {{prev_results}}, {{battery}}, {{storage}}, {{memory}} from prior steps."
            ),
            ToolParameter(
                name = "capability",
                type = ToolParameterType.STRING,
                required = false,
                description = "Explicit CrossAppCapability name for execute_strategy."
            ),
            ToolParameter(
                name = "allow_share_sheet",
                type = ToolParameterType.BOOLEAN,
                required = false,
                defaultValue = "false",
                description = "Allow last-resort Android Share Sheet chooser if no direct ComponentName target exists."
            ),
            ToolParameter(
                name = "accessibility_only",
                type = ToolParameterType.BOOLEAN,
                required = false,
                defaultValue = "false",
                description = "Strictly require NovaAccessibilityService without substituting Intents, native APIs, or Shizuku."
            ),
            ToolParameter(
                name = "automation_steps_json",
                type = ToolParameterType.STRING,
                required = false,
                description = "Optional JSON array of explicit UI automation steps (action, exact_text, contains_text, content_description, hint_text, resource_id, text, x, y, expected_package_after, expected_text_after, allow_coordinate_fallback)."
            )
        )
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase().orEmpty()
        return when (action) {
            "automation_status" -> {
                val status = engine.describeAutomationReadiness()
                val summary = "UI Automation: ${status["accessibility_status"]} | Shizuku: ${status["shizuku_access_mode"]} | Direct Share Sheet bypass: available."
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = summary,
                    data = status + mapOf(
                        "action" to "automation_status",
                        "workflow_stage" to WorkflowStage.FINAL_VERIFIED.label,
                        "workflow_stage_code" to WorkflowStage.FINAL_VERIFIED.name,
                        ExecutionMethod.EVIDENCE_KEY to "Local CrossAppExecutionEngine Readiness Check",
                        ExecutionMethod.VERIFIED_KEY to "true",
                        ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "false"
                    )
                )
            }

            "list_strategies" -> {
                val strategies = engine.listRegisteredStrategies()
                val data = linkedMapOf(
                    "action" to "list_strategies",
                    "strategies" to strategies.joinToString(" -> ") { "${it.priority}. ${it.label}" },
                    "adapters" to engine.integrationRegistry.listAdapters().joinToString(", ") { "${it.id} (${it.displayName})" },
                    "workflow_stage" to WorkflowStage.FINAL_VERIFIED.label,
                    "workflow_stage_code" to WorkflowStage.FINAL_VERIFIED.name,
                    ExecutionMethod.EVIDENCE_KEY to "Local CrossAppExecutionEngine Registry",
                    ExecutionMethod.VERIFIED_KEY to "true",
                    ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "false"
                )
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = "Cross-app strategies (${strategies.size}): ${data["strategies"]}",
                    data = data
                )
            }

            "test_settings_battery" -> {
                val report = engine.runSettingsBatterySelfTest()
                ToolResult(
                    toolId = TOOL_ID,
                    success = report.passed,
                    summary = report.summary,
                    data = report.toEvidenceMap() + mapOf("action" to "test_settings_battery"),
                    errorType = if (report.passed) null else ToolErrorType.EXECUTION_FAILED,
                    errorMessage = if (report.passed) null else report.failureReason,
                    requiresUserAction = !report.passed
                )
            }

            "create_note_direct", "share_to_app", "send_message", "execute_strategy" -> {
                val capability = when (action) {
                    "create_note_direct" -> CrossAppCapability.CREATE_NOTE
                    "share_to_app" -> CrossAppCapability.SHARE_TEXT
                    "send_message" -> CrossAppCapability.SEND_MESSAGE
                    else -> parseCapability(parameters["capability"]) ?: return ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = "Missing or invalid capability \"${parameters["capability"].orEmpty()}\" for execute_strategy. Valid values: ${CrossAppCapability.entries.joinToString(", ") { it.name }}.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Invalid or missing capability name."
                    )
                }
                val allowChooser = parameters["allow_share_sheet"].equals("true", ignoreCase = true)
                val accessibilityOnly = parameters["accessibility_only"].equals("true", ignoreCase = true)
                val parsedSteps = parseAutomationSteps(parameters["automation_steps_json"])
                    .getOrElse { err ->
                        return ToolResult(
                            toolId = TOOL_ID,
                            success = false,
                            summary = "Invalid automation_steps_json: ${err.message}",
                            errorType = ToolErrorType.INVALID_ARGUMENTS,
                            errorMessage = err.message ?: "Malformed automation steps JSON."
                        )
                    }
                if (accessibilityOnly && parsedSteps.isEmpty()) {
                    return ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = "accessibility_only=true requires non-empty automation_steps_json.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Missing automation steps for accessibility-only execution."
                    )
                }
                val extras = linkedMapOf<String, String>()
                if (action == "send_message") {
                    extras["explicit_send_requested"] = "true"
                    extras["user_approved_send"] = context.userConfirmed.toString()
                } else if (capability == CrossAppCapability.SEND_MESSAGE) {
                    // Only trust ToolExecutionContext.userConfirmed, never model-supplied parameters.
                    extras["user_approved_send"] = context.userConfirmed.toString()
                }
                val request = CrossAppRequest(
                    capability = capability,
                    targetAppQuery = parameters["target_app"]?.trim()?.takeIf { it.isNotEmpty() },
                    targetPackage = parameters["target_package"]?.trim()?.takeIf { it.isNotEmpty() },
                    targetContactOrAddress = parameters["contact"]?.trim()?.takeIf { it.isNotEmpty() },
                    title = parameters["title"]?.trim()?.takeIf { it.isNotEmpty() },
                    body = parameters["body"]?.trim()?.takeIf { it.isNotEmpty() },
                    extras = extras,
                    automationSteps = parsedSteps,
                    allowShareSheetFallback = if (accessibilityOnly) false else allowChooser,
                    accessibilityOnly = accessibilityOnly
                )
                val result = engine.execute(request)
                ToolResult(
                    toolId = TOOL_ID,
                    success = result.success,
                    summary = result.summary,
                    data = result.toEvidenceMap() + mapOf("action" to action),
                    errorType = if (result.success) null else when (result.manualInterventionReason) {
                        ManualInterventionReason.PERMISSION_REQUIRED ->
                            if (engine.isAccessibilityConnected) ToolErrorType.EXECUTION_FAILED else ToolErrorType.PERMISSION_DENIED
                        ManualInterventionReason.AMBIGUOUS_TARGET -> ToolErrorType.INVALID_ARGUMENTS
                        ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED -> engine.accessibilityUnavailableErrorType()
                        ManualInterventionReason.ACCESSIBILITY_DISCONNECTED -> ToolErrorType.EXECUTION_FAILED
                        ManualInterventionReason.UNSUPPORTED_APP_FLOW -> ToolErrorType.UNSUPPORTED_OPERATION
                        else -> ToolErrorType.EXECUTION_FAILED
                    },
                    errorMessage = if (result.success) null else (result.errorDetail ?: result.summary),
                    requiresUserAction = result.manualInterventionRequired
                )
            }

            else -> ToolResult(
                toolId = TOOL_ID,
                success = false,
                summary = "Unsupported cross_app_workflow action: \"$action\".",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Unsupported action."
            )
        }
    }

    private fun parseCapability(raw: String?): CrossAppCapability? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw.trim().uppercase()
        return CrossAppCapability.entries.firstOrNull { it.name == normalized }
    }

    internal fun parseAutomationSteps(rawJson: String?): Result<List<UiAutomationStepSpec>> =
        Companion.validateAutomationStepsJson(rawJson)

    companion object {
        const val TOOL_ID = "cross_app_workflow"
        private const val MAX_AUTOMATION_STEPS = 12

        fun validateAutomationStepsJson(rawJson: String?): Result<List<UiAutomationStepSpec>> = runCatching {
            if (rawJson.isNullOrBlank()) return@runCatching emptyList()
            val array = org.json.JSONArray(rawJson)
            require(array.length() <= MAX_AUTOMATION_STEPS) {
                "automation_steps_json exceeds maximum of $MAX_AUTOMATION_STEPS steps."
            }
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val stepActionName = obj.optString("action").trim().lowercase()
                    require(stepActionName.isNotEmpty()) { "Step $i is missing 'action'." }
                    val selector = UiNodeSelector(
                        exactText = obj.optString("exact_text").trim().ifEmpty { null },
                        containsText = obj.optString("contains_text").trim().ifEmpty { null },
                        contentDescription = obj.optString("content_description").trim().ifEmpty { null },
                        hintText = obj.optString("hint_text").trim().ifEmpty { null },
                        resourceIdSuffix = obj.optString("resource_id").trim().ifEmpty { null },
                        requireClickable = stepActionName == "click",
                        requireEditable = stepActionName == "set_text"
                    )
                    val hasSelector = selector.exactText != null || selector.containsText != null ||
                        selector.contentDescription != null || selector.hintText != null ||
                        selector.resourceIdSuffix != null
                    val uiAction: UiAutomationAction = when (stepActionName) {
                        "click" -> {
                            require(hasSelector) { "Step $i click requires a selector." }
                            UiAutomationAction.Click(selector)
                        }
                        "set_text" -> {
                            require(obj.has("text")) { "Step $i set_text requires 'text'." }
                            UiAutomationAction.SetText(selector.copy(requireEditable = true), obj.optString("text"))
                        }
                        "focus" -> {
                            require(hasSelector) { "Step $i focus requires a selector." }
                            UiAutomationAction.Focus(selector)
                        }
                        "ime_enter" -> UiAutomationAction.ImeEnter(if (hasSelector) selector else null)
                        "scroll_forward" -> UiAutomationAction.ScrollForward(if (hasSelector) selector else null)
                        "scroll_backward" -> UiAutomationAction.ScrollBackward(if (hasSelector) selector else null)
                        "back" -> UiAutomationAction.NavigateBack
                        "home" -> UiAutomationAction.NavigateHome
                        "recents" -> UiAutomationAction.NavigateRecents
                        "wait_for_screen" -> UiAutomationAction.WaitForScreen(
                            expectedPackage = obj.optString("expected_package").trim().ifEmpty { null },
                            expectedText = obj.optString("expected_text").trim().ifEmpty { null }
                        )
                        "tap_coordinates" -> {
                            require(obj.has("x") && obj.has("y")) { "Step $i tap_coordinates requires integer x and y." }
                            val x = obj.getInt("x")
                            val y = obj.getInt("y")
                            require(x >= 0 && y >= 0) { "Step $i tap_coordinates requires non-negative x and y." }
                            UiAutomationAction.TapCoordinatesFallback(x, y, obj.optString("description", "workflow step"))
                        }
                        else -> error("Unsupported automation step action \"$stepActionName\" at index $i.")
                    }
                    val expectedTextAfter = obj.optString("expected_text_after").trim().ifEmpty { null }
                    val stepDescription = obj.optString("description").trim().ifEmpty { uiAction.label }
                    val isLastStep = i == array.length() - 1
                    val isCommitAction = isConsequentialCommitStep(stepActionName, selector, stepDescription)
                    add(
                        UiAutomationStepSpec(
                            stepId = obj.optString("step_id").trim().ifEmpty { "step_${i + 1}" },
                            description = stepDescription,
                            action = uiAction,
                            expectedPackageAfter = obj.optString("expected_package_after").trim().ifEmpty { null },
                            expectedTextAfter = expectedTextAfter,
                            allowCoordinateFallback = obj.optBoolean("allow_coordinate_fallback", false),
                            verifyTextEntered = stepActionName == "set_text",
                            milestoneOnSuccess = if (isLastStep && (expectedTextAfter != null || isCommitAction)) {
                                WorkflowStage.FINAL_VERIFIED
                            } else {
                                WorkflowStage.DESTINATION_OPENED
                            }
                        )
                    )
                }
            }
        }

        private val COMMIT_KEYWORD_REGEX = Regex(
            "(?:^|[^a-zA-Z0-9])(send|save|submit|done|confirm|post|create|publish|share|apply)(?:$|[^a-zA-Z0-9])",
            RegexOption.IGNORE_CASE
        )

        private fun isConsequentialCommitStep(
            actionName: String,
            selector: UiNodeSelector,
            description: String
        ): Boolean {
            if (actionName == "scroll_forward" || actionName == "scroll_backward" ||
                actionName == "focus" || actionName == "wait_for_screen" ||
                actionName == "home" || actionName == "recents" || actionName == "back" ||
                actionName == "set_text"
            ) {
                return false
            }
            val haystacks = listOfNotNull(
                selector.exactText,
                selector.containsText,
                selector.contentDescription,
                selector.resourceIdSuffix,
                description
            )
            return haystacks.any { COMMIT_KEYWORD_REGEX.containsMatchIn(it) }
        }
    }
}
