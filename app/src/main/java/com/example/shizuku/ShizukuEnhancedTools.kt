package com.example.shizuku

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
import com.example.tools.AppResolver

/**
 * Safe, allowlisted Shizuku Enhanced Mode environment & system settings diagnostics tool.
 * Always reports the actual execution source honestly and returns real per-key values and
 * unavailable statuses instead of generic summaries. Supports strictly allowlisted
 * Settings.System writes with read-back verification (no arbitrary shell execution).
 */
class ShizukuEnvironmentTool(
    private val manager: ShizukuManager,
    private val capabilityManager: DeviceCapabilityManager? = null
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Shizuku Environment",
        category = ToolCategory.SHIZUKU,
        description = "Inspects Shizuku Enhanced Mode health (ADB/Root UID, version, SELinux context), live capability counts, read-only system settings with exact values, and safe allowlisted Settings.System updates with read-back verification.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Operation: status, capabilities, diagnostics, or set_setting.",
                required = false,
                enumValues = listOf("status", "capabilities", "diagnostics", "set_setting"),
                defaultValue = "status"
            ),
            ToolParameter(
                name = "key",
                type = ToolParameterType.STRING,
                description = "Allowlisted Settings.System key for set_setting (screen_brightness, screen_brightness_mode, screen_off_timeout, accelerometer_rotation).",
                required = false
            ),
            ToolParameter(
                name = "value",
                type = ToolParameterType.STRING,
                description = "Integer value for set_setting.",
                required = false
            )
        ),
        limitationNote = "Reports the real execution source per call. Never claims Shizuku IPC ran a standard ContentResolver read. Arbitrary shell execution is permanently blocked."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase()?.ifEmpty { "status" } ?: "status"
        val snap = manager.refreshStatus()

        return when (action) {
            "status" -> {
                val execSource = if (snap.isBinderAlive) {
                    if (snap.isRootMode) ExecutionMethod.SHIZUKU_ROOT.label
                    else "Shizuku Binder IPC (UID ${snap.serverUid ?: "unknown"})"
                } else {
                    "Standard Android API (PackageManager / Binder Ping)"
                }
                val data = buildMap {
                    put("action", "status")
                    put("connection_state", snap.connectionState.label)
                    put("access_mode", snap.accessMode.label)
                    put("installed", snap.isInstalled.toString())
                    put("binder_alive", snap.isBinderAlive.toString())
                    put("authorized", snap.isAuthorized.toString())
                    put("shizuku_active", snap.isAuthorized.toString())
                    snap.shizukuVersion?.let { put("shizuku_version", it.toString()) }
                    snap.serverUid?.let { put("server_uid", it.toString()) }
                    snap.seLinuxContext?.let { put("selinux_context", it) }
                    put(ExecutionMethod.EVIDENCE_KEY, execSource)
                    put(ExecutionMethod.TARGET_KEY, "moe.shizuku.privileged.api")
                    put(ExecutionMethod.VERIFIED_KEY, "true")
                }
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = "${snap.privilegeLabel}. ${snap.statusDetail}",
                    data = data
                )
            }

            "capabilities" -> {
                val specs = capabilityManager?.evaluateAll().orEmpty()
                val counts = capabilityManager?.summaryCounts(specs)
                val availNames = specs.filter { it.availability.isUsableNow }.joinToString(", ") { it.title }
                val shizukuNames = specs.filter {
                    it.availability in setOf(
                        CapabilityAvailability.REQUIRES_SHIZUKU_INSTALL,
                        CapabilityAvailability.REQUIRES_SHIZUKU_START,
                        CapabilityAvailability.REQUIRES_SHIZUKU_AUTH
                    )
                }.joinToString(", ") { it.title }
                val permNames = specs.filter {
                    it.availability == CapabilityAvailability.REQUIRES_PERMISSION
                }.joinToString(", ") { it.title }
                val awaitingConnNames = specs.filter {
                    it.availability == CapabilityAvailability.AWAITING_CONNECTION
                }.joinToString(", ") { it.title }
                val execSource = if (snap.isAuthorized) {
                    "Capability Registry (${snap.accessMode.label} active)"
                } else {
                    "Capability Registry (Standard Mode)"
                }
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = if (counts != null) {
                        "Access mode: ${snap.accessMode.label}. ${counts.availableNow} available, ${counts.needsShizukuSetup} awaiting Shizuku, ${counts.needsPermission} awaiting permission, ${counts.restrictedOrUnsupported} restricted/unsupported."
                    } else {
                        "Access mode: ${snap.accessMode.label}."
                    },
                    data = buildMap {
                        put("action", "capabilities")
                        put("access_mode", snap.accessMode.label)
                        put("shizuku_active", snap.isAuthorized.toString())
                        counts?.let {
                            put("available_count", it.availableNow.toString())
                            put("needs_shizuku_count", it.needsShizukuSetup.toString())
                            put("needs_permission_count", it.needsPermission.toString())
                            put("restricted_count", it.restrictedOrUnsupported.toString())
                        }
                        put("available_now", availNames.ifBlank { "none" })
                        put("needs_shizuku", shizukuNames.ifBlank { "none" })
                        put("needs_permission", permNames.ifBlank { "none" })
                        if (awaitingConnNames.isNotBlank()) {
                            put("awaiting_connection", awaitingConnNames)
                        }
                        put(ExecutionMethod.EVIDENCE_KEY, execSource)
                        put(ExecutionMethod.VERIFIED_KEY, "true")
                    }
                )
            }

            "diagnostics" -> {
                val records = manager.readDiagnosticSettingRecords()
                val readable = records.filter { it.readStatus == SettingReadStatus.READ_OK }
                val unavailable = records.filter { it.readStatus == SettingReadStatus.UNAVAILABLE }
                val settingSource = if (snap.isAuthorized) {
                    "Standard Android API (ContentResolver); Shizuku ${snap.accessMode.label} binder metadata verified separately"
                } else {
                    "Standard Android API (ContentResolver)"
                }

                val data = linkedMapOf(
                    "action" to "diagnostics",
                    "access_mode" to snap.accessMode.label,
                    "connection_state" to snap.connectionState.label,
                    "binder_alive" to snap.isBinderAlive.toString(),
                    "authorized" to snap.isAuthorized.toString(),
                    "shizuku_active" to snap.isAuthorized.toString(),
                    "settings_read_ok" to readable.size.toString(),
                    "settings_unavailable" to unavailable.size.toString(),
                    "unavailable_keys" to unavailable.joinToString(", ") { it.qualifiedKey }.ifBlank { "none" },
                    ExecutionMethod.EVIDENCE_KEY to settingSource,
                    ExecutionMethod.TARGET_KEY to "Android system/secure/global diagnostic settings",
                    ExecutionMethod.VERIFIED_KEY to "true"
                )
                snap.shizukuVersion?.let { data["shizuku_version"] = it.toString() }
                snap.serverUid?.let { data["server_uid"] = it.toString() }
                snap.seLinuxContext?.let { data["selinux_context"] = it }
                readable.forEach { rec ->
                    data[rec.qualifiedKey] = rec.value.orEmpty()
                }

                val valuePreview = readable.joinToString(", ") { "${it.qualifiedKey}=${it.value}" }
                val unavailableSuffix = if (unavailable.isNotEmpty()) {
                    " | Unavailable (${unavailable.size}): ${unavailable.joinToString(", ") { it.qualifiedKey }}"
                } else ""
                val summary = if (readable.isNotEmpty()) {
                    "System settings (${readable.size} read via ContentResolver): $valuePreview$unavailableSuffix"
                } else {
                    "No diagnostic settings were readable on this device (${unavailable.size} unavailable)."
                }
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = summary,
                    data = data
                )
            }

            "set_setting" -> {
                val key = parameters["key"]?.trim().orEmpty()
                val value = parameters["value"]?.trim().orEmpty()
                if (key.isEmpty() || value.isEmpty()) {
                    return ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = "Provide both \"key\" and \"value\" to update a safe system setting.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Allowlisted keys: ${ShizukuManager.SAFE_WRITABLE_SYSTEM_KEYS.joinToString(", ")}"
                    )
                }
                val writeResult = manager.writeSafeSetting(key, value)
                val data = linkedMapOf(
                    "action" to "set_setting",
                    "key" to writeResult.qualifiedKey,
                    "requested_value" to writeResult.requestedValue,
                    "previous_value" to (writeResult.previousValue ?: "unavailable"),
                    "verified_value" to (writeResult.verifiedValue ?: "unavailable"),
                    "write_status" to writeResult.status.label,
                    ExecutionMethod.EVIDENCE_KEY to writeResult.executionSource,
                    ExecutionMethod.TARGET_KEY to writeResult.qualifiedKey,
                    ExecutionMethod.VERIFIED_KEY to writeResult.verified.toString()
                )
                when (writeResult.status) {
                    SafeSettingWriteStatus.VERIFIED,
                    SafeSettingWriteStatus.WRITTEN_UNVERIFIED -> ToolResult(
                        toolId = TOOL_ID,
                        success = true,
                        summary = writeResult.message,
                        data = data
                    )
                    SafeSettingWriteStatus.WRITE_DENIED -> ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = writeResult.message,
                        data = data + (ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true"),
                        errorType = ToolErrorType.PERMISSION_DENIED,
                        errorMessage = writeResult.message,
                        requiresUserAction = true
                    )
                    SafeSettingWriteStatus.UNSUPPORTED_KEY -> ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = writeResult.message,
                        data = data,
                        errorType = ToolErrorType.UNSUPPORTED_OPERATION,
                        errorMessage = writeResult.message
                    )
                    SafeSettingWriteStatus.INVALID_VALUE -> ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = writeResult.message,
                        data = data,
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = writeResult.message
                    )
                    SafeSettingWriteStatus.WRITE_FAILED -> ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = writeResult.message,
                        data = data,
                        errorType = ToolErrorType.EXECUTION_FAILED,
                        errorMessage = writeResult.message
                    )
                }
            }

            else -> ToolResult(
                toolId = TOOL_ID,
                success = false,
                summary = "Unknown action \"$action\".",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Use status, capabilities, diagnostics, or set_setting."
            )
        }
    }

    companion object {
        const val TOOL_ID = "shizuku_environment"
    }
}

