package com.example.skydiving

import com.example.automation.NodeBounds

/**
 * High-level runtime state for a SKYDIVING voice-controlled screen session.
 */
enum class SkydivingSessionState(val label: String) {
    STOPPED("Stopped"),
    STARTING("Starting…"),
    ACTIVE("Active"),
    LISTENING("Listening"),
    PROCESSING("Understanding"),
    EXECUTING("Executing"),
    SPEAKING("Speaking"),
    PAUSED("Paused"),
    AWAITING_AUTHORIZATION("Approval Needed"),
    BLOCKED("Blocked");

    val isRunning: Boolean
        get() = this != STOPPED

    val isMicActive: Boolean
        get() = this == LISTENING

    fun toMarkVisualState(): SkydivingMarkVisualState = when (this) {
        STOPPED -> SkydivingMarkVisualState.STOPPED
        PAUSED -> SkydivingMarkVisualState.PAUSED
        LISTENING -> SkydivingMarkVisualState.LISTENING
        STARTING, PROCESSING, EXECUTING -> SkydivingMarkVisualState.PROCESSING
        ACTIVE, SPEAKING, AWAITING_AUTHORIZATION, BLOCKED -> SkydivingMarkVisualState.ACTIVE
    }
}

/**
 * Distinct visual modes rendered by the floating SKYDIVING MARK.
 */
enum class SkydivingMarkVisualState(val label: String) {
    ACTIVE("Active"),
    LISTENING("Listening"),
    PROCESSING("Processing"),
    PAUSED("Paused"),
    STOPPED("Stopped")
}

/**
 * Explicit outcome honesty ladder matching NOVA's evidence-gated design.
 * SKYDIVING never upgrades ATTEMPTED or COMPLETED to VERIFIED without screen evidence.
 */
