package com.example.agent

import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ExecutionMethod
import com.example.shizuku.ShizukuEnvironmentTool
import com.example.shizuku.ShizukuPackageInspectTool
import com.example.tools.AppControlTool
import com.example.tools.BrowserControlTool
import com.example.tools.ClipboardTool
import com.example.tools.DeviceActionsTool
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.ListInstalledAppsTool
import com.example.tools.MediaControlTool
import com.example.tools.NotificationsTool
import com.example.tools.SafFileManagementTool
import com.example.tools.ShizukuStatusTool
import com.example.tools.SystemSettingsTool

/**
 * Produces grounded, value-rich, user-facing answers directly from structured tool outputs.
 * Never discards returned data behind generic summaries (e.g. "15 settings inspected"),
 * always separates verified results from unverified/handoff actions, states the real
 * execution method used, and reports failures/limitations honestly.
 */
object AgentResponseSynthesizer {

    private val INTERNAL_META_KEYS = setOf(
        "action",
        ExecutionMethod.EVIDENCE_KEY,
        ExecutionMethod.TARGET_KEY,
        ExecutionMethod.VERIFIED_KEY,
        ExecutionMethod.REQUIRES_USER_INTERACTION_KEY,
        ExecutionMethod.REMAINING_ACTION_KEY,
        ExecutionMethod.MESSAGE_SENT_KEY,
        ExecutionMethod.MESSAGE_COMPOSED_KEY,
        ExecutionMethod.TARGET_RESOLVED_KEY
    )

    fun synthesize(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        verification: AgentVerificationReport,
        terminalState: AgentTaskState,
        directResponse: String? = null
    ): String {
        if (!directResponse.isNullOrBlank()) {
            return directResponse.trim()
        }

        if (terminalState == AgentTaskState.CANCELLED) {
            val denied = steps.firstOrNull { it.errorDetail?.contains("Denied", ignoreCase = true) == true }
            return if (denied != null) {
                "Action cancelled — user denied \"${denied.description}\". No unapproved changes were made."
            } else {
                "Task cancelled by user."
            }
        }

        val completed = steps.filter { it.status == AgentStepStatus.COMPLETED }
        val failed = steps.filter { it.status == AgentStepStatus.FAILED }
        val remaining = steps.filter {
            it.status in setOf(
                AgentStepStatus.PENDING,
                AgentStepStatus.WAITING_FOR_APPROVAL,
                AgentStepStatus.RUNNING,
                AgentStepStatus.RETRYING,
                AgentStepStatus.UNCERTAIN_AFTER_RESTART
            )
        }
        val stopReason = run.stopReason?.takeIf { it.isNotBlank() }

        // Single-step clean direct result with all actual values preserved ONLY when truly completed
        if (terminalState == AgentTaskState.COMPLETED && completed.size == 1 && failed.isEmpty() && remaining.isEmpty()) {
            return formatSingleStepResult(completed.first())
        }

        // Multi-step / blocked grounded synthesis preserving confirmed vs unverified vs failed vs remaining steps
        return buildString {
            if (completed.isNotEmpty()) {
                val verified = completed.filter { it.verificationStatus == AgentVerificationStatus.VERIFIED_SUCCESS }
                val unverified = completed.filter { it.verificationStatus != AgentVerificationStatus.VERIFIED_SUCCESS }

                if (verified.isNotEmpty() && (unverified.isNotEmpty() || failed.isNotEmpty() || remaining.isNotEmpty())) {
                    appendLine("Confirmed results:")
                    verified.forEach { appendLine(formatSingleStepResult(it)) }
                } else if (verified.isNotEmpty()) {
                    verified.forEachIndexed { idx, step ->
                        if (idx > 0) appendLine()
                        appendLine(formatSingleStepResult(step))
                    }
                }

                if (unverified.isNotEmpty()) {
                    if (isNotEmpty()) appendLine()
                    if (verified.isNotEmpty() || failed.isNotEmpty() || remaining.isNotEmpty() || terminalState != AgentTaskState.COMPLETED) {
                        appendLine("Handoff / awaiting confirmation:")
                    }
                    unverified.forEach { appendLine(formatSingleStepResult(it)) }
                }
            }

            if (failed.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                appendLine("Failed / blocked:")
                failed.forEach { step ->
                    val blockerType = step.resultEvidence["cp_blocker_type"]
                    val statusLabel = when {
                        blockerType == "SERVICE_CONNECTION_DISCONNECTED" -> "Service disconnected"
                        blockerType == "REPEATED_PERMISSION_BLOCKER" -> "Blocked (not re-requested)"
                        step.verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION -> "Permission required"
                        step.verificationStatus == AgentVerificationStatus.UNSUPPORTED -> "Unsupported"
                        step.verificationStatus == AgentVerificationStatus.CANCELLED -> "Cancelled"
                        else -> "Failed"
                    }
                    val reason = step.errorDetail ?: step.errorCategory?.label ?: "Execution failed"
                    appendLine("• $statusLabel — \"${step.description}\": $reason")
                }
            }

            if (remaining.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                appendLine("Not completed yet:")
                remaining.forEach { step ->
                    appendLine("• \"${step.description}\" (${step.status.label})")
                }
            }

            if (terminalState != AgentTaskState.COMPLETED && terminalState != AgentTaskState.CANCELLED) {
                val alreadyIncludesReason = stopReason != null &&
                    failed.any { it.errorDetail?.contains(stopReason, ignoreCase = true) == true }
                if (stopReason != null && !alreadyIncludesReason) {
                    if (isNotEmpty()) appendLine()
                    appendLine("Reason stopped: $stopReason")
                } else if (failed.isEmpty() && completed.isEmpty() && isBlank()) {
                    appendLine(verification.summary)
                }

                val nextStep = buildNextStepGuidance(terminalState, failed, remaining, stopReason)
                if (!nextStep.isNullOrBlank()) {
                    if (isNotEmpty()) appendLine()
                    appendLine("What you need to do: $nextStep")
                }
            }
        }.trim().ifBlank { verification.summary }
    }