/**
 * Safe package metadata inspection tool using Standard PackageManager.
 * Always states honestly that PackageManager ran the query and reports Shizuku status separately.
 */
class ShizukuPackageInspectTool(
    private val bridge: ShizukuEnhancedBridge,
    private val appResolver: AppResolver
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Package Inspector",
        category = ToolCategory.SHIZUKU,
        description = "Inspects detailed Android package metadata (app name, package ID, version, target SDK, UID, installer, enabled/launcher status) for visible apps, honestly reporting the execution source.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Inspection action: inspect or list_packages.",
                required = false,
                enumValues = listOf("inspect", "list_packages"),
                defaultValue = "inspect"
            ),
            ToolParameter(
                name = "package_name",
                type = ToolParameterType.STRING,
                description = "Target package ID or app name for inspect.",
                required = false
            )
        ),
        limitationNote = "Uses targeted <queries> visibility via Standard PackageManager. Does not claim Shizuku IPC executed package queries and does not modify other apps."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase()?.ifEmpty { "inspect" } ?: "inspect"
        val snap = bridge.snapshot()
        return when (action) {
            "inspect" -> {
                val query = parameters["package_name"]?.trim().orEmpty()
                if (query.isEmpty()) {
                    return ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = "Provide a package name or app label to inspect.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Parameter \"package_name\" is required."
                    )
                }
                val resolvedPkg = if (query.contains('.')) {
                    query
                } else {
                    appResolver.findByNameOrPackage(query)?.packageName ?: query
                }
                val meta = bridge.inspectPackage(resolvedPkg)
                    ?: return ToolResult(
                        toolId = TOOL_ID,
                        success = false,
                        summary = "Package \"$resolvedPkg\" is not visible or not installed.",
                        data = mapOf(
                            ExecutionMethod.EVIDENCE_KEY to "Standard Android API (PackageManager)",
                            ExecutionMethod.TARGET_KEY to resolvedPkg,
                            "shizuku_active" to snap.isAuthorized.toString()
                        ),
                        errorType = ToolErrorType.TARGET_NOT_FOUND,
                        errorMessage = "In Standard Mode, only apps declared via <queries> or launcher intents are visible."
                    )
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = "${meta.appLabel} (${meta.packageName}) v${meta.versionName ?: "unknown"} (code ${meta.versionCode}) • targetSdk ${meta.targetSdk} • UID ${meta.uid} • enabled=${meta.enabled} • launcher=${meta.hasLauncherIntent} • installer=${meta.installerPackage ?: "unknown"} [via ${meta.executionSource}]",
                    data = mapOf(
                        "action" to "inspect",
                        "package_name" to meta.packageName,
                        "app_label" to meta.appLabel,
                        "version_name" to (meta.versionName ?: "unknown"),
                        "version_code" to meta.versionCode.toString(),
                        "target_sdk" to meta.targetSdk.toString(),
                        "uid" to meta.uid.toString(),
                        "enabled" to meta.enabled.toString(),
                        "system_app" to meta.isSystemApp.toString(),
                        "has_launcher" to meta.hasLauncherIntent.toString(),
                        "installer" to (meta.installerPackage ?: "unknown"),
                        "access_mode" to meta.accessModeUsed.label,
                        "shizuku_active" to meta.shizukuActive.toString(),
                        ExecutionMethod.EVIDENCE_KEY to meta.executionSource,
                        ExecutionMethod.TARGET_KEY to meta.packageName,
                        ExecutionMethod.VERIFIED_KEY to "true"
                    )
                )
            }

            "list_packages" -> {
                val apps = appResolver.discoverApps()
                ToolResult(
                    toolId = TOOL_ID,
                    success = true,
                    summary = "Found ${apps.size} visible launchable app(s) via Standard PackageManager.",
                    data = buildMap {
                        put("action", "list_packages")
                        put("count", apps.size.toString())
                        put("access_mode", snap.accessMode.label)
                        put("shizuku_active", snap.isAuthorized.toString())
                        put("sample_packages", apps.take(25).joinToString(", ") { "${it.appName} (${it.packageName})" })
                        put(ExecutionMethod.EVIDENCE_KEY, "Standard Android API (PackageManager)")
                        put(ExecutionMethod.VERIFIED_KEY, "true")
                    }
                )
            }

            else -> ToolResult(
                toolId = TOOL_ID,
                success = false,
                summary = "Unknown action \"$action\".",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Use inspect or list_packages."
            )
        }
    }

    companion object {
        const val TOOL_ID = "shizuku_package_inspect"
    }
}
