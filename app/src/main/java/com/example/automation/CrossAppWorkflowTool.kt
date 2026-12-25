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
                    "execute_strategy",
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

            "create_note_direct", "share_to_app", "execute_strategy" -> {
                val capability = when (action) {
                    "create_note_direct" -> CrossAppCapability.CREATE_NOTE
                    "share_to_app" -> CrossAppCapability.SHARE_TEXT
                    else -> parseCapability(parameters["capability"])
                }
                val allowChooser = parameters["allow_share_sheet"].equals("true", ignoreCase = true)
                val request = CrossAppRequest(
                    capability = capability,
                    targetAppQuery = parameters["target_app"]?.trim()?.takeIf { it.isNotEmpty() },
                    targetPackage = parameters["target_package"]?.trim()?.takeIf { it.isNotEmpty() },
                    targetContactOrAddress = parameters["contact"]?.trim()?.takeIf { it.isNotEmpty() },
                    title = parameters["title"]?.trim()?.takeIf { it.isNotEmpty() },
                    body = parameters["body"]?.trim()?.takeIf { it.isNotEmpty() },
                    allowShareSheetFallback = allowChooser
                )
                val result = engine.execute(request)
                ToolResult(
                    toolId = TOOL_ID,
                    success = result.success,
                    summary = result.summary,
                    data = result.toEvidenceMap() + mapOf("action" to action),
                    errorType = if (result.success) null else when (result.manualInterventionReason) {
                        ManualInterventionReason.PERMISSION_REQUIRED -> ToolErrorType.PERMISSION_DENIED
                        ManualInterventionReason.AMBIGUOUS_TARGET -> ToolErrorType.INVALID_ARGUMENTS
                        ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED,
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

    private fun parseCapability(raw: String?): CrossAppCapability {
        if (raw.isNullOrBlank()) return CrossAppCapability.OPEN_DESTINATION
        val normalized = raw.trim().uppercase()
        return CrossAppCapability.entries.firstOrNull { it.name == normalized }
            ?: CrossAppCapability.OPEN_DESTINATION
    }

    companion object {
        const val TOOL_ID = "cross_app_workflow"
    }
}