    private fun buildNextStepGuidance(
        terminalState: AgentTaskState,
        failed: List<AgentPlanStep>,
        remaining: List<AgentPlanStep>,
        stopReason: String?
    ): String? {
        val combined = buildString {
            stopReason?.let { append(it).append(' ') }
            failed.forEach { append(it.errorDetail.orEmpty()).append(' ') }
        }.lowercase()
        val hasPermissionBlocker = failed.any { it.verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION }
        val isBudget = combined.contains("budget") || combined.contains("token") ||
            combined.contains("maximum ai requests") || combined.contains("maximum execution iterations") ||
            combined.contains("maximum task duration") || combined.contains("estimated usage cost")
        val isA11yDisconnected = failed.any { it.resultEvidence["cp_blocker_type"] == "SERVICE_CONNECTION_DISCONNECTED" } ||
            combined.contains("binder") ||
            (combined.contains("accessibility") && (combined.contains("not connected") || combined.contains("disconnected")))
        val isRepeatedBlocker = failed.any { it.resultEvidence["cp_blocker_type"] == "REPEATED_PERMISSION_BLOCKER" } ||
            combined.contains("already requested once")
        val isShizuku = combined.contains("shizuku")

        return when {
            isA11yDisconnected ->
                "\"NOVA UI Automation\" is already enabled in Settings, but Android's service binder did not connect (this is not a missing permission). Open Android Settings → Accessibility, toggle it off and back on, and run a new check instead of repeating retries."
            isRepeatedBlocker ->
                "NOVA stopped instead of re-requesting the same unavailable permission. Grant it manually in Permissions / Android Settings before starting a new attempt."
            isShizuku ->
                "Start and authorize Shizuku in Permissions / Shizuku settings, then try again."
            hasPermissionBlocker ->
                "Grant the required permission in Permissions or Android Settings, then tap Resume to continue from the blocked step."
            isBudget ->
                "Your completed steps are saved. Extend the task budget or start a narrower follow-up to finish the remaining steps."
            terminalState == AgentTaskState.WAITING_FOR_APPROVAL || remaining.any { it.status == AgentStepStatus.WAITING_FOR_APPROVAL } ->
                "Review and approve or deny the pending step to continue."
            terminalState == AgentTaskState.WAITING_FOR_USER_INTERACTION ->
                "Complete the final action directly in the opened app (NOVA did not claim it was finished automatically)."
            combined.contains("loop guard") || combined.contains("repeated identical") || combined.contains("consecutive failed") ->
                "Review the blocker above and adjust the target app, permissions, or request before trying again."
            combined.contains("duplicate") || combined.contains("same plan") ->
                "Provide additional context or adjust the goal so NOVA can choose a different approach."
            terminalState == AgentTaskState.FAILED && failed.any { it.verificationStatus == AgentVerificationStatus.UNSUPPORTED } ->
                "This action is not supported on this device or Android configuration."
            terminalState == AgentTaskState.PAUSED && !stopReason.isNullOrBlank() ->
                "Address the blocker above, then tap Resume to continue without repeating completed steps."
            else -> null
        }
    }

