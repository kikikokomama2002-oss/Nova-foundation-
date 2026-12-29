package com.example.skydiving

import com.example.ai.AiProviderFactory
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.repository.CredentialRepository
import org.json.JSONObject
import java.util.UUID

/**
 * Optional LLM-backed planner hook for ambiguous/multi-step natural-language voice commands.
 * Abstracted so deterministic tests never require network access.
 */
fun interface SkydivingAiPlanner {
    suspend fun plan(
        utterance: String,
        screen: SkydivingScreenSummary?,
        recentTurns: List<SkydivingTurnRecord>
    ): SkydivingActionPlan?
}

/**
 * Connects [SkydivingAiPlanner] to NOVA's existing configured [AiProviderFactory].
 */
class NovaProviderSkydivingAiPlanner(
    private val providerFactory: AiProviderFactory,
    private val credentialRepository: CredentialRepository,
    private val configProvider: suspend () -> AiProviderConfig
) : SkydivingAiPlanner {
    override suspend fun plan(
        utterance: String,
        screen: SkydivingScreenSummary?,
        recentTurns: List<SkydivingTurnRecord>
    ): SkydivingActionPlan? {
        val config = configProvider()
        val target = runCatching {
            providerFactory.resolveAgentTarget(config, credentialRepository)
        }.getOrNull() ?: return null
        if (target.requiresApiKey && target.apiKey.isNullOrBlank()) return null

        val systemPrompt = """
            You are NOVA SKYDIVING, a strict voice-to-screen command planner.
            Analyze ONLY the user's explicit voice command, the live screen snapshot, and the last 3 turns.
            Never invent actions the user did not ask for.
            If the utterance sounds like unrelated background chatter, return {"action":"ignore"}.
            Return ONLY a single compact JSON object with no markdown:
            - {"action":"click","target":"<label>"} or {"action":"click","index":<1-based int>}
            - {"action":"type","text":"<text>","field":"<optional label>"}
            - {"action":"scroll","direction":"down"|"up"}
            - {"action":"open_app","app":"<app name>"}
            - {"action":"back"|"home"|"recents"|"read_screen"}
            - {"action":"clarify","message":"<short question>"}
            - {"action":"respond","message":"<short answer>"}
            - {"action":"ignore"}
        """.trimIndent()

        val historyText = recentTurns.takeLast(3).joinToString("\n") {
            "User: ${it.userUtterance}\nNOVA: ${it.novaResponse}"
        }
        val userPayload = buildString {
            if (historyText.isNotBlank()) {
                appendLine("Recent context:")
                appendLine(historyText)
                appendLine()
            }
            appendLine(screen?.toPromptContext() ?: "Current screen: unavailable (Accessibility not connected or protected).")
            appendLine()
            append("Voice command: \"$utterance\"")
        }

        val now = System.currentTimeMillis()
        val messages = listOf(
            ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = "skydiving",
                role = ChatRole.SYSTEM,
                content = systemPrompt,
                timestamp = now
            ),
            ChatMessage(
                id = UUID.randomUUID().toString(),
                conversationId = "skydiving",
                role = ChatRole.USER,
                content = userPayload,
                timestamp = now
            )
        )

        val result = runCatching {
            target.provider.completeChat(
                config = target.effectiveConfig.copy(maxOutputTokens = 220),
                apiKey = target.apiKey,
                messages = messages
            )
        }.getOrNull() ?: return null

        val rawText = (result as? AiStreamEvent.Completed)?.fullText ?: return null
        return parseAiJsonPlan(rawText)
    }

    internal fun parseAiJsonPlan(raw: String): SkydivingActionPlan? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull() ?: return null
        return when (json.optString("action").trim().lowercase()) {
            "click" -> {
                val idx = json.optInt("index", -1).takeIf { it > 0 }
                val target = json.optString("target").trim().takeIf { it.isNotEmpty() }
                val roleHint = json.optString("role").trim().takeIf { it.isNotEmpty() }
                if (idx == null && target == null) null
                else SkydivingCommandEngine.applySafetyClassification(
                    SkydivingActionPlan.ClickElement(targetQuery = target, targetIndex = idx, roleHint = roleHint)
                )
            }
            "toggle" -> {
                val idx = json.optInt("index", -1).takeIf { it > 0 }
                val target = json.optString("target").trim().takeIf { it.isNotEmpty() }
                val desired = json.optBoolean("enabled", true)
                SkydivingActionPlan.ToggleElement(targetQuery = target, targetIndex = idx, desiredChecked = desired)
            }
            "find" -> {
                val target = json.optString("target").trim()
                if (target.isEmpty()) null
                else SkydivingActionPlan.FindElement(
                    targetQuery = target,
                    roleHint = json.optString("role").trim().takeIf { it.isNotEmpty() }
                )
            }
            "type" -> {
                val text = json.optString("text").trim()
                if (text.isEmpty()) null
                else SkydivingActionPlan.TypeText(
                    text = text,
                    fieldQuery = json.optString("field").trim().takeIf { it.isNotEmpty() }
                )
            }
            "scroll" -> {
                val dir = if (json.optString("direction").equals("up", ignoreCase = true)) {
                    ScrollDirection.UP
                } else {
                    ScrollDirection.DOWN
                }
                SkydivingActionPlan.Scroll(dir)
            }
            "open_app" -> {
                val app = json.optString("app").trim()
                if (app.isEmpty()) null else SkydivingActionPlan.OpenApp(app)
            }
            "back" -> SkydivingActionPlan.NavigateBack
            "home" -> SkydivingActionPlan.NavigateHome
            "recents" -> SkydivingActionPlan.NavigateRecents
            "read_screen" -> SkydivingActionPlan.ReadScreen
            "clarify" -> {
                val msg = json.optString("message").trim()
                if (msg.isEmpty()) null else SkydivingActionPlan.Clarify(msg)
            }
            "respond" -> {
                val msg = json.optString("message").trim()
                if (msg.isEmpty()) null else SkydivingActionPlan.RespondOnly(msg)
            }
            "ignore" -> SkydivingActionPlan.RespondOnly("")
            else -> null
        }
    }
}

