package com.example.tools

import com.example.domain.model.NovaTask
import com.example.domain.model.TaskStatus
import com.example.domain.model.ToolCallProposal
import com.example.domain.model.ToolExecutionStep
import com.example.domain.model.ToolRiskLevel
import com.example.domain.model.ToolStepStatus
import org.json.JSONObject
import java.util.UUID

data class PlannedTaskBundle(
    val task: NovaTask,
    val steps: List<ToolExecutionStep>
)

/**
 * Deterministic natural-language command planner and AI proposal validator.
 * Produces auditable, validated multi-step plans before any execution occurs.
 */
class CommandPlanner(
    private val engine: ToolExecutionEngine,
    private val appResolver: AppResolver? = null
) {
    fun buildPlanFromCommand(
        command: String,
        sourceConversationId: String? = null
    ): PlannedTaskBundle {
        val clean = command.trim()
        val proposals = extractDeterministicProposals(clean)
        return buildPlanFromProposals(
            title = clean.take(60).ifBlank { "New Task" },
            description = clean,
            proposals = proposals,
            sourceConversationId = sourceConversationId
        )
    }

    fun buildPlanFromProposals(
        title: String,
        description: String,
        proposals: List<ToolCallProposal>,
        sourceConversationId: String? = null
    ): PlannedTaskBundle {
        val now = System.currentTimeMillis()
        val taskId = UUID.randomUUID().toString()
        val steps = proposals.mapIndexedNotNull { idx, proposal ->
            val def = engine.findTool(proposal.toolId) ?: return@mapIndexedNotNull null
            val needsApproval = engine.requiresApproval(proposal.toolId, proposal.arguments)
            ToolExecutionStep(
                id = UUID.randomUUID().toString(),
                taskId = taskId,
                stepIndex = idx,
                toolId = def.id,
                toolName = def.name,
                argumentsJson = encodeArgsJson(proposal.arguments),
                status = if (needsApproval) ToolStepStatus.AWAITING_APPROVAL else ToolStepStatus.PENDING,
                riskLevel = def.riskLevel,
                requiresApproval = needsApproval
            )
        }

        val maxRisk = steps.maxOfOrNull { it.riskLevel } ?: ToolRiskLevel.LOW
        val requiredPerms = steps.flatMap { step ->
            engine.findTool(step.toolId)?.requiredPermissionIds.orEmpty()
        }.distinct()
        val requiresApproval = steps.any { it.requiresApproval } || steps.size > 1 || maxRisk.requiresApprovalByDefault
        val status = when {
            steps.isEmpty() -> TaskStatus.DRAFT
            requiresApproval -> TaskStatus.AWAITING_APPROVAL
            else -> TaskStatus.READY
        }

        val task = NovaTask(
            id = taskId,
            title = title,
            description = description,
            status = status,
            category = steps.firstOrNull()?.toolName ?: "Planned",
            createdAt = now,
            updatedAt = now,
            isDemoData = false,
            riskLevel = maxRisk,
            requiredPermissionIds = requiredPerms,
            estimatedSteps = steps.size,
            completedSteps = 0,
            sourceConversationId = sourceConversationId
        )
        return PlannedTaskBundle(task, steps)
    }

    internal fun extractDeterministicProposals(command: String): List<ToolCallProposal> {
        if (com.example.agent.AgentPlanner.shouldAnswerDirectlyWithoutTools(command)) {
            return emptyList()
        }
        val lower = command.lowercase()
        val proposals = mutableListOf<ToolCallProposal>()
        var counter = 0
        fun nextId() = "plan_${++counter}"

        val isFileMention = Regex("""\b(file|files|folder|directory|saf|duplicate|create\s+(?:a\s+)?text\s+file|read\s+(?:the\s+)?file)\b""")
            .containsMatchIn(lower)

        // Cross-app UI automation readiness & strategies
        if (lower.contains("automation status") || lower.contains("ui automation status") || lower.contains("accessibility status")) {
            proposals.add(ToolCallProposal(nextId(), com.example.automation.CrossAppWorkflowTool.TOOL_ID, mapOf("action" to "automation_status")))
            return proposals
        }
        if (lower.contains("cross-app strategies") || lower.contains("execution strategies") || lower.contains("list strategies")) {
            proposals.add(ToolCallProposal(nextId(), com.example.automation.CrossAppWorkflowTool.TOOL_ID, mapOf("action" to "list_strategies")))
            return proposals
        }

        // Real Accessibility UI automation commands (never substitute Intent/Shizuku for Accessibility tests)
        if (Regex("""\b(?:run|execute|start)?\s*(?:accessibility|ui\s+automation)\s*(?:self[\s-]?)?test\b|\bsettings\s+battery\s+test\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)) {
            proposals.add(ToolCallProposal(nextId(), com.example.tools.UiAutomationTool.TOOL_ID, mapOf("action" to "test_settings_battery")))
            return proposals
        }
        if (Regex("""\b(?:inspect|read|scan|describe)\s+(?:the\s+)?(?:active\s+|current\s+)?screen\b|\bwhat(?:'s|\s+is)\s+on\s+(?:the\s+|my\s+)?screen\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)) {
            proposals.add(ToolCallProposal(nextId(), com.example.tools.UiAutomationTool.TOOL_ID, mapOf("action" to "inspect")))
            return proposals
        }
        if (lower == "scroll down" || lower == "scroll forward") {
            proposals.add(ToolCallProposal(nextId(), com.example.tools.UiAutomationTool.TOOL_ID, mapOf("action" to "scroll_forward")))
            return proposals
        }
        if (lower == "scroll up" || lower == "scroll backward") {
            proposals.add(ToolCallProposal(nextId(), com.example.tools.UiAutomationTool.TOOL_ID, mapOf("action" to "scroll_backward")))
            return proposals
        }
        if (lower == "go back" || lower == "press back" || lower == "navigate back") {
            proposals.add(ToolCallProposal(nextId(), com.example.tools.UiAutomationTool.TOOL_ID, mapOf("action" to "back")))
            return proposals
        }
        val uiClickMatch = Regex("""^(?:click|tap)\s+(?:on\s+)?(?:the\s+)?["']?([^"']+?)["']?\s*$""", RegexOption.IGNORE_CASE).find(command.trim())
        if (uiClickMatch != null) {
            val target = uiClickMatch.groupValues[1].trim()
            if (target.isNotEmpty() && !lower.contains("http")) {
                proposals.add(
                    ToolCallProposal(
                        nextId(),
                        com.example.tools.UiAutomationTool.TOOL_ID,
                        mapOf("action" to "click", "contains_text" to target, "allow_coordinate_fallback" to "true")
                    )
                )
                return proposals
            }
        }
        val uiTypeMatch = Regex("""^(?:type|enter|input)\s+["']?(.+?)["']?\s+(?:into|in)\s+(?:the\s+)?["']?(.+?)["']?\s*$""", RegexOption.IGNORE_CASE).find(command.trim())
        if (uiTypeMatch != null) {
            val text = uiTypeMatch.groupValues[1].trim()
            val field = uiTypeMatch.groupValues[2].trim()
            if (text.isNotEmpty() && field.isNotEmpty()) {
                proposals.add(
                    ToolCallProposal(
                        nextId(),
                        com.example.tools.UiAutomationTool.TOOL_ID,
                        mapOf("action" to "set_text", "text" to text, "hint_text" to field, "allow_coordinate_fallback" to "true")
                    )
                )
                return proposals
            }
        }

        // Shizuku status, capabilities, and read-only system settings diagnostics
        val wantsSettingsInspect = Regex(
            """\b(inspect|read|show|check|get|list)\b.*\b(system\s+settings?|global\s+settings?|secure\s+settings?|shizuku\s+diagnostics?)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(command)
        val wantsShizukuCapabilities = lower.contains("shizuku capabilities") ||
            (lower.contains("shizuku") && lower.contains("capabilit"))
        val wantsShizukuStatus = lower.contains("shizuku status") ||
            lower.contains("check shizuku") ||
            lower == "shizuku"
        if (wantsSettingsInspect || lower.contains("shizuku diagnostics")) {
            proposals.add(ToolCallProposal(nextId(), com.example.shizuku.ShizukuEnvironmentTool.TOOL_ID, mapOf("action" to "diagnostics")))
        } else if (wantsShizukuCapabilities) {
            proposals.add(ToolCallProposal(nextId(), com.example.shizuku.ShizukuEnvironmentTool.TOOL_ID, mapOf("action" to "capabilities")))
        } else if (wantsShizukuStatus) {
            proposals.add(ToolCallProposal(nextId(), com.example.shizuku.ShizukuEnvironmentTool.TOOL_ID, mapOf("action" to "status")))
        }

        // Safe allowlisted Settings.System changes (screen_brightness, accelerometer_rotation, screen_off_timeout)
        val brightnessMatch = Regex("""\b(?:set|change)\s+(?:screen\s+)?brightness\s+(?:to\s+)?(\d{1,3})\b""", RegexOption.IGNORE_CASE).find(command)
        if (brightnessMatch != null) {
            proposals.add(
                ToolCallProposal(
                    nextId(),
                    com.example.shizuku.ShizukuEnvironmentTool.TOOL_ID,
                    mapOf("action" to "set_setting", "key" to "screen_brightness", "value" to brightnessMatch.groupValues[1])
                )
            )
        }
        val rotateMatch = Regex("""\b(?:turn\s+)?auto[\s-]?rotate\s+(on|off)\b""", RegexOption.IGNORE_CASE).find(command)
        if (rotateMatch != null) {
            val v = if (rotateMatch.groupValues[1].equals("on", ignoreCase = true)) "1" else "0"
            proposals.add(
                ToolCallProposal(
                    nextId(),
                    com.example.shizuku.ShizukuEnvironmentTool.TOOL_ID,
                    mapOf("action" to "set_setting", "key" to "accelerometer_rotation", "value" to v)
                )
            )
        }

        // Package metadata inspection ("inspect samsung notes", "app info for whatsapp", "version of chrome")
        val inspectPkgMatch = Regex(
            """\b(?:inspect|check\s+metadata\s+(?:of|for)|app\s+info\s+(?:of|for)|version\s+of|package\s+info\s+(?:of|for))\s+(.+?)(?:\s+app)?$""",
            RegexOption.IGNORE_CASE
        ).find(command)
        if (inspectPkgMatch != null && !wantsSettingsInspect && !lower.contains("shizuku") && !lower.contains("battery") && !lower.contains("storage") && !isFileMention) {
            val targetName = inspectPkgMatch.groupValues[1].trim().trimEnd('.', '?', '!')
            if (targetName.isNotEmpty() && !targetName.equals("device", true) && !targetName.equals("system", true)) {
                proposals.add(
                    ToolCallProposal(
                        nextId(),
                        com.example.shizuku.ShizukuPackageInspectTool.TOOL_ID,
                        mapOf("action" to "inspect", "package_name" to targetName)
                    )
                )
            }
        }
        val hasDeviceIntent = Regex("""\b(my|check|show|get|current|remaining|free|level|percentage|percent|diagnostics?|device\s+info|system\s+status|device\s+status)\b""")
            .containsMatchIn(lower)
        val mentionsDeviceMetric = Regex("""\b(battery|storage|ram|memory|diagnostics?|device\s+info|device\s+status|system\s+status|network\s+status|wifi\s+status)\b""")
            .containsMatchIn(lower)
        if ((mentionsDeviceMetric && hasDeviceIntent) || lower.contains("diagnostics") || lower.contains("device info")) {
            val section = when {
                lower.contains("battery") && !lower.contains("storage") && !lower.contains("ram") && !lower.contains("memory") && !lower.contains("network") -> "battery"
                lower.contains("storage") && !lower.contains("battery") && !lower.contains("ram") && !lower.contains("memory") -> "storage"
                (lower.contains("ram") || lower.contains("memory")) && !lower.contains("battery") && !lower.contains("storage") -> "memory"
                (lower.contains("wifi") || lower.contains("network")) && !lower.contains("battery") && !lower.contains("storage") -> "network"
                else -> "all"
            }
            if (!(lower.contains("shizuku diagnostics") && section == "all")) {
                proposals.add(ToolCallProposal(nextId(), DeviceDiagnosticsTool.TOOL_ID, mapOf("section" to section)))
            }
        }

        val urlMatch = Regex("""https?://\S+""").find(command)?.value
        if (urlMatch != null) {
            proposals.add(ToolCallProposal(nextId(), BrowserControlTool.TOOL_ID, mapOf("action" to "open_url", "value" to urlMatch)))
        } else if (!isFileMention && (lower.startsWith("search ") || lower.contains("search the web for ") || lower.contains("search online for "))) {
            val query = command
                .substringAfter("search the web for ", command.substringAfter("search online for ", command.substringAfter("search ", "")))
                .trim()
            if (query.isNotEmpty()) {
                proposals.add(ToolCallProposal(nextId(), BrowserControlTool.TOOL_ID, mapOf("action" to "search_web", "value" to query)))
            }
        }

        val openMatch = Regex("""\b(?:open|launch|start|go to)\s+([^,;.]+)""", RegexOption.IGNORE_CASE).find(command)
        if (openMatch != null && urlMatch == null && !isFileMention) {
            val target = openMatch.groupValues[1].trim()
            when {
                target.contains("wifi", true) || target.contains("wi-fi", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "wifi")))
                target.contains("bluetooth", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "bluetooth")))
                target.contains("location", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "location")))
                target.contains("display", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "display")))
                target.contains("sound", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "sound")))
                target.contains("accessibility", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "accessibility")))
                target.contains("notification", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "notifications")))
                target.contains("storage", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "storage")))
                target.contains("security", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "security")))
                target.contains("date", true) || target.contains("time", true) ->
                    proposals.add(ToolCallProposal(nextId(), SystemSettingsTool.TOOL_ID, mapOf("page" to "date_time")))
                target.equals("camera", true) ->
                    proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "open_camera")))
                target.startsWith("maps", true) -> {
                    val place = target.substringAfter("to ", "").substringAfter("for ", "").trim()
                    if (place.isNotEmpty()) {
                        proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "open_maps", "target" to place)))
                    } else {
                        proposals.add(ToolCallProposal(nextId(), AppControlTool.TOOL_ID, mapOf("action" to "launch", "target" to target)))
                    }
                }
                target.isNotEmpty() && (lower.startsWith("open ") || lower.startsWith("launch ") || lower.startsWith("start ")) -> {
                    val resolvedTarget = appResolver?.let { resolver ->
                        when (val match = resolver.resolveMatch(target)) {
                            is AppMatchResult.Exact -> match.app.packageName
                            else -> target
                        }
                    } ?: target
                    proposals.add(ToolCallProposal(nextId(), AppControlTool.TOOL_ID, mapOf("action" to "launch", "target" to resolvedTarget)))
                }
            }
        }

        // Natural-language app discovery ("find my notes app", "check if samsung notes is installed")
        val findAppMatch = Regex("""\b(?:find|locate)\s+(?:my\s+)?(.+?)(?:\s+app)?$""", RegexOption.IGNORE_CASE).find(command)
        if (findAppMatch != null && !lower.contains("duplicate") && !isFileMention) {
            val query = findAppMatch.groupValues[1].trim()
            if (query.isNotEmpty()) {
                proposals.add(ToolCallProposal(nextId(), AppControlTool.TOOL_ID, mapOf("action" to "check", "target" to query)))
            }
        }

        // Safe Android Intent device actions (alarms, timers, calendar, maps, email/SMS/WhatsApp, dialer, camera, notes)
        val alarmTime = Regex("""\b(?:alarm|wake me up).*?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\b""", RegexOption.IGNORE_CASE).find(command)
        if (alarmTime != null && (lower.contains("alarm") || lower.contains("wake me"))) {
            var hour = alarmTime.groupValues[1].toIntOrNull() ?: 7
            val minute = alarmTime.groupValues[2].toIntOrNull() ?: 0
            val ampm = alarmTime.groupValues[3].lowercase()
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            proposals.add(
                ToolCallProposal(
                    nextId(),
                    DeviceActionsTool.TOOL_ID,
                    mapOf("action" to "create_alarm", "hour" to hour.coerceIn(0, 23).toString(), "minute" to minute.coerceIn(0, 59).toString())
                )
            )
        }

        val timerMatch = Regex("""\btimer\s+(?:for\s+)?(\d+)\s*(second|seconds|sec|s|minute|minutes|min|m|hour|hours|hr|h)\b""", RegexOption.IGNORE_CASE).find(command)
        if (timerMatch != null) {
            val value = timerMatch.groupValues[1].toIntOrNull() ?: 60
            val unit = timerMatch.groupValues[2].lowercase()
            val seconds = when {
                unit.startsWith("h") -> value * 3600
                unit.startsWith("m") -> value * 60
                else -> value
            }
            proposals.add(
                ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "start_timer", "seconds" to seconds.toString()))
            )
        }

        if (lower.contains("add calendar event") || lower.contains("create calendar event") || lower.contains("calendar event") || lower.contains("schedule a meeting")) {
            val rawTail = command
                .substringAfter("calendar event", command.substringAfter("event", command))
                .trim()
                .trimStart(':', '-', ' ')
            val parsedRange = NaturalDateTimeParser.parse(rawTail)
            val cleanedTitle = if (parsedRange != null && parsedRange.matchedText.isNotBlank()) {
                rawTail.replace(parsedRange.matchedText, "", ignoreCase = true)
                    .replace(Regex("""\b(for|on|at|called|titled)\s*$""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s{2,}"""), " ")
                    .trim()
                    .trimStart(':', '-', ' ')
                    .ifBlank { "New Event" }
            } else {
                rawTail.ifBlank { "New Event" }
            }
            val args = linkedMapOf(
                "action" to "add_calendar_event",
                "title" to cleanedTitle
            )
            if (parsedRange != null) {
                args["begin_time_ms"] = parsedRange.startMillis.toString()
                args["end_time_ms"] = parsedRange.endMillis.toString()
            }
            proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, args))
        }

        val mapsMatch = Regex("""\b(?:directions to|navigate to|map of)\s+([^,;.]+)""", RegexOption.IGNORE_CASE).find(command)
        if (mapsMatch != null) {
            val place = mapsMatch.groupValues[1].trim()
            if (place.isNotEmpty()) {
                proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "open_maps", "target" to place)))
            }
        }

        val dialMatch = Regex("""\b(?:dial|call)\s+([+\d][\d\s\-()]{2,})""", RegexOption.IGNORE_CASE).find(command)
        if (dialMatch != null) {
            proposals.add(
                ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "dial_number", "target" to dialMatch.groupValues[1].trim()))
            )
        }

        val emailMatch = Regex("""\b(?:compose|draft|send)\s+(?:an?\s+)?email\s+(?:to\s+)?(\S+@\S+)""", RegexOption.IGNORE_CASE).find(command)
        if (emailMatch != null) {
            proposals.add(
                ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "compose_email", "target" to emailMatch.groupValues[1].trim()))
            )
        }

        val whatsappWithBody = Regex(
            """\b(compose|draft|send|message)\s+(?:a\s+)?whatsapp(?:\s+message)?\s+to\s+([+\d][\d\s\-()]{2,}|.+?)(?:\s+saying\s+|\s*[:\-]\s*)(.+)$""",
            RegexOption.IGNORE_CASE
        ).find(command)
        val whatsappTargetBeforeVia = if (whatsappWithBody == null) {
            Regex(
                """\b(compose|draft|send|message)\s+(?:a\s+)?(?:message\s+)?to\s+([+\d][\d\s\-()]{2,}|.+?)\s+(?:via|on|using|through)\s+whatsapp(?:\s+saying\s+|\s*[:\-]\s*)(.+)$""",
                RegexOption.IGNORE_CASE
            ).find(command)
        } else null
        val whatsappBodyBeforeVia = if (whatsappWithBody == null && whatsappTargetBeforeVia == null) {
            Regex(
                """\b(compose|draft|send|message)\s+(?:a\s+)?(?:whatsapp\s+)?(?:message\s+)?["“]?(.+?)["”]?\s+to\s+([+\d][\d\s\-()]{2,}|.+?)\s+(?:via|on|using|through)\s+whatsapp\b""",
                RegexOption.IGNORE_CASE
            ).find(command)
        } else null
        val whatsappTargetOnly = if (whatsappWithBody == null && whatsappTargetBeforeVia == null && whatsappBodyBeforeVia == null) {
            Regex(
                """\b(compose|draft|send|message)\s+(?:a\s+)?whatsapp(?:\s+message)?(?:\s+to\s+([+\d][\d\s\-()]{2,}|[^:,\-]+))?$""",
                RegexOption.IGNORE_CASE
            ).find(command)
        } else null
        val whatsappMatch = whatsappWithBody ?: whatsappTargetBeforeVia ?: whatsappBodyBeforeVia ?: whatsappTargetOnly
        if (whatsappMatch != null && lower.contains("whatsapp")) {
            val verb = whatsappMatch.groupValues[1].trim().lowercase()
            val target = when {
                whatsappBodyBeforeVia != null -> whatsappBodyBeforeVia.groupValues[3].trim()
                else -> whatsappMatch.groupValues[2].trim()
            }
            val rawBody = when {
                whatsappWithBody != null -> whatsappWithBody.groupValues[3].trim()
                whatsappTargetBeforeVia != null -> whatsappTargetBeforeVia.groupValues[3].trim()
                whatsappBodyBeforeVia != null -> whatsappBodyBeforeVia.groupValues[2].trim()
                else -> ""
            }.trim('"', '“', '”', ' ')
            val genericPlaceholderBodies = setOf("the message", "message", "a message", "text", "a text")
            val effectiveBody = if (rawBody.lowercase() in genericPlaceholderBodies) "" else rawBody
            if (verb == "send" && target.isNotEmpty() && effectiveBody.isNotEmpty()) {
                val args = linkedMapOf(
                    "action" to "send_message",
                    "target_app" to "WhatsApp",
                    "contact" to target,
                    "body" to effectiveBody
                )
                proposals.add(ToolCallProposal(nextId(), com.example.automation.CrossAppWorkflowTool.TOOL_ID, args))
            } else {
                val args = linkedMapOf("action" to "compose_whatsapp")
                if (target.isNotEmpty()) args["target"] = target
                if (effectiveBody.isNotEmpty()) args["body"] = effectiveBody
                proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, args))
            }
        }

        val smsMatch = Regex("""\b(?:compose|draft|send)\s+(?:an?\s+)?(?:sms|text)\s+(?:to\s+)?([+\d][\d\s\-()]{2,})""", RegexOption.IGNORE_CASE).find(command)
        if (smsMatch != null) {
            proposals.add(
                ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "compose_sms", "target" to smsMatch.groupValues[1].trim()))
            )
        }

        if (lower.contains("take a photo") || lower.contains("take photo")) {
            proposals.add(ToolCallProposal(nextId(), DeviceActionsTool.TOOL_ID, mapOf("action" to "open_camera")))
        }

        val noteInAppMatch = Regex(
            """\b(?:create|save|write|make)\s+(?:a\s+)?note\s+in\s+([A-Za-z0-9._\-\s]+?)(?:\s+(?:containing|with|saying|about|using)\s+(.+)|\s*[:\-]\s*(.+)|$)""",
            RegexOption.IGNORE_CASE
        ).find(command)
        val referencesPrevResults = Regex(
            """\b(the\s+results?|these\s+results?|those\s+results?|that\s+info|this\s+info|the\s+output|above)\b""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(lower)
        val alreadyHasDiagnostics = proposals.any { it.toolId == DeviceDiagnosticsTool.TOOL_ID }

        if (noteInAppMatch != null) {
            val targetApp = noteInAppMatch.groupValues[1].trim()
                .replace(Regex("""\s+(?:app|please)$""", RegexOption.IGNORE_CASE), "")
                .trim()
            val explicitBody = noteInAppMatch.groupValues[2].ifBlank { noteInAppMatch.groupValues[3] }.trim()
            val body = if (alreadyHasDiagnostics && (explicitBody.isBlank() || referencesPrevResults)) {
                "{{prev_results}}"
            } else {
                explicitBody.ifBlank { if (alreadyHasDiagnostics) "{{prev_results}}" else "" }
            }
            val args = linkedMapOf(
                "action" to "create_note_direct",
                "title" to if (alreadyHasDiagnostics) "Device Status" else "NOVA Note",
                "allow_share_sheet" to "false"
            )
            if (targetApp.isNotEmpty()) args["target_app"] = targetApp
            if (body.isNotEmpty()) args["body"] = body
            proposals.add(ToolCallProposal(nextId(), com.example.automation.CrossAppWorkflowTool.TOOL_ID, args))
        } else {
            val noteMatch = Regex("""\b(?:create|save|write|make)\s+(?:a\s+)?note(?:\s*[:\-]\s*|\s+about\s+|\s+saying\s+|\s+with\s+|\s+containing\s+)(.+)""", RegexOption.IGNORE_CASE).find(command)
            if (noteMatch != null) {
                val content = noteMatch.groupValues[1].trim()
                val body = if (alreadyHasDiagnostics && referencesPrevResults) "{{prev_results}}" else content
                if (body.isNotEmpty()) {
                    proposals.add(
                        ToolCallProposal(
                            nextId(),
                            com.example.automation.CrossAppWorkflowTool.TOOL_ID,
                            mapOf(
                                "action" to "create_note_direct",
                                "title" to if (alreadyHasDiagnostics) "Device Status" else "NOVA Note",
                                "body" to body,
                                "allow_share_sheet" to "false"
                            )
                        )
                    )
                }
            }
        }

        val shareToAppMatch = Regex(
            """\bshare\s+["']?(.+?)["']?\s+(?:to|via|with|in)\s+([A-Za-z0-9._\-\s]+?)\s*[.!?]*$""",
            RegexOption.IGNORE_CASE
        ).find(command)
        if (shareToAppMatch != null && noteInAppMatch == null) {
            val payload = shareToAppMatch.groupValues[1].trim()
            val targetApp = shareToAppMatch.groupValues[2].trim()
            val body = if (alreadyHasDiagnostics && referencesPrevResults) "{{prev_results}}" else payload
            if (body.isNotEmpty() && targetApp.isNotEmpty()) {
                proposals.add(
                    ToolCallProposal(
                        nextId(),
                        com.example.automation.CrossAppWorkflowTool.TOOL_ID,
                        mapOf(
                            "action" to "share_to_app",
                            "target_app" to targetApp,
                            "body" to body,
                            "allow_share_sheet" to "false"
                        )
                    )
                )
            }
        }

        if (lower.contains("pause music") || lower.contains("pause media")) {
            proposals.add(ToolCallProposal(nextId(), MediaControlTool.TOOL_ID, mapOf("action" to "pause")))
        } else if (lower.contains("play music") || lower.contains("resume music")) {
            proposals.add(ToolCallProposal(nextId(), MediaControlTool.TOOL_ID, mapOf("action" to "play")))
        } else if (lower.contains("next track") || lower.contains("skip song")) {
            proposals.add(ToolCallProposal(nextId(), MediaControlTool.TOOL_ID, mapOf("action" to "next")))
        } else if (lower.contains("volume")) {
            val num = Regex("""\b(\d{1,3})\b""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
            if (num != null && num in 0..100) {
                proposals.add(ToolCallProposal(nextId(), MediaControlTool.TOOL_ID, mapOf("action" to "set_volume", "volume_percent" to num.toString())))
            } else {
                proposals.add(ToolCallProposal(nextId(), MediaControlTool.TOOL_ID, mapOf("action" to "status")))
            }
        }

        if (lower.contains("list apps") || lower.contains("installed apps")) {
            proposals.add(ToolCallProposal(nextId(), ListInstalledAppsTool.TOOL_ID, emptyMap()))
        }

        val readFileMatch = Regex("""\b(?:read|show|open)\s+(?:the\s+)?file\s+["']?([\w.\-]+)["']?""", RegexOption.IGNORE_CASE).find(command)
        val createFileMatch = Regex("""\b(?:create|write|save)\s+(?:a\s+)?(?:text\s+)?file\s+(?:named\s+|called\s+)?["']?([\w.\-]+)["']?(?:\s+(?:with\s+content|saying|containing)\s+(.+))?""", RegexOption.IGNORE_CASE).find(command)
        if (lower.contains("organize my project") || lower.contains("organize project") || lower.contains("organize my folder")) {
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, mapOf("action" to "list")))
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, mapOf("action" to "find_duplicates")))
        } else if (lower.contains("duplicate file") || lower.contains("find duplicate")) {
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, mapOf("action" to "find_duplicates")))
        } else if (readFileMatch != null) {
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, mapOf("action" to "read_text", "name" to readFileMatch.groupValues[1].trim())))
        } else if (createFileMatch != null) {
            val fileName = createFileMatch.groupValues[1].trim()
            val content = createFileMatch.groupValues[2].trim().trim('"', '\'')
            val args = linkedMapOf("action" to "create_text", "name" to fileName)
            if (content.isNotEmpty()) args["content"] = content
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, args))
        } else if (lower.contains("largest file") || lower.contains("biggest file") || lower.contains("list files") || lower.contains("browse folder")) {
            proposals.add(ToolCallProposal(nextId(), SafFileManagementTool.TOOL_ID, mapOf("action" to "list")))
        }

        if (lower.contains("clipboard")) {
            val action = when {
                lower.contains("clear") -> "clear"
                lower.contains("read") || lower.contains("show") || lower.contains("paste") -> "read"
                else -> "status"
            }
            proposals.add(ToolCallProposal(nextId(), ClipboardTool.TOOL_ID, mapOf("action" to action)))
        }

        return proposals
    }

    companion object {
        fun encodeArgsJson(args: Map<String, String>): String {
            val obj = JSONObject()
            args.forEach { (k, v) -> obj.put(k, v) }
            return obj.toString()
        }

        fun decodeArgsJson(json: String): Map<String, String> {
            return runCatching {
                val obj = JSONObject(json)
                val map = mutableMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    map[key] = obj.optString(key, "")
                }
                map
            }.getOrDefault(emptyMap())
        }
    }
}