    internal fun formatSingleStepResult(step: AgentPlanStep): String {
        val ev = step.resultEvidence
        val source = step.actualExecutionMethod
        return when (step.toolId) {
            DeviceDiagnosticsTool.TOOL_ID -> formatDeviceDiagnostics(step, ev, source)
            ShizukuEnvironmentTool.TOOL_ID -> formatShizukuEnvironment(step, ev, source)
            ShizukuPackageInspectTool.TOOL_ID -> formatPackageInspect(step, ev, source)
            ShizukuStatusTool.TOOL_ID -> formatShizukuStatusLegacy(step, ev, source)
            ListInstalledAppsTool.TOOL_ID -> formatInstalledApps(step, ev, source)
            AppControlTool.TOOL_ID -> formatAppControl(step, ev, source)
            DeviceActionsTool.TOOL_ID -> formatDeviceAction(step, ev, source)
            MediaControlTool.TOOL_ID -> formatMediaControl(step, ev, source)
            BrowserControlTool.TOOL_ID -> formatBrowserControl(step, ev, source)
            SystemSettingsTool.TOOL_ID -> formatSystemSettings(step, ev, source)
            ClipboardTool.TOOL_ID -> formatClipboard(step, ev, source)
            NotificationsTool.TOOL_ID -> formatNotifications(step, ev, source)
            SafFileManagementTool.TOOL_ID -> formatFileManagement(step, ev, source)
            com.example.automation.CrossAppWorkflowTool.TOOL_ID -> formatCrossAppWorkflow(step, ev, source)
            else -> formatGenericFallback(step, ev, source)
        }
    }

