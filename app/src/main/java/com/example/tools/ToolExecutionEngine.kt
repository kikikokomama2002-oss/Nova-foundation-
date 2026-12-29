package com.example.tools

import com.example.domain.ai.ToolExecutorRegistry
import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.ToolCatalogueRepository
import com.example.domain.tool.ToolDispatcher
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.ToolPermissionManager
import com.example.domain.tool.ToolValidationResult
import com.example.domain.tool.ToolValidator
import com.example.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import java.util.UUID

class DefaultToolValidator : ToolValidator {
    override fun validate(
        definition: ToolDefinition,
        parameters: Map<String, String>
    ): ToolValidationResult {
        val allowedNames = definition.parameters.map { it.name }.toSet()
        val unknown = parameters.keys.filter { it !in allowedNames }
        if (unknown.isNotEmpty() && allowedNames.isNotEmpty()) {
            return ToolValidationResult.Invalid("Unknown parameter(s): ${unknown.joinToString(", ")}")
        }

        val sanitized = mutableMapOf<String, String>()
        for (spec in definition.parameters) {
            val raw = parameters[spec.name]?.trim()
            if (raw.isNullOrEmpty()) {
                if (spec.required) {
                    return ToolValidationResult.Invalid("Missing required parameter: ${spec.name}")
                }
                spec.defaultValue?.let { sanitized[spec.name] = it }
                continue
            }
            when (spec.type) {
                ToolParameterType.INTEGER -> {
                    if (raw.toIntOrNull() == null) {
                        return ToolValidationResult.Invalid("Parameter \"${spec.name}\" must be an integer.")
                    }
                }
                ToolParameterType.BOOLEAN -> {
                    if (!raw.equals("true", true) && !raw.equals("false", true)) {
                        return ToolValidationResult.Invalid("Parameter \"${spec.name}\" must be true or false.")
                    }
                }
                ToolParameterType.STRING -> {
                    if (raw.length > MAX_STRING_ARG_LEN) {
                        return ToolValidationResult.Invalid("Parameter \"${spec.name}\" exceeds max length ($MAX_STRING_ARG_LEN).")
                    }
                }
            }
            if (spec.enumValues.isNotEmpty() && spec.enumValues.none { it.equals(raw, ignoreCase = true) }) {
                return ToolValidationResult.Invalid(
                    "Parameter \"${spec.name}\" must be one of: ${spec.enumValues.joinToString(", ")}"
                )
            }
            sanitized[spec.name] = raw
        }
        return ToolValidationResult.Valid(sanitized)
    }

    companion object {
        private const val MAX_STRING_ARG_LEN = 4096
    }
}

class DefaultToolPermissionManager(
    private val permissionRepository: PermissionRepository
) : ToolPermissionManager {
    override fun checkMissingPermissions(definition: ToolDefinition): List<String> {
        if (definition.requiredPermissionIds.isEmpty()) return emptyList()
        return definition.requiredPermissionIds.filterNot { isPermissionGranted(it) }
    }

    override fun isPermissionGranted(permissionId: String): Boolean {
        if (permissionId == "package_visibility") return true // Covered by manifest <queries>
        val state = permissionRepository.checkAllPermissions().find { it.type.id == permissionId }
        return state?.status == com.example.domain.model.PermissionStatus.GRANTED
    }

    override fun isAwaitingServiceConnection(permissionId: String): Boolean {
        if (permissionId != "accessibility") return false
        val state = permissionRepository.checkAllPermissions().find { it.type.id == permissionId }
        return state?.status == com.example.domain.model.PermissionStatus.NOT_CONFIGURED
    }

    override fun getCapabilityNote(permissionId: String): String? {
        return permissionRepository.checkAllPermissions()
            .find { it.type.id == permissionId }
            ?.statusDetail
    }
}

