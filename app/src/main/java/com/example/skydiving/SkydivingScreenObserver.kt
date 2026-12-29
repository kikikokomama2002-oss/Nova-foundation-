package com.example.skydiving

import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.UiAutomationDriver
import com.example.automation.UiElementFinder
import com.example.automation.UiNodeMatchResult
import com.example.automation.UiNodeSelector
import com.example.automation.UiScreenSnapshot
import kotlinx.coroutines.delay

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
 * and [UiScreenSnapshot], builds a compact indexed semantic map with explicit quality/freshness
 * metadata, redacts sensitive values, supports multilingual semantic matching, and verifies
 * post-action screen transitions with bounded waits.
 */
class SkydivingScreenObserver(
    private val driverProvider: () -> UiAutomationDriver?,
    private val ownPackageName: String? = null,
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val screenChangeSequenceProvider: () -> Long = { 0L }
) {
    constructor(
        bridge: AccessibilityUiAutomationBridge,
        ownPackageName: String? = null,
        clockFn: () -> Long = { System.currentTimeMillis() },
        screenChangeSequenceProvider: () -> Long = { 0L }
    ) : this(
        driverProvider = { bridge.currentDriver() },
        ownPackageName = ownPackageName,
        clockFn = clockFn,
        screenChangeSequenceProvider = screenChangeSequenceProvider
    )

    val isAvailable: Boolean
        get() = driverProvider()?.isConnected == true

    suspend fun captureSnapshot(): UiScreenSnapshot? {
        val driver = driverProvider() ?: return null
        if (!driver.isConnected) return null
        return runCatching { driver.captureScreen() }.getOrNull()
    }

    /**
     * Full structured observation with explicit status, source, completeness, sensitivity,
     * and change detection against [previous].
     */
    suspend fun observe(previous: SkydivingScreenSummary? = null): SkydivingObservationResult {
        val now = clockFn()
        val driver = driverProvider()
        if (driver == null || !driver.isConnected) {
            return SkydivingObservationResult(
                snapshot = null,
                summary = null,
                status = SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE,
                source = SkydivingObservationSource.NONE,
                message = "Accessibility screen observation is unavailable (service disconnected or not enabled).",
                changeSequence = screenChangeSequenceProvider(),
                observedAtMs = now
            )
        }

        val captureOutcome = runCatching { driver.captureScreen() }
        if (captureOutcome.isFailure) {
            val err = captureOutcome.exceptionOrNull()?.message ?: "unknown exception"
            return SkydivingObservationResult(
                snapshot = null,
                summary = null,
                status = SkydivingObservationStatus.FAILED,
                source = SkydivingObservationSource.ACCESSIBILITY_LIVE,
                message = "Screen capture failed: $err",
                changeSequence = screenChangeSequenceProvider(),
                observedAtMs = now
            )
        }

        val snapshot = captureOutcome.getOrNull()
        if (snapshot == null) {
            val reason = driver.lastActionError
                ?: "No active window node tree is available (screen may be locked, protected by FLAG_SECURE, or transitioning)."
            return SkydivingObservationResult(
                snapshot = null,
                summary = null,
                status = SkydivingObservationStatus.FAILED,
                source = SkydivingObservationSource.ACCESSIBILITY_LIVE,
                message = reason,
                changeSequence = screenChangeSequenceProvider(),
                observedAtMs = now
            )
        }

        val liveSeq = maxOf(snapshot.changeSequence, screenChangeSequenceProvider())
        val rawSummary = summarize(
            snapshot = snapshot,
            previous = previous,
            changeSequence = liveSeq
        )
        val status = rawSummary.observationStatus
        val message = rawSummary.statusDetail.ifBlank {
            when (status) {
                SkydivingObservationStatus.OBSERVED ->
                    "Observed ${rawSummary.elements.size} elements on ${rawSummary.packageName}."
                SkydivingObservationStatus.PARTIAL ->
                    "Partial UI tree observed (${rawSummary.elements.size} of ${rawSummary.totalVisibleNodes} nodes)."
                SkydivingObservationStatus.TRANSITIONING ->
                    "Screen appears to be loading or transitioning."
                SkydivingObservationStatus.STALE ->
                    "Observation is stale."
                SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE ->
                    "Accessibility unavailable."
                SkydivingObservationStatus.FAILED ->
                    "Observation failed."
            }
        }
        return SkydivingObservationResult(
            snapshot = snapshot,
            summary = rawSummary,
            status = status,
            source = SkydivingObservationSource.ACCESSIBILITY_LIVE,
            message = message,
            changeSequence = liveSeq,
            observedAtMs = rawSummary.capturedAtMs
        )
    }

    suspend fun observeScreen(): Pair<UiScreenSnapshot?, SkydivingScreenSummary?> {
        val result = observe()
        return result.snapshot to result.summary
    }

    /**
     * Checks whether a cached [summary] is stale due to age or newer Accessibility events.
     */
    fun isStale(summary: SkydivingScreenSummary?): Boolean {
        if (summary == null) return true
        if (summary.isStale) return true
        val currentSeq = screenChangeSequenceProvider()
        if (currentSeq > 0L && summary.screenChangeSequence > 0L && currentSeq != summary.screenChangeSequence) {
            return true
        }
        return (clockFn() - summary.capturedAtMs) > STALE_THRESHOLD_MS
    }

    /**
     * Bounded wait after an action until the screen meaningfully changes or the timeout expires.
     * Avoids endless polling and returns the latest real observation.
     */
    suspend fun awaitTransition(
        before: SkydivingScreenSummary,
        maxWaitMs: Long = DEFAULT_TRANSITION_WAIT_MS,
        pollIntervalMs: Long = DEFAULT_TRANSITION_POLL_MS,
        delayFn: suspend (Long) -> Unit = { ms -> if (ms > 0L) delay(ms) },
        acceptChange: (UiScreenSnapshot, SkydivingScreenSummary, SkydivingScreenDiff) -> Boolean = { _, _, diff ->
            diff.screenChanged
        }
    ): Pair<SkydivingObservationResult, SkydivingScreenDiff> {
        var elapsed = 0L
        var latest = observe(previous = before)
        var latestDiff = diffScreens(before, latest.summary)

        while (elapsed < maxWaitMs) {
            val snap = latest.snapshot
            val sum = latest.summary
            if (latest.status == SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE) {
                return latest to latestDiff
            }
            if (snap != null && sum != null &&
                latest.status != SkydivingObservationStatus.TRANSITIONING &&
                acceptChange(snap, sum, latestDiff)
            ) {
                return latest to latestDiff
            }
            val wait = pollIntervalMs.coerceAtMost((maxWaitMs - elapsed).coerceAtLeast(0L))
            if (wait <= 0L) break
            delayFn(wait)
            elapsed += wait
            latest = observe(previous = before)
            latestDiff = diffScreens(before, latest.summary)
        }
        return latest to latestDiff
    }

    /**
     * Compares two screen observations to verify whether a meaningful UI change occurred.
     */
    fun diffScreens(before: SkydivingScreenSummary?, after: SkydivingScreenSummary?): SkydivingScreenDiff {
        if (before == null || after == null) {
            return SkydivingScreenDiff(
                screenChanged = false,
                summary = if (after == null) "After-action observation unavailable." else "No baseline observation."
            )
        }
        val packageChanged = before.packageName != after.packageName
        val activityChanged = !before.activityName.isNullOrBlank() &&
            !after.activityName.isNullOrBlank() &&
            before.activityName != after.activityName
        val dialogStateChanged = before.isDialogOverlay != after.isDialogOverlay ||
            before.isPermissionPrompt != after.isPermissionPrompt

        val beforeKeys = before.elements.map { "${it.role}|${it.label.lowercase()}" }.toSet()
        val afterKeys = after.elements.map { "${it.role}|${it.label.lowercase()}" }.toSet()
        val added = (afterKeys - beforeKeys).size
        val removed = (beforeKeys - afterKeys).size

        val beforeStates = before.elements.associateBy(
            { "${it.role}|${it.label.lowercase()}|${it.resourceIdShort.orEmpty()}" },
            { "${it.isEnabled}|${it.isChecked}|${it.isSelected}|${it.isFocused}|${it.stateDescription.orEmpty()}" }
        )
        val stateChanged = after.elements.any { elem ->
            val key = "${elem.role}|${elem.label.lowercase()}|${elem.resourceIdShort.orEmpty()}"
            val oldState = beforeStates[key]
            oldState != null && oldState != "${elem.isEnabled}|${elem.isChecked}|${elem.isSelected}|${elem.isFocused}|${elem.stateDescription.orEmpty()}"
        }
        val fingerprintChanged = before.fingerprint() != after.fingerprint()
        val screenChanged = packageChanged || activityChanged || dialogStateChanged ||
            added > 0 || removed > 0 || stateChanged || fingerprintChanged

        val summary = buildList {
            if (packageChanged) add("app changed to ${after.packageName.substringAfterLast('.')}")
            if (activityChanged) add("screen changed")
            if (dialogStateChanged) add(if (after.isDialogOverlay || after.isPermissionPrompt) "dialog opened" else "dialog closed")
            if (added > 0) add("+$added elements")
            if (removed > 0) add("-$removed elements")
            if (stateChanged) add("control state changed")
            if (isEmpty() && fingerprintChanged) add("layout shifted")
            if (isEmpty()) add("no visible change")
        }.joinToString(", ")

        return SkydivingScreenDiff(
            screenChanged = screenChanged,
            packageChanged = packageChanged,
            activityChanged = activityChanged,
            elementsAdded = added,
            elementsRemoved = removed,
            stateChanged = stateChanged,
            dialogStateChanged = dialogStateChanged,
            summary = summary
        )
    }

    fun summarize(
        snapshot: UiScreenSnapshot,
        maxElements: Int = MAX_SUMMARY_ELEMENTS,
        previous: SkydivingScreenSummary? = null,
        changeSequence: Long = snapshot.changeSequence
    ): SkydivingScreenSummary {
        val visibleNodes = snapshot.allNodes.filter { it.isVisible }
        val elements = mutableListOf<SkydivingUiElement>()
        val seenKeys = mutableSetOf<String>()
        var hasPasswordField = visibleNodes.any { it.isPassword }
        var hasSensitiveContextText = visibleNodes.any { n ->
            val raw = listOfNotNull(n.text, n.contentDescription, n.hintText)
                .joinToString(" ")
                .lowercase()
            SENSITIVE_CONTEXT_KEYWORDS.any { raw.contains(it) }
        }
        var hasLoadingIndicator = false
        var hasErrorCue = false
        var hasEmptyCue = false
        var hasAnyScrollable = false
        var skippedUnlabeledInteractive = 0

        for (node in visibleNodes) {
            val classLower = node.className.lowercase()
            if (classLower.contains("progressbar") || classLower.contains("swiperefresh")) {
                hasLoadingIndicator = true
            }
            if (node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward) {
                hasAnyScrollable = true
            }

            val role = classifyRole(node)
            val isInteractive = node.isEffectivelyClickable ||
                node.isEffectivelyEditable ||
                node.isScrollable ||
                node.isCheckable

            val rawText = listOfNotNull(node.text, node.contentDescription, node.hintText)
                .joinToString(" ")
                .lowercase()
            if (ERROR_KEYWORDS.any { rawText.contains(it) }) {
                hasErrorCue = true
            }
            if (LOADING_KEYWORDS.any { rawText.contains(it) }) {
                hasLoadingIndicator = true
            }
            if (EMPTY_KEYWORDS.any { rawText.contains(it) }) {
                hasEmptyCue = true
            }

            if (elements.size >= maxElements) continue

            val (rawLabel, fromResId) = extractBestLabelWithOrigin(node) ?: run {
                if (isInteractive && node.viewIdResourceName.isNullOrBlank()) skippedUnlabeledInteractive++
                continue
            }

            // Keep interactive controls and concise meaningful labels while avoiding noisy text walls.
            if (!isInteractive && !node.isHeading && rawLabel.length > MAX_NON_INTERACTIVE_LABEL) continue

            val redactedLabel = redactSensitiveText(
                raw = rawLabel,
                isPasswordNode = node.isPassword,
                sensitiveScreenContext = hasSensitiveContextText || hasPasswordField
            )
            val cleanLabel = redactedLabel.replace(Regex("\\s+"), " ").trim().take(MAX_LABEL_LENGTH)
            if (cleanLabel.isEmpty()) continue
            if (redactedLabel != rawLabel) {
                hasSensitiveContextText = true
            }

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
                    bounds = node.bounds,
                    isEnabled = node.isEnabled,
                    isSelected = node.isSelected,
                    isFocused = node.isFocused,
                    isCheckable = node.isCheckable,
                    isPassword = node.isPassword || cleanLabel == REDACTED_LABEL,
                    isHeading = node.isHeading,
                    stateDescription = node.stateDescription?.takeIf { !node.isPassword }?.let {
                        redactSensitiveText(it, isPasswordNode = false, sensitiveScreenContext = hasSensitiveContextText)
                    },
                    depth = node.depth,
                    parentNodeId = node.parentNodeId,
                    labelFromResourceId = fromResId
                )
            )
        }

        val isPermissionPrompt = snapshot.isPermissionPrompt(ownPackageName = ownPackageName)
        val isDialogOverlay = snapshot.isDialogOverlay()
        val isSensitive = hasPasswordField || hasSensitiveContextText
        val isEmpty = !hasLoadingIndicator && elements.none { !it.label.contains(REDACTED_LABEL) && it.role != "scrollable" } && visibleNodes.size <= 6
        val isTransitioning = snapshot.packageName.isBlank() ||
            (hasLoadingIndicator && elements.count { it.isInteractive } == 0)

        val completeness = computeCompleteness(
            visibleCount = visibleNodes.size,
            elementCount = elements.size,
            isTruncated = snapshot.isTruncated,
            skippedUnlabeledInteractive = skippedUnlabeledInteractive,
            hasAnyScrollable = hasAnyScrollable
        )

        val observationStatus = when {
            isTransitioning -> SkydivingObservationStatus.TRANSITIONING
            snapshot.isTruncated ||
                visibleNodes.size > maxElements * 3 ||
                (skippedUnlabeledInteractive >= 4 && elements.size < 4) ||
                (visibleNodes.size > 0 && elements.isEmpty()) -> SkydivingObservationStatus.PARTIAL
            else -> SkydivingObservationStatus.OBSERVED
        }

        val screenKind = when {
            isPermissionPrompt -> SkydivingScreenKind.PERMISSION_PROMPT
            isDialogOverlay -> SkydivingScreenKind.DIALOG_OVERLAY
            isTransitioning || hasLoadingIndicator && elements.size <= 2 -> SkydivingScreenKind.LOADING
            hasErrorCue -> SkydivingScreenKind.ERROR
            isEmpty || hasEmptyCue && elements.count { it.isInteractive } <= 2 -> SkydivingScreenKind.EMPTY
            isSensitive -> SkydivingScreenKind.SENSITIVE
            else -> SkydivingScreenKind.NORMAL
        }

        val detail = when (observationStatus) {
            SkydivingObservationStatus.TRANSITIONING ->
                if (snapshot.packageName.isBlank()) "Foreground window package is not yet ready."
                else "Loading indicator visible; waiting for screen content."
            SkydivingObservationStatus.PARTIAL -> when {
                snapshot.isTruncated -> "UI tree truncated (${elements.size} summarized of ${visibleNodes.size} visible nodes)."
                visibleNodes.isNotEmpty() && elements.isEmpty() -> "Nodes present but unreadable (custom canvas or unlabeled views)."
                skippedUnlabeledInteractive >= 4 -> "$skippedUnlabeledInteractive interactive controls lacked accessibility labels."
                else -> "Showing top ${elements.size} of ${visibleNodes.size} visible nodes."
            }
            else -> "Observed ${elements.size} elements on ${snapshot.packageName}."
        }

        val draft = SkydivingScreenSummary(
            packageName = snapshot.packageName,
            activityName = snapshot.activityName,
            elements = elements,
            totalVisibleNodes = visibleNodes.size,
            isPermissionPrompt = isPermissionPrompt,
            isDialogOverlay = isDialogOverlay,
            capturedAtMs = clockFn(),
            windowTitle = snapshot.windowTitle,
            observationStatus = observationStatus,
            observationSource = SkydivingObservationSource.ACCESSIBILITY_LIVE,
            completeness = completeness,
            screenKind = screenKind,
            isLoading = hasLoadingIndicator,
            isEmpty = isEmpty || (hasEmptyCue && elements.count { it.isInteractive } <= 2),
            isError = hasErrorCue,
            isSensitive = isSensitive,
            isTruncated = snapshot.isTruncated,
            isStale = false,
            screenChangeSequence = changeSequence,
            changedFromPrevious = false,
            statusDetail = detail
        )
        val changed = previous != null && diffScreens(previous, draft).screenChanged
        return draft.copy(changedFromPrevious = changed)
    }

    /**
     * Resolves a clickable target by 1-based index (supporting interactive/role-filtered ordering
     * for phrases like "second conversation") or semantic label with multilingual synonym matching.
     */
    fun resolveClickTarget(
        snapshot: UiScreenSnapshot,
        summary: SkydivingScreenSummary,
        targetQuery: String? = null,
        targetIndex: Int? = null,
        roleHint: String? = null,
        ordinalInRole: Boolean = false
    ): SkydivingElementResolution {
        if (targetIndex != null) {
            val pool = when {
                ordinalInRole && roleHint == "conversation" -> {
                    val items = summary.elements.filter { it.isClickable && it.isEnabled && !it.isEditable && it.role !in setOf("tab", "scrollable", "heading") }
                    if (items.size >= targetIndex) items else summary.elements
                }
                ordinalInRole && !roleHint.isNullOrBlank() -> {
                    val roleMatches = summary.elements.filter { it.isEnabled && matchesRoleHint(it, roleHint) }
                    if (roleMatches.isNotEmpty()) roleMatches else summary.elements.filter { it.isClickable && it.isEnabled }
                }
                else -> summary.elements
            }
            val selected = if (ordinalInRole) {
                pool.getOrNull(targetIndex - 1)
            } else {
                summary.elements.firstOrNull { it.index == targetIndex }
            }
            if (selected != null) {
                return SkydivingElementResolution.Resolved(selected, "index_$targetIndex")
            }
            return SkydivingElementResolution.NotFound(
                "I couldn't find item $targetIndex on the current screen (${pool.size} matching items)."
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
                return SkydivingElementResolution.Resolved(
                    element = toUiElement(exact.candidate.node, summary),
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

        // 2. Try semantic substring match on clickable nodes (including stateDescription).
        when (
            val partial = UiElementFinder.find(
                snapshot,
                UiNodeSelector(containsText = query, requireClickable = true, allowClickableAncestor = true)
            )
        ) {
            is UiNodeMatchResult.Matched -> {
                return SkydivingElementResolution.Resolved(
                    element = toUiElement(partial.candidate.node, summary),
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

        // 3. Score against summarized elements using Unicode tokens, multilingual synonyms,
        //    resource IDs, and semantic role hints.
        val queryLower = query.lowercase()
        val queryTokens = tokenize(query)
        val expandedQueryTerms = expandSynonyms(queryTokens)

        val scored = summary.elements.mapNotNull { elem ->
            val labelLower = elem.label.lowercase()
            val resLower = elem.resourceIdShort?.lowercase().orEmpty()
            val labelTokens = tokenize(elem.label) + tokenize(resLower.replace('_', ' '))
            val elemExpanded = expandSynonyms(labelTokens)

            val exactMatch = labelLower == queryLower
            val containsMatch = labelLower.contains(queryLower) || (resLower.isNotBlank() && resLower.contains(queryLower))
            val tokenOverlap = if (queryTokens.isEmpty()) 0.0 else {
                queryTokens.count { qt ->
                    labelTokens.any { lt -> lt == qt || lt.startsWith(qt) || (qt.length >= 3 && lt.contains(qt)) }
                }.toDouble() / queryTokens.size
            }
            val synonymOverlap = if (expandedQueryTerms.isEmpty()) 0.0 else {
                val matched = expandedQueryTerms.count { it in elemExpanded }
                if (matched > 0) (matched.toDouble() / queryTokens.size.coerceAtLeast(1)).coerceAtMost(1.0) else 0.0
            }
            val roleBonus = if (!roleHint.isNullOrBlank() && matchesRoleHint(elem, roleHint)) 0.14 else 0.0
            val interactiveBonus = if (elem.isClickable && elem.isEnabled) 0.08 else 0.0
            val disabledPenalty = if (!elem.isEnabled) -0.15 else 0.0

            val base = when {
                exactMatch -> 1.0
                containsMatch -> 0.85
                tokenOverlap >= 0.5 -> 0.72 * tokenOverlap
                synonymOverlap >= 0.5 -> 0.68 * synonymOverlap
                else -> 0.0
            }
            val score = base + (if (base > 0.0) roleBonus + interactiveBonus + disabledPenalty else 0.0)
            if (score >= 0.45) {
                val how = when {
                    exactMatch -> "exact_label"
                    containsMatch -> "contains_label"
                    tokenOverlap >= 0.5 -> "unicode_tokens"
                    else -> "multilingual_synonym"
                }
                Triple(elem, score, how)
            } else null
        }.sortedByDescending { it.second }

        if (scored.isEmpty()) {
            return SkydivingElementResolution.NotFound("I couldn't find \"$query\" on the current screen.")
        }

        val top = scored.first()
        val close = scored.drop(1).filter { (top.second - it.second) < 0.08 }
        return if (close.isNotEmpty() && top.second < 0.95) {
            SkydivingElementResolution.Ambiguous((listOf(top) + close.take(3)).map { it.first })
        } else {
            SkydivingElementResolution.Resolved(top.first, top.third)
        }
    }

    /**
     * Resolves a switch/checkbox/toggle target for commands like "turn this setting off".
     */
    fun resolveToggleTarget(
        snapshot: UiScreenSnapshot,
        summary: SkydivingScreenSummary,
        targetQuery: String? = null,
        targetIndex: Int? = null
    ): SkydivingElementResolution {
        val normalized = targetQuery?.trim()?.lowercase().orEmpty()
        val toggleElements = summary.elements.filter {
            it.isEnabled && (it.isCheckable || it.role in setOf("switch", "checkbox", "toggle", "radio"))
        }
        if (normalized.isEmpty() || normalized in setOf("this", "it", "this setting", "setting", "switch", "toggle")) {
            return when {
                targetIndex != null -> {
                    val match = summary.elements.firstOrNull { it.index == targetIndex }
                        ?: toggleElements.getOrNull(targetIndex - 1)
                    if (match != null) SkydivingElementResolution.Resolved(match, "toggle_index_$targetIndex")
                    else SkydivingElementResolution.NotFound("No toggle found at item $targetIndex.")
                }
                toggleElements.size == 1 -> SkydivingElementResolution.Resolved(toggleElements.first(), "sole_toggle")
                toggleElements.isEmpty() -> SkydivingElementResolution.NotFound("I don't see a toggle or switch on the current screen.")
                else -> SkydivingElementResolution.Ambiguous(toggleElements.take(4))
            }
        }
        return resolveClickTarget(
            snapshot = snapshot,
            summary = summary,
            targetQuery = targetQuery,
            targetIndex = targetIndex,
            roleHint = "switch"
        )
    }

    /**
     * Resolves an editable input field dynamically by index, label/hint, focused field, or sole visible input.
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

    /**
     * Finds the best matching visible element (interactive or informational) for read-only "find" commands.
     */
    fun findElementForQuery(
        snapshot: UiScreenSnapshot,
        summary: SkydivingScreenSummary,
        targetQuery: String,
        roleHint: String? = null
    ): SkydivingElementResolution = resolveClickTarget(
        snapshot = snapshot,
        summary = summary,
        targetQuery = targetQuery,
        roleHint = roleHint
    )

    fun findScrollableNode(snapshot: UiScreenSnapshot): AccessibleNode? =
        UiElementFinder.findFirstScrollable(snapshot)

    private fun extractBestLabelWithOrigin(node: AccessibleNode): Pair<String, Boolean>? {
        if (node.isPassword) return REDACTED_LABEL to false
        node.text?.takeIf { it.isNotBlank() && it != REDACTED_PASSWORD_TOKEN }?.let { return it to false }
        node.contentDescription?.takeIf { it.isNotBlank() && it != REDACTED_PASSWORD_TOKEN }?.let { return it to false }
        node.hintText?.takeIf { it.isNotBlank() }?.let { return it to false }
        node.stateDescription?.takeIf { it.isNotBlank() && node.isEffectivelyClickable }?.let { return it to false }
        if (node.isEffectivelyClickable || node.isEffectivelyEditable || node.isCheckable) {
            val resShort = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            val readable = humanizeResourceId(resShort)
            if (readable.isNotBlank()) return readable to true
        }
        return null
    }

    private fun humanizeResourceId(resShort: String): String {
        if (resShort.isBlank()) return ""
        val cleaned = resShort
            .replace(Regex("^(?:btn|ic|iv|tv|et|img|action|menu|fab|nav|tab|item|switch|chk|cb)_", RegexOption.IGNORE_CASE), "")
            .replace(Regex("_(?:btn|button|icon|view|container|wrapper|text|label|root|layout)$", RegexOption.IGNORE_CASE), "")
            .replace('_', ' ')
            .replace(Regex("([a-z])([A-Z])"), "$1 $2")
            .trim()
        return if (cleaned.length in 2..32 && !cleaned.equals("root", true) && !cleaned.equals("container", true)) {
            cleaned
        } else {
            ""
        }
    }

    private fun classifyRole(node: AccessibleNode): String {
        val cls = node.className.lowercase()
        val res = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
        return when {
            node.isEffectivelyEditable -> "input"
            cls.contains("switch") || cls.contains("toggleswitch") -> "switch"
            cls.contains("checkbox") -> "checkbox"
            cls.contains("radiobutton") -> "radio"
            node.isCheckable -> "toggle"
            cls.contains("tab") || res.contains("tab") -> "tab"
            cls.contains("menu") || res.contains("menu") -> "menu"
            node.isHeading -> "heading"
            node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward -> "scrollable"
            cls.contains("button") || cls.contains("imagebutton") -> "button"
            cls.contains("imageview") && node.isEffectivelyClickable -> "button"
            cls.contains("imageview") -> "image"
            node.isEffectivelyClickable && node.depth >= 2 && node.parentNodeId != null -> "list_item"
            node.isEffectivelyClickable -> "button"
            else -> "text"
        }
    }

    private fun matchesRoleHint(elem: SkydivingUiElement, roleHint: String): Boolean = when (roleHint.lowercase()) {
        "icon", "button" -> elem.role == "button" || elem.labelFromResourceId || (elem.isClickable && !elem.isEditable)
        "switch", "toggle", "checkbox" -> elem.isCheckable || elem.role in setOf("switch", "checkbox", "toggle", "radio")
        "tab" -> elem.role == "tab"
        "menu" -> elem.role == "menu" || elem.label.contains("more", true) || elem.label.contains("menu", true)
        "input", "field" -> elem.isEditable
        "conversation", "chat", "message", "item" -> elem.isClickable && !elem.isEditable && elem.role !in setOf("tab", "scrollable", "heading")
        else -> true
    }

    private fun computeCompleteness(
        visibleCount: Int,
        elementCount: Int,
        isTruncated: Boolean,
        skippedUnlabeledInteractive: Int,
        hasAnyScrollable: Boolean
    ): Float {
        if (visibleCount <= 0) return 0f
        var score = if (elementCount > 0) 0.9f else 0.2f
        if (isTruncated) score -= 0.28f
        if (skippedUnlabeledInteractive > 0) {
            score -= (skippedUnlabeledInteractive * 0.06f).coerceAtMost(0.30f)
        }
        if (visibleCount > MAX_SUMMARY_ELEMENTS * 2) score -= 0.12f
        if (hasAnyScrollable && elementCount >= 8) score -= 0.04f
        return score.coerceIn(0.0f, 1.0f)
    }

    private fun redactSensitiveText(
        raw: String,
        isPasswordNode: Boolean,
        sensitiveScreenContext: Boolean
    ): String {
        if (isPasswordNode || raw == REDACTED_PASSWORD_TOKEN) return REDACTED_LABEL
        var output = raw
        // Redact credit/debit card-like digit sequences (13-19 digits with optional spaces/dashes).
        output = CARD_NUMBER_REGEX.replace(output, REDACTED_NUMBER_TOKEN)
        // Redact 4-8 digit OTP/PIN/verification codes when sensitive auth context is present.
        if (sensitiveScreenContext || OTP_INLINE_REGEX.containsMatchIn(output)) {
            output = OTP_CODE_REGEX.replace(output, REDACTED_CODE_TOKEN)
        }
        return output
    }

    private fun toUiElement(node: AccessibleNode, summary: SkydivingScreenSummary): SkydivingUiElement {
        summary.elements.firstOrNull { it.nodeId == node.nodeId }?.let { return it }
        val labelPair = extractBestLabelWithOrigin(node)
        val rawLabel = labelPair?.first
            ?: node.viewIdResourceName?.substringAfterLast('/')
            ?: classifyRole(node)
        val clean = redactSensitiveText(rawLabel, node.isPassword, summary.isSensitive).take(MAX_LABEL_LENGTH)
        return SkydivingUiElement(
            index = 0,
            nodeId = node.nodeId,
            label = clean,
            role = classifyRole(node),
            isClickable = node.isEffectivelyClickable,
            isEditable = node.isEffectivelyEditable,
            isScrollable = node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward,
            isChecked = node.isChecked,
            resourceIdShort = node.viewIdResourceName?.substringAfterLast('/'),
            bounds = node.bounds,
            isEnabled = node.isEnabled,
            isSelected = node.isSelected,
            isFocused = node.isFocused,
            isCheckable = node.isCheckable,
            isPassword = node.isPassword || clean == REDACTED_LABEL,
            isHeading = node.isHeading,
            stateDescription = node.stateDescription,
            depth = node.depth,
            parentNodeId = node.parentNodeId,
            labelFromResourceId = labelPair?.second == true
        )
    }

    /**
     * Unicode-aware tokenizer preserving Arabic, CJK, Cyrillic, accented Latin, and other scripts.
     */
    private fun tokenize(text: String): List<String> =
        text.lowercase()
            .replace(NON_WORD_UNICODE_REGEX, " ")
            .split(WHITESPACE_REGEX)
            .filter { it.isNotBlank() && it !in STOP_WORDS }

    private fun expandSynonyms(tokens: List<String>): Set<String> {
        val out = tokens.toMutableSet()
        for (token in tokens) {
            SYNONYM_GROUPS.forEach { group ->
                if (token in group) out.addAll(group)
            }
        }
        return out
    }

    companion object {
        const val MAX_SUMMARY_ELEMENTS = 36
        const val STALE_THRESHOLD_MS = 10_000L
        const val DEFAULT_TRANSITION_WAIT_MS = 900L
        const val DEFAULT_TRANSITION_POLL_MS = 180L
        const val APP_LAUNCH_WAIT_MS = 1_800L
        private const val MAX_LABEL_LENGTH = 80
        private const val MAX_NON_INTERACTIVE_LABEL = 70
        private const val REDACTED_PASSWORD_TOKEN = "[REDACTED_PASSWORD]"
        const val REDACTED_LABEL = "[REDACTED]"
        private const val REDACTED_CODE_TOKEN = "[REDACTED_CODE]"
        private const val REDACTED_NUMBER_TOKEN = "[REDACTED_NUMBER]"

        private val NON_WORD_UNICODE_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val CARD_NUMBER_REGEX = Regex("\\b(?:\\d[ -]*?){13,19}\\b")
        private val OTP_INLINE_REGEX = Regex("(?:otp|code|pin|cvv|verification|passcode|رمز|تحقق|كود|código|code de vérification)", RegexOption.IGNORE_CASE)
        private val OTP_CODE_REGEX = Regex("\\b\\d{4,8}\\b")

        private val STOP_WORDS = setOf(
            "the", "a", "an", "on", "of", "to", "in", "button", "item", "option", "please", "icon",
            "el", "la", "le", "der", "die", "das"
        )

        private val SENSITIVE_CONTEXT_KEYWORDS = listOf(
            "password", "passcode", "one-time", "otp", "verification code", "2fa", "security code",
            "cvv", "card number", "iban", "routing number", "bank account", "pin code",
            "كلمة المرور", "رمز التحقق", "رقم البطاقة",
            "contraseña", "código de verificación", "mot de passe", "passwort"
        )

        private val LOADING_KEYWORDS = listOf(
            "loading", "please wait", "connecting", "refreshing", "syncing",
            "جاري التحميل", "cargando", "chargement", "laden"
        )

        private val ERROR_KEYWORDS = listOf(
            "something went wrong", "try again", "failed to load", "no internet", "error", "unable to",
            "حدث خطأ", "حاول مرة أخرى", "error", "intenta de nuevo", "erreur", "fehler"
        )

        private val EMPTY_KEYWORDS = listOf(
            "no results", "nothing here", "no messages", "no items", "empty",
            "لا توجد نتائج", "sin resultados", "aucun résultat", "keine ergebnisse"
        )

        private val SYNONYM_GROUPS: List<Set<String>> = listOf(
            setOf("search", "find", "lookup", "بحث", "buscar", "rechercher", "suchen"),
            setOf("save", "keep", "حفظ", "guardar", "enregistrer", "sauvegarder", "speichern"),
            setOf("send", "dispatch", "إرسال", "ارسال", "enviar", "envoyer", "senden"),
            setOf("back", "previous", "رجوع", "العودة", "atrás", "retour", "zurück"),
            setOf("close", "dismiss", "إغلاق", "cerrar", "fermer", "schließen"),
            setOf("cancel", "إلغاء", "الغاء", "cancelar", "annuler", "abbrechen"),
            setOf("delete", "remove", "trash", "حذف", "eliminar", "borrar", "supprimer", "löschen"),
            setOf("settings", "preferences", "الإعدادات", "اعدادات", "ajustes", "configuración", "paramètres", "einstellungen"),
            setOf("menu", "more", "options", "القائمة", "المزيد", "menú", "más", "plus", "menü", "mehr"),
            setOf("share", "مشاركة", "compartir", "partager", "teilen"),
            setOf("add", "create", "new", "إضافة", "جديد", "añadir", "nuevo", "ajouter", "nouveau", "hinzufügen", "neu"),
            setOf("edit", "modify", "تعديل", "editar", "modifier", "bearbeiten"),
            setOf("done", "finish", "ok", "confirm", "تم", "موافق", "hecho", "listo", "terminé", "fertig"),
            setOf("next", "continue", "التالي", "siguiente", "suivant", "weiter")
        )
    }
}
