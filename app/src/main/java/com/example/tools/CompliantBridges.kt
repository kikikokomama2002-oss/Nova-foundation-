package com.example.tools

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.domain.model.NotificationRecord
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.NotificationHistoryRepository
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.UiAutomationBridge
import kotlinx.coroutines.flow.first
import java.util.UUID

/**
 * Creator Program-compliant UI automation bridge.
 * Does NOT declare BIND_ACCESSIBILITY_SERVICE or silently inspect other apps.
 */
class CompliantUiAutomationBridge(
    private val context: Context
) : UiAutomationBridge {
    override val isServiceDeclared: Boolean = false
    override val isServiceConnected: Boolean
        get() = runCatching {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true)
        }.getOrDefault(false)

    override val statusSummary: String
        get() = if (isServiceConnected) "Connected" else "Compliant mode (system AccessibilityService omitted)"

    override fun listLimitations(): List<String> = listOf(
        "Google Play Creator Program prohibits BIND_ACCESSIBILITY_SERVICE.",
        "This build uses zero-permission Android intents, SAF, and Settings panels instead of screen-reading automation.",
        "System-wide UI clicking/scrolling requires an explicit sideloaded build opt-in."
    )

    override suspend fun inspectActiveUi(contextDescription: String?): ToolResult {
        return ToolResult(
            toolId = UiAutomationTool.TOOL_ID,
            success = false,
            summary = "System-wide AccessibilityService is omitted in this Creator Program-compliant build.",
            errorType = ToolErrorType.UNSUPPORTED_OPERATION,
            errorMessage = "Use App Control, Browser Control, SAF File Management, or System Settings intents instead.",
            requiresUserAction = true
        )
    }
}

/**
 * Creator Program-compliant notification bridge.
 * Posts NOVA's own contextual notifications via NotificationManager + POST_NOTIFICATIONS (API 33+)
 * without declaring NotificationListenerService / BIND_NOTIFICATION_LISTENER_SERVICE.
 */
class CompliantNotificationBridge(
    private val context: Context,
    private val historyRepository: NotificationHistoryRepository
) : NotificationBridge {

    override val isListenerDeclared: Boolean = false
    override val isListenerConnected: Boolean
        get() = runCatching {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            enabled.contains(context.packageName, ignoreCase = true)
        }.getOrDefault(false)

    override val canPostLocalNotifications: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    override val statusSummary: String
        get() = when {
            canPostLocalNotifications -> "Local NOVA alerts ready (listener omitted)"
            else -> "Local alerts need permission (listener omitted)"
        }

    override suspend fun postLocalNotification(
        title: String,
        body: String,
        channelId: String,
        tag: String?,
        notificationId: Int?
    ): ToolResult {
        if (!canPostLocalNotifications) {
            return ToolResult(
                toolId = NotificationsTool.TOOL_ID,
                success = false,
                summary = "POST_NOTIFICATIONS permission not granted.",
                errorType = ToolErrorType.PERMISSION_DENIED,
                errorMessage = "Grant notification permission in Permissions to post NOVA alerts.",
                requiresUserAction = true
            )
        }
        return runCatching {
            ensureChannel(channelId)
            val id = notificationId ?: (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title.take(80))
                .setContentText(body.take(240))
                .setAutoCancel(true)
                .build()
            val manager = NotificationManagerCompat.from(context)
            if (tag != null) {
                manager.notify(tag, id, notification)
            } else {
                manager.notify(id, notification)
            }
            historyRepository.recordNotification(
                NotificationRecord(
                    id = UUID.randomUUID().toString(),
                    sourcePackage = context.packageName,
                    title = title.take(80),
                    body = body.take(240),
                    timestamp = System.currentTimeMillis(),
                    isLocalNova = true
                )
            )
            ToolResult(
                toolId = NotificationsTool.TOOL_ID,
                success = true,
                summary = "Posted NOVA notification: \"${title.take(60)}\".",
                data = buildMap {
                    put("notification_id", id.toString())
                    put("title", title.take(80))
                    if (tag != null) put("tag", tag)
                }
            )
        }.getOrElse { err ->
            ToolResult(
                toolId = NotificationsTool.TOOL_ID,
                success = false,
                summary = "Failed to post notification.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "NotificationManager error."
            )
        }
    }

    override suspend fun cancelNotification(tag: String?, notificationId: Int): Boolean {
        return runCatching {
            val manager = NotificationManagerCompat.from(context)
            if (tag != null) {
                manager.cancel(tag, notificationId)
            } else {
                manager.cancel(notificationId)
            }
            true
        }.getOrDefault(false)
    }

    override suspend fun listAvailableNotifications(redactSensitive: Boolean): List<NotificationRecord> {
        return historyRepository.observeNotifications().first().map { rec ->
            if (redactSensitive) rec.copy(body = "[Redacted for privacy]") else rec
        }
    }

    private fun ensureChannel(channelId: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        "NOVA Assistant Alerts",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Task updates and user-requested reminders from NOVA."
                    }
                )
            }
        }
    }
}