class DefaultToolDispatcher : ToolDispatcher {
    override suspend fun dispatch(
        handler: ToolHandler,
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolExecutionResult {
        val started = System.currentTimeMillis()
        return try {
            val result = withTimeout(handler.definition.timeoutMs.coerceAtLeast(500L)) {
                handler.execute(parameters, context)
            }
            val duration = System.currentTimeMillis() - started
            if (result.success) {
                val enriched = LinkedHashMap<String, String>(
                    result.data.mapValues { (_, v) -> SecretRedactor.redact(v) }
                )
                if (result.requiresUserAction) {
                    if (!enriched.containsKey(ExecutionMethod.REQUIRES_USER_INTERACTION_KEY)) {
                        enriched[ExecutionMethod.REQUIRES_USER_INTERACTION_KEY] = "true"
                    }
                    if (!enriched.containsKey(ExecutionMethod.VERIFIED_KEY)) {
                        enriched[ExecutionMethod.VERIFIED_KEY] = "false"
                    }
                }
                enriched["_duration_ms"] = duration.toString()
                ToolExecutionResult.Succeeded(
                    summary = SecretRedactor.redact(result.summary),
                    output = enriched
                )
            } else {
                when (result.errorType) {
                    ToolErrorType.CONFIRMATION_REQUIRED -> ToolExecutionResult.NeedsConfirmation(
                        toolId = handler.definition.id,
                        toolName = handler.definition.name,
                        riskLevel = handler.definition.riskLevel,
                        reason = result.summary,
                        parameters = parameters
                    )
                    ToolErrorType.PERMISSION_DENIED -> ToolExecutionResult.MissingPermission(
                        toolId = handler.definition.id,
                        missingPermissionIds = handler.definition.requiredPermissionIds,
                        detail = SecretRedactor.redact(result.errorMessage ?: result.summary)
                    )
                    else -> ToolExecutionResult.Failed(
                        error = SecretRedactor.redact(
                            result.errorMessage?.let { "${result.summary} ($it)" } ?: result.summary
                        ),
                        errorType = result.errorType ?: ToolErrorType.EXECUTION_FAILED
                    )
                }
            }
        } catch (_: TimeoutCancellationException) {
            ToolExecutionResult.TimedOut(handler.definition.id, handler.definition.timeoutMs)
        } catch (_: CancellationException) {
            ToolExecutionResult.Cancelled(handler.definition.id)
        } catch (t: Throwable) {
            ToolExecutionResult.Failed(
                error = SecretRedactor.redact(t.message ?: "Unexpected tool execution error."),
                errorType = ToolErrorType.EXECUTION_FAILED
            )
        }
    }
}

/**
 * Central Phase 3 Tool Execution Engine enforcing:
 * 1. Explicit allowlist lookup (rejects unknown / shell / arbitrary code)
 * 2. Strict schema & type validation
 * 3. Permission & capability checks
 * 4. Confirmation gates for sensitive/high-risk or destructive actions
 * 5. Timeout & coroutine cancellation
 * 6. Secret-redacted Activity audit logging
 */
class ToolExecutionEngine(
    handlers: List<ToolHandler>,
    private val validator: ToolValidator = DefaultToolValidator(),
    private val permissionManager: ToolPermissionManager,
    private val dispatcher: ToolDispatcher = DefaultToolDispatcher(),
    private val activityRepository: ActivityRepository,
    private val healthMonitor: com.example.tools.intelligence.ToolCapabilityHealthMonitor? = null
) : ToolCatalogueRepository, ToolExecutorRegistry {

    private val handlerMap: Map<String, ToolHandler> = handlers.associateBy { it.definition.id }

    override fun getToolCatalogue(): List<ToolDefinition> =
        handlerMap.values.map { it.definition }.sortedBy { it.category.ordinal }

    override fun listRegisteredTools(): List<ToolDefinition> = getToolCatalogue()

    override fun findTool(toolId: String): ToolDefinition? = handlerMap[toolId]?.definition

    /**
     * Computes the canonical approval fingerprint after applying the tool validator's
     * trimming and default parameter values, so approval stored from raw step args
     * matches the validated args checked during execution.
     */
    fun canonicalApprovalFingerprint(toolId: String, parameters: Map<String, String>): String {
        val cleanId = toolId.trim()
        val def = findTool(cleanId) ?: return approvalFingerprint(cleanId, parameters)
        val canonicalParams = when (val v = validator.validate(def, parameters)) {
            is ToolValidationResult.Valid -> v.sanitizedParameters
            is ToolValidationResult.Invalid -> parameters
        }
        return approvalFingerprint(cleanId, canonicalParams)
    }

    fun requiresApproval(toolId: String, parameters: Map<String, String>): Boolean {
        val def = findTool(toolId) ?: return true
        if (toolId == UiAutomationTool.TOOL_ID) {
            val action = parameters["action"]?.trim()?.lowercase().orEmpty().ifBlank { "inspect" }
            if (action == "status") return false
            if (def.riskLevel == ToolRiskLevel.CRITICAL) return true
            if (action in SAFE_UI_AUTOMATION_ACTIONS) return false
            if (action == "tap_coordinates") return true
            if (action in CONSEQUENTIAL_CHECK_UI_ACTIONS) {
                val combined = buildString {
                    listOf("exact_text", "contains_text", "content_description", "hint_text", "resource_id", "text", "context")
                        .forEach { key -> parameters[key]?.let { append(it).append(' ') } }
                }.lowercase()
                return containsConsequentialKeyword(combined)
            }
            return true
        }
        if (toolId == com.example.automation.CrossAppWorkflowTool.TOOL_ID) {
            val action = parameters["action"]?.trim()?.lowercase().orEmpty()
            if (action == "send_message") return true
            if (action == "execute_strategy") {
                val cap = parameters["capability"]?.trim()?.uppercase().orEmpty()
                if (cap == "SEND_MESSAGE" || cap == "SEND_EMAIL") return true
            }
            val stepsJson = parameters["automation_steps_json"]?.lowercase().orEmpty()
            if (stepsJson.isNotBlank() &&
                (stepsJson.contains("tap_coordinates") || containsConsequentialKeyword(stepsJson))
            ) {
                return true
            }
        }
        if (def.requiresUserConfirmation || def.riskLevel.requiresApprovalByDefault) return true
        if (toolId == SafFileManagementTool.TOOL_ID) {
            val action = parameters["action"]?.trim()?.lowercase().orEmpty()
            if (action in MUTATING_FILE_ACTIONS) return true
        }
        if (toolId == DeviceActionsTool.TOOL_ID) {
            val action = parameters["action"]?.trim()?.lowercase().orEmpty()
            if (action == "compose_whatsapp" || action == "compose_sms" || action == "compose_email") return true
        }
        if (toolId == ClipboardTool.TOOL_ID && !parameters["action"].equals("status", true)) return true
        return false
    }

    override suspend fun execute(request: ToolExecutionRequest): ToolExecutionResult {
        val cleanId = request.toolId.trim()
        if (cleanId in FORBIDDEN_TOOL_IDS) {
            val reason = "Arbitrary command/code execution tool \"$cleanId\" is permanently prohibited."
            logEvent("Tool Blocked", reason, ActivityStatus.FAILED, request.context.taskId, reason)
            return ToolExecutionResult.Denied(reason)
        }

        val handler = handlerMap[cleanId] ?: run {
            val reason = "Tool \"$cleanId\" is not registered. Unknown operations are rejected."
            logEvent("Unknown Tool Rejected", reason, ActivityStatus.FAILED, request.context.taskId, reason)
            return ToolExecutionResult.Denied(reason)
        }
        val def = handler.definition

        val validated = when (val v = validator.validate(def, request.parameters)) {
            is ToolValidationResult.Valid -> v.sanitizedParameters
            is ToolValidationResult.Invalid -> {
                logEvent(
                    action = "Tool Validation Failed",
                    description = "${def.name}: ${v.reason}",
                    status = ActivityStatus.FAILED,
                    taskId = request.context.taskId,
                    errorDetail = v.reason
                )
                return ToolExecutionResult.Failed(v.reason, ToolErrorType.INVALID_ARGUMENTS)
            }
        }

        // Check permissions before running tools that strictly require them (except read-only status/capability probes).
        val actionLower = validated["action"]?.lowercase().orEmpty()
        val isStatusCheck = actionLower == "status" ||
            actionLower == "list_local" ||
            (def.id == "shizuku_environment" && actionLower in setOf("status", "capabilities", "diagnostics")) ||
            (def.id == com.example.automation.CrossAppWorkflowTool.TOOL_ID && actionLower in setOf("automation_status", "list_strategies"))
        if (!isStatusCheck && def.id != UiAutomationTool.TOOL_ID && def.id != ShizukuStatusTool.TOOL_ID) {
            val missing = permissionManager.checkMissingPermissions(def)
            if (missing.isNotEmpty()) {
                val awaitingConnection = missing.filter { permissionManager.isAwaitingServiceConnection(it) }
                val genuinelyMissing = missing - awaitingConnection.toSet()
                if (genuinelyMissing.isNotEmpty()) {
                    val detail = genuinelyMissing.joinToString("; ") { id ->
                        permissionManager.getCapabilityNote(id) ?: "$id permission is not granted."
                    }
                    logEvent(
                        action = "Tool Missing Permission",
                        description = "${def.name} blocked (missing: ${genuinelyMissing.joinToString(", ")})",
                        status = ActivityStatus.FAILED,
                        taskId = request.context.taskId,
                        errorDetail = detail
                    )
                    return ToolExecutionResult.MissingPermission(def.id, genuinelyMissing, detail)
                }
                val detail = awaitingConnection.joinToString("; ") { id ->
                    permissionManager.getCapabilityNote(id)
                        ?: "$id is enabled in Settings, but its live service binder is not connected yet."
                }
                logEvent(
                    action = "Tool Service Disconnected",
                    description = "${def.name} waiting for live service connection (${awaitingConnection.joinToString(", ")})",
                    status = ActivityStatus.FAILED,
                    taskId = request.context.taskId,
                    errorDetail = detail
                )
                return ToolExecutionResult.Failed(detail, ToolErrorType.EXECUTION_FAILED)
            }
        }

        val needsApproval = requiresApproval(cleanId, validated)
        val isConfirmed = request.userConfirmed || request.context.userConfirmed
        val expectedFingerprint = approvalFingerprint(cleanId, validated)
        val approvedFingerprint = request.context.approvedActionFingerprint
        val fingerprintMismatch = approvedFingerprint != null && approvedFingerprint != expectedFingerprint
        if (needsApproval && (!isConfirmed || fingerprintMismatch)) {
            val reason = if (fingerprintMismatch) {
                "${def.name} arguments or action changed after approval. Explicit re-confirmation is required."
            } else {
                "${def.name} (${def.riskLevel.label}) requires your explicit confirmation before running."
            }
            logEvent(
                action = if (fingerprintMismatch) "Approval Fingerprint Mismatch" else "Approval Required",
                description = reason,
                status = ActivityStatus.INFO,
                taskId = request.context.taskId
            )
            return ToolExecutionResult.NeedsConfirmation(
                toolId = def.id,
                toolName = def.name,
                riskLevel = def.riskLevel,
                reason = reason,
                parameters = validated
            )
        }

        val execContext = request.context.copy(userConfirmed = isConfirmed)
        logEvent(
            action = "Tool Started",
            description = "Running ${def.name} (${summarizeArgs(validated, execContext.privacyRedactLogs)})",
            status = ActivityStatus.INFO,
            taskId = execContext.taskId
        )

        val dispatchStart = System.currentTimeMillis()
        val result = dispatcher.dispatch(handler, validated, execContext)
        val dispatchDuration = (System.currentTimeMillis() - dispatchStart).coerceAtLeast(0L)
        runCatching { healthMonitor?.recordOutcome(def.id, result, dispatchDuration) }
        when (result) {
            is ToolExecutionResult.Succeeded -> logEvent(
                action = "Tool Completed",
                description = "${def.name}: ${result.summary}",
                status = ActivityStatus.SUCCESS,
                taskId = execContext.taskId
            )
            is ToolExecutionResult.Cancelled -> logEvent(
                action = "Tool Cancelled",
                description = "${def.name} was cancelled.",
                status = ActivityStatus.INFO,
                taskId = execContext.taskId
            )
            is ToolExecutionResult.TimedOut -> logEvent(
                action = "Tool Timed Out",
                description = "${def.name} exceeded ${result.timeoutMs} ms timeout.",
                status = ActivityStatus.FAILED,
                taskId = execContext.taskId,
                errorDetail = "Timed out after ${result.timeoutMs} ms"
            )
            is ToolExecutionResult.MissingPermission -> logEvent(
                action = "Tool Missing Permission",
                description = "${def.name}: ${result.detail}",
                status = ActivityStatus.FAILED,
                taskId = execContext.taskId,
                errorDetail = result.detail
            )
            is ToolExecutionResult.Failed -> logEvent(
                action = "Tool Failed",
                description = "${def.name} failed (${result.errorType.code}).",
                status = ActivityStatus.FAILED,
                taskId = execContext.taskId,
                errorDetail = result.error
            )
            is ToolExecutionResult.NeedsConfirmation -> Unit
            is ToolExecutionResult.Denied -> logEvent(
                action = "Tool Denied",
                description = "${def.name}: ${result.reason}",
                status = ActivityStatus.FAILED,
                taskId = execContext.taskId,
                errorDetail = result.reason
            )
            is ToolExecutionResult.NotImplemented -> logEvent(
                action = "Tool Unavailable",
                description = "${def.name} not implemented yet.",
                status = ActivityStatus.INFO,
                taskId = execContext.taskId
            )
        }
        return result
    }

    private fun summarizeArgs(args: Map<String, String>, redact: Boolean): String {
        if (args.isEmpty()) return "no args"
        return args.entries.joinToString(", ") { (k, v) ->
            val safeV = when {
                k.equals("content", true) -> "[${v.length} chars]"
                k.equals("body", true) && redact -> "[redacted]"
                else -> SecretRedactor.redact(v.take(60))
            }
            "$k=$safeV"
        }
    }

    private suspend fun logEvent(
        action: String,
        description: String,
        status: ActivityStatus,
        taskId: String? = null,
        errorDetail: String? = null
    ) {
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = action,
                description = SecretRedactor.redact(description),
                status = status,
                timestamp = System.currentTimeMillis(),
                taskId = taskId,
                errorDetail = errorDetail?.let { SecretRedactor.redact(it) }
            )
        )
    }

    companion object {
        val MUTATING_FILE_ACTIONS = setOf(
            "create_text",
            "write_text",
            "export",
            "create_folder",
            "rename",
            "copy",
            "delete"
        )
        private val SAFE_UI_AUTOMATION_ACTIONS = setOf(
            "status",
            "inspect",
            "scroll_forward",
            "scroll_backward",
            "back",
            "home",
            "recents",
            "test_settings_battery"
        )
        private val CONSEQUENTIAL_CHECK_UI_ACTIONS = setOf(
            "click",
            "set_text",
            "focus",
            "ime_enter"
        )
        private val CONSEQUENTIAL_KEYWORD_REGEX = Regex(
            """\b(send|delete|remove|buy|purchase|pay|submit|confirm|call|dial|uninstall|reset|clear|block|sign[\s_]*out|log[\s_]*out|transfer|order|post|publish|reply|forward|approve|allow|grant|erase|wipe|cancel\s+subscription)\b""",
            RegexOption.IGNORE_CASE
        )
        private val FORBIDDEN_TOOL_IDS = setOf(
            "shell", "exec", "exec_shell", "exec_shell_cmd", "sh", "bash", "adb", "eval", "kotlin_eval", "js_eval"
        )

        internal fun containsConsequentialKeyword(text: String): Boolean =
            text.isNotBlank() && CONSEQUENTIAL_KEYWORD_REGEX.containsMatchIn(text)

        /**
         * Canonical SHA-256 fingerprint binding an explicit user approval to one exact
         * tool ID and parameter map so approval cannot be reused for mutated arguments.
         */
        fun approvalFingerprint(toolId: String, parameters: Map<String, String>): String {
            val canonical = buildString {
                val id = toolId.trim()
                append(id.length).append(':').append(id).append('|')
                parameters.entries
                    .sortedBy { it.key }
                    .forEach { (k, v) ->
                        val tk = k.trim()
                        val tv = v.trim()
                        append(tk.length).append(':').append(tk)
                        append('=')
                        append(tv.length).append(':').append(tv)
                        append('|')
                    }
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
