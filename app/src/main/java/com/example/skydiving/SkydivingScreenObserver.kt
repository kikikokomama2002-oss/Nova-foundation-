package com.example.skydiving

import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.UiAutomationDriver
import com.example.automation.UiElementFinder
import com.example.automation.UiNodeMatchResult
import com.example.automation.UiNodeSelector
import com.example.automation.UiScreenSnapshot

/**
 * Result of semantically resolving a voice target against the live accessibility node tree.
 */
sealed interface SkydivingElementResolution {
    data class Resolved(val element: SkydivingUiElement, val matchedBy: String) : SkydivingElementResolution
    data class Ambiguous(val candidates: List<SkydivingUiElement>) : SkydivingElementResolution
    data class NotFound(val reason: String) : SkydivingElementResolution
}

/**
 * Observes the active foreground screen using NOVA's existing [AccessibilityUiAutomationBridge]
 * and [UiScreenSnapshot], builds a compact indexed semantic map, and resolves targets dynamically
 * without relying on hardcoded screen coordinates.
 */
class SkydivingScreenObserver(
    private val driverProvider: () -> UiAutomationDriver?,
    private val ownPackageName: String? = null,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        bridge: AccessibilityUiAutomationBridge,
        ownPackageName: String? = null,
        clockFn: () -> Long = { System.currentTimeMillis() }
    ) : this(
        driverProvider = { bridge.currentDriver() },
        ownPackageName = ownPackageName,
        clockFn = clockFn
    )

    val isAvailable: Boolean
        get() = driverProvider()?.isConnected == true

    suspend fun captureSnapshot(): UiScreenSnapshot? {
        val driver = driverProvider() ?: return null
        if (!driver.isConnected) return null
        return runCatching { driver.captureScreen() }.getOrNull()
    }

    suspend fun observeScreen(): Pair<UiScreenSnapshot?, SkydivingScreenSummary?> {
        val snapshot = captureSnapshot() ?: return null to null
        return snapshot to summarize(snapshot)
    }

    fun summarize(snapshot: UiScreenSnapshot, maxElements: Int = MAX_SUMMARY_ELEMENTS): SkydivingScreenSummary {
        val visibleNodes = snapshot.allNodes.filter { it.isVisible && it.isEnabled }
        val elements = mutableListOf<SkydivingUiElement>()
        val seenKeys = mutableSetOf<String>()

        for (node in visibleNodes) {
            if (elements.size >= maxElements) break
            val rawLabel = extractBestLabel(node) ?: continue
            val role = classifyRole(node)
            val isInteractive = node.isEffectivelyClickable || node.isEffectivelyEditable || node.isScrollable
            // Keep interactive controls and concise meaningful text labels while skipping huge noisy dumps.
            if (!isInteractive && rawLabel.length > MAX_NON_INTERACTIVE_LABEL) continue
            val cleanLabel = rawLabel.replace(Regex("\\s+"), " ").trim().take(MAX_LABEL_LENGTH)
            if (cleanLabel.isEmpty()) continue
            val dedupeKey = "${cleanLabel.lowercase()}|$role|${node.bounds.left / 12}|${node.bounds.top / 12}"
            if (!seenKeys.add(dedupeKey)) continue

            elements.add(
                SkydivingUiElement(
                    index = elements.size + 1,
                    nodeId = node.nodeId,
                    label = cleanLabel,
                    role = role,
                    isClickable = node.isEffectivelyClickable,
                    isEditable = node.isEffectivelyEditable,
                    isScrollable = node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward,
                    isChecked = node.isChecked,
                    resourceIdShort = node.viewIdResourceName?.substringAfterLast('/'),
                    bounds = node.bounds
                )
            )
        }

        return SkydivingScreenSummary(
            packageName = snapshot.packageName,
            activityName = snapshot.activityName,
            elements = elements,
            totalVisibleNodes = visibleNodes.size,
            isPermissionPrompt = snapshot.isPermissionPrompt(ownPackageName = ownPackageName),
            isDialogOverlay = snapshot.isDialogOverlay(),
            capturedAtMs = clockFn()
        )
    }

    /**
     * Resolves a clickable target by 1-based index (e.g., "tap the second one") or semantic label.
     */
    fun resolveClickTarget(
        snapshot: UiScreenSnapshot,
        summary: SkydivingScreenSummary,
        targetQuery: String? = null,
        targetIndex: Int? = null
    ): SkydivingElementResolution {
        if (targetIndex != null) {
            val clickableFirst = summary.elements.firstOrNull { it.index == targetIndex }
            if (clickableFirst != null) {
                return SkydivingElementResolution.Resolved(clickableFirst, "index_$targetIndex")
            }
            return SkydivingElementResolution.NotFound(
                "I couldn't find item $targetIndex on the current screen (${summary.elements.size} visible items)."
            )
        }

        val query = targetQuery?.trim().orEmpty()
        if (query.isEmpty()) {
            return SkydivingElementResolution.NotFound("No target name was provided.")
        }

        // 1. Try NOVA's existing semantic UiElementFinder with exact text first.
        when (
            val exact = UiElementFinder.find(
                snapshot,
                UiNodeSelector(exactText = query, requireClickable = true, allowClickableAncestor = true)
            )
        ) {
            is UiNodeMatchResult.Matched -> {
                val node = exact.candidate.node
                return SkydivingElementResolution.Resolved(
                    element = toUiElement(node, summary),
                    matchedBy = exact.candidate.matchedBy
                )
            }
            is UiNodeMatchResult.Ambiguous -> {
                return SkydivingElementResolution.Ambiguous(
                    exact.candidates.map { toUiElement(it.node, summary) }
                )
            }
            is UiNodeMatchResult.NotFound -> Unit
        }

        // 2. Try semantic substring match on clickable nodes.
        when (
            val partial = UiElementFinder.find(
                snapshot,
                UiNodeSelector(containsText = query, requireClickable = true, allowClickableAncestor = true)
            )
        ) {
            is UiNodeMatchResult.Matched -> {
                val node = partial.candidate.node
                return SkydivingElementResolution.Resolved(
                    element = toUiElement(node, summary),
                    matchedBy = partial.candidate.matchedBy
                )
            }
            is UiNodeMatchResult.Ambiguous -> {
                return SkydivingElementResolution.Ambiguous(
                    partial.candidates.map { toUiElement(it.node, summary) }
                )
            }
            is UiNodeMatchResult.NotFound -> Unit
        }

        // 3. Score against summarized elements using token overlap for natural voice phrases.
        val queryTokens = tokenize(query)
        val scored = summary.elements.mapNotNull { elem ->
            val labelLower = elem.label.lowercase()
            val labelTokens = tokenize(elem.label)
            val overlap = if (queryTokens.isEmpty()) 0.0 else {
                queryTokens.count { qt ->
                    labelTokens.any { lt -> lt == qt || lt.startsWith(qt) || (qt.length >= 4 && lt.contains(qt)) }
                }.toDouble() / queryTokens.size
            }
            val score = when {
                labelLower == query.lowercase() -> 1.0
                labelLower.contains(query.lowercase()) -> 0.85
                overlap >= 0.6 -> 0.72 * overlap
                else -> 0.0
            } + (if (elem.isClickable) 0.08 else 0.0)
            if (score >= 0.45) elem to score else null
        }.sortedByDescending { it.second }

        if (scored.isEmpty()) {
            return SkydivingElementResolution.NotFound("I couldn't find \"$query\" on the current screen.")
        }

        val top = scored.first()
        val close = scored.drop(1).filter { (top.second - it.second) < 0.08 }
        return if (close.isNotEmpty() && top.second < 0.95) {
            SkydivingElementResolution.Ambiguous((listOf(top) + close.take(3)).map { it.first })
        } else {
            SkydivingElementResolution.Resolved(top.first, "semantic_tokens")
        }
    }

    /**
     * Resolves an editable input field dynamically by index, label/hint, focused field, or first visible input.
     */
    fun resolveEditableTarget(
        snapshot: UiScreenSnapshot,
        summary: SkydivingScreenSummary,
        fieldQuery: String? = null,
        fieldIndex: Int? = null
    ): SkydivingElementResolution {
        if (fieldIndex != null) {
            val match = summary.elements.firstOrNull { it.index == fieldIndex && it.isEditable }
                ?: summary.elements.filter { it.isEditable }.getOrNull(fieldIndex - 1)
            return if (match != null) {
                SkydivingElementResolution.Resolved(match, "input_index_$fieldIndex")
            } else {
                SkydivingElementResolution.NotFound("No editable field at index $fieldIndex on this screen.")
            }
        }

        val query = fieldQuery?.trim().orEmpty()
        if (query.isNotEmpty()) {
            val selector = UiNodeSelector(
                containsText = query,
                requireEditable = true
            )
            when (val match = UiElementFinder.find(snapshot, selector)) {
                is UiNodeMatchResult.Matched -> {
                    return SkydivingElementResolution.Resolved(
                        toUiElement(match.candidate.node, summary),
                        match.candidate.matchedBy
                    )
                }
                is UiNodeMatchResult.Ambiguous -> {
                    return SkydivingElementResolution.Ambiguous(match.candidates.map { toUiElement(it.node, summary) })
                }
                is UiNodeMatchResult.NotFound -> {
                    val byHint = UiElementFinder.find(snapshot, UiNodeSelector(hintText = query, requireEditable = true))
                    if (byHint is UiNodeMatchResult.Matched) {
                        return SkydivingElementResolution.Resolved(
                            toUiElement(byHint.candidate.node, summary),
                            byHint.candidate.matchedBy
                        )
                    }
                    val near = UiElementFinder.find(snapshot, UiNodeSelector(nearLabel = query, requireEditable = true))
                    if (near is UiNodeMatchResult.Matched) {
                        return SkydivingElementResolution.Resolved(
                            toUiElement(near.candidate.node, summary),
                            near.candidate.matchedBy
                        )
                    }
                }
            }
        }

        // Prefer focused editable field, then single visible editable field.
        val editableNodes = snapshot.allNodes.filter { it.isVisible && it.isEnabled && it.isEffectivelyEditable }
        val focused = editableNodes.firstOrNull { it.isFocused }
        if (focused != null) {
            return SkydivingElementResolution.Resolved(toUiElement(focused, summary), "focused_input")
        }
        return when (editableNodes.size) {
            0 -> SkydivingElementResolution.NotFound("I don't see an editable text field on the current screen.")
            1 -> SkydivingElementResolution.Resolved(toUiElement(editableNodes.first(), summary), "sole_input")
            else -> SkydivingElementResolution.Ambiguous(editableNodes.take(4).map { toUiElement(it, summary) })
        }
    }

    fun findScrollableNode(snapshot: UiScreenSnapshot): AccessibleNode? =
        UiElementFinder.findFirstScrollable(snapshot)

    private fun extractBestLabel(node: AccessibleNode): String? =
        node.text?.takeIf { it.isNotBlank() && it != "[REDACTED_PASSWORD]" }
            ?: node.contentDescription?.takeIf { it.isNotBlank() && it != "[REDACTED_PASSWORD]" }
            ?: node.hintText?.takeIf { it.isNotBlank() }

    private fun classifyRole(node: AccessibleNode): String = when {
        node.isEffectivelyEditable -> "input"
        node.className.contains("Switch", ignoreCase = true) ||
            node.className.contains("CheckBox", ignoreCase = true) -> "toggle"
        node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward -> "scrollable"
        node.isEffectivelyClickable -> "button"
        else -> "text"
    }

    private fun toUiElement(node: AccessibleNode, summary: SkydivingScreenSummary): SkydivingUiElement {
        summary.elements.firstOrNull { it.nodeId == node.nodeId }?.let { return it }
        return SkydivingUiElement(
            index = 0,
            nodeId = node.nodeId,
            label = extractBestLabel(node)?.take(MAX_LABEL_LENGTH)
                ?: node.viewIdResourceName?.substringAfterLast('/')
                ?: classifyRole(node),
            role = classifyRole(node),
            isClickable = node.isEffectivelyClickable,
            isEditable = node.isEffectivelyEditable,
            isScrollable = node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward,
            isChecked = node.isChecked,
            resourceIdShort = node.viewIdResourceName?.substringAfterLast('/'),
            bounds = node.bounds
        )
    }

    private fun tokenize(text: String): List<String> =
        text.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in STOP_WORDS }

    companion object {
        const val MAX_SUMMARY_ELEMENTS = 36
        private const val MAX_LABEL_LENGTH = 80
        private const val MAX_NON_INTERACTIVE_LABEL = 70
        private val STOP_WORDS = setOf("the", "a", "an", "on", "button", "item", "option", "please")
    }
}
