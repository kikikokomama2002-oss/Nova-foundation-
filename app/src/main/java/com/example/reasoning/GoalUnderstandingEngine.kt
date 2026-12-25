package com.example.reasoning

import com.example.domain.model.AmbiguitySeverity
import com.example.domain.model.GoalComplexity
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.StructuredGoal
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolRiskLevel
import com.example.security.SecretRedactor

/**
 * Extracts structured intent, secondary objectives, constraints, preferences,
 * deadlines, contradictions, ambiguity, and capability/risk requirements from a goal.
 */
object GoalUnderstandingEngine {

    fun analyze(
        rawGoal: String,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState> = emptyList(),
        memories: List<MemoryRecord> = emptyList()
    ): StructuredGoal {
        val redactedGoal = SecretRedactor.redact(rawGoal.trim())
        val lower = redactedGoal.lowercase()

        val clauses = splitClauses(redactedGoal)
        val primary = clauses.firstOrNull()?.ifBlank { redactedGoal } ?: redactedGoal
        val secondary = if (clauses.size > 1) clauses.drop(1) else emptyList()

        val constraints = extractConstraints(lower)
        val deadlineHint = extractDeadlineHint(lower)
        val activeUserPrefs = memories
            .filter {
                it.category == MemoryCategory.PREFERENCE ||
                    it.category == MemoryCategory.CONSTRAINT ||
                    it.isPinned
            }
            .map { "${it.title}: ${it.content}".take(140) }
            .distinct()
            .take(5)

        val matchedTools = inferMatchingTools(lower, tools)
        val conflicts = detectConflicts(lower, constraints, memories)
        val missingInfo = detectMissingInfo(lower, matchedTools)
        val unsupportedCapabilities = detectUnsupportedCapabilities(lower, tools, permissions)

        val ambiguitySeverity = when {
            redactedGoal.isBlank() -> AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED
            conflicts.isNotEmpty() -> AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED
            isPronounOnlyOrUnderspecifiedAction(lower, matchedTools) -> AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED
            missingInfo.any { it.startsWith("Target ") || it.startsWith("Missing destination") } ->
                AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED
            missingInfo.isNotEmpty() -> AmbiguitySeverity.LOW_SAFE_DEFAULT
            else -> AmbiguitySeverity.NONE
        }

        val clarificationQuestion = buildClarificationQuestion(
            rawGoal = redactedGoal,
            conflicts = conflicts,
            missingInfo = missingInfo,
            ambiguitySeverity = ambiguitySeverity
        )

        val estimatedRisk = computeEstimatedRisk(lower, matchedTools)
        val requiresApproval = estimatedRisk.requiresApprovalByDefault ||
            matchedTools.any { it.requiresUserConfirmation } ||
            lower.contains("delete") || lower.contains("uninstall") || lower.contains("remove")

        val complexity = when {
            conflicts.isNotEmpty() || secondary.size >= 2 || matchedTools.size >= 3 ||
                estimatedRisk == ToolRiskLevel.HIGH || estimatedRisk == ToolRiskLevel.CRITICAL -> GoalComplexity.COMPLEX
            secondary.isNotEmpty() || matchedTools.size == 2 || constraints.isNotEmpty() ||
                missingInfo.isNotEmpty() -> GoalComplexity.MODERATE
            else -> GoalComplexity.SIMPLE
        }

        val expectedOutcome = buildExpectedOutcome(primary, secondary, matchedTools)
        val supportsFastPath = complexity == GoalComplexity.SIMPLE &&
            ambiguitySeverity == AmbiguitySeverity.NONE &&
            conflicts.isEmpty() &&
            matchedTools.isNotEmpty() &&
            unsupportedCapabilities.isEmpty()

        val requiredCapabilities = (matchedTools.flatMap { it.requiredPermissionIds } +
            matchedTools.map { "tool:${it.id}" }).distinct()

        return StructuredGoal(
            rawGoal = redactedGoal,
            primaryObjective = primary,
            secondaryObjectives = secondary,
            constraints = constraints,
            userPreferences = activeUserPrefs,
            deadlineHint = deadlineHint,
            expectedOutcome = expectedOutcome,
            complexity = complexity,
            requiredCapabilities = requiredCapabilities,
            missingInformation = missingInfo + unsupportedCapabilities,
            conflictingInstructions = conflicts,
            ambiguitySeverity = ambiguitySeverity,
            clarificationQuestion = clarificationQuestion,
            estimatedRisk = estimatedRisk,
            requiresApprovalLikely = requiresApproval,
            supportsLocalFastPath = supportsFastPath,
            memoryConstraintsApplied = activeUserPrefs
        )
    }

