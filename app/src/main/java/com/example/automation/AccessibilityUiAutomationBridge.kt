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
 * and live service binder connection state.
 * Never claims Accessibility UI automation is active when unregistered, disabled, or disconnected.
 */
class AccessibilityUiAutomationBridge(
    private val context: Context,
    private val driverProvider: () -> UiAutomationDriver? = { NovaAccessibilityService.activeInstance() },
    private val declaredChecker: () -> Boolean = { NovaAccessibilityService.isServiceDeclared(context) },
    private val enabledChecker: () -> Boolean = { NovaAccessibilityService.isServiceEnabledInSettings(context) }
) : UiAutomationBridge {

    override val isServiceDeclared: Boolean
        get() = declaredChecker()

    override val isServiceConnected: Boolean
        get() = driverProvider()?.isConnected == true

    val isEnabledInSettings: Boolean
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
                val preview = nodes.take(20).mapNotNull { n ->
                    val label = n.text?.takeIf { it.isNotBlank() } ?: n.contentDescription?.takeIf { it.isNotBlank() }
                    val id = n.viewIdResourceName?.substringAfterLast('/')
                    if (label == null && id == null) null
                    else "${label ?: id}${if (n.isClickable) " [clickable]" else ""}${if (n.isEditable) " [editable]" else ""}"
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
                        ExecutionMethod.VERIFIED_KEY to "true"
                    )
                )
            }
            return ToolResult(
                toolId = UiAutomationTool.TOOL_ID,
                success = false,
                summary = "AccessibilityService is connected, but no active window node tree is available (screen may be locked, protected by FLAG_SECURE, or transitioning).",
                data = linkedMapOf(
                    "service_declared" to "true",
                    "service_enabled_in_settings" to status.isPermissionEnabled.toString(),
                    "service_connected" to "true",
                    "ui_automation_available" to "true",
                    ExecutionMethod.EVIDENCE_KEY to "Android AccessibilityService (Window Root Unavailable)",
                    ExecutionMethod.VERIFIED_KEY to "false"
                ),
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = "rootInActiveWindow returned null."
            )
        }
        return ToolResult(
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
            errorType = if (status.isServiceRegistered) ToolErrorType.PERMISSION_DENIED else ToolErrorType.UNSUPPORTED_OPERATION,
            errorMessage = status.detailMessage,
            requiresUserAction = true
        )
    }
}
