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
 * Compact semantic representation of a visible UI node for voice understanding and indexed follow-ups.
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
    val bounds: NodeBounds = NodeBounds(0, 0, 0, 0)
) {
    fun toCompactLine(): String {
        val flags = buildList {
            if (isEditable) add("input")
            else if (isClickable) add("button")
            if (isScrollable) add("scroll")
            if (isChecked) add("checked")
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
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    fun fingerprint(): String = buildString {
        append(packageName)
        append('|')
        append(activityName.orEmpty())
        append('|')
        elements.take(18).forEach {
            append(it.label.take(24))
            append(':')
            append(it.isChecked)
            append(';')
        }
    }

    fun toPromptContext(maxElements: Int = 28): String = buildString {
        appendLine("Current app: $packageName${activityName?.let { " ($it)" }.orEmpty()}")
        if (isPermissionPrompt) appendLine("Notice: System permission dialog is on screen.")
        if (isDialogOverlay) appendLine("Notice: Modal dialog overlay is visible.")
        if (elements.isEmpty()) {
            appendLine("Visible interactive elements: none detected (screen may be locked, empty, or FLAG_SECURE).")
        } else {
            appendLine("Visible elements (${elements.size} of $totalVisibleNodes nodes):")
            elements.take(maxElements).forEach { appendLine(it.toCompactLine()) }
        }
    }

    fun spokenSummary(maxItems: Int = 6): String {
        if (elements.isEmpty()) {
            return "I don't see readable items on the current screen."
        }
        val appLabel = packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val highlights = elements
            .filter { it.label.isNotBlank() && it.label.length <= 42 }
            .distinctBy { it.label.lowercase() }
            .take(maxItems)
            .joinToString(", ") { it.label }
        return if (highlights.isBlank()) {
            "I see $appLabel open with $totalVisibleNodes elements."
        } else {
            "You are in $appLabel. Visible items include: $highlights."
        }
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
        override val actionLabel: String = targetQuery?.let { "Tap \"$it\"" } ?: "Tap item ${targetIndex ?: ""}".trim(),
        override val isConsequential: Boolean = false,
        override val authorizationReason: String? = null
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
    val executedActionLabel: String? = null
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