/**
 * Optional Shizuku evaluation bridge. Works seamlessly when Shizuku is absent.
 */
class OptionalShizukuBridge(
    private val context: Context
) : ShizukuBridge {
    override val isInstalled: Boolean
        get() = runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)

    override val isBinderAvailable: Boolean = false
    override val isAuthorized: Boolean = false

    override val statusSummary: String
        get() = when {
            isInstalled -> "App detected (binder unauthorized)"
            else -> "Not installed (optional)"
        }

    override fun explainCapabilities(): String =
        "Shizuku is completely optional. Standard NOVA tools (App Control, Browser, SAF Files, Media, Diagnostics, and Settings panels) work without Shizuku. Installing and authorizing Shizuku enables future privileged diagnostics if explicitly enabled."
}

class UiAutomationTool(
    private val bridge: UiAutomationBridge
) : ToolHandler {
    override val definition: ToolDefinition
        get() {
            val declared = bridge.isServiceDeclared
            val connected = declared && bridge.isServiceConnected
            val status = when {
                connected -> ToolImplementationStatus.OPERATIONAL
                declared -> ToolImplementationStatus.REQUIRES_SETUP
                else -> ToolImplementationStatus.RESTRICTED_BY_POLICY
            }
            val desc = when {
                connected -> "Executes real Android UI automation via NovaAccessibilityService: inspect screen, click, set text, focus, IME enter, scroll, navigation, controlled bounds-tap, and Settings→Battery self-test."
                declared -> "NovaAccessibilityService is registered in this APK but not enabled/connected yet. Enable \"NOVA UI Automation\" in Android Settings → Accessibility to execute UI actions."
                else -> "Status & compliant boundary for UI automation. System AccessibilityService is omitted in this APK."
            }
            return ToolDefinition(
                id = TOOL_ID,
                name = "UI Automation (Accessibility)",
                category = ToolCategory.ACCESSIBILITY,
                description = desc,
                status = status,
                requiredPermissionIds = listOf("accessibility"),
                requiresUserConfirmation = false,
                riskLevel = if (declared) ToolRiskLevel.MODERATE else ToolRiskLevel.CRITICAL,
                timeoutMs = 35_000L,
                parameters = listOf(
                    ToolParameter(
                        name = "action",
                        type = ToolParameterType.STRING,
                        description = "Accessibility UI action to execute.",
                        required = false,
                        defaultValue = "inspect",
                        enumValues = listOf(
                            "status",
                            "inspect",
                            "click",
                            "set_text",
                            "focus",
                            "ime_enter",
                            "scroll_forward",
                            "scroll_backward",
                            "back",
                            "home",
                            "recents",
                            "tap_coordinates",
                            "test_settings_battery"
                        )
                    ),
                    ToolParameter(
                        name = "exact_text",
                        type = ToolParameterType.STRING,
                        description = "Exact visible text or content description to match.",
                        required = false
                    ),
                    ToolParameter(
                        name = "contains_text",
                        type = ToolParameterType.STRING,
                        description = "Substring of visible text, content description, or hint to match.",
                        required = false
                    ),
                    ToolParameter(
                        name = "content_description",
                        type = ToolParameterType.STRING,
                        description = "Content description to match.",
                        required = false
                    ),
                    ToolParameter(
                        name = "hint_text",
                        type = ToolParameterType.STRING,
                        description = "Input hint text (e.g. \"Search settings\") to match.",
                        required = false
                    ),
                    ToolParameter(
                        name = "resource_id",
                        type = ToolParameterType.STRING,
                        description = "View resource ID suffix (e.g. search_src_text).",
                        required = false
                    ),
                    ToolParameter(
                        name = "text",
                        type = ToolParameterType.STRING,
                        description = "Text to type for set_text.",
                        required = false
                    ),
                    ToolParameter(
                        name = "x",
                        type = ToolParameterType.INTEGER,
                        description = "X coordinate for explicit tap_coordinates.",
                        required = false
                    ),
                    ToolParameter(
                        name = "y",
                        type = ToolParameterType.INTEGER,
                        description = "Y coordinate for explicit tap_coordinates.",
                        required = false
                    ),
                    ToolParameter(
                        name = "allow_coordinate_fallback",
                        type = ToolParameterType.BOOLEAN,
                        description = "Allow controlled node-bounds gesture tap fallback if ACTION_CLICK/focus fails.",
                        required = false,
                        defaultValue = "false"
                    ),
                    ToolParameter(
                        name = "context",
                        type = ToolParameterType.STRING,
                        description = "Optional reason or screen context.",
                        required = false
                    )
                ),
                limitationNote = if (declared) {
                    "Requires user-enabled \"NOVA UI Automation\" in Android Settings → Accessibility. On Android 13+ sideloaded APKs, unlock via App Info → ⋮ → Allow restricted settings."
                } else {
                    "BIND_ACCESSIBILITY_SERVICE is not declared in this APK build."
                }
            )
        }

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult = bridge.executeUiAction(parameters)

    companion object {
        const val TOOL_ID = "ui_automation"
    }
}