    private fun splitClauses(goal: String): List<String> {
        if (goal.isBlank()) return emptyList()
        return goal.split(Regex("""(?i)(?:\s*;\s*|\s*,\s*then\s+|\s+\bthen\b\s+|\s+\band\s+also\b\s+|\s+and\s+(?=(?:check|open|list|show|pause|play|next|find|clean|organize|create|delete|copy|save|export|send|search|summarize|inspect|verify)\b))"""))
            .map { it.trim().trimEnd('.', ',') }
            .filter { it.isNotEmpty() }
    }

    private fun extractConstraints(lower: String): List<String> {
        val out = mutableListOf<String>()
        if (Regex("""\b(without deleting|do not delete|don't delete|never delete|keep existing|read[\s-]?only)\b""").containsMatchIn(lower)) {
            out += "Preserve existing data (no destructive deletes)"
        }
        if (Regex("""\b(without opening|don't open|do not open|no browser)\b""").containsMatchIn(lower)) {
            out += "Do not launch external apps/browser"
        }
        if (Regex("""\b(offline|local only|without internet|no network)\b""").containsMatchIn(lower)) {
            out += "Prefer local/offline execution"
        }
        if (Regex("""\b(brief|short|concise|summary only)\b""").containsMatchIn(lower)) {
            out += "Concise output preference"
        }
        if (Regex("""\b(only|strictly)\b""").containsMatchIn(lower) && out.isEmpty()) {
            out += "Scoped execution constraint detected"
        }
        return out
    }

    private fun extractDeadlineHint(lower: String): String? {
        val patterns = listOf(
            Regex("""\b(every\s+(?:morning|evening|night|day|hour|week|monday|tuesday|wednesday|thursday|friday|saturday|sunday))\b"""),
            Regex("""\b(daily|hourly|weekly|tomorrow|tonight|this evening|right now|immediately)\b"""),
            Regex("""\b(in\s+\d+\s+(?:minute|minutes|hour|hours|day|days))\b"""),
            Regex("""\b(before\s+\d{1,2}(?::\d{2})?\s*(?:am|pm)?)\b""")
        )
        return patterns.firstNotNullOfOrNull { it.find(lower)?.value }
    }

