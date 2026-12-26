package com.example.automation

import android.content.Context
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolResult
import com.example.domain.tool.UiAutomationBridge
import com.example.tools.UiAutomationTool

/**
 * Snapshot of truthful Accessibility / UI Automation runtime states exposed to NOVA Settings,
 * Permissions, and Agent capability checks.
 */
data class AccessibilityServiceStatus(
    val isServiceRegistered: Boolean = false,
    val isPermissionEnabled: Boolean = false,
    val isServiceConnected: Boolean = false,
    val isUiAutomationAvailable: Boolean = false,
    val statusSummary: String = "Checking…",
    val detailMessage: String = ""
)

/**
 * Truthful UiAutomationBridge backed by [NovaAccessibilityService].
 * Reports exact manifest registration, Android Accessibility Settings enablement,
 * and live service binder connection state, AND dispatches real UI actions
 * (click, set_text, focus, ime_enter, scroll, back, home, recents, bounds-tap,
 * and the Accessibility-only Settings -> Search -> Battery self-test).
 * Never claims Accessibility UI automation is active when unregistered, disabled, or disconnected.
 */
class AccessibilityUiAutomationBridge(
    private val context: Context,
    private val driverProvider: () -> UiAutomationDriver? = { NovaAccessibilityService.activeInstance() },
    private val declaredChecker: () -> Boolean = { NovaAccessibilityService.isServiceDeclared(context) },
    private val enabledChecker: () -> Boolean = { NovaAccessibilityService.isServiceEnabledInSettings(context) },
    private val selfTestRunnerProvider: (() -> AccessibilitySelfTestRunner)? = null
) : UiAutomationBridge {

    override val isServiceDeclared: Boolean
        get() = declaredChecker()

    override val isServiceConnected: Boolean
        get() = driverProvider()?.isConnected == true

    override val isEnabledInSettings: Boolean
        get() = enabledChecker()

    val isUiAutomationAvailable: Boolean
        get() = isServiceDeclared && isServiceConnected

    override val statusSummary: String
        get() = when {
            isServiceDeclared && isServiceConnected -> "Active (NovaAccessibilityService connected)"
            isServiceDeclared && isEnabledInSettings -> "Registered & enabled (awaiting binder connection)"
            isServiceDeclared -> "Registered (enable in Android Accessibility Settings)"
            else -> "Service not registered in this installed APK"
        }

    fun getServiceStatus(): AccessibilityServiceStatus {
        val registered = isServiceDeclared
        val enabled = if (registered) isEnabledInSettings else false
        val connected = if (registered) isServiceConnected else false
        val available = registered && connected
        val summary = when {
            available -> "Active (NovaAccessibilityService connected)"
            registered && enabled -> "Registered & enabled (awaiting binder connection)"
            registered -> "Registered (enable in Android Accessibility Settings)"
            else -> "Service not registered in this installed APK"
        }
        val detail = when {
            available -> "NOVA UI Automation is enabled and connected. Cross-app workflows can inspect screens, match elements semantically, execute actions, and verify transitions (apps with FLAG_SECURE or custom canvases may still restrict access)."
            registered && enabled -> "NOVA UI Automation is registered and turned on in Android Settings, but the live Accessibility binder is not connected yet. Toggle it off/on in Accessibility Settings or restart the device if it stays disconnected."
            registered -> "NOVA UI Automation is registered in this APK. Tap Open Accessibility Settings and enable \"NOVA UI Automation\" to allow multi-step cross-app UI completion. On Android 13+ sideloaded APKs, if the toggle is blocked by Restricted Settings, first open App Info → ⋮ → Allow restricted settings."
            else -> "This installed APK does not contain the registered NovaAccessibilityService component. Install a build that declares NovaAccessibilityService in AndroidManifest.xml to appear in Android Settings → Accessibility."
        }
        return AccessibilityServiceStatus(
            isServiceRegistered = registered,
            isPermissionEnabled = enabled,
            isServiceConnected = connected,
            isUiAutomationAvailable = available,
            statusSummary = summary,
            detailMessage = detail
        )
    }

    fun currentDriver(): UiAutomationDriver? =
        if (isServiceDeclared) driverProvider()?.takeIf { it.isConnected } else null

    suspend fun runSettingsBatterySelfTest(
        isCancelled: () -> Boolean = { false }
    ): AccessibilitySelfTestReport {
        val runner = selfTestRunnerProvider?.invoke()
            ?: AccessibilitySelfTestRunner(context = context, bridge = this)
        return runner.runSettingsBatteryTest(isCancelled = isCancelled)
    }

    override fun listLimitations(): List<String> {
        val status = getServiceStatus()
        return when {
            status.isUiAutomationAvailable -> listOf(
                "UI automation is active for apps exposing AccessibilityNodeInfo.",
                "Apps using FLAG_SECURE, custom WebViews, or non-accessible canvases may limit node inspection.",
                "Sensitive actions (sending messages, payments, destructive changes) still require confirmation."
            )
            status.isServiceRegistered -> listOf(
                status.detailMessage,
                "Android 13+ Restricted Settings may gray out Accessibility for sideloaded APKs until unlocked via App Info → ⋮ → Allow restricted settings.",
                "Cross-app tasks still bypass Share Sheets via explicit ComponentName targeted intents whenever supported."
            )
            else -> listOf(
                "This installed APK does not contain the registered NovaAccessibilityService component in AndroidManifest.xml.",
                "The UI automation engine (UiElementFinder, UiAutomationStateMachine, NovaAccessibilityService) and XML config (res/xml/nova_accessibility_service.xml) are implemented in source.",
                "Cross-app tasks automatically bypass Share Sheets via explicit ComponentName targeted intents whenever supported, and fall back to user handoff when finishing requires Accessibility."
            )
        }
    }

    override suspend fun inspectActiveUi(contextDescription: String?): ToolResult {
        val status = getServiceStatus()
        val driver = currentDriver()
        if (status.isUiAutomationAvailable && driver != null) {
            val snap = driver.captureScreen()
            if (snap != null) {
                val nodes = snap.allNodes.filter { it.isVisible }
                val preview = nodes.take(25).mapNotNull { n ->
                    val label = n.text?.takeIf { it.isNotBlank() }
                        ?: n.contentDescription?.takeIf { it.isNotBlank() }
                        ?: n.hintText?.takeIf { it.isNotBlank() }
                    val id = n.viewIdResourceName?.substringAfterLast('/')
                    if (label == null && id == null) null
                    else "${label ?: id}${if (n.isEffectivelyClickable) " [clickable]" else ""}${if (n.isEffectivelyEditable) " [editable]" else ""}"
                }
                return ToolResult(
                    toolId = UiAutomationTool.TOOL_ID,
                    success = true,
                    summary = "Inspected active screen (${snap.packageName}): ${nodes.size} visible node(s).",
                    data = linkedMapOf(
                        "package_name" to snap.packageName,
                        "activity_name" to (snap.activityName ?: "unknown"),
                        "visible_node_count" to nodes.size.toString(),
                        "preview_nodes" to preview.joinToString("; "),
                        "service_declared" to "true",
                        "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
                        "service_connected" to "true",
                        "ui_automation_available" to "true",
                        ExecutionMethod.EVIDENCE_KEY to "Android AccessibilityService (Live Node Tree)",
                        ExecutionMethod.VERIFIED_KEY to "true",
                        ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "false"
                    )
                )
            }
            return ToolResult(
                toolId = UiAutomationTool.TOOL_ID,
                success = false,
                summary = driver.lastActionError
                    ?: "AccessibilityService is connected, but no active window node tree is available (screen may be locked, protected by FLAG_SECURE, or transitioning).",
                data = linkedMapOf(
                    "service_declared" to "true",
                    "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
                    "service_connected" to "true",
                    "ui_automation_available" to "true",
                    ExecutionMethod.EVIDENCE_KEY to "Android AccessibilityService (Window Root Unavailable)",
                    ExecutionMethod.VERIFIED_KEY to "false"
                ),
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = driver.lastActionError ?: "rootInActiveWindow returned null."
            )
        }
        return unavailableResult(status)
    }

    override suspend fun executeUiAction(parameters: Map<String, String>): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase().orEmpty().ifBlank { "inspect" }
        val status = getServiceStatus()

        if (action == "status") {
            return ToolResult(
                toolId = UiAutomationTool.TOOL_ID,
                success = true,
                summary = status.statusSummary,
                data = linkedMapOf(
                    "action" to "status",
                    "service_declared" to status.isServiceRegistered.toString(),
                    "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
                    "service_connected" to status.isServiceConnected.toString(),
                    "ui_automation_available" to status.isUiAutomationAvailable.toString(),
                    "detail" to status.detailMessage,
                    ExecutionMethod.EVIDENCE_KEY to "Live AccessibilityService State Check",
                    ExecutionMethod.VERIFIED_KEY to "true",
                    ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to (!status.isUiAutomationAvailable).toString()
                )
            )
        }

        if (action == "inspect") {
            return inspectActiveUi(parameters["context"])
        }

        if (action == "test_settings_battery") {
            val report = runSettingsBatterySelfTest()
            return ToolResult(
                toolId = UiAutomationTool.TOOL_ID,
                success = report.passed,
                summary = report.summary,
                data = report.toEvidenceMap() + mapOf("action" to action),
                errorType = if (report.passed) null else if (!status.isUiAutomationAvailable) {
                    errorTypeForUnavailable(status)
                } else {
                    ToolErrorType.EXECUTION_FAILED
                },
                errorMessage = if (report.passed) null else report.failureReason,
                requiresUserAction = !report.passed
            )
        }

        val driver = currentDriver()
        if (!status.isUiAutomationAvailable || driver == null) {
            return unavailableResult(status)
        }

        val allowFallback = parameters["allow_coordinate_fallback"].equals("true", ignoreCase = true)
        val selector = buildSelector(parameters)
        val stepAction: UiAutomationAction = when (action) {
            "click" -> {
                if (selector == null) {
                    return invalidArgs("click requires exact_text, contains_text, content_description, hint_text, or resource_id.")
                }
                UiAutomationAction.Click(selector.copy(requireClickable = true))
            }
            "set_text" -> {
                val text = parameters["text"] ?: return invalidArgs("set_text requires a 'text' parameter.")
                val effective = selector ?: UiNodeSelector(requireEditable = true)
                UiAutomationAction.SetText(effective.copy(requireEditable = true), text)
            }
            "focus" -> {
                if (selector == null) return invalidArgs("focus requires a node selector parameter.")
                UiAutomationAction.Focus(selector)
            }
            "ime_enter" -> UiAutomationAction.ImeEnter(selector)
            "scroll_forward" -> UiAutomationAction.ScrollForward(selector)
            "scroll_backward" -> UiAutomationAction.ScrollBackward(selector)
            "back" -> UiAutomationAction.NavigateBack
            "home" -> UiAutomationAction.NavigateHome
            "recents" -> UiAutomationAction.NavigateRecents
            "tap_coordinates" -> {
                val x = parameters["x"]?.toIntOrNull()
                val y = parameters["y"]?.toIntOrNull()
                if (x == null || y == null || x < 0 || y < 0) {
                    return invalidArgs("tap_coordinates requires non-negative integer 'x' and 'y'.")
                }
                UiAutomationAction.TapCoordinatesFallback(x, y, parameters["context"] ?: "explicit request")
            }
            else -> return invalidArgs("Unsupported ui_automation action \"$action\".")
        }

        val machine = UiAutomationStateMachine(driver, ownPackageName = context.packageName)
        val report = machine.executeWorkflow(
            steps = listOf(
                UiAutomationStepSpec(
                    stepId = "ui_$action",
                    description = stepAction.label,
                    action = stepAction,
                    allowCoordinateFallback = allowFallback,
                    verifyTextEntered = action == "set_text",
                    milestoneOnSuccess = WorkflowStage.FINAL_VERIFIED
                )
            )
        )
        val verified = report.completed && report.finalState == UiAutomationRunState.COMPLETED
        val methods = report.transitions.mapNotNull { it.executionMethod?.takeIf(String::isNotBlank) }.distinct()
        val evidenceLabel = if (methods.isNotEmpty()) {
            "NovaAccessibilityService (${driver.driverLabel}): ${methods.joinToString(", ")}"
        } else {
            "NovaAccessibilityService (${driver.driverLabel})"
        }
        val data = linkedMapOf<String, String>(
            "action" to action,
            "final_state" to report.finalState.name,
            "reached_stage" to report.reachedStage.label,
            "used_coordinate_fallback" to report.usedCoordinateFallback.toString(),
            "service_declared" to "true",
            "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
            "service_connected" to driver.isConnected.toString(),
            "ui_transitions" to report.transitions.joinToString(" -> ") { "${it.state.name}:${it.outcome}" },
            ExecutionMethod.EVIDENCE_KEY to evidenceLabel,
            ExecutionMethod.VERIFIED_KEY to verified.toString(),
            ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to (!verified || report.manualInterventionRequired).toString()
        )
        if (methods.isNotEmpty()) {
            data["ui_execution_methods"] = methods.joinToString(", ")
        }
        if (report.manualInterventionReason == ManualInterventionReason.PERMISSION_REQUIRED) {
            data["foreground_permission_prompt"] = "true"
        }
        report.lastSnapshot?.packageName?.let { data["package_name"] = it }
        report.failureReason?.let { data["error_detail"] = it }

        val mappedErrorType = if (verified) {
            null
        } else when (report.manualInterventionReason) {
            ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED -> errorTypeForUnavailable(getServiceStatus())
            ManualInterventionReason.PERMISSION_REQUIRED ->
                if (status.isUiAutomationAvailable) ToolErrorType.EXECUTION_FAILED else ToolErrorType.PERMISSION_DENIED
            ManualInterventionReason.AMBIGUOUS_TARGET -> ToolErrorType.INVALID_ARGUMENTS
            else -> ToolErrorType.EXECUTION_FAILED
        }

        return ToolResult(
            toolId = UiAutomationTool.TOOL_ID,
            success = verified,
            summary = if (verified) {
                "Executed ${stepAction.label} via ${driver.driverLabel}${if (report.usedCoordinateFallback) " (bounds-tap fallback)" else ""}."
            } else {
                report.failureReason ?: "UI action ${stepAction.label} failed (${report.finalState.label})."
            },
            data = data,
            errorType = mappedErrorType,
            errorMessage = if (verified) null else report.failureReason,
            requiresUserAction = !verified && report.manualInterventionRequired
        )
    }

    private fun buildSelector(parameters: Map<String, String>): UiNodeSelector? {
        val exact = parameters["exact_text"]?.trim()?.takeIf { it.isNotEmpty() }
        val contains = parameters["contains_text"]?.trim()?.takeIf { it.isNotEmpty() }
        val desc = parameters["content_description"]?.trim()?.takeIf { it.isNotEmpty() }
        val hint = parameters["hint_text"]?.trim()?.takeIf { it.isNotEmpty() }
        val resId = parameters["resource_id"]?.trim()?.takeIf { it.isNotEmpty() }
        if (exact == null && contains == null && desc == null && hint == null && resId == null) {
            return null
        }
        return UiNodeSelector(
            exactText = exact,
            containsText = contains,
            contentDescription = desc,
            hintText = hint,
            resourceIdSuffix = resId
        )
    }

    private fun unavailableResult(status: AccessibilityServiceStatus): ToolResult = ToolResult(
        toolId = UiAutomationTool.TOOL_ID,
        success = false,
        summary = status.detailMessage,
        data = linkedMapOf(
            "service_declared" to status.isServiceRegistered.toString(),
            "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
            "service_connected" to status.isServiceConnected.toString(),
            "ui_automation_available" to "false",
            "engine_implemented" to "true",
            "config_xml" to "res/xml/nova_accessibility_service.xml",
            ExecutionMethod.EVIDENCE_KEY to "Capability Check (AccessibilityService Not Active)",
            ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true",
            ExecutionMethod.VERIFIED_KEY to "false"
        ),
        errorType = errorTypeForUnavailable(status),
        errorMessage = status.detailMessage,
        requiresUserAction = true
    )

    private fun errorTypeForUnavailable(status: AccessibilityServiceStatus): ToolErrorType = when {
        !status.isServiceRegistered -> ToolErrorType.UNSUPPORTED_OPERATION
        status.isPermissionEnabled && !status.isServiceConnected -> ToolErrorType.EXECUTION_FAILED
        else -> ToolErrorType.PERMISSION_DENIED
    }

    private fun invalidArgs(msg: String): ToolResult = ToolResult(
        toolId = UiAutomationTool.TOOL_ID,
        success = false,
        summary = msg,
        errorType = ToolErrorType.INVALID_ARGUMENTS,
        errorMessage = msg
    )
}