class NotificationsTool(
    private val bridge: NotificationBridge
) : ToolHandler {
    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Notifications",
        category = ToolCategory.NOTIFICATIONS,
        description = "Posts NOVA's own local notifications and views local alert history. External notification reading requires a non-Creator-Program listener service.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = listOf("post_notifications"),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Notification action",
                required = true,
                enumValues = listOf("post_local", "list_local", "status"),
                defaultValue = "status"
            ),
            ToolParameter(
                name = "title",
                type = ToolParameterType.STRING,
                description = "Notification title for post_local",
                required = false
            ),
            ToolParameter(
                name = "body",
                type = ToolParameterType.STRING,
                description = "Notification body text for post_local",
                required = false
            )
        ),
        limitationNote = "Reading notifications from other apps requires BIND_NOTIFICATION_LISTENER_SERVICE, which is omitted in Creator Program builds."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        return when (parameters["action"]?.lowercase() ?: "status") {
            "status" -> ToolResult(
                toolId = definition.id,
                success = true,
                summary = bridge.statusSummary,
                data = mapOf(
                    "local_notifications_permitted" to bridge.canPostLocalNotifications.toString(),
                    "listener_declared" to bridge.isListenerDeclared.toString(),
                    "listener_connected" to bridge.isListenerConnected.toString()
                )
            )
            "post_local" -> {
                val title = parameters["title"]?.trim().orEmpty()
                val body = parameters["body"]?.trim().orEmpty()
                if (title.isEmpty() || body.isEmpty()) {
                    ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Title and body are required for post_local.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Provide both title and body."
                    )
                } else {
                    bridge.postLocalNotification(title, body)
                }
            }
            "list_local" -> {
                val list = bridge.listAvailableNotifications(redactSensitive = context.privacyRedactLogs)
                ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = "${list.size} local NOVA notification(s) recorded.",
                    data = list.take(15).associate { "${it.timestamp}" to "${it.title}: ${it.body}" }
                )
            }
            else -> ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unknown notification action.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Use status, post_local, or list_local."
            )
        }
    }

    companion object {
        const val TOOL_ID = "notifications"
    }
}

class ShizukuStatusTool(
    private val bridge: ShizukuBridge
) : ToolHandler {
    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Shizuku Bridge",
        category = ToolCategory.SHIZUKU,
        description = "Inspects optional Shizuku availability and explains supported boundaries. Never required for standard NOVA tools.",
        status = ToolImplementationStatus.ARCHITECTURE_READY,
        requiredPermissionIds = listOf("shizuku"),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        limitationNote = "Privileged binder calls require external Shizuku installation and explicit user authorization."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = "${bridge.statusSummary}. ${bridge.explainCapabilities()}",
            data = mapOf(
                "installed" to bridge.isInstalled.toString(),
                "binder_available" to bridge.isBinderAvailable.toString(),
                "authorized" to bridge.isAuthorized.toString()
            )
        )
    }

    companion object {
        const val TOOL_ID = "shizuku_status"
    }
}