    internal fun inferMatchingTools(lower: String, tools: List<ToolDefinition>): List<ToolDefinition> {
        if (com.example.agent.AgentPlanner.shouldAnswerDirectlyWithoutTools(lower)) {
            return emptyList()
        }
        val matches = linkedSetOf<ToolDefinition>()
        fun addById(id: String) {
            tools.find { it.id == id }?.let { matches += it }
        }

        val isDeviceQuery = Regex("""\b(my|check|show|get|current|remaining|free|level|percentage|percent|status|diagnostic|device\s+info)\b""")
            .containsMatchIn(lower)
        if ((lower.contains("battery") || lower.contains("storage") || lower.contains("ram") || lower.contains("network") || lower.contains("wifi status")) && isDeviceQuery ||
            lower.contains("diagnostic") || lower.contains("device info")
        ) {
            addById("device_info")
        }
        if (lower.contains("list apps") || lower.contains("installed apps") || lower.contains("what apps")) {
            addById("list_installed_apps")
        }
        if (lower.contains("open app") || lower.contains("launch ") ||
            (lower.contains("open ") && !lower.contains("setting") && !lower.contains("http") && !lower.contains("browser") && !lower.contains("file"))
        ) {
            if (!lower.contains("wifi") && !lower.contains("bluetooth") && !lower.contains("display") && !lower.contains("settings")) {
                addById("app_control")
            }
        }
        val isFileRequest = Regex("""\b(file|files|folder|directory|saf|duplicate|create_text|read_text|write_text)\b""")
            .containsMatchIn(lower)
        if (lower.contains("http://") || lower.contains("https://") || lower.contains("browser") ||
            (!isFileRequest && Regex("""\b(search\s+the\s+web|search\s+online|web\s+search|google\s+)\b""").containsMatchIn(lower)) ||
            (!isFileRequest && lower.startsWith("search ") && !lower.contains("file") && !lower.contains("folder"))
        ) {
            addById("browser_control")
        }
        if (lower.contains("setting") || lower.contains("wifi") || lower.contains("bluetooth") ||
            lower.contains("brightness") || lower.contains("sound") || lower.contains("security") ||
            lower.contains("storage settings")
        ) {
            addById("system_settings")
        }
        if (lower.contains("music") || lower.contains("media") || Regex("""\b(play|pause)\s+(music|media|song|track|audio)\b""").containsMatchIn(lower) ||
            lower.contains("next track") || lower.contains("previous track") || lower.contains("song")
        ) {
            addById("media_control")
        }
        if (isFileRequest || lower.contains("download") || lower.contains("export") ||
            Regex("""\b(save|write|read|create|open|delete|rename|copy)\s+(?:a\s+|the\s+)?(document|report)\b""").containsMatchIn(lower)
        ) {
            addById("file_management")
        }
        if (lower.contains("clipboard") || lower.contains("paste") ||
            Regex("""\bcopy\s+(?:this|that|the\s+text|to\s+clipboard)\b""").containsMatchIn(lower)
        ) {
            addById("clipboard")
        }
        if (lower.contains("notification") || lower.contains("notify") || lower.contains("alert me")) {
            addById("notifications")
        }
        if (lower.contains("shizuku")) {
            addById("shizuku_status")
        }
        if (lower.contains("tap ") || lower.contains("click screen") || lower.contains("accessibility")) {
            addById("ui_automation")
        }
        if (listOf("alarm", "wake me", "timer", "calendar", "event", "maps", "directions", "navigate to", "camera", "take photo", "take a photo", "compose email", "draft email", "compose sms", "whatsapp", "dial ", "share ", "create note", "save note").any { lower.contains(it) }) {
            addById("device_actions")
        }
        return matches.toList()
    }

    private fun detectConflicts(
        lower: String,
        constraints: List<String>,
        memories: List<MemoryRecord>
    ): List<String> {
        val conflicts = mutableListOf<String>()

        // Contradictory delete + preserve instructions
        val asksDelete = Regex("""\b(delete|remove|wipe|erase)\b""").containsMatchIn(lower)
        val asksPreserve = constraints.any { it.contains("no destructive deletes", ignoreCase = true) }
        if (asksDelete && asksPreserve) {
            conflicts += "Goal asks to delete/remove items while also constraining against deletion."
        }

        // Contradictory media actions
        if (Regex("""\bplay\b""").containsMatchIn(lower) && Regex("""\bpause\b""").containsMatchIn(lower)) {
            conflicts += "Goal requests both playing and pausing media simultaneously."
        }

        // Contradictory online + offline constraints
        val wantsWeb = lower.contains("search ") || lower.contains("http://") || lower.contains("https://")
        val wantsOffline = constraints.any { it.contains("offline", ignoreCase = true) }
        if (wantsWeb && wantsOffline) {
            conflicts += "Goal asks for online web/search while also specifying offline-only execution."
        }

        // Check memory constraints (e.g., "Never delete downloads" or "Never open X")
        memories
            .filter { it.category == MemoryCategory.PREFERENCE || it.category == MemoryCategory.CONSTRAINT }
            .forEach { mem ->
                val memLower = mem.content.lowercase()
                if ((memLower.contains("never delete") || memLower.contains("don't delete")) && asksDelete) {
                    conflicts += "Conflicts with stored user preference (${mem.title}): ${mem.content.take(80)}"
                }
                if (memLower.contains("never auto-run") && lower.contains("automatically")) {
                    conflicts += "Conflicts with stored preference requiring confirmation (${mem.title})."
                }
            }

        return conflicts.distinct()
    }

