package com.example.tools

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import java.net.URLEncoder

class BrowserControlTool(
    private val context: Context
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Browser Control",
        category = ToolCategory.BROWSER_CONTROL,
        description = "Opens validated HTTP/HTTPS URLs or triggers a user-visible web search in the default browser.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Browser operation",
                required = true,
                enumValues = listOf("open_url", "search_web"),
                defaultValue = "open_url"
            ),
            ToolParameter(
                name = "value",
                type = ToolParameterType.STRING,
                description = "URL (https://...) or web search query",
                required = true
            )
        ),
        limitationNote = "Opens browser intents visibly; cannot read webpage contents or bypass authentication/CAPTCHAs."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim().orEmpty()
        val value = parameters["value"]?.trim().orEmpty()
        if (value.isEmpty()) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "URL or search query cannot be empty.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide a URL or query."
            )
        }

        return when (action) {
            "open_url" -> {
                val normalized = validateHttpUrl(value)
                    ?: return ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Invalid or unsupported URL.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Only http:// and https:// URLs with a host are allowed."
                    )
                launchBrowserIntent(
                    Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    successSummary = "Opened $normalized in browser.",
                    destination = normalized
                )
            }

            "search_web" -> {
                val webSearchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra(SearchManager.QUERY, value)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (webSearchIntent.resolveActivity(this.context.packageManager) != null) {
                    launchBrowserIntent(
                        webSearchIntent,
                        successSummary = "Launched web search for \"$value\".",
                        destination = "search:$value"
                    )
                } else {
                    val encoded = runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)
                    val searchUrl = "https://www.google.com/search?q=$encoded"
                    launchBrowserIntent(
                        Intent(Intent.ACTION_VIEW, Uri.parse(searchUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        successSummary = "Opened web search for \"$value\" in browser.",
                        destination = searchUrl
                    )
                }
            }

            else -> ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported browser action: $action",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Use open_url or search_web."
            )
        }
    }

    private fun launchBrowserIntent(intent: Intent, successSummary: String, destination: String): ToolResult {
        if (intent.resolveActivity(context.packageManager) == null) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "No browser app found to handle this link.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Install or enable a web browser app."
            )
        }
        return runCatching {
            context.startActivity(intent)
        }.fold(
            onSuccess = {
                ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = successSummary,
                    data = mapOf(
                        "destination" to destination,
                        com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                        com.example.domain.model.ExecutionMethod.TARGET_KEY to destination,
                        com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                    )
                )
            },
            onFailure = { err ->
                ToolResult(
                    toolId = definition.id,
                    success = false,
                    summary = "Failed to launch browser.",
                    errorType = ToolErrorType.EXECUTION_FAILED,
                    errorMessage = err.message ?: "Browser intent error."
                )
            }
        )
    }

    companion object {
        const val TOOL_ID = "browser_control"

        fun validateHttpUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val candidate = if (!trimmed.contains("://")) "https://$trimmed" else trimmed
            val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase()
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host?.trim()
            if (host.isNullOrEmpty() || !host.contains(".")) return null
            return candidate
        }
    }
}

class SystemSettingsTool(
    private val context: Context
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "System Settings",
        category = ToolCategory.SYSTEM_SETTINGS,
        description = "Opens permitted Android Settings screens and quick system panels (Wi-Fi, Bluetooth, Display, Sound, Battery, Notifications, Accessibility, Apps).",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "page",
                type = ToolParameterType.STRING,
                description = "Settings page or system panel to open",
                required = true,
                enumValues = SUPPORTED_PAGES,
                defaultValue = "wifi"
            )
        ),
        limitationNote = "Android restricts direct toggling of Wi-Fi, Bluetooth, and Location; NOVA opens the official Settings screen or panel instead."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val page = parameters["page"]?.trim()?.lowercase().orEmpty()
        val intent = resolveSettingsIntent(page)
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported settings page: \"$page\".",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Supported pages: ${SUPPORTED_PAGES.joinToString(", ")}"
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        val resolved = intent.resolveActivity(this.context.packageManager)
        val fallbackIntent = if (resolved == null) {
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else intent

        return runCatching {
            this.context.startActivity(fallbackIntent)
        }.fold(
            onSuccess = {
                val note = if (resolved == null) {
                    "Requested panel unavailable; opened main Android Settings."
                } else {
                    "Opened Android $page settings panel. Direct toggle requires your interaction."
                }
                ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = note,
                    data = mapOf(
                        "page" to page,
                        "panel_opened" to (resolved != null).toString(),
                        com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                        com.example.domain.model.ExecutionMethod.TARGET_KEY to page,
                        com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true",
                        com.example.domain.model.ExecutionMethod.REMAINING_ACTION_KEY to "Adjust the setting directly inside the opened Android Settings screen.",
                        com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                    ),
                    requiresUserAction = true
                )
            },
            onFailure = { err ->
                ToolResult(
                    toolId = definition.id,
                    success = false,
                    summary = "Failed to open Android Settings.",
                    errorType = ToolErrorType.EXECUTION_FAILED,
                    errorMessage = err.message ?: "Settings launch error."
                )
            }
        )
    }

    internal fun resolveSettingsIntent(page: String): Intent? {
        return when (page) {
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "battery" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "app_details" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
            "notifications" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
            }
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "permissions" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            "security" -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            "date_time" -> Intent(Settings.ACTION_DATE_SETTINGS)
            "internet_panel" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            "volume_panel" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_VOLUME)
            } else {
                Intent(Settings.ACTION_SOUND_SETTINGS)
            }
            else -> null
        }
    }

    companion object {
        const val TOOL_ID = "system_settings"
        val SUPPORTED_PAGES = listOf(
            "wifi", "bluetooth", "location", "display", "sound",
            "battery", "apps", "app_details", "notifications",
            "accessibility", "permissions", "storage", "security", "date_time",
            "internet_panel", "volume_panel"
        )
    }
}