/**
 * Natural-language voice command interpreter for SKYDIVING.
 * Combines fast deterministic local rules (zero latency, offline-safe, follow-up aware),
 * ambient chatter rejection, consequential-action safety tagging, and optional AI fallback.
 */
class SkydivingCommandEngine(
    private val aiPlanner: SkydivingAiPlanner? = null
) {

    suspend fun interpret(
        rawUtterance: String,
        screen: SkydivingScreenSummary?,
        recentTurns: List<SkydivingTurnRecord>,
        lastActionPlan: SkydivingActionPlan? = null
    ): SkydivingActionPlan? {
        val cleaned = rawUtterance.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return null
        if (isAmbientNoiseOrFiller(cleaned)) return null

        // Strip polite / wake-prefix phrasing ("nova ", "hey nova ", "please ", "can you ").
        val stripped = stripPrefixes(cleaned)
        if (stripped.isEmpty()) return null
        val lower = stripped.lowercase()

        // 1. Session control commands take top priority.
        parseControlCommand(lower)?.let { return it }

        // 2. Follow-up commands referring to the previous action ("do that again", "more").
        if (lower in setOf("scroll more", "more", "keep scrolling", "again", "do that again")) {
            when (lastActionPlan) {
                is SkydivingActionPlan.Scroll -> return lastActionPlan
                else -> if (lower.contains("scroll") || lower == "more") {
                    return SkydivingActionPlan.Scroll(ScrollDirection.DOWN)
                }
            }
        }

        // 3. Global navigation.
        when {
            lower == "back" || lower == "go back" || lower == "navigate back" ->
                return SkydivingActionPlan.NavigateBack
            lower == "home" || lower == "go home" || lower == "home screen" ->
                return SkydivingActionPlan.NavigateHome
            lower in setOf("recents", "recent apps", "open recents", "app switcher") ->
                return SkydivingActionPlan.NavigateRecents
        }

        // 4. Scroll commands.
        if (lower.startsWith("scroll ") || lower.startsWith("swipe ") || lower.startsWith("page ")) {
            val isUp = lower.contains("up") || lower.contains("top") || lower.contains("previous")
            val isDown = lower.contains("down") || lower.contains("bottom") || lower.contains("next")
            if (isUp || isDown) {
                return SkydivingActionPlan.Scroll(if (isUp) ScrollDirection.UP else ScrollDirection.DOWN)
            }
        }

        // 5. Screen reading / inspection.
        if (
            lower.contains("read screen") ||
            lower.contains("what's on my screen") ||
            lower.contains("what is on my screen") ||
            lower.contains("what is currently on my screen") ||
            lower.contains("what's currently on my screen") ||
            lower.contains("describe this screen") ||
            lower.contains("what do you see") ||
            lower == "read this"
        ) {
            return SkydivingActionPlan.ReadScreen
        }

        // 5b. Find / locate an element on screen without tapping it.
        parseFindCommand(stripped)?.let { return it }

        // 5c. Toggle switch/setting on or off safely with current-state check.
        parseToggleCommand(stripped)?.let { return it }

        // 6. Type / enter text commands.
        parseTypeCommand(stripped)?.let { return it }

        // 7. Open app or ordinal list item ("open the second conversation").
        parseOpenAppCommand(stripped, screen)?.let { return it }

        // 8. Click / tap / select element commands (supports ordinals like "second one" and role hints).
        parseClickCommand(stripped)?.let { return applySafetyClassification(it) }

        // 9. Optional AI planner fallback when configured and utterance looks like a deliberate instruction.
        if (aiPlanner != null && looksLikeDirectedInstruction(cleaned, lower)) {
            val aiPlan = aiPlanner.plan(stripped, screen, recentTurns)
            if (aiPlan is SkydivingActionPlan.RespondOnly && aiPlan.message.isBlank()) {
                return null
            }
            if (aiPlan != null) {
                return when (aiPlan) {
                    is SkydivingActionPlan.ClickElement -> applySafetyClassification(aiPlan)
                    else -> aiPlan
                }
            }
        }

        // 10. If utterance directly matches a visible element label (e.g., "Battery", "Search"), allow tap.
        if (screen != null && cleaned.split(' ').size <= 4) {
            val exactVisible = screen.elements.firstOrNull {
                it.isClickable && it.label.equals(stripped, ignoreCase = true)
            }
            if (exactVisible != null) {
                return applySafetyClassification(
                    SkydivingActionPlan.ClickElement(
                        targetQuery = exactVisible.label,
                        targetIndex = exactVisible.index,
                        resolvedNodeId = exactVisible.nodeId
                    )
                )
            }
        }

        // Do not guess or execute arbitrary actions for unrecognized speech.
        return if (looksLikeDirectedInstruction(cleaned, lower)) {
            SkydivingActionPlan.Clarify("I didn't recognize that command yet. Try \"tap\", \"scroll down\", \"type\", \"open\", or \"read screen\".")
        } else {
            null
        }
    }

    private fun parseControlCommand(lower: String): SkydivingActionPlan.ControlSession? = when (lower) {
        "pause", "pause skydiving", "hold on", "wait a second" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.PAUSE)
        "resume", "resume skydiving", "continue", "keep listening" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.RESUME)
        "stop", "stop skydiving", "exit skydiving", "close skydiving", "quit" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.STOP)
        "cancel", "never mind", "nevermind", "abort" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.CANCEL)
        "be quiet", "quiet", "shut up", "stop talking", "stop speaking", "mute" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.INTERRUPT_SPEECH)
        "repeat", "say that again", "repeat that" ->
            SkydivingActionPlan.ControlSession(SkydivingSessionControl.REPEAT_LAST)
        else -> null
    }

    private fun parseTypeCommand(text: String): SkydivingActionPlan.TypeText? {
        val withFieldRegex = Regex(
            """^(?:type|enter|write|input)\s+(.+?)\s+(?:in|into)\s+(?:the\s+)?(.+?)(?:\s+field|\s+box)?$""",
            RegexOption.IGNORE_CASE
        )
        withFieldRegex.matchEntire(text)?.let { match ->
            val value = match.groupValues[1].trim().trim('"')
            val field = match.groupValues[2].trim()
            if (value.isNotEmpty()) {
                return SkydivingActionPlan.TypeText(text = value, fieldQuery = field.ifBlank { null })
            }
        }

        val simpleRegex = Regex("""^(?:type|enter|write|input)\s+(.+)$""", RegexOption.IGNORE_CASE)
        simpleRegex.matchEntire(text)?.let { match ->
            val value = match.groupValues[1].trim().trim('"')
            if (value.isNotEmpty()) {
                return SkydivingActionPlan.TypeText(text = value)
            }
        }
        return null
    }

    private fun parseFindCommand(text: String): SkydivingActionPlan.FindElement? {
        val regex = Regex("""^(?:find|locate|where is|show me)\s+(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE)
        val match = regex.matchEntire(text) ?: return null
        val rawTarget = match.groupValues[1].trim()
        if (rawTarget.isEmpty()) return null
        val (cleanTarget, roleHint) = extractRoleSuffix(rawTarget)
        if (cleanTarget.isEmpty()) return null
        return SkydivingActionPlan.FindElement(targetQuery = cleanTarget, roleHint = roleHint)
    }

    private fun parseToggleCommand(text: String): SkydivingActionPlan.ToggleElement? {
        val turnOffRegex = Regex("""^(?:turn\s+off|switch\s+off|disable)\s+(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE)
        val turnOnRegex = Regex("""^(?:turn\s+on|switch\s+on|enable)\s+(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE)
        val midOffRegex = Regex("""^(?:turn|switch)\s+(?:the\s+)?(.+?)\s+off$""", RegexOption.IGNORE_CASE)
        val midOnRegex = Regex("""^(?:turn|switch)\s+(?:the\s+)?(.+?)\s+on$""", RegexOption.IGNORE_CASE)

        val (target, desired) = when {
            midOffRegex.matches(text) -> midOffRegex.matchEntire(text)!!.groupValues[1].trim() to false
            midOnRegex.matches(text) -> midOnRegex.matchEntire(text)!!.groupValues[1].trim() to true
            turnOffRegex.matches(text) -> turnOffRegex.matchEntire(text)!!.groupValues[1].trim() to false
            turnOnRegex.matches(text) -> turnOnRegex.matchEntire(text)!!.groupValues[1].trim() to true
            else -> return null
        }
        val ordinal = parseOrdinalTarget(target)
        return SkydivingActionPlan.ToggleElement(
            targetQuery = if (ordinal != null) null else target,
            targetIndex = ordinal?.first,
            desiredChecked = desired,
            actionLabel = "${if (desired) "Turn on" else "Turn off"} ${target.ifBlank { "setting" }}"
        )
    }

    private fun parseOpenAppCommand(
        text: String,
        screen: SkydivingScreenSummary?
    ): SkydivingActionPlan? {
        val regex = Regex("""^(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app)?$""", RegexOption.IGNORE_CASE)
        val match = regex.matchEntire(text) ?: return null
        val target = match.groupValues[1].trim()
        if (target.isEmpty()) return null

        // Resolve ordinal references like "open the second conversation" against the live screen.
        parseOrdinalTarget(target)?.let { (ordinal, roleHint) ->
            return SkydivingActionPlan.ClickElement(
                targetIndex = ordinal,
                roleHint = roleHint,
                ordinalInRole = roleHint != null,
                actionLabel = "Open ${roleHint ?: "item"} $ordinal"
            )
        }

        // If the phrase matches a clickable menu/item right on the current screen, prefer tapping it in context.
        val (cleanTarget, roleHint) = extractRoleSuffix(target)
        val screenMatch = screen?.elements?.firstOrNull {
            it.isClickable && (
                it.label.equals(target, ignoreCase = true) ||
                    (cleanTarget.isNotEmpty() && it.label.equals(cleanTarget, ignoreCase = true))
                )
        }
        if (screenMatch != null && !text.lowercase().endsWith(" app")) {
            return applySafetyClassification(
                SkydivingActionPlan.ClickElement(
                    targetQuery = screenMatch.label,
                    targetIndex = screenMatch.index,
                    resolvedNodeId = screenMatch.nodeId,
                    roleHint = roleHint
                )
            )
        }
        return SkydivingActionPlan.OpenApp(target)
    }

    private fun parseClickCommand(text: String): SkydivingActionPlan.ClickElement? {
        val regex = Regex("""^(?:tap|click|press|select|choose|hit)\s+(?:on\s+)?(?:the\s+)?(.+)$""", RegexOption.IGNORE_CASE)
        val match = regex.matchEntire(text) ?: return null
        val rawTarget = match.groupValues[1].trim()
        if (rawTarget.isEmpty()) return null

        parseOrdinalTarget(rawTarget)?.let { (ordinal, roleHint) ->
            return SkydivingActionPlan.ClickElement(
                targetIndex = ordinal,
                roleHint = roleHint,
                ordinalInRole = roleHint != null,
                actionLabel = "Tap ${roleHint ?: "item"} $ordinal"
            )
        }

        val (cleanTarget, roleHint) = extractRoleSuffix(rawTarget)
        if (cleanTarget.isEmpty()) return null
        return SkydivingActionPlan.ClickElement(
            targetQuery = cleanTarget,
            roleHint = roleHint
        )
    }

    private fun extractRoleSuffix(raw: String): Pair<String, String?> {
        val lower = raw.lowercase().trim()
        val roleSuffixes = listOf(
            "button" to "button",
            "icon" to "icon",
            "tab" to "tab",
            "switch" to "switch",
            "toggle" to "toggle",
            "checkbox" to "checkbox",
            "menu" to "menu",
            "field" to "field",
            "box" to "field",
            "conversation" to "conversation",
            "chat" to "conversation",
            "message" to "message",
            "setting" to "switch",
            "option" to "item",
            "result" to "item",
            "item" to "item"
        )
        for ((suffix, role) in roleSuffixes) {
            if (lower.endsWith(" $suffix")) {
                return raw.dropLast(suffix.length + 1).trim() to role
            }
        }
        return raw.trim() to null
    }

    private fun parseOrdinalTarget(target: String): Pair<Int, String?>? {
        val lower = target.lowercase().trim()
        Regex("""^(?:item|number|#)\s*(\d+)$""").matchEntire(lower)?.let { m ->
            return (m.groupValues[1].toIntOrNull() ?: return null) to null
        }
        val roleWords = listOf(
            "conversation" to "conversation",
            "chat" to "conversation",
            "message" to "conversation",
            "result" to "item",
            "option" to "item",
            "item" to "item",
            "tab" to "tab",
            "switch" to "switch",
            "setting" to "switch",
            "toggle" to "switch",
            "button" to "button",
            "icon" to "icon",
            "one" to null
        )
        var detectedRole: String? = null
        var cleaned = lower
        for ((word, role) in roleWords) {
            if (cleaned.endsWith(" $word")) {
                cleaned = cleaned.removeSuffix(" $word").trim()
                detectedRole = role
                break
            }
        }
        val ordinal = ORDINALS[cleaned] ?: return null
        return ordinal to detectedRole
    }

    private fun stripPrefixes(text: String): String {
        var result = text.trim()
        val prefixes = listOf(
            "hey nova", "ok nova", "okay nova", "nova", "please", "can you", "could you", "would you"
        )
        var changed = true
        while (changed) {
            changed = false
            val lower = result.lowercase()
            for (prefix in prefixes) {
                if (lower.startsWith("$prefix ") || lower.startsWith("$prefix,")) {
                    result = result.substring(prefix.length).trimStart(',', ' ')
                    changed = true
                    break
                }
            }
        }
        return result.trim()
    }

    private fun isAmbientNoiseOrFiller(text: String): Boolean {
        val lower = text.lowercase().trim('.', '!', '?', ',')
        if (lower.length <= 1) return true
        if (lower in FILLER_UTTERANCES) return true
        return false
    }

    private fun looksLikeDirectedInstruction(raw: String, strippedLower: String): Boolean {
        if (raw.lowercase().startsWith("nova") || raw.lowercase().startsWith("hey nova") || raw.lowercase().startsWith("ok nova")) {
            return true
        }
        // Very long rambling sentences without an action verb are likely background conversation.
        val wordCount = strippedLower.split(' ').size
        if (wordCount > 14) return false
        return INSTRUCTION_VERBS.any { verb ->
            strippedLower == verb || strippedLower.startsWith("$verb ")
        }
    }

    companion object {
        private val FILLER_UTTERANCES = setOf(
            "um", "uh", "hmm", "hm", "ah", "oh", "yeah", "yep", "no", "nope",
            "okay", "ok", "right", "sure", "thanks", "thank you", "hello", "hi", "hey"
        )

        private val INSTRUCTION_VERBS = setOf(
            "open", "launch", "start", "tap", "click", "press", "select", "choose", "hit",
            "scroll", "swipe", "page", "type", "enter", "write", "input", "search", "find",
            "go", "navigate", "read", "describe", "show", "pause", "resume", "stop", "cancel",
            "repeat", "what", "what's", "where", "how", "help", "delete", "send", "call"
        )

        private val ORDINALS = mapOf(
            "first" to 1, "1st" to 1, "one" to 1, "1" to 1,
            "second" to 2, "2nd" to 2, "two" to 2, "2" to 2,
            "third" to 3, "3rd" to 3, "three" to 3, "3" to 3,
            "fourth" to 4, "4th" to 4, "four" to 4, "4" to 4,
            "fifth" to 5, "5th" to 5, "five" to 5, "5" to 5,
            "sixth" to 6, "6th" to 6, "six" to 6, "6" to 6
        )

        private val CONSEQUENTIAL_KEYWORDS = listOf(
            "send" to "Sending a message or email requires your explicit approval.",
            "pay" to "Making a payment requires your explicit approval.",
            "purchase" to "Completing a purchase requires your explicit approval.",
            "buy" to "Making a purchase requires your explicit approval.",
            "place order" to "Placing an order requires your explicit approval.",
            "checkout" to "Completing checkout requires your explicit approval.",
            "transfer" to "Transferring money or data requires your explicit approval.",
            "delete" to "Deleting content requires your explicit approval.",
            "erase" to "Erasing data requires your explicit approval.",
            "uninstall" to "Uninstalling an app requires your explicit approval.",
            "remove" to "Removing an item requires your explicit approval.",
            "call" to "Placing a phone call requires your explicit approval.",
            "dial" to "Placing a phone call requires your explicit approval.",
            "submit" to "Submitting a form requires your explicit approval.",
            "publish" to "Publishing content requires your explicit approval.",
            "post" to "Posting content requires your explicit approval.",
            "factory reset" to "Resetting a device requires your explicit approval.",
            "confirm payment" to "Confirming payment requires your explicit approval.",
            "إرسال" to "Sending a message or email requires your explicit approval.",
            "حذف" to "Deleting content requires your explicit approval.",
            "دفع" to "Making a payment requires your explicit approval.",
            "enviar" to "Sending a message or email requires your explicit approval.",
            "eliminar" to "Deleting content requires your explicit approval.",
            "pagar" to "Making a payment requires your explicit approval.",
            "envoyer" to "Sending a message or email requires your explicit approval.",
            "supprimer" to "Deleting content requires your explicit approval.",
            "payer" to "Making a payment requires your explicit approval.",
            "senden" to "Sending a message or email requires your explicit approval.",
            "löschen" to "Deleting content requires your explicit approval.",
            "bezahlen" to "Making a payment requires your explicit approval."
        )

        /**
         * Determines whether a tap target represents a consequential / irreversible action
         * requiring explicit user authorization before dispatch.
         */
        fun applySafetyClassification(plan: SkydivingActionPlan.ClickElement): SkydivingActionPlan.ClickElement {
            val label = plan.targetQuery?.lowercase().orEmpty()
            val match = CONSEQUENTIAL_KEYWORDS.firstOrNull { (keyword, _) ->
                if (keyword.all { it.code < 128 }) {
                    Regex("\\b${Regex.escape(keyword)}\\b").containsMatchIn(label)
                } else {
                    label.contains(keyword)
                }
            }
            return if (match != null) {
                plan.copy(
                    isConsequential = true,
                    authorizationReason = match.second
                )
            } else {
                plan
            }
        }
    }
}