    private fun detectMissingInfo(lower: String, matchedTools: List<ToolDefinition>): List<String> {
        val missing = mutableListOf<String>()
        if (matchedTools.any { it.id == "app_control" }) {
            val genericOnly = Regex("""^(open|launch|start)\s+(the\s+)?(app|it|that|this|application)\.?$""").matches(lower)
            if (genericOnly) missing += "Target app name is missing."
        }
        if (matchedTools.any { it.id == "browser_control" }) {
            val genericOnly = Regex("""^(open|search|browse|look up)\s+(it|that|this|the web|browser|url)\.?$""").matches(lower)
            if (genericOnly) missing += "Missing destination URL or search query."
        }
        if (matchedTools.any { it.id == "file_management" } &&
            Regex("""\b(delete|remove|rename|move)\b""").containsMatchIn(lower) &&
            !Regex("""\b(duplicate|temp|cache|report|summary|downloads|documents)\b""").containsMatchIn(lower) &&
            !lower.contains(".")
        ) {
            missing += "Target file or folder criteria is underspecified for modification."
        }
        if (Regex("""\b(send|email|text|message|call)\b""").containsMatchIn(lower)) {
            missing += "NOVA does not send third-party messages/calls autonomously without an explicit safe intent target."
        }
        return missing.distinct()
    }

    private fun detectUnsupportedCapabilities(
        lower: String,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState>
    ): List<String> {
        val issues = mutableListOf<String>()
        if (Regex("""\b(root|adb shell|su |flash|reboot recovery|terminal command|run bash)\b""").containsMatchIn(lower)) {
            issues += "Arbitrary shell/root execution is permanently blocked by NOVA security policy."
        }
        if (Regex("""\b(read all sms|read call log|intercept notifications from whatsapp|spy)\b""").containsMatchIn(lower)) {
            issues += "Prohibited/Play-restricted background SMS, Call Log, or third-party notification interception is disabled."
        }
        if (lower.contains("file") || lower.contains("download") || lower.contains("saf") || lower.contains("document")) {
            val safGranted = permissions.find { it.type.id == "file_access" }?.status == PermissionStatus.GRANTED
            if (permissions.isNotEmpty() && !safGranted) {
                issues += "SAF working folder has not been selected yet in Tools, Settings, or Permissions."
            }
        }
        val activeIds = tools.map { it.id }.toSet()
        if (lower.contains("clipboard") && "clipboard" !in activeIds) {
            // Clipboard handler comes in Phase 7; check gracefully
            issues += "Clipboard tool is not registered in this configuration."
        }
        return issues
    }

    private fun isPronounOnlyOrUnderspecifiedAction(lower: String, matchedTools: List<ToolDefinition>): Boolean {
        if (lower.length < 4) return true
        val ambiguousVague = Regex("""^(do it|run it|handle this|fix it|open it|delete it|clean it|help me with that|check that)\.?$""")
        if (ambiguousVague.matches(lower)) return true
        if (matchedTools.isEmpty() && lower.split(Regex("""\s+""")).size <= 2 &&
            Regex("""^(it|that|this|stuff|things|everything|nothing)\b""").containsMatchIn(lower)
        ) {
            return true
        }
        return false
    }

    private fun buildClarificationQuestion(
        rawGoal: String,
        conflicts: List<String>,
        missingInfo: List<String>,
        ambiguitySeverity: AmbiguitySeverity
    ): String? {
        if (ambiguitySeverity != AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED) return null
        return when {
            conflicts.isNotEmpty() ->
                "Your request contains conflicting instructions (${conflicts.first()}). Which behavior should take priority?"
            missingInfo.isNotEmpty() ->
                "Before NOVA proceeds with \"${rawGoal.take(60)}\", please specify: ${missingInfo.first()}"
            else ->
                "Your request is ambiguous. What specific app, file, setting, or check should NOVA perform?"
        }
    }

    private fun computeEstimatedRisk(lower: String, matchedTools: List<ToolDefinition>): ToolRiskLevel {
        if (Regex("""\b(delete|erase|wipe|uninstall|clear all)\b""").containsMatchIn(lower)) {
            return ToolRiskLevel.HIGH
        }
        return matchedTools.maxByOrNull { it.riskLevel.ordinal }?.riskLevel ?: ToolRiskLevel.LOW
    }

    private fun buildExpectedOutcome(
        primary: String,
        secondary: List<String>,
        matchedTools: List<ToolDefinition>
    ): String {
        val toolSummary = if (matchedTools.isEmpty()) "compatible registered tool(s)" else matchedTools.joinToString(", ") { it.id }
        return if (secondary.isEmpty()) {
            "Complete \"$primary\" via $toolSummary with verified output."
        } else {
            "Complete \"$primary\" plus ${secondary.size} follow-up objective(s) via $toolSummary with verified output."
        }
    }
}
