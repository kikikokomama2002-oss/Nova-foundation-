package com.example.skydiving

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.UiAutomationDriver
import com.example.tools.AppDiscoveryEngine
import com.example.tools.AppMatchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Callback allowing the session manager to trigger real Android app launches
 * or use a fake launcher in JVM tests.
 */
fun interface SkydivingAppLauncher {
    suspend fun launchApp(appQuery: String): Pair<Boolean, String>
}

/**
 * Authoritative runtime coordinator for NOVA SKYDIVING.
 *
 * Ties together:
 * - Voice input/output ([SkydivingVoiceController]) with barge-in TTS interruption
 * - Screen observation & semantic resolution ([SkydivingScreenObserver])
 * - Natural-language interpretation ([SkydivingCommandEngine])
 * - Safety authorization gates for consequential actions (send, call, purchase, delete, submit)
 * - Post-action re-observation and honest verification status reporting (attempted vs completed vs verified)
 * - Shared immutable [SkydivingUiState] consumed by both the floating overlay and in-app screen
 */
class SkydivingSessionManager(
    private val observer: SkydivingScreenObserver,
    private val voiceController: SkydivingVoiceController,
    private val commandEngine: SkydivingCommandEngine,
    private val appLauncher: SkydivingAppLauncher,
    private val driverProvider: () -> UiAutomationDriver?,
    private val capabilityProvider: suspend () -> SkydivingCapabilityStatus,
    private val settleFn: suspend (Long) -> Unit = { ms -> if (ms > 0L) delay(ms) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val speechRateProvider: suspend () -> Float = { 1.0f },
    private val languageCodeProvider: suspend () -> String = { "en-US" },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val executionMutex: Mutex = Mutex()
) {
    private val _uiState = MutableStateFlow(SkydivingUiState())
    val uiState: StateFlow<SkydivingUiState> = _uiState.asStateFlow()

    private val _overlayState = MutableStateFlow(SkydivingUiState().toOverlayState())
    val overlayState: StateFlow<SkydivingOverlayState> = _overlayState.asStateFlow()

    private var lastActionPlan: SkydivingActionPlan? = null
    private var lastSpokenMessage: String = ""
    private var consecutiveQuietCycles: Int = 0

    var onStartOverlayRequested: (() -> Unit)? = null
    var onStopOverlayRequested: (() -> Unit)? = null

    private fun updateState(transform: (SkydivingUiState) -> SkydivingUiState) {
        _uiState.update(transform)
        _overlayState.value = _uiState.value.toOverlayState()
    }

    suspend fun refreshCapabilities(): SkydivingCapabilityStatus {
        val status = capabilityProvider()
        updateState { it.copy(capabilities = status) }
        return status
    }

    fun setOverlayShowing(showing: Boolean) {
        updateState { it.copy(isOverlayShowing = showing) }
    }

    fun setContinuousListening(enabled: Boolean) {
        updateState { it.copy(continuousListening = enabled) }
    }

    fun setVoiceFeedbackEnabled(enabled: Boolean) {
        if (!enabled) {
            voiceController.interruptSpeech()
        }
        updateState { it.copy(voiceFeedbackEnabled = enabled) }
    }

    /**
     * Dismisses/minimizes only the NOVA response card underneath the SKYDIVING MARK.
     * Crucially, this does NOT stop SKYDIVING itself.
     */
    fun dismissResponseArea() {
        updateState { it.copy(isResponseDismissed = true, isResponseExpanded = false) }
    }

    fun showResponseArea() {
        updateState { it.copy(isResponseDismissed = false) }
    }

    fun toggleResponseAreaVisibility() {
        updateState {
            it.copy(
                isResponseDismissed = !it.isResponseDismissed,
                isResponseExpanded = if (it.isResponseDismissed) false else it.isResponseExpanded
            )
        }
    }

    fun toggleResponseExpanded() {
        updateState { it.copy(isResponseExpanded = !it.isResponseExpanded, isResponseDismissed = false) }
    }

    /**
     * Starts an explicit user-authorized SKYDIVING session.
     * Does not loop permission prompts; reports exact missing blocker clearly if unavailable.
     */
    suspend fun startSession(launchOverlayIfPermitted: Boolean = true): Boolean {
        consecutiveQuietCycles = 0
        val caps = refreshCapabilities()
        if (!caps.recordAudioGranted) {
            val msg = "Microphone permission is required to start SKYDIVING."
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.BLOCKED,
                    statusLine = "Action blocked",
                    responseText = msg,
                    blockerMessage = msg,
                    verificationStatus = SkydivingVerificationStatus.BLOCKED
                )
            }
            return false
        }

        val initialScreen = if (caps.canObserveAndInteract) {
            observer.observeScreen().second
        } else {
            null
        }

        val accessibilityNote = when {
            caps.canObserveAndInteract -> "SKYDIVING is active. Listening for your command."
            !caps.accessibilityDeclared -> "Voice is ready, but AccessibilityService is missing in this build."
            !caps.accessibilityEnabledInSettings -> "Voice is ready. Enable NOVA UI Automation in Accessibility Settings for screen control."
            else -> "Voice is ready, but Accessibility is enabled and disconnected. Toggle it off/on in Settings."
        }

        updateState {
            it.copy(
                sessionState = SkydivingSessionState.ACTIVE,
                statusLine = if (caps.canObserveAndInteract) "Observing screen…" else "Accessibility unavailable",
                responseText = accessibilityNote,
                blockerMessage = if (caps.canObserveAndInteract) null else accessibilityNote,
                currentScreen = initialScreen,
                pendingAuthorization = null,
                isResponseDismissed = false,
                verificationStatus = if (caps.canObserveAndInteract) {
                    SkydivingVerificationStatus.NOT_APPLICABLE
                } else {
                    SkydivingVerificationStatus.BLOCKED
                }
            )
        }

        if (launchOverlayIfPermitted && caps.overlayPermissionGranted) {
            onStartOverlayRequested?.invoke()
        }

        if (caps.speechRecognizerAvailable) {
            startListeningTurn()
        } else {
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.BLOCKED,
                    statusLine = "Speech recognizer missing",
                    responseText = "No speech recognition service is available on this device.",
                    blockerMessage = "No speech recognition service is available on this device.",
                    verificationStatus = SkydivingVerificationStatus.BLOCKED
                )
            }
        }
        return true
    }

    /**
     * Immediately pauses listening and speaking without tearing down the session or overlay mark.
     */
    fun pauseSession() {
        voiceController.stopListening()
        voiceController.interruptSpeech()
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.PAUSED,
                statusLine = "Paused",
                partialTranscript = "",
                responseText = "SKYDIVING is paused. Tap Resume or the mic when you're ready."
            )
        }
    }

    /**
     * Resumes from PAUSED state and re-observes the foreground screen before accepting actions.
     */
    suspend fun resumeSession() {
        consecutiveQuietCycles = 0
        val screen = if (observer.isAvailable) observer.observeScreen().second else null
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.ACTIVE,
                statusLine = if (screen != null) "Observing screen…" else "Ready",
                currentScreen = screen ?: it.currentScreen,
                blockerMessage = null
            )
        }
        startListeningTurn()
    }

    /**
     * Stops SKYDIVING completely, releases active mic & TTS playback, clears pending authorizations,
     * and hides the floating overlay.
     */
    fun stopSession() {
        voiceController.stopListening()
        voiceController.interruptSpeech()
        consecutiveQuietCycles = 0
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.STOPPED,
                statusLine = "Stopped",
                partialTranscript = "",
                pendingAuthorization = null,
                isOverlayShowing = false,
                responseText = "SKYDIVING stopped.",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
        }
        onStopOverlayRequested?.invoke()
    }

    /**
     * Interrupts NOVA's current spoken TTS response immediately (barge-in).
     */
    fun interruptSpeech() {
        voiceController.interruptSpeech()
        if (_uiState.value.sessionState == SkydivingSessionState.SPEAKING) {
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.ACTIVE,
                    statusLine = "Speech interrupted"
                )
            }
        }
    }

    fun toggleListening() {
        val current = _uiState.value.sessionState
        when {
            current == SkydivingSessionState.SPEAKING -> {
                interruptSpeech()
                startListeningTurn()
            }
            current == SkydivingSessionState.LISTENING -> {
                voiceController.stopListening()
                updateState {
                    it.copy(
                        sessionState = SkydivingSessionState.ACTIVE,
                        statusLine = "Ready",
                        partialTranscript = ""
                    )
                }
            }
            current == SkydivingSessionState.PAUSED -> {
                scope.launch { resumeSession() }
            }
            current == SkydivingSessionState.STOPPED -> {
                scope.launch { startSession() }
            }
            else -> startListeningTurn()
        }
    }

    fun startListeningTurn() {
        val state = _uiState.value
        if (state.sessionState == SkydivingSessionState.STOPPED ||
            state.sessionState == SkydivingSessionState.PAUSED
        ) {
            return
        }
        voiceController.interruptSpeech()
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.LISTENING,
                statusLine = "Listening…",
                partialTranscript = ""
            )
        }
        scope.launch {
            val lang = languageCodeProvider()
            voiceController.startListening(lang) { event ->
                onSpeechEvent(event)
            }
        }
    }

    internal fun onSpeechEvent(event: SkydivingSpeechEvent) {
        when (event) {
            SkydivingSpeechEvent.ReadyForSpeech -> {
                updateState {
                    if (it.sessionState.isRunning && it.sessionState != SkydivingSessionState.PAUSED) {
                        it.copy(sessionState = SkydivingSessionState.LISTENING, statusLine = "Listening…")
                    } else it
                }
            }
            SkydivingSpeechEvent.SpeechStarted -> {
                consecutiveQuietCycles = 0
                updateState {
                    it.copy(sessionState = SkydivingSessionState.LISTENING, statusLine = "Hearing command…")
                }
            }
            is SkydivingSpeechEvent.PartialResult -> {
                updateState { it.copy(partialTranscript = event.text) }
            }
            is SkydivingSpeechEvent.FinalResult -> {
                consecutiveQuietCycles = 0
                updateState { it.copy(partialTranscript = "", lastCommand = event.text) }
                scope.launch {
                    handleVoiceCommand(event.text)
                }
            }
            is SkydivingSpeechEvent.RmsChanged -> Unit
            SkydivingSpeechEvent.Stopped -> {
                if (_uiState.value.sessionState == SkydivingSessionState.LISTENING) {
                    updateState {
                        it.copy(sessionState = SkydivingSessionState.ACTIVE, statusLine = "Ready", partialTranscript = "")
                    }
                }
            }
            is SkydivingSpeechEvent.Error -> {
                if (event.isNoMatchOrTimeout) {
                    consecutiveQuietCycles++
                    val canAutoRetry = _uiState.value.continuousListening &&
                        consecutiveQuietCycles < MAX_QUIET_CYCLES &&
                        _uiState.value.sessionState != SkydivingSessionState.PAUSED &&
                        _uiState.value.sessionState != SkydivingSessionState.STOPPED
                    if (canAutoRetry) {
                        updateState {
                            it.copy(
                                sessionState = SkydivingSessionState.ACTIVE,
                                statusLine = "Listening again…",
                                partialTranscript = ""
                            )
                        }
                        scope.launch {
                            delay(250L)
                            if (_uiState.value.sessionState == SkydivingSessionState.ACTIVE) {
                                startListeningTurn()
                            }
                        }
                    } else {
                        updateState {
                            it.copy(
                                sessionState = SkydivingSessionState.ACTIVE,
                                statusLine = "Standby — tap mic",
                                partialTranscript = "",
                                responseText = "I stopped auto-listening after silence. Tap the mic when you're ready."
                            )
                        }
                    }
                } else {
                    updateState {
                        it.copy(
                            sessionState = SkydivingSessionState.ACTIVE,
                            statusLine = "Voice error",
                            partialTranscript = "",
                            responseText = event.message,
                            verificationStatus = SkydivingVerificationStatus.FAILED,
                            errorCount = it.errorCount + 1
                        )
                    }
                }
            }
        }
    }

    /**
     * Explicit user approval for a paused consequential action (send, call, purchase, delete, submit).
     */
    suspend fun approvePendingAuthorization(): SkydivingCommandOutcome? {
        val pending = _uiState.value.pendingAuthorization ?: return null
        updateState {
            it.copy(
                pendingAuthorization = null,
                sessionState = SkydivingSessionState.EXECUTING,
                statusLine = "Executing approved action…"
            )
        }
        val outcome = executePlan(pending.plan, authorized = true)
        finalizeTurn(pending.commandText, outcome, resumeListening = true)
        return outcome
    }

    fun denyPendingAuthorization() {
        val pending = _uiState.value.pendingAuthorization ?: return
        val outcome = SkydivingCommandOutcome(
            responseText = "Cancelled \"${pending.actionLabel}\". Nothing was executed.",
            statusLine = "Action cancelled",
            verificationStatus = SkydivingVerificationStatus.CANCELLED
        )
        updateState { it.copy(pendingAuthorization = null) }
        finalizeTurn(pending.commandText, outcome, resumeListening = false)
    }

    /**
     * Full voice command pipeline:
     * Understand -> Observe screen -> Safety gate -> Execute -> Settle & Re-observe -> Verify -> Respond & Speak.
     */
    suspend fun handleVoiceCommand(rawUtterance: String): SkydivingCommandOutcome = executionMutex.withLock {
        val utterance = rawUtterance.trim()
        if (utterance.isEmpty()) {
            return@withLock SkydivingCommandOutcome(
                responseText = "",
                statusLine = "Ready",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
        }

        // If awaiting authorization, accept explicit spoken confirmation/denial.
        val pending = _uiState.value.pendingAuthorization
        if (pending != null) {
            val lower = utterance.lowercase()
            if (lower in setOf("approve", "yes", "confirm", "do it", "go ahead", "yes do it")) {
                updateState { it.copy(pendingAuthorization = null, sessionState = SkydivingSessionState.EXECUTING, statusLine = "Executing approved action…") }
                val outcome = executePlan(pending.plan, authorized = true)
                finalizeTurn(utterance, outcome, resumeListening = true)
                return@withLock outcome
            }
            if (lower in setOf("no", "cancel", "deny", "don't", "stop", "abort")) {
                val cancelled = SkydivingCommandOutcome(
                    responseText = "Cancelled \"${pending.actionLabel}\".",
                    statusLine = "Action cancelled",
                    verificationStatus = SkydivingVerificationStatus.CANCELLED
                )
                updateState { it.copy(pendingAuthorization = null) }
                finalizeTurn(utterance, cancelled, resumeListening = true)
                return@withLock cancelled
            }
        }

        updateState {
            it.copy(
                sessionState = SkydivingSessionState.PROCESSING,
                statusLine = "Observing screen…",
                lastCommand = utterance,
                partialTranscript = ""
            )
        }

        val (_, screenSummary) = if (observer.isAvailable) {
            observer.observeScreen()
        } else {
            null to null
        }
        updateState {
            it.copy(
                statusLine = "Understanding command…",
                currentScreen = screenSummary ?: it.currentScreen
            )
        }

        val plan = commandEngine.interpret(
            rawUtterance = utterance,
            screen = screenSummary,
            recentTurns = _uiState.value.turns,
            lastActionPlan = lastActionPlan
        )

        if (plan == null) {
            // Ignored ambient/unrecognized chatter — do not execute anything.
            updateState {
                it.copy(
                    sessionState = if (it.sessionState == SkydivingSessionState.PAUSED) {
                        SkydivingSessionState.PAUSED
                    } else {
                        SkydivingSessionState.ACTIVE
                    },
                    statusLine = "Ignored non-command"
                )
            }
            return@withLock SkydivingCommandOutcome(
                responseText = "",
                statusLine = "Ignored non-command",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
        }

        // Session control plans bypass consequential gate and execute immediately.
        if (plan is SkydivingActionPlan.ControlSession) {
            return@withLock handleControlPlan(plan.control, utterance)
        }

        if (_uiState.value.sessionState == SkydivingSessionState.PAUSED) {
            val pausedOutcome = SkydivingCommandOutcome(
                responseText = "SKYDIVING is paused. Say \"resume\" to continue.",
                statusLine = "Paused",
                verificationStatus = SkydivingVerificationStatus.BLOCKED
            )
            updateState { it.copy(responseText = pausedOutcome.responseText, statusLine = "Paused") }
            return@withLock pausedOutcome
        }

        // Consequential actions require explicit user authorization BEFORE execution.
        if (plan.isConsequential) {
            val auth = SkydivingPendingAuthorization(
                id = UUID.randomUUID().toString(),
                commandText = utterance,
                actionLabel = plan.actionLabel,
                targetSummary = (plan as? SkydivingActionPlan.ClickElement)?.targetQuery
                    ?: plan.actionLabel,
                reason = plan.authorizationReason ?: "This action requires your explicit approval.",
                plan = plan,
                createdAtMs = clockFn()
            )
            val promptText = "${auth.reason} Approve \"${auth.actionLabel}\"?"
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.AWAITING_AUTHORIZATION,
                    statusLine = "Approval needed",
                    responseText = promptText,
                    pendingAuthorization = auth,
                    isResponseDismissed = false,
                    verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
                )
            }
            speakAndMaybeListen(promptText, resumeListening = true)
            return@withLock SkydivingCommandOutcome(
                responseText = promptText,
                statusLine = "Approval needed",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
        }

        updateState {
            it.copy(
                sessionState = SkydivingSessionState.EXECUTING,
                statusLine = "Executing action…"
            )
        }

        val outcome = executePlan(plan, authorized = false)
        lastActionPlan = plan
        finalizeTurn(utterance, outcome, resumeListening = true)
        return@withLock outcome
    }

    private fun handleControlPlan(
        control: SkydivingSessionControl,
        utterance: String
    ): SkydivingCommandOutcome = when (control) {
        SkydivingSessionControl.PAUSE -> {
            pauseSession()
            SkydivingCommandOutcome(
                responseText = "Paused.",
                statusLine = "Paused",
                verificationStatus = SkydivingVerificationStatus.COMPLETED
            )
        }
        SkydivingSessionControl.RESUME -> {
            scope.launch { resumeSession() }
            SkydivingCommandOutcome(
                responseText = "Resuming.",
                statusLine = "Active",
                verificationStatus = SkydivingVerificationStatus.COMPLETED
            )
        }
        SkydivingSessionControl.STOP -> {
            stopSession()
            SkydivingCommandOutcome(
                responseText = "SKYDIVING stopped.",
                statusLine = "Stopped",
                verificationStatus = SkydivingVerificationStatus.COMPLETED
            )
        }
        SkydivingSessionControl.CANCEL -> {
            val hadAuth = _uiState.value.pendingAuthorization != null
            updateState {
                it.copy(
                    pendingAuthorization = null,
                    sessionState = SkydivingSessionState.ACTIVE,
                    statusLine = "Cancelled",
                    responseText = if (hadAuth) "Pending action cancelled." else "Nothing pending to cancel.",
                    verificationStatus = SkydivingVerificationStatus.CANCELLED
                )
            }
            SkydivingCommandOutcome(
                responseText = if (hadAuth) "Pending action cancelled." else "Nothing pending to cancel.",
                statusLine = "Cancelled",
                verificationStatus = SkydivingVerificationStatus.CANCELLED
            )
        }
        SkydivingSessionControl.INTERRUPT_SPEECH -> {
            interruptSpeech()
            SkydivingCommandOutcome(
                responseText = "Okay, listening.",
                statusLine = "Speech interrupted",
                verificationStatus = SkydivingVerificationStatus.COMPLETED
            )
        }
        SkydivingSessionControl.REPEAT_LAST -> {
            val msg = lastSpokenMessage.ifBlank { _uiState.value.responseText }
            val outcome = SkydivingCommandOutcome(
                responseText = msg,
                statusLine = "Repeating response",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
            finalizeTurn(utterance, outcome, resumeListening = true)
            outcome
        }
    }

    private suspend fun executePlan(
        plan: SkydivingActionPlan,
        authorized: Boolean
    ): SkydivingCommandOutcome {
        return when (plan) {
            is SkydivingActionPlan.RespondOnly -> SkydivingCommandOutcome(
                responseText = plan.message,
                statusLine = "Done",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
            is SkydivingActionPlan.Clarify -> SkydivingCommandOutcome(
                responseText = plan.question,
                statusLine = "Clarification needed",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
            is SkydivingActionPlan.ControlSession -> handleControlPlan(plan.control, plan.actionLabel)

            is SkydivingActionPlan.OpenApp -> {
                val (ok, detail) = appLauncher.launchApp(plan.appQuery)
                if (!ok) {
                    return SkydivingCommandOutcome(
                        responseText = detail,
                        statusLine = "Action blocked",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        executedActionLabel = plan.actionLabel
                    )
                }
                settleFn(SETTLE_APP_LAUNCH_MS)
                val after = if (observer.isAvailable) observer.observeScreen().second else null
                val verified = after != null &&
                    (after.packageName.contains(plan.appQuery.lowercase().replace(" ", "")) ||
                        after.elements.any { it.label.contains(plan.appQuery, ignoreCase = true) })
                SkydivingCommandOutcome(
                    responseText = if (verified) {
                        "Opened ${plan.appQuery} and verified it's on screen."
                    } else {
                        detail
                    },
                    statusLine = if (verified) "Action verified." else "Action completed.",
                    verificationStatus = if (verified) {
                        SkydivingVerificationStatus.VERIFIED
                    } else {
                        SkydivingVerificationStatus.COMPLETED
                    },
                    screenChanged = verified,
                    afterScreen = after,
                    executedActionLabel = plan.actionLabel
                )
            }

            SkydivingActionPlan.ReadScreen -> {
                val (_, summary) = observer.observeScreen()
                if (summary == null) {
                    blockedAccessibilityOutcome()
                } else {
                    SkydivingCommandOutcome(
                        responseText = summary.spokenSummary(),
                        statusLine = "Screen observed",
                        verificationStatus = SkydivingVerificationStatus.VERIFIED,
                        afterScreen = summary,
                        executedActionLabel = plan.actionLabel
                    )
                }
            }

            SkydivingActionPlan.NavigateBack -> executeDriverGlobalAction(
                actionName = "NavigateBack",
                invoke = { it.performBack() },
                successLine = "Went back"
            )

            SkydivingActionPlan.NavigateHome -> executeDriverGlobalAction(
                actionName = "NavigateHome",
                invoke = { it.performHome() },
                successLine = "Went home"
            )

            SkydivingActionPlan.NavigateRecents -> executeDriverGlobalAction(
                actionName = "NavigateRecents",
                invoke = { it.performRecents() },
                successLine = "Opened recents"
            )

            is SkydivingActionPlan.Scroll -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val (snapshot, beforeSummary) = observer.observeScreen()
                if (snapshot == null || beforeSummary == null) return blockedAccessibilityOutcome()
                val scrollable = observer.findScrollableNode(snapshot)
                    ?: return SkydivingCommandOutcome(
                        responseText = "Nothing scrollable is visible on this screen.",
                        statusLine = "Action blocked",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel
                    )
                val dispatched = driver.performScroll(scrollable.nodeId, forward = plan.direction == ScrollDirection.DOWN)
                if (!dispatched) {
                    return SkydivingCommandOutcome(
                        responseText = driver.lastActionError ?: "Couldn't scroll this screen.",
                        statusLine = "Action failed",
                        verificationStatus = SkydivingVerificationStatus.FAILED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel
                    )
                }
                settleFn(SETTLE_ACTION_MS)
                val afterSummary = observer.observeScreen().second
                val changed = afterSummary != null && afterSummary.fingerprint() != beforeSummary.fingerprint()
                SkydivingCommandOutcome(
                    responseText = if (changed) {
                        "Scrolled ${plan.direction.name.lowercase()} and observed new content."
                    } else {
                        "Attempted scroll ${plan.direction.name.lowercase()}, but screen content did not change."
                    },
                    statusLine = if (changed) "Action verified." else "Action attempted",
                    verificationStatus = if (changed) {
                        SkydivingVerificationStatus.VERIFIED
                    } else {
                        SkydivingVerificationStatus.ATTEMPTED
                    },
                    screenChanged = changed,
                    afterScreen = afterSummary,
                    executedActionLabel = plan.actionLabel
                )
            }

            is SkydivingActionPlan.ClickElement -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val (snapshot, beforeSummary) = observer.observeScreen()
                if (snapshot == null || beforeSummary == null) return blockedAccessibilityOutcome()

                val resolution = observer.resolveClickTarget(
                    snapshot = snapshot,
                    summary = beforeSummary,
                    targetQuery = plan.targetQuery,
                    targetIndex = plan.targetIndex
                )
                when (resolution) {
                    is SkydivingElementResolution.NotFound -> SkydivingCommandOutcome(
                        responseText = resolution.reason,
                        statusLine = "Target not found",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel
                    )
                    is SkydivingElementResolution.Ambiguous -> {
                        val names = resolution.candidates.take(3).joinToString(", ") {
                            "${it.index}: ${it.label}"
                        }
                        SkydivingCommandOutcome(
                            responseText = "I found multiple matches ($names). Say \"tap the first one\" or a number.",
                            statusLine = "Clarification needed",
                            verificationStatus = SkydivingVerificationStatus.BLOCKED,
                            afterScreen = beforeSummary,
                            executedActionLabel = plan.actionLabel
                        )
                    }
                    is SkydivingElementResolution.Resolved -> {
                        val target = resolution.element
                        // Secondary safety check on the actual resolved on-screen label!
                        val resolvedSafety = SkydivingCommandEngine.applySafetyClassification(
                            plan.copy(targetQuery = target.label)
                        )
                        if (!authorized && resolvedSafety.isConsequential) {
                            val auth = SkydivingPendingAuthorization(
                                id = UUID.randomUUID().toString(),
                                commandText = _uiState.value.lastCommand,
                                actionLabel = "Tap \"${target.label}\"",
                                targetSummary = target.label,
                                reason = resolvedSafety.authorizationReason
                                    ?: "This action requires your explicit approval.",
                                plan = resolvedSafety.copy(resolvedNodeId = target.nodeId),
                                createdAtMs = clockFn()
                            )
                            updateState { it.copy(pendingAuthorization = auth) }
                            return SkydivingCommandOutcome(
                                responseText = "${auth.reason} Approve \"${auth.actionLabel}\"?",
                                statusLine = "Approval needed",
                                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE,
                                afterScreen = beforeSummary
                            )
                        }

                        val dispatched = driver.performClick(target.nodeId)
                        if (!dispatched) {
                            return SkydivingCommandOutcome(
                                responseText = driver.lastActionError ?: "Couldn't tap \"${target.label}\".",
                                statusLine = "Action failed",
                                verificationStatus = SkydivingVerificationStatus.FAILED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel
                            )
                        }
                        settleFn(SETTLE_ACTION_MS)
                        val afterSummary = observer.observeScreen().second
                        val changed = afterSummary != null && afterSummary.fingerprint() != beforeSummary.fingerprint()
                        SkydivingCommandOutcome(
                            responseText = if (changed) {
                                "Tapped \"${target.label}\" and verified screen changed."
                            } else {
                                "Tapped \"${target.label}\", but no visible screen change was confirmed yet."
                            },
                            statusLine = if (changed) "Action verified." else "Action attempted",
                            verificationStatus = if (changed) {
                                SkydivingVerificationStatus.VERIFIED
                            } else {
                                SkydivingVerificationStatus.ATTEMPTED
                            },
                            screenChanged = changed,
                            afterScreen = afterSummary,
                            executedActionLabel = "Tap \"${target.label}\""
                        )
                    }
                }
            }

            is SkydivingActionPlan.TypeText -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val (snapshot, beforeSummary) = observer.observeScreen()
                if (snapshot == null || beforeSummary == null) return blockedAccessibilityOutcome()

                val resolution = observer.resolveEditableTarget(
                    snapshot = snapshot,
                    summary = beforeSummary,
                    fieldQuery = plan.fieldQuery,
                    fieldIndex = plan.fieldIndex
                )
                when (resolution) {
                    is SkydivingElementResolution.NotFound -> SkydivingCommandOutcome(
                        responseText = resolution.reason,
                        statusLine = "No input field",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel
                    )
                    is SkydivingElementResolution.Ambiguous -> {
                        val names = resolution.candidates.take(3).joinToString(", ") { it.label }
                        SkydivingCommandOutcome(
                            responseText = "I see multiple text fields ($names). Tell me which one to type into.",
                            statusLine = "Clarification needed",
                            verificationStatus = SkydivingVerificationStatus.BLOCKED,
                            afterScreen = beforeSummary,
                            executedActionLabel = plan.actionLabel
                        )
                    }
                    is SkydivingElementResolution.Resolved -> {
                        val target = resolution.element
                        val dispatched = driver.performSetText(target.nodeId, plan.text)
                        if (!dispatched) {
                            return SkydivingCommandOutcome(
                                responseText = driver.lastActionError ?: "Couldn't enter text in \"${target.label}\".",
                                statusLine = "Action failed",
                                verificationStatus = SkydivingVerificationStatus.FAILED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel
                            )
                        }
                        settleFn(SETTLE_ACTION_MS)
                        val (afterSnap, afterSummary) = observer.observeScreen()
                        val textVisible = afterSnap?.containsText(plan.text) == true
                        SkydivingCommandOutcome(
                            responseText = if (textVisible) {
                                "Entered \"${plan.text}\" and verified it appears on screen."
                            } else {
                                "Attempted to enter \"${plan.text}\", but couldn't verify the updated text on screen."
                            },
                            statusLine = if (textVisible) "Action verified." else "Action attempted",
                            verificationStatus = if (textVisible) {
                                SkydivingVerificationStatus.VERIFIED
                            } else {
                                SkydivingVerificationStatus.ATTEMPTED
                            },
                            screenChanged = textVisible,
                            afterScreen = afterSummary,
                            executedActionLabel = plan.actionLabel
                        )
                    }
                }
            }
        }
    }

    private suspend fun executeDriverGlobalAction(
        actionName: String,
        invoke: suspend (UiAutomationDriver) -> Boolean,
        successLine: String
    ): SkydivingCommandOutcome {
        val driver = driverProvider() ?: return blockedAccessibilityOutcome()
        val before = observer.observeScreen().second
        val ok = invoke(driver)
        if (!ok) {
            return SkydivingCommandOutcome(
                responseText = driver.lastActionError ?: "$actionName was rejected by Android.",
                statusLine = "Action blocked",
                verificationStatus = SkydivingVerificationStatus.FAILED,
                afterScreen = before,
                executedActionLabel = actionName
            )
        }
        settleFn(SETTLE_ACTION_MS)
        val after = observer.observeScreen().second
        val changed = before != null && after != null && after.fingerprint() != before.fingerprint()
        return SkydivingCommandOutcome(
            responseText = if (changed) {
                "$successLine and verified screen updated."
            } else {
                "$successLine requested."
            },
            statusLine = if (changed) "Action verified." else "Action completed.",
            verificationStatus = if (changed) {
                SkydivingVerificationStatus.VERIFIED
            } else {
                SkydivingVerificationStatus.COMPLETED
            },
            screenChanged = changed,
            afterScreen = after,
            executedActionLabel = actionName
        )
    }

    private fun blockedAccessibilityOutcome(): SkydivingCommandOutcome = SkydivingCommandOutcome(
        responseText = "Accessibility screen control is unavailable right now. Enable NOVA UI Automation and ensure it is connected.",
        statusLine = "Action blocked",
        verificationStatus = SkydivingVerificationStatus.BLOCKED
    )

    private fun finalizeTurn(
        utterance: String,
        outcome: SkydivingCommandOutcome,
        resumeListening: Boolean
    ) {
        val turn = SkydivingTurnRecord(
            id = UUID.randomUUID().toString(),
            userUtterance = utterance,
            novaResponse = outcome.responseText,
            verificationStatus = outcome.verificationStatus,
            actionLabel = outcome.executedActionLabel,
            screenPackage = outcome.afterScreen?.packageName ?: _uiState.value.currentScreen?.packageName,
            timestampMs = clockFn()
        )
        val waitingAuth = _uiState.value.pendingAuthorization != null
        updateState {
            it.copy(
                sessionState = when {
                    waitingAuth -> SkydivingSessionState.AWAITING_AUTHORIZATION
                    outcome.verificationStatus == SkydivingVerificationStatus.BLOCKED -> SkydivingSessionState.ACTIVE
                    else -> SkydivingSessionState.ACTIVE
                },
                statusLine = outcome.statusLine,
                responseText = outcome.responseText,
                verificationStatus = outcome.verificationStatus,
                currentScreen = outcome.afterScreen ?: it.currentScreen,
                blockerMessage = if (outcome.verificationStatus == SkydivingVerificationStatus.BLOCKED) {
                    outcome.responseText
                } else {
                    null
                },
                turns = (it.turns + turn).takeLast(MAX_TURN_HISTORY)
            )
        }
        speakAndMaybeListen(outcome.responseText, resumeListening = resumeListening && !waitingAuth)
    }

    private fun speakAndMaybeListen(text: String, resumeListening: Boolean) {
        if (text.isBlank()) return
        lastSpokenMessage = text
        val state = _uiState.value
        if (!state.voiceFeedbackEnabled || !voiceController.isTtsReady.value) {
            if (resumeListening && state.continuousListening &&
                state.sessionState != SkydivingSessionState.PAUSED &&
                state.sessionState != SkydivingSessionState.STOPPED
            ) {
                startListeningTurn()
            }
            return
        }
        if (state.pendingAuthorization == null) {
            updateState {
                it.copy(sessionState = SkydivingSessionState.SPEAKING)
            }
        }
        scope.launch {
            val rate = speechRateProvider()
            val lang = languageCodeProvider()
            voiceController.speak(
                text = text,
                speechRate = rate,
                languageCode = lang,
                onComplete = {
                    val current = _uiState.value
                    if (current.sessionState == SkydivingSessionState.SPEAKING) {
                        updateState {
                            it.copy(
                                sessionState = if (current.pendingAuthorization != null) {
                                    SkydivingSessionState.AWAITING_AUTHORIZATION
                                } else {
                                    SkydivingSessionState.ACTIVE
                                }
                            )
                        }
                    }
                    if (resumeListening && current.continuousListening &&
                        current.sessionState != SkydivingSessionState.PAUSED &&
                        current.sessionState != SkydivingSessionState.STOPPED
                    ) {
                        startListeningTurn()
                    }
                }
            )
        }
    }

    fun release() {
        stopSession()
        voiceController.release()
    }

    companion object {
        const val MAX_TURN_HISTORY = 12
        const val MAX_QUIET_CYCLES = 2
        private const val SETTLE_ACTION_MS = 280L
        private const val SETTLE_APP_LAUNCH_MS = 750L

        /**
         * Builds live Android [SkydivingCapabilityStatus] without re-prompting granted permissions.
         */
        fun inspectAndroidCapabilities(
            context: Context,
            bridge: AccessibilityUiAutomationBridge,
            voiceController: SkydivingVoiceController,
            aiConfigured: Boolean,
            aiProviderLabel: String
        ): SkydivingCapabilityStatus {
            val a11y = bridge.getServiceStatus()
            val micGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val overlayGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            } else {
                true
            }
            val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            return SkydivingCapabilityStatus(
                recordAudioGranted = micGranted,
                overlayPermissionGranted = overlayGranted,
                accessibilityDeclared = a11y.isServiceRegistered,
                accessibilityEnabledInSettings = a11y.isPermissionEnabled,
                accessibilityConnected = a11y.isServiceConnected,
                notificationsGranted = notificationsGranted,
                speechRecognizerAvailable = voiceController.isRecognitionAvailable(),
                ttsReady = voiceController.isTtsReady.value,
                aiProviderConfigured = aiConfigured,
                aiProviderLabel = aiProviderLabel
            )
        }

        /**
         * Default Android app launcher backed by NOVA's existing [AppDiscoveryEngine].
         */
        fun createAndroidAppLauncher(
            context: Context,
            appDiscoveryEngine: AppDiscoveryEngine
        ): SkydivingAppLauncher = SkydivingAppLauncher { query ->
            when (val match = appDiscoveryEngine.resolve(query)) {
                is AppMatchResult.Exact -> {
                    val launchIntent = context.packageManager.getLaunchIntentForPackage(match.app.packageName)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launchIntent == null) {
                        false to "Found ${match.app.appName}, but it exposes no launch activity."
                    } else {
                        runCatching {
                            context.startActivity(launchIntent)
                            true to "Launched ${match.app.appName}."
                        }.getOrElse { err ->
                            false to "Couldn't launch ${match.app.appName}: ${err.message ?: err.javaClass.simpleName}"
                        }
                    }
                }
                is AppMatchResult.Ambiguous -> {
                    val names = match.candidates.take(3).joinToString(", ") { it.app.appName }
                    false to "Multiple apps match \"$query\": $names. Please be more specific."
                }
                is AppMatchResult.NotFound -> false to "I couldn't find an installed app matching \"$query\"."
            }
        }
    }
}
