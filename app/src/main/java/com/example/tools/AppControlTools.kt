package com.example.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import com.example.domain.model.InstalledAppInfo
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
 * Resolves visible/launchable apps via AppDiscoveryEngine using flags = 0
 * (fixes Samsung Notes / OEM launcher apps omitted by MATCH_DEFAULT_ONLY) and targeted `<queries>`.
 */
class AppResolver(
    private val context: Context,
    private val discoveryEngine: AppDiscoveryEngine = AppDiscoveryEngine(context)
) {
    fun listLaunchableApps(): List<InstalledAppInfo> =
        discoveryEngine.discoverLaunchableApps().map { it.toInstalledAppInfo() }

    fun discoverApps(): List<DiscoveredApp> = discoveryEngine.discoverLaunchableApps()

    fun resolveMatch(query: String): AppMatchResult = discoveryEngine.resolve(query)

    fun findByNameOrPackage(query: String): InstalledAppInfo? = when (val result = discoveryEngine.resolve(query)) {
        is AppMatchResult.Exact -> result.app.toInstalledAppInfo()
        is AppMatchResult.Ambiguous -> result.candidates.firstOrNull()?.app?.toInstalledAppInfo()
        is AppMatchResult.NotFound -> null
    }
}

class ListInstalledAppsTool(
    private val resolver: AppResolver
) : ToolHandler {
    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "List Installed Apps",
        category = ToolCategory.APPLICATION_CONTROL,
        description = "Lists launchable Android applications visible through targeted package visibility rules (without MATCH_DEFAULT_ONLY filtering).",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = listOf("package_visibility"),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "filter",
                type = ToolParameterType.STRING,
                description = "Optional substring or category (e.g. notes, browser, gallery)",
                required = false
            )
        ),
        limitationNote = "Uses targeted <queries> intents rather than QUERY_ALL_PACKAGES."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val filter = parameters["filter"]?.trim().orEmpty()
        val allDiscovered = resolver.discoverApps()
        val apps = if (filter.isEmpty()) {
            allDiscovered
        } else {
            val lower = filter.lowercase()
            allDiscovered.filter {
                it.appName.contains(filter, ignoreCase = true) ||
                    it.packageName.contains(filter, ignoreCase = true) ||
                    it.semanticTags.any { tag -> tag.contains(lower) }
            }
        }
        val preview = apps.take(25).associate { it.packageName to it.appName }
        return ToolResult(
            toolId = definition.id,
            success = true,
            summary = if (apps.isEmpty()) {
                if (filter.isEmpty()) "No launchable applications visible."
                else "No visible launchable apps matched \"$filter\" (scanned ${allDiscovered.size} visible apps)."
            } else {
                "Found ${apps.size} launchable app(s): ${apps.take(5).joinToString(", ") { it.appName }}${if (apps.size > 5) "…" else ""}"
            },
            data = preview + mapOf(
                "total_count" to apps.size.toString(),
                "visible_app_count" to allDiscovered.size.toString(),
                com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Standard Android API (PackageManager)",
                com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "true"
            )
        )
    }

    companion object {
        const val TOOL_ID = "list_installed_apps"
    }
}