enum class SkydivingVerificationStatus(val label: String) {
    NOT_APPLICABLE("Info"),
    ATTEMPTED("Attempted"),
    COMPLETED("Completed"),
    VERIFIED("Verified"),
    BLOCKED("Blocked"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

/**
 * Live Android capability snapshot for SKYDIVING.
 * Distinguishes Accessibility enabled-in-settings from live binder connection
 * and prevents re-prompting already granted permissions.
 */
data class SkydivingCapabilityStatus(
    val recordAudioGranted: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val accessibilityDeclared: Boolean = false,
    val accessibilityEnabledInSettings: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val notificationsGranted: Boolean = true,
    val speechRecognizerAvailable: Boolean = false,
    val ttsReady: Boolean = false,
    val ttsError: String? = null,
    val aiProviderConfigured: Boolean = false,
    val aiProviderLabel: String = "Local Command Mode"
) {
    val canObserveAndInteract: Boolean
        get() = accessibilityDeclared && accessibilityConnected

    val missingHardBlockers: List<String>
        get() = buildList {
            if (!recordAudioGranted) {
                add("Microphone permission is required for voice commands.")
            }
            if (!speechRecognizerAvailable) {
                add("No Android speech recognition service is available on this device.")
            }
            if (!accessibilityDeclared) {
                add("NOVA AccessibilityService is not registered in this build.")
            } else if (!accessibilityEnabledInSettings) {
                add("Enable \"NOVA UI Automation\" in Android Accessibility Settings to observe and interact with apps.")
            } else if (!accessibilityConnected) {
                add("Accessibility is enabled in Settings, but the live service binder is disconnected.")
            }
        }

    val overlayWarning: String?
        get() = if (!overlayPermissionGranted) {
            "Display-over-other-apps permission is not granted yet. SKYDIVING can still run inside NOVA, or grant overlay access to show the floating mark over other apps."
        } else {
            null
        }

    val canStartVoiceSession: Boolean
        get() = recordAudioGranted
}

/**
 * Explicit quality/freshness status for every screen observation.
 */
enum class SkydivingObservationStatus(val label: String) {
    OBSERVED("Observed"),
    PARTIAL("Partial UI tree"),
    STALE("Stale observation"),
    ACCESSIBILITY_UNAVAILABLE("Accessibility unavailable"),
    TRANSITIONING("Screen transitioning"),
    FAILED("Observation failed")
}

/**
 * Origin of a screen observation.
 */
enum class SkydivingObservationSource(val label: String) {
    ACCESSIBILITY_LIVE("Android Accessibility (Live)"),
    NONE("Unavailable")
}

/**
 * High-level classification of the observed foreground screen.
 */
enum class SkydivingScreenKind(val label: String) {
    NORMAL("Screen"),
    PERMISSION_PROMPT("Permission prompt"),
    DIALOG_OVERLAY("Dialog"),
    LOADING("Loading"),
    EMPTY("Empty"),
    ERROR("Error"),
    SENSITIVE("Sensitive")
}

/**
 * Structured comparison between two consecutive screen observations.
 */
data class SkydivingScreenDiff(
    val screenChanged: Boolean,
    val packageChanged: Boolean = false,
    val activityChanged: Boolean = false,
    val elementsAdded: Int = 0,
    val elementsRemoved: Int = 0,
    val stateChanged: Boolean = false,
    val dialogStateChanged: Boolean = false,
    val summary: String = ""
)

/**
 * Full result returned by [SkydivingScreenObserver.observe].
 * Never fabricates UI elements when Accessibility is unavailable or capture fails.
 */
data class SkydivingObservationResult(
    val snapshot: com.example.automation.UiScreenSnapshot? = null,
    val summary: SkydivingScreenSummary? = null,
    val status: SkydivingObservationStatus,
    val source: SkydivingObservationSource,
    val message: String,
    val changeSequence: Long = 0L,
    val observedAtMs: Long = System.currentTimeMillis()
) {
    val isUsable: Boolean
        get() = snapshot != null && summary != null &&
            (status == SkydivingObservationStatus.OBSERVED || status == SkydivingObservationStatus.PARTIAL)
}

/**
 * Compact semantic representation of a visible UI node for voice understanding,
 * hierarchy context, multilingual matching, and indexed follow-ups.
 */
data class SkydivingUiElement(
    val index: Int,
    val nodeId: String,
    val label: String,
    val role: String,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isChecked: Boolean = false,
    val resourceIdShort: String? = null,
    val bounds: NodeBounds = NodeBounds(0, 0, 0, 0),
    val isEnabled: Boolean = true,
    val isSelected: Boolean = false,
    val isFocused: Boolean = false,
    val isCheckable: Boolean = false,
    val isPassword: Boolean = false,
    val isHeading: Boolean = false,
    val stateDescription: String? = null,
    val depth: Int = 0,
    val parentNodeId: String? = null,
    val labelFromResourceId: Boolean = false
) {
    val isInteractive: Boolean
        get() = isClickable || isEditable || isScrollable || isCheckable

    fun toCompactLine(): String {
        val flags = buildList {
            when {
                isEditable -> add("input")
                role != "text" -> add(role)
                isClickable -> add("button")
            }
            if (isScrollable && role != "scrollable") add("scroll")
            if (isCheckable || role == "switch" || role == "checkbox" || role == "toggle") {
                add(if (isChecked) "checked" else "unchecked")
            } else if (isChecked) {
                add("checked")
            }
            if (isSelected) add("selected")
            if (isFocused) add("focused")
            if (!isEnabled) add("disabled")
            if (isHeading) add("heading")
            stateDescription?.takeIf { it.isNotBlank() && !isPassword }?.let { add("state=${it.take(20)}") }
        }.joinToString(",")
        return if (flags.isNotBlank()) "[$index] $label ($flags)" else "[$index] $label"
    }
}

/**
 * Structured semantic view of the current foreground screen.
 */
data class SkydivingScreenSummary(
    val packageName: String,
    val activityName: String? = null,
    val elements: List<SkydivingUiElement> = emptyList(),
    val totalVisibleNodes: Int = 0,
    val isPermissionPrompt: Boolean = false,
    val isDialogOverlay: Boolean = false,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val windowTitle: String? = null,
    val observationStatus: SkydivingObservationStatus = SkydivingObservationStatus.OBSERVED,
    val observationSource: SkydivingObservationSource = SkydivingObservationSource.ACCESSIBILITY_LIVE,
    val completeness: Float = 1.0f,
    val screenKind: SkydivingScreenKind = SkydivingScreenKind.NORMAL,
    val isLoading: Boolean = false,
    val isEmpty: Boolean = false,
    val isError: Boolean = false,
    val isSensitive: Boolean = false,
    val isTruncated: Boolean = false,
    val isStale: Boolean = false,
    val screenChangeSequence: Long = 0L,
    val changedFromPrevious: Boolean = false,
    val statusDetail: String = ""
) {
    val confidenceLabel: String
        get() = when {
            isStale -> "stale"
            observationStatus == SkydivingObservationStatus.OBSERVED && completeness >= 0.8f -> "high"
            observationStatus == SkydivingObservationStatus.PARTIAL || completeness >= 0.45f -> "partial"
            else -> "low"
        }

    fun fingerprint(): String = buildString {
        append(packageName)
        append('|')
        append(activityName.orEmpty())
        append('|')
        append(windowTitle.orEmpty())
        append('|')
        append(isPermissionPrompt)
        append('|')
        append(isDialogOverlay)
        append('|')
        append(totalVisibleNodes)
        append('|')
        elements.take(36).forEach {
            append(it.role)
            append(':')
            append(it.label.take(28))
            append(':')
            append(it.isEnabled)
            append(':')
            append(it.isChecked)
            append(':')
            append(it.isSelected)
            append(':')
            append(it.isFocused)
            append(':')
            append(it.stateDescription?.take(16).orEmpty())
            append(':')
            append(it.bounds.top / 24)
            append(';')
        }
    }

    fun toPromptContext(maxElements: Int = 28): String = buildString {
        val contextTitle = listOfNotNull(
            packageName.ifBlank { null },
            activityName?.substringAfterLast('.')?.takeIf { it.isNotBlank() },
            windowTitle?.takeIf { it.isNotBlank() }
        ).joinToString(" / ")
        appendLine("Current app: ${contextTitle.ifBlank { "unknown" }}")
        appendLine("Observation: ${observationStatus.label} (source=${observationSource.label}, confidence=$confidenceLabel, completeness=${(completeness * 100).toInt()}%)")
        if (isStale) appendLine("Warning: Observation is stale and should be refreshed before acting.")
        if (isTruncated) appendLine("Notice: UI tree was truncated due to depth/size limits.")
        if (isPermissionPrompt) appendLine("Notice: System permission dialog is on screen.")
        if (isDialogOverlay) appendLine("Notice: Modal dialog overlay is visible.")
        if (isLoading) appendLine("Notice: Loading or transition indicator is visible.")
        if (isEmpty) appendLine("Notice: Screen appears empty.")
        if (isError) appendLine("Notice: Error message or retry state detected.")
        if (isSensitive) appendLine("Notice: Sensitive content redacted for privacy.")
        if (elements.isEmpty()) {
            appendLine("Visible elements: none detected (screen may be locked, empty, transitioning, or FLAG_SECURE).")
        } else {
            appendLine("Visible elements (${elements.size} summarized of $totalVisibleNodes visible nodes):")
            elements.take(maxElements).forEach { elem ->
                val safeLine = if (elem.isPassword) "[${elem.index}] [REDACTED] (input)" else elem.toCompactLine()
                appendLine(safeLine)
            }
        }
    }

    fun spokenSummary(maxItems: Int = 6): String {
        if (isStale) {
            return "My last screen snapshot is out of date. Please refresh or try again."
        }
        if (elements.isEmpty()) {
            return when {
                isLoading -> "The screen appears to be loading right now."
                else -> "I don't see readable items on the current screen."
            }
        }
        val appLabel = windowTitle?.takeIf { it.isNotBlank() }
            ?: packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val highlights = elements
            .filter { !it.isPassword && !it.label.contains("[REDACTED") && it.label.isNotBlank() && it.label.length <= 42 }
            .distinctBy { it.label.lowercase() }
            .take(maxItems)
            .joinToString(", ") { it.label }
        val notices = buildList {
            if (isPermissionPrompt) add("A permission prompt is open.")
            else if (isDialogOverlay) add("A dialog is open.")
            if (isLoading) add("It looks like it's still loading.")
            if (isError) add("An error notice is visible.")
            if (isSensitive) add("Sensitive fields were hidden.")
            if (observationStatus == SkydivingObservationStatus.PARTIAL) add("Only part of the screen could be read.")
        }.joinToString(" ")
        val base = if (highlights.isBlank()) {
            "I see $appLabel open with $totalVisibleNodes visible elements."
        } else {
            "You are in $appLabel. Visible items include: $highlights."
        }
        return if (notices.isBlank()) base else "$base $notices"
    }
}

enum class ScrollDirection {
    DOWN,
    UP
}

enum class SkydivingSessionControl {
    PAUSE,
    RESUME,
    STOP,
    CANCEL,
    INTERRUPT_SPEECH,
    REPEAT_LAST
}

/**
 * Semantic action plan produced from a voice command + live screen context.
 * Never carries hardcoded screen coordinates.
 */
sealed interface SkydivingActionPlan {
    val actionLabel: String
    val isConsequential: Boolean
        get() = false
    val authorizationReason: String?
        get() = null

    data class ClickElement(
        val targetQuery: String? = null,
        val targetIndex: Int? = null,
        val resolvedNodeId: String? = null,
        val roleHint: String? = null,
        val ordinalInRole: Boolean = false,
        override val actionLabel: String = targetQuery?.let { "Tap \"$it\"" } ?: "Tap item ${targetIndex ?: ""}".trim(),
        override val isConsequential: Boolean = false,
        override val authorizationReason: String? = null
    ) : SkydivingActionPlan

    data class ToggleElement(
        val targetQuery: String? = null,
        val targetIndex: Int? = null,
        val desiredChecked: Boolean,
        override val actionLabel: String = "${if (desiredChecked) "Turn on" else "Turn off"} ${targetQuery ?: "setting"}"
    ) : SkydivingActionPlan

    data class FindElement(
        val targetQuery: String,
        val roleHint: String? = null,
        override val actionLabel: String = "Find \"$targetQuery\""
    ) : SkydivingActionPlan

    data class TypeText(
        val text: String,
        val fieldQuery: String? = null,
        val fieldIndex: Int? = null,
        override val actionLabel: String = "Type \"${text.take(36)}\""
    ) : SkydivingActionPlan

    data class Scroll(
        val direction: ScrollDirection,
        override val actionLabel: String = if (direction == ScrollDirection.DOWN) "Scroll down" else "Scroll up"
    ) : SkydivingActionPlan

    data object NavigateBack : SkydivingActionPlan {
        override val actionLabel: String = "Go back"
    }

    data object NavigateHome : SkydivingActionPlan {
        override val actionLabel: String = "Go home"
    }

    data object NavigateRecents : SkydivingActionPlan {
        override val actionLabel: String = "Open recents"
    }

    data class OpenApp(
        val appQuery: String,
        override val actionLabel: String = "Open $appQuery"
    ) : SkydivingActionPlan

    data object ReadScreen : SkydivingActionPlan {
        override val actionLabel: String = "Read screen"
    }

    data class ControlSession(
        val control: SkydivingSessionControl,
        override val actionLabel: String = control.name.lowercase().replace('_', ' ')
    ) : SkydivingActionPlan

    data class RespondOnly(
        val message: String,
        override val actionLabel: String = "Respond"
    ) : SkydivingActionPlan

    data class Clarify(
        val question: String,
        override val actionLabel: String = "Ask clarification"
    ) : SkydivingActionPlan
}

data class SkydivingPendingAuthorization(
    val id: String,
    val commandText: String,
    val actionLabel: String,
    val targetSummary: String,
    val reason: String,
    val plan: SkydivingActionPlan,
    val originPackage: String? = null,
    val originActivity: String? = null,
    val originWindowTitle: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class SkydivingTurnRecord(
    val id: String,
    val userUtterance: String,
    val novaResponse: String,
    val verificationStatus: SkydivingVerificationStatus,
    val actionLabel: String? = null,
    val screenPackage: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class SkydivingCommandOutcome(
    val responseText: String,
    val statusLine: String,
    val verificationStatus: SkydivingVerificationStatus,
    val screenChanged: Boolean = false,
    val afterScreen: SkydivingScreenSummary? = null,
    val executedActionLabel: String? = null,
    val screenDiff: SkydivingScreenDiff? = null,
    val observationStatus: SkydivingObservationStatus? = null
)

/**
 * UI state specifically backing the floating SKYDIVING MARK and connected NOVA RESPONSE AREA.
 */
data class SkydivingOverlayState(
    val isOverlayShowing: Boolean = false,
    val isResponseDismissed: Boolean = false,
    val isResponseExpanded: Boolean = false,
    val markState: SkydivingMarkVisualState = SkydivingMarkVisualState.STOPPED,
    val sessionState: SkydivingSessionState = SkydivingSessionState.STOPPED,
    val statusLine: String = "Idle",
    val responseText: String = "",
    val partialTranscript: String = "",
    val verificationStatus: SkydivingVerificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE,
    val pendingAuthorization: SkydivingPendingAuthorization? = null,
    val blockerMessage: String? = null,
    val micActive: Boolean = false,
    val isSpeaking: Boolean = false
)

/**
 * Master immutable state shared by SkydivingScreen, SkydivingViewModel, and SkydivingOverlayService.
 */
data class SkydivingUiState(
    val sessionState: SkydivingSessionState = SkydivingSessionState.STOPPED,
    val continuousListening: Boolean = true,
    val voiceFeedbackEnabled: Boolean = true,
    val statusLine: String = "Ready to start",
    val responseText: String = "Tap Start SKYDIVING to control your screen with voice commands.",
    val partialTranscript: String = "",
    val lastCommand: String = "",
    val verificationStatus: SkydivingVerificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE,
    val capabilities: SkydivingCapabilityStatus = SkydivingCapabilityStatus(),
    val currentScreen: SkydivingScreenSummary? = null,
    val observationStatus: SkydivingObservationStatus = SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE,
    val observationMessage: String = "No screen observed yet.",
    val pendingAuthorization: SkydivingPendingAuthorization? = null,
    val blockerMessage: String? = null,
    val turns: List<SkydivingTurnRecord> = emptyList(),
    val isResponseDismissed: Boolean = false,
    val isResponseExpanded: Boolean = false,
    val isOverlayShowing: Boolean = false,
    val errorCount: Int = 0
) {
    fun toOverlayState(): SkydivingOverlayState = SkydivingOverlayState(
        isOverlayShowing = isOverlayShowing,
        isResponseDismissed = isResponseDismissed,
        isResponseExpanded = isResponseExpanded,
        markState = sessionState.toMarkVisualState(),
        sessionState = sessionState,
        statusLine = statusLine,
        responseText = responseText,
        partialTranscript = partialTranscript,
        verificationStatus = verificationStatus,
        pendingAuthorization = pendingAuthorization,
        blockerMessage = blockerMessage,
        micActive = sessionState.isMicActive,
        isSpeaking = sessionState == SkydivingSessionState.SPEAKING
    )
}