    private fun formatDeviceDiagnostics(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String {
        val lines = buildList {
            ev["device"]?.let { d ->
                val android = ev["android"]?.let { " • $it" }.orEmpty()
                add("Device: $d$android")
            }
            val batteryLine = ev["battery"] ?: ev["battery_percent"]?.let { pct ->
                val status = ev["battery_status"] ?: ev["battery_charging"]?.let {
                    if (it == "true") "Charging" else "Discharging"
                }
                if (!status.isNullOrBlank()) "$pct% ($status)" else "$pct%"
            }
            batteryLine?.let { add("Battery: $it") }
            ev["power_save"]?.let { add("Power Save: $it") }

            val storageLine = ev["storage"] ?: ev["storage_summary"] ?: run {
                val free = ev["storage_free_gb"]
                val total = ev["storage_total_gb"]
                if (free != null && total != null) "$free GB free of $total GB" else null
            }
            storageLine?.let { line ->
                val used = ev["storage_used_gb"]?.let { " ($it GB used)" }.orEmpty()
                add("Storage: $line$used")
            }

            val ramLine = ev["memory"] ?: ev["memory_summary"] ?: run {
                val free = ev["ram_free_gb"]
                val total = ev["ram_total_gb"]
                if (free != null && total != null) "$free GB free of $total GB" else null
            }
            ramLine?.let { add("RAM: $it") }

            ev["display"]?.let { add("Display: $it") }

            val networkLine = ev["network"] ?: ev["network_summary"]
            networkLine?.let { net ->
                val extras = listOfNotNull(
                    ev["wifi"]?.let { "Wi-Fi: $it" },
                    ev["metered"]?.takeIf { it != "Unavailable" },
                    ev["vpn"]?.let { if (it == "Active") "VPN: Active" else null }
                )
                add(if (extras.isNotEmpty()) "Network: $net (${extras.joinToString(", ")})" else "Network: $net")
            }

            ev["shizuku"]?.let { add("Shizuku: $it") }
            ev["notifications"]?.let { add("Notifications: $it") }
            ev["root_status"]?.let { add("Root check: $it") }
            if (source != null) add("Source: $source")
        }
        return if (lines.isNotEmpty()) lines.joinToString("\n")
        else step.resultSummary ?: "Device diagnostics retrieved."
    }

    private fun formatShizukuEnvironment(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String {
        val action = ev["action"] ?: step.arguments["action"]?.lowercase() ?: "status"
        return when (action) {
            "diagnostics" -> buildString {
                val settingEntries = ev.entries.filter { (k, _) ->
                    k.startsWith("global.") || k.startsWith("secure.") || k.startsWith("system.")
                }
                val readOk = ev["settings_read_ok"] ?: settingEntries.size.toString()
                val unavailableCount = ev["settings_unavailable"]?.toIntOrNull() ?: 0
                val unavailableKeys = ev["unavailable_keys"]?.takeIf { it.isNotBlank() && it != "none" }
                appendLine("System Settings ($readOk read, $unavailableCount unavailable):")
                if (settingEntries.isNotEmpty()) {
                    settingEntries.forEach { (k, v) -> appendLine("• $k = $v") }
                } else {
                    appendLine("• (No readable setting values returned)")
                }
                if (unavailableKeys != null) {
                    appendLine("Unavailable keys: $unavailableKeys")
                }
                ev["connection_state"]?.let { appendLine("Shizuku state: $it (${ev["access_mode"] ?: "Standard Mode"})") }
                ev["server_uid"]?.let { appendLine("Shizuku UID: $it") }
                ev["selinux_context"]?.let { appendLine("SELinux context: $it") }
                if (source != null) append("Source: $source")
            }.trim()

            "status" -> buildString {
                appendLine("Shizuku Status: ${ev["connection_state"] ?: "Unknown"}")
                appendLine("Access Mode: ${ev["access_mode"] ?: "Standard Mode"}")
                ev["installed"]?.let { appendLine("Installed: $it") }
                ev["binder_alive"]?.let { appendLine("Binder alive: $it") }
                ev["authorized"]?.let { appendLine("Authorized: $it") }
                ev["shizuku_version"]?.let { appendLine("Version: $it") }
                ev["server_uid"]?.let { appendLine("Server UID: $it") }
                ev["selinux_context"]?.let { appendLine("SELinux: $it") }
                if (source != null) append("Source: $source")
            }.trim()

            "capabilities" -> buildString {
                appendLine("Capabilities (${ev["access_mode"] ?: "Standard Mode"}):")
                ev["available_count"]?.let { appendLine("• Available now ($it): ${ev["available_now"] ?: "none"}") }
                    ?: ev["available_now"]?.let { appendLine("• Available now: $it") }
                ev["needs_shizuku_count"]?.let { appendLine("• Awaiting Shizuku ($it): ${ev["needs_shizuku"] ?: "none"}") }
                    ?: ev["needs_shizuku"]?.let { appendLine("• Awaiting Shizuku: $it") }
                ev["needs_permission_count"]?.let { appendLine("• Awaiting permission ($it): ${ev["needs_permission"] ?: "none"}") }
                ev["restricted_count"]?.let { appendLine("• Restricted / unsupported: $it") }
                if (source != null) append("Source: $source")
            }.trim()

            "set_setting" -> buildString {
                val key = ev["key"] ?: step.arguments["key"] ?: "setting"
                val prev = ev["previous_value"] ?: "unavailable"
                val req = ev["requested_value"] ?: step.arguments["value"] ?: "?"
                val ver = ev["verified_value"] ?: "unavailable"
                val verified = ev[ExecutionMethod.VERIFIED_KEY] == "true"
                appendLine("Setting: $key")
                appendLine("Previous: $prev → Requested: $req → Verified read-back: $ver")
                appendLine("Status: ${ev["write_status"] ?: if (verified) "Verified" else "Unverified"}")
                if (source != null) append("Source: $source")
            }.trim()

            else -> formatGenericFallback(step, ev, source)
        }
    }

    private fun formatPackageInspect(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String {
        val action = ev["action"] ?: step.arguments["action"]?.lowercase() ?: "inspect"
        return if (action == "list_packages") {
            buildString {
                appendLine("Visible packages: ${ev["count"] ?: "0"}")
                ev["sample_packages"]?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                if (source != null) append("Source: $source")
            }.trim()
        } else {
            buildString {
                val label = ev["app_label"] ?: ev["package_name"] ?: step.arguments["package_name"] ?: "App"
                val pkg = ev["package_name"] ?: "?"
                appendLine("$label ($pkg)")
                appendLine("Version: ${ev["version_name"] ?: "unknown"} (code ${ev["version_code"] ?: "?"})")
                ev["target_sdk"]?.let { appendLine("Target SDK: $it") }
                ev["uid"]?.let { appendLine("UID: $it") }
                val flags = listOfNotNull(
                    ev["enabled"]?.let { "Enabled: $it" },
                    ev["system_app"]?.let { "System app: $it" },
                    ev["has_launcher"]?.let { "Launchable: $it" }
                )
                if (flags.isNotEmpty()) appendLine(flags.joinToString(" • "))
                ev["installer"]?.let { appendLine("Installer: $it") }
                ev["shizuku_active"]?.let { appendLine("Shizuku active during call: $it") }
                if (source != null) append("Source: $source")
            }.trim()
        }
    }

    private fun formatShizukuStatusLegacy(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        append(step.resultSummary ?: "Shizuku status checked.")
        val extras = ev.filterKeys { it !in INTERNAL_META_KEYS }
        if (extras.isNotEmpty()) {
            extras.forEach { (k, v) -> append("\n• $k: $v") }
        }
        if (source != null) append("\nSource: $source")
    }.trim()

    private fun formatInstalledApps(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        val count = ev["total_count"] ?: ev["count"]
        appendLine(if (count != null) "Visible launchable apps ($count):" else (step.resultSummary ?: "Installed apps:"))
        val apps = ev.entries.filter { (k, _) ->
            k !in INTERNAL_META_KEYS && k != "total_count" && k != "visible_app_count"
        }
        apps.forEach { (pkg, label) -> appendLine("• $label ($pkg)") }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatAppControl(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "App action executed.")
        ev["package"]?.let { pkg ->
            val name = ev["app_name"]?.let { "$it ($pkg)" } ?: pkg
            appendLine("Target: $name")
        }
        ev["confidence"]?.let { conf ->
            val reason = ev["match_reason"]?.let { " ($it)" }.orEmpty()
            appendLine("Match confidence: $conf$reason")
        }
        if (ev[ExecutionMethod.VERIFIED_KEY] == "false") {
            appendLine("Verification: Intent dispatched — foreground state cannot be independently confirmed.")
        }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatDeviceAction(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Device action opened.")
        val target = ev[ExecutionMethod.TARGET_KEY] ?: step.arguments["target"]
        val resolved = ev[ExecutionMethod.TARGET_RESOLVED_KEY]
        if (!target.isNullOrBlank()) {
            appendLine("Target: $target${resolved?.let { if (it == "true") " (resolved)" else " (not resolved to a direct ID/number)" }.orEmpty()}")
        }
        ev["target_package"]?.let { appendLine("Opened app: $it") }
        ev[ExecutionMethod.MESSAGE_COMPOSED_KEY]?.let { composed ->
            appendLine("Message composed: ${if (composed == "true") "Yes" else "No"}")
        }
        ev[ExecutionMethod.MESSAGE_SENT_KEY]?.let { sent ->
            appendLine("Message sent automatically: ${if (sent == "true") "Yes" else "No (user must confirm)"}")
        }
        ev[ExecutionMethod.REMAINING_ACTION_KEY]?.let { next ->
            appendLine("Remaining action: $next")
        }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatMediaControl(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Media action completed.")
        ev["volume_percent"]?.let { pct ->
            val lvl = ev["volume_level"]?.let { " ($it)" }.orEmpty()
            appendLine("Volume: $pct%$lvl")
        }
        ev["is_music_active"]?.let { active ->
            appendLine("Playback active: ${if (active == "true") "Yes" else "No"}")
        }
        ev["command"]?.let { cmd ->
            appendLine("Dispatched command: $cmd (receiving player confirmation unavailable without NotificationListener)")
        }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatBrowserControl(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Browser intent opened.")
        ev["destination"]?.let { appendLine("Destination: $it") }
        appendLine("Note: Opened in external browser; page contents cannot be read back.")
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatSystemSettings(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Opened Android Settings.")
        ev["page"]?.let { appendLine("Panel: $it") }
        ev[ExecutionMethod.REMAINING_ACTION_KEY]?.let { appendLine("Remaining action: $it") }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatClipboard(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Clipboard inspected.")
        ev.filterKeys { it !in INTERNAL_META_KEYS }.forEach { (k, v) -> appendLine("• $k: $v") }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatNotifications(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        appendLine(step.resultSummary ?: "Notifications inspected.")
        ev.filterKeys { it !in INTERNAL_META_KEYS }.forEach { (k, v) -> appendLine("• $k: $v") }
        if (source != null) append("Source: $source")
    }.trim()

    private fun formatFileManagement(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String {
        val action = step.arguments["action"]?.lowercase().orEmpty()
        val name = ev["name"] ?: step.arguments["name"] ?: ""
        val verified = ev["verified"]
        val content = ev["content"] ?: ev["content_preview"]
        return buildString {
            when (action) {
                "read_text" -> {
                    if (!content.isNullOrEmpty()) {
                        append("Contents of \"$name\":\n$content")
                    } else {
                        append(step.resultSummary ?: "Read \"$name\".")
                    }
                }
                "create_text", "write_text", "export", "copy" -> {
                    val bytes = ev["bytes_written"] ?: ev["verified_bytes"]
                    val statusNote = when (verified) {
                        "true" -> "verified on disk"
                        "false" -> "write could not be verified"
                        else -> "completed"
                    }
                    val sizePart = bytes?.let { " ($it B)" }.orEmpty()
                    append("\"$name\" saved$sizePart — $statusNote.")
                    if (!content.isNullOrBlank()) {
                        append("\nContent: ${content.take(400)}")
                    }
                }
                else -> append(step.resultSummary ?: "File operation completed.")
            }
            if (source != null) append("\nSource: $source")
        }.trim()
    }

    private fun formatCrossAppWorkflow(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String {
        val action = ev["action"] ?: step.arguments["action"]?.lowercase().orEmpty()
        return when (action) {
            "automation_status" -> buildString {
                appendLine("UI Automation Status: ${ev["accessibility_status"] ?: "Unknown"}")
                ev["accessibility_declared"]?.let { appendLine("• Service declared: $it") }
                ev["accessibility_enabled_in_settings"]?.let { appendLine("• Enabled in Settings: $it") }
                ev["accessibility_connected"]?.let { appendLine("• Live connection: $it") }
                ev["shizuku_access_mode"]?.let { appendLine("• Shizuku: $it (authorized: ${ev["shizuku_authorized"] ?: "false"})") }
                ev["direct_share_bypass_available"]?.let { appendLine("• Direct Share Sheet bypass: $it") }
                ev["registered_adapters"]?.takeIf { it.isNotBlank() }?.let { appendLine("• Adapters: $it") }
                if (source != null) append("Source: $source")
            }.trim()

            "list_strategies" -> buildString {
                appendLine("Cross-App Execution Strategies:")
                ev["strategies"]?.let { appendLine("• $it") }
                ev["adapters"]?.takeIf { it.isNotBlank() }?.let { appendLine("• Registered adapters: $it") }
                if (source != null) append("Source: $source")
            }.trim()

            else -> buildString {
                appendLine(step.resultSummary ?: "Cross-app workflow executed.")
                ev["strategy_selected"]?.let { appendLine("Strategy: $it") }
                val target = listOfNotNull(ev["target_app"], ev["target_package"]?.let { "($it)" }).joinToString(" ")
                if (target.isNotBlank()) appendLine("Target: $target")
                ev["target_component"]?.let { appendLine("Component: $it") }
                ev["chooser_bypassed"]?.let {
                    appendLine("Share Sheet bypassed: ${if (it == "true") "Yes" else "No"}")
                }
                ev["workflow_stage"]?.let { appendLine("Stage reached: $it") }
                ev["content_preview"]?.takeIf { it.isNotBlank() }?.let {
                    appendLine("Content passed: ${it.take(300)}")
                }
                ev["ui_transitions"]?.takeIf { it.isNotBlank() }?.let {
                    appendLine("UI transitions (${ev["ui_transitions_count"] ?: "?"}): $it")
                }
                val needsManual = ev["manual_intervention_required"] == "true"
                if (needsManual) {
                    val reason = ev["manual_intervention_reason"]?.takeIf { it != "None" } ?: "User action required"
                    appendLine("Manual intervention required: Yes ($reason)")
                }
                ev[ExecutionMethod.REMAINING_ACTION_KEY]?.takeIf { it.isNotBlank() }?.let {
                    appendLine("Remaining action: $it")
                }
                ev["strategy_attempts"]?.takeIf { it.isNotBlank() }?.let {
                    appendLine("Attempts: $it")
                }
                if (source != null) append("Source: $source")
            }.trim()
        }
    }

    private fun formatGenericFallback(
        step: AgentPlanStep,
        ev: Map<String, String>,
        source: String?
    ): String = buildString {
        append(step.resultSummary ?: "Executed ${step.description}.")
        val details = ev.filterKeys { it !in INTERNAL_META_KEYS && !it.startsWith("_") }
        if (details.isNotEmpty()) {
            details.entries.take(20).forEach { (k, v) -> append("\n• $k: $v") }
        }
        if (source != null) append("\nSource: $source")
    }.trim()
}