class AppControlTool(
    private val context: Context,
    private val resolver: AppResolver
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Application Control",
        category = ToolCategory.APPLICATION_CONTROL,
        description = "Checks availability (with fuzzy/semantic matching), launches installed applications, opens app details in Android Settings, or resolves permitted deep links.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = listOf("package_visibility"),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.MODERATE,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Action to perform",
                required = true,
                enumValues = listOf("launch", "check", "open_settings", "deep_link"),
                defaultValue = "launch"
            ),
            ToolParameter(
                name = "target",
                type = ToolParameterType.STRING,
                description = "App name, category (e.g. notes, gallery), package identifier, or deep link URI",
                required = true
            )
        ),
        limitationNote = "Never silently uninstalls or disables apps. Destructive changes require Android system dialogs."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim().orEmpty()
        val target = parameters["target"]?.trim().orEmpty()
        if (target.isEmpty()) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Missing target app or URI.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Provide an app name, package ID, or deep link."
            )
        }

        return when (action) {
            "check" -> when (val match = resolver.resolveMatch(target)) {
                is AppMatchResult.Exact -> ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = "${match.app.appName} (${match.app.packageName}) is ${if (match.app.canLaunch) "launchable" else "installed (no launcher activity)"}.",
                    data = mapOf(
                        "app_name" to match.app.appName,
                        "package" to match.app.packageName,
                        "can_launch" to match.app.canLaunch.toString(),
                        "match_reason" to match.matchReason,
                        "confidence" to "%.2f".format(match.confidence),
                        com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Standard Android API (PackageManager)",
                        com.example.domain.model.ExecutionMethod.TARGET_KEY to match.app.packageName,
                        com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "true"
                    )
                )

                is AppMatchResult.Ambiguous -> {
                    val names = match.candidates.joinToString(", ") { "${it.app.appName} (${it.app.packageName})" }
                    ToolResult(
                        toolId = definition.id,
                        success = true,
                        summary = "Multiple installed apps matched \"$target\": $names.",
                        data = mapOf("ambiguous" to "true", "candidates" to names)
                    )
                }

                is AppMatchResult.NotFound -> {
                    val hint = if (match.closestSuggestions.isNotEmpty()) {
                        " Closest visible apps: ${match.closestSuggestions.joinToString(", ") { it.appName }}."
                    } else ""
                    ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Application \"$target\" was not visible to NOVA.$hint",
                        errorType = ToolErrorType.TARGET_NOT_FOUND,
                        errorMessage = "${match.reason}$hint"
                    )
                }
            }

            "launch" -> when (val match = resolver.resolveMatch(target)) {
                is AppMatchResult.Ambiguous -> {
                    val names = match.candidates.joinToString(", ") { "${it.app.appName} (${it.app.packageName})" }
                    ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Multiple apps match \"$target\". Please specify which one: $names.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Ambiguous app target: $names",
                        data = mapOf("ambiguous" to "true", "candidates" to names),
                        requiresUserAction = true
                    )
                }

                is AppMatchResult.NotFound -> {
                    val hint = if (match.closestSuggestions.isNotEmpty()) {
                        " Did you mean: ${match.closestSuggestions.joinToString(", ") { it.appName }}?"
                    } else ""
                    ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Cannot launch \"$target\" — not found among visible installed apps.$hint",
                        errorType = ToolErrorType.TARGET_NOT_FOUND,
                        errorMessage = "${match.reason}$hint"
                    )
                }

                is AppMatchResult.Exact -> {
                    val app = match.app
                    val launchIntent = this.context.packageManager.getLaunchIntentForPackage(app.packageName)
                        ?: if (!app.activityName.isNullOrBlank()) {
                            Intent(Intent.ACTION_MAIN).apply {
                                addCategory(Intent.CATEGORY_LAUNCHER)
                                setClassName(app.packageName, app.activityName)
                            }
                        } else null
                    if (launchIntent == null) {
                        return ToolResult(
                            toolId = definition.id,
                            success = false,
                            summary = "${app.appName} (${app.packageName}) is installed, but has no launchable activity.",
                            errorType = ToolErrorType.TARGET_NOT_FOUND,
                            errorMessage = "getLaunchIntentForPackage returned null."
                        )
                    }
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching {
                        this.context.startActivity(launchIntent)
                    }.fold(
                        onSuccess = {
                            ToolResult(
                                toolId = definition.id,
                                success = true,
                                summary = "Launched ${app.appName} (${app.packageName}).",
                                data = mapOf(
                                    "package" to app.packageName,
                                    "app_name" to app.appName,
                                    "match_reason" to match.matchReason,
                                    "confidence" to "%.2f".format(match.confidence),
                                    com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                                    com.example.domain.model.ExecutionMethod.TARGET_KEY to app.packageName,
                                    com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                                )
                            )
                        },
                        onFailure = { err ->
                            ToolResult(
                                toolId = definition.id,
                                success = false,
                                summary = "Failed to launch ${app.appName}.",
                                errorType = ToolErrorType.EXECUTION_FAILED,
                                errorMessage = err.message ?: "Activity launch failed."
                            )
                        }
                    )
                }
            }

            "open_settings" -> {
                val pkg = resolver.findByNameOrPackage(target)?.packageName ?: target
                val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", pkg, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (settingsIntent.resolveActivity(this.context.packageManager) == null) {
                    return ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Android Settings activity unavailable for $pkg.",
                        errorType = ToolErrorType.TARGET_NOT_FOUND,
                        errorMessage = "No activity resolved ACTION_APPLICATION_DETAILS_SETTINGS."
                    )
                }
                runCatching {
                    this.context.startActivity(settingsIntent)
                }.fold(
                    onSuccess = {
                        ToolResult(
                            toolId = definition.id,
                            success = true,
                            summary = "Opened app details in Android Settings for $pkg.",
                            data = mapOf(
                                "package" to pkg,
                                com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                                com.example.domain.model.ExecutionMethod.TARGET_KEY to pkg,
                                com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true",
                                com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                            ),
                            requiresUserAction = true
                        )
                    },
                    onFailure = { err ->
                        ToolResult(
                            toolId = definition.id,
                            success = false,
                            summary = "Could not open app settings for $pkg.",
                            errorType = ToolErrorType.EXECUTION_FAILED,
                            errorMessage = err.message ?: "Intent launch error."
                        )
                    }
                )
            }

            "deep_link" -> openSafeDeepLink(target)

            else -> ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported app_control action: $action",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Use one of: launch, check, open_settings, deep_link."
            )
        }
    }

    private fun openSafeDeepLink(rawUri: String): ToolResult {
        val parsed = runCatching { Uri.parse(rawUri) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase().orEmpty()
        if (parsed == null || scheme.isEmpty() || scheme in BLOCKED_SCHEMES) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Blocked unsafe or invalid deep link URI.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Scheme \"$scheme\" is not allowed."
            )
        }
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intent.resolveActivity(context.packageManager) == null) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "No app found to handle deep link.",
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "No activity resolved $scheme URI."
            )
        }
        return runCatching {
            context.startActivity(intent)
        }.fold(
            onSuccess = {
                ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = "Opened deep link: $rawUri",
                    data = mapOf(
                        "uri" to rawUri,
                        com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                        com.example.domain.model.ExecutionMethod.TARGET_KEY to rawUri,
                        com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                    )
                )
            },
            onFailure = { err ->
                ToolResult(
                    toolId = definition.id,
                    success = false,
                    summary = "Failed to open deep link.",
                    errorType = ToolErrorType.EXECUTION_FAILED,
                    errorMessage = err.message ?: "Deep link launch failed."
                )
            }
        )
    }

    companion object {
        const val TOOL_ID = "app_control"
        private val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "intent")
    }
}
