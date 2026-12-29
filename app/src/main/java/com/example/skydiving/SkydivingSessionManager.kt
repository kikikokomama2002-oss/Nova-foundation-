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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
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
    private val executionMutex: Mutex = Mutex(),
    private val screenChangeSequenceFlow: Flow<Long>? = null
) {
    private val _uiState = MutableStateFlow(SkydivingUiState())
    val uiState: StateFlow<SkydivingUiState> = _uiState.asStateFlow()

    private val _overlayState = MutableStateFlow(SkydivingUiState().toOverlayState())
    val overlayState: StateFlow<SkydivingOverlayState> = _overlayState.asStateFlow()

    private var lastActionPlan: SkydivingActionPlan? = null
    private var lastSpokenMessage: String = ""
    private var consecutiveQuietCycles: Int = 0
    private var screenChangeJob: Job? = null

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

    fun reportOverlayUnavailable(reason: String) {
        updateState {
            it.copy(
                isOverlayShowing = false,
                blockerMessage = it.blockerMessage ?: reason,
                responseText = if (it.responseText.isBlank()) reason else it.responseText
            )
        }
    }

    fun reportMicPermissionDenied(permanentlyDenied: Boolean = false) {
        val msg = if (permanentlyDenied) {
            "Microphone permission was denied. Open App Info to enable Microphone access for SKYDIVING."
        } else {
            "Microphone permission is required to start SKYDIVING. Tap Grant to allow it."
        }
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.BLOCKED,
                statusLine = "Microphone needed",
                responseText = msg,
                blockerMessage = msg,
                verificationStatus = SkydivingVerificationStatus.BLOCKED
            )
        }
    }

    suspend fun refreshScreenObservation(): SkydivingObservationResult {
        val obs = observer.observe(previous = _uiState.value.currentScreen)
        updateState {
            it.copy(
                currentScreen = obs.summary,
                observationStatus = obs.status,
                observationMessage = obs.message,
                statusLine = if (it.sessionState.isRunning) it.statusLine else obs.status.label
            )
        }
        return obs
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

        if (!caps.speechRecognizerAvailable) {
            val msg = "No speech recognition service is available on this device."
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.BLOCKED,
                    statusLine = "Speech recognizer missing",
                    responseText = msg,
                    blockerMessage = msg,
                    verificationStatus = SkydivingVerificationStatus.BLOCKED
                )
            }
            return false
        }

        val initialObservation = if (caps.canObserveAndInteract) {
            observer.observe()
        } else {
            SkydivingObservationResult(
                status = SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE,
                source = SkydivingObservationSource.NONE,
                message = when {
                    !caps.accessibilityDeclared -> "AccessibilityService is missing in this build."
                    !caps.accessibilityEnabledInSettings -> "Enable NOVA UI Automation in Accessibility Settings."
                    else -> "Accessibility is enabled in Settings, but the live binder is disconnected."
                },
                observedAtMs = clockFn()
            )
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
                statusLine = if (caps.canObserveAndInteract) {
                    initialObservation.status.label
                } else {
                    "Accessibility unavailable"
                },
                responseText = accessibilityNote,
                blockerMessage = if (caps.canObserveAndInteract) null else accessibilityNote,
                currentScreen = initialObservation.summary,
                observationStatus = initialObservation.status,
                observationMessage = initialObservation.message,
                pendingAuthorization = null,
                isResponseDismissed = false,
                verificationStatus = if (caps.canObserveAndInteract) {
                    SkydivingVerificationStatus.NOT_APPLICABLE
                } else {
                    SkydivingVerificationStatus.BLOCKED
                }
            )
        }
        startScreenChangeWatcher()

        if (launchOverlayIfPermitted && caps.overlayPermissionGranted) {
            onStartOverlayRequested?.invoke()
        }

        startListeningTurn()
        return true
    }

    /**
     * Immediately pauses listening and speaking without tearing down the session or overlay mark.
     */
    fun pauseSession() {
        stopScreenChangeWatcher()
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
        val caps = refreshCapabilities()
        if (!caps.recordAudioGranted) {
            reportMicPermissionDenied()
            return
        }
        if (!caps.speechRecognizerAvailable) {
            val msg = "No speech recognition service is available on this device."
            updateState {
                it.copy(
                    sessionState = SkydivingSessionState.BLOCKED,
                    statusLine = "Speech recognizer missing",
                    responseText = msg,
                    blockerMessage = msg,
                    verificationStatus = SkydivingVerificationStatus.BLOCKED
                )
            }
            return
        }
        val obs = observer.observe(previous = _uiState.value.currentScreen)
        val a11yBlocker = if (caps.canObserveAndInteract) {
            null
        } else {
            when {
                !caps.accessibilityDeclared -> "AccessibilityService is missing in this build."
                !caps.accessibilityEnabledInSettings -> "Enable NOVA UI Automation in Accessibility Settings for screen control."
                else -> "Accessibility is enabled in Settings, but the live binder is disconnected."
            }
        }
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.ACTIVE,
                statusLine = if (obs.isUsable) "Observing screen…" else obs.status.label,
                currentScreen = obs.summary,
                observationStatus = obs.status,
                observationMessage = obs.message,
                blockerMessage = a11yBlocker
            )
        }
        startScreenChangeWatcher()
        startListeningTurn()
    }

    /**
     * Stops SKYDIVING completely, releases active mic & TTS playback, clears pending authorizations,
     * and hides the floating overlay.
     */
    fun stopSession() {
        stopScreenChangeWatcher()
        voiceController.stopListening()
        voiceController.interruptSpeech()
        consecutiveQuietCycles = 0
        lastActionPlan = null
        lastSpokenMessage = ""
        updateState {
            it.copy(
                sessionState = SkydivingSessionState.STOPPED,
                statusLine = "Stopped",
                partialTranscript = "",
                pendingAuthorization = null,
                isOverlayShowing = false,
                currentScreen = null,
                observationStatus = SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE,
                observationMessage = "Session stopped.",
                responseText = "SKYDIVING stopped.",
                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE
            )
        }
        onStopOverlayRequested?.invoke()
    }

    private fun startScreenChangeWatcher() {
        stopScreenChangeWatcher()
        val flow = screenChangeSequenceFlow ?: return
        screenChangeJob = scope.launch {
            flow.collect { seq ->
                val state = _uiState.value
                val cached = state.currentScreen ?: return@collect
                if (seq > 0L && cached.screenChangeSequence != seq && !cached.isStale) {
                    updateState {
                        it.copy(
                            currentScreen = cached.copy(
                                isStale = true,
                                observationStatus = SkydivingObservationStatus.STALE,
                                statusDetail = "Screen changed; refreshing before next action."
                            ),
                            observationStatus = SkydivingObservationStatus.STALE,
                            observationMessage = "Screen changed; cached observation invalidated."
                        )
                    }
                }
            }
        }
    }

    private fun stopScreenChangeWatcher() {
        screenChangeJob?.cancel()
        screenChangeJob = null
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
                val cur = _uiState.value.sessionState
                if (cur == SkydivingSessionState.STOPPED || cur == SkydivingSessionState.PAUSED) {
                    return
                }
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
                val cur = _uiState.value.sessionState
                if (cur == SkydivingSessionState.STOPPED || cur == SkydivingSessionState.PAUSED) {
                    return
                }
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
     * Verifies freshness and foreground screen identity before executing to avoid clicking on a changed screen.
     */
    suspend fun approvePendingAuthorization(): SkydivingCommandOutcome? = executionMutex.withLock {
        val pending = _uiState.value.pendingAuthorization ?: return@withLock null
        return@withLock executePendingAuthorizationLocked(pending, pending.commandText)
    }

    private suspend fun executePendingAuthorizationLocked(
        pending: SkydivingPendingAuthorization,
        utterance: String
    ): SkydivingCommandOutcome {
        val ageMs = clockFn() - pending.createdAtMs
        if (ageMs > PENDING_AUTH_MAX_AGE_MS) {
            updateState { it.copy(pendingAuthorization = null) }
            val expired = SkydivingCommandOutcome(
                responseText = "Approval expired for \"${pending.actionLabel}\". Nothing was executed.",
                statusLine = "Approval expired",
                verificationStatus = SkydivingVerificationStatus.CANCELLED
            )
            finalizeTurn(utterance, expired, resumeListening = true)
            return expired
        }

        if (!pending.originPackage.isNullOrBlank()) {
            val currentObs = observer.observe(previous = _uiState.value.currentScreen)
            val currentSummary = currentObs.summary
            val packageMismatch = currentSummary != null &&
                !currentSummary.packageName.equals(pending.originPackage, ignoreCase = true)
            val activityMismatch = currentSummary != null &&
                !pending.originActivity.isNullOrBlank() &&
                !currentSummary.activityName.isNullOrBlank() &&
                !currentSummary.activityName.equals(pending.originActivity, ignoreCase = true)
            if (currentSummary == null || packageMismatch || activityMismatch) {
                updateState { it.copy(pendingAuthorization = null) }
                val changed = SkydivingCommandOutcome(
                    responseText = "Screen changed since approval was requested for \"${pending.actionLabel}\". Nothing was executed.",
                    statusLine = "Approval cancelled — screen changed",
                    verificationStatus = SkydivingVerificationStatus.BLOCKED,
                    afterScreen = currentSummary,
                    observationStatus = currentObs.status
                )
                finalizeTurn(utterance, changed, resumeListening = true)
                return changed
            }
        }

        updateState {
            it.copy(
                pendingAuthorization = null,
                sessionState = SkydivingSessionState.EXECUTING,
                statusLine = "Executing approved action…"
            )
        }
        val outcome = executePlan(pending.plan, authorized = true)
        lastActionPlan = pending.plan
        finalizeTurn(utterance, outcome, resumeListening = true)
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
                return@withLock executePendingAuthorizationLocked(pending, utterance)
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
            // User issued a different command — clear stale pending authorization.
            updateState { it.copy(pendingAuthorization = null) }
        }

        updateState {
            it.copy(
                sessionState = SkydivingSessionState.PROCESSING,
                statusLine = "Observing screen…",
                lastCommand = utterance,
                partialTranscript = ""
            )
        }

        val observation = observer.observe(previous = _uiState.value.currentScreen)
        val screenSummary = observation.summary
        updateState {
            it.copy(
                statusLine = "Understanding command…",
                currentScreen = screenSummary,
                observationStatus = observation.status,
                observationMessage = observation.message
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
                originPackage = screenSummary?.packageName,
                originActivity = screenSummary?.activityName,
                originWindowTitle = screenSummary?.windowTitle,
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
                val beforeSummary = observer.observe(previous = _uiState.value.currentScreen).summary
                val (ok, detail) = appLauncher.launchApp(plan.appQuery)
                if (!ok) {
                    return SkydivingCommandOutcome(
                        responseText = detail,
                        statusLine = "Action blocked",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = _uiState.value.observationStatus
                    )
                }
                val baseline = beforeSummary ?: SkydivingScreenSummary(packageName = "")
                val (afterObs, diff) = observer.awaitTransition(
                    before = baseline,
                    maxWaitMs = SkydivingScreenObserver.APP_LAUNCH_WAIT_MS,
                    pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                    delayFn = settleFn,
                    acceptChange = { _, afterSum, d ->
                        val queryNorm = plan.appQuery.lowercase().replace(" ", "")
                        d.packageChanged ||
                            afterSum.packageName.lowercase().contains(queryNorm) ||
                            afterSum.windowTitle?.contains(plan.appQuery, ignoreCase = true) == true
                    }
                )
                val after = afterObs.summary
                val queryNorm = plan.appQuery.lowercase().replace(" ", "")
                val appConfirmed = after != null && (
                    after.packageName.lowercase().contains(queryNorm) ||
                        after.windowTitle?.contains(plan.appQuery, ignoreCase = true) == true ||
                        (diff.packageChanged && after.elements.any { it.label.contains(plan.appQuery, ignoreCase = true) })
                    )
                SkydivingCommandOutcome(
                    responseText = when {
                        appConfirmed -> "Opened ${plan.appQuery} and verified it is on screen."
                        after == null -> "$detail ${afterObs.message}"
                        else -> "$detail I couldn't confirm ${plan.appQuery} is in the foreground yet."
                    },
                    statusLine = if (appConfirmed) "Action verified." else "Action attempted",
                    verificationStatus = if (appConfirmed) {
                        SkydivingVerificationStatus.VERIFIED
                    } else {
                        SkydivingVerificationStatus.ATTEMPTED
                    },
                    screenChanged = diff.screenChanged,
                    afterScreen = after,
                    executedActionLabel = plan.actionLabel,
                    screenDiff = diff,
                    observationStatus = afterObs.status
                )
            }

            SkydivingActionPlan.ReadScreen -> {
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val summary = obs.summary
                if (summary == null || obs.status == SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE ||
                    obs.status == SkydivingObservationStatus.FAILED
                ) {
                    unavailableObservationOutcome(obs)
                } else {
                    val status = when (obs.status) {
                        SkydivingObservationStatus.PARTIAL -> SkydivingVerificationStatus.COMPLETED
                        SkydivingObservationStatus.TRANSITIONING -> SkydivingVerificationStatus.ATTEMPTED
                        else -> SkydivingVerificationStatus.VERIFIED
                    }
                    SkydivingCommandOutcome(
                        responseText = summary.spokenSummary(),
                        statusLine = obs.status.label,
                        verificationStatus = status,
                        afterScreen = summary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                }
            }

            is SkydivingActionPlan.FindElement -> {
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val snap = obs.snapshot
                val summary = obs.summary
                if (snap == null || summary == null) return unavailableObservationOutcome(obs)
                when (
                    val res = observer.findElementForQuery(
                        snapshot = snap,
                        summary = summary,
                        targetQuery = plan.targetQuery,
                        roleHint = plan.roleHint
                    )
                ) {
                    is SkydivingElementResolution.Resolved -> {
                        val el = res.element
                        val stateBits = buildList {
                            if (!el.isEnabled) add("disabled")
                            if (el.isCheckable || el.role in setOf("switch", "checkbox", "toggle")) {
                                add(if (el.isChecked) "on" else "off")
                            }
                            if (el.isSelected) add("selected")
                        }.joinToString(", ")
                        val detail = if (stateBits.isNotBlank()) " ($stateBits)" else ""
                        SkydivingCommandOutcome(
                            responseText = "Found \"${el.label}\" as item ${el.index} (${el.role}$detail).",
                            statusLine = "Element found",
                            verificationStatus = SkydivingVerificationStatus.VERIFIED,
                            afterScreen = summary,
                            executedActionLabel = plan.actionLabel,
                            observationStatus = obs.status
                        )
                    }
                    is SkydivingElementResolution.Ambiguous -> {
                        val names = res.candidates.take(3).joinToString(", ") { "${it.index}: ${it.label}" }
                        SkydivingCommandOutcome(
                            responseText = "I found multiple matches for \"${plan.targetQuery}\" ($names).",
                            statusLine = "Multiple matches",
                            verificationStatus = SkydivingVerificationStatus.COMPLETED,
                            afterScreen = summary,
                            executedActionLabel = plan.actionLabel,
                            observationStatus = obs.status
                        )
                    }
                    is SkydivingElementResolution.NotFound -> SkydivingCommandOutcome(
                        responseText = res.reason,
                        statusLine = "Not found",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = summary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                }
            }

            is SkydivingActionPlan.ToggleElement -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val snapshot = obs.snapshot
                val beforeSummary = obs.summary
                if (snapshot == null || beforeSummary == null) return unavailableObservationOutcome(obs)

                when (
                    val res = observer.resolveToggleTarget(
                        snapshot = snapshot,
                        summary = beforeSummary,
                        targetQuery = plan.targetQuery,
                        targetIndex = plan.targetIndex
                    )
                ) {
                    is SkydivingElementResolution.NotFound -> SkydivingCommandOutcome(
                        responseText = res.reason,
                        statusLine = "Target not found",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                    is SkydivingElementResolution.Ambiguous -> {
                        val names = res.candidates.take(3).joinToString(", ") { "${it.index}: ${it.label}" }
                        SkydivingCommandOutcome(
                            responseText = "I found multiple settings ($names). Tell me which one to turn ${if (plan.desiredChecked) "on" else "off"}.",
                            statusLine = "Clarification needed",
                            verificationStatus = SkydivingVerificationStatus.BLOCKED,
                            afterScreen = beforeSummary,
                            executedActionLabel = plan.actionLabel,
                            observationStatus = obs.status
                        )
                    }
                    is SkydivingElementResolution.Resolved -> {
                        val target = res.element
                        val desiredWord = if (plan.desiredChecked) "on" else "off"
                        if (!target.isEnabled) {
                            return SkydivingCommandOutcome(
                                responseText = "\"${target.label}\" is currently disabled on this screen.",
                                statusLine = "Action blocked",
                                verificationStatus = SkydivingVerificationStatus.BLOCKED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
                        if ((target.isCheckable || target.role in setOf("switch", "checkbox", "toggle")) &&
                            target.isChecked == plan.desiredChecked
                        ) {
                            return SkydivingCommandOutcome(
                                responseText = "\"${target.label}\" is already $desiredWord.",
                                statusLine = "Already $desiredWord",
                                verificationStatus = SkydivingVerificationStatus.VERIFIED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
                        val dispatched = driver.performClick(target.nodeId)
                        if (!dispatched) {
                            return SkydivingCommandOutcome(
                                responseText = driver.lastActionError ?: "Couldn't toggle \"${target.label}\".",
                                statusLine = "Action failed",
                                verificationStatus = SkydivingVerificationStatus.FAILED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
                        val (afterObs, diff) = observer.awaitTransition(
                            before = beforeSummary,
                            maxWaitMs = SkydivingScreenObserver.DEFAULT_TRANSITION_WAIT_MS,
                            pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                            delayFn = settleFn,
                            acceptChange = { _, afterSum, d ->
                                val afterEl = findMatchingElement(afterSum, target)
                                (afterEl != null && afterEl.isChecked == plan.desiredChecked) || d.stateChanged
                            }
                        )
                        val afterSum = afterObs.summary
                        val afterEl = afterSum?.let { findMatchingElement(it, target) }
                        val verifiedState = afterEl != null && afterEl.isChecked == plan.desiredChecked
                        SkydivingCommandOutcome(
                            responseText = when {
                                verifiedState -> "Turned \"${target.label}\" $desiredWord and verified its state changed."
                                afterSum == null -> "Tapped \"${target.label}\", but couldn't re-observe the screen to confirm it turned $desiredWord."
                                else -> "Tapped \"${target.label}\", but couldn't confirm it is now $desiredWord."
                            },
                            statusLine = if (verifiedState) "Action verified." else "Action attempted",
                            verificationStatus = if (verifiedState) {
                                SkydivingVerificationStatus.VERIFIED
                            } else {
                                SkydivingVerificationStatus.ATTEMPTED
                            },
                            screenChanged = diff.screenChanged,
                            afterScreen = afterSum,
                            executedActionLabel = "${if (plan.desiredChecked) "Turn on" else "Turn off"} \"${target.label}\"",
                            screenDiff = diff,
                            observationStatus = afterObs.status
                        )
                    }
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
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val snapshot = obs.snapshot
                val beforeSummary = obs.summary
                if (snapshot == null || beforeSummary == null) return unavailableObservationOutcome(obs)
                val scrollable = observer.findScrollableNode(snapshot)
                    ?: return SkydivingCommandOutcome(
                        responseText = "Nothing scrollable is visible on this screen.",
                        statusLine = "Action blocked",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                val dispatched = driver.performScroll(scrollable.nodeId, forward = plan.direction == ScrollDirection.DOWN)
                if (!dispatched) {
                    return SkydivingCommandOutcome(
                        responseText = driver.lastActionError ?: "Couldn't scroll this screen.",
                        statusLine = "Action failed",
                        verificationStatus = SkydivingVerificationStatus.FAILED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                }
                val (afterObs, diff) = observer.awaitTransition(
                    before = beforeSummary,
                    maxWaitMs = SkydivingScreenObserver.DEFAULT_TRANSITION_WAIT_MS,
                    pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                    delayFn = settleFn
                )
                val afterSummary = afterObs.summary
                SkydivingCommandOutcome(
                    responseText = if (diff.screenChanged) {
                        "Scrolled ${plan.direction.name.lowercase()} and observed updated content (${diff.summary})."
                    } else {
                        "Attempted scroll ${plan.direction.name.lowercase()}, but screen content did not change."
                    },
                    statusLine = if (diff.screenChanged) "Action verified." else "Action attempted",
                    verificationStatus = if (diff.screenChanged) {
                        SkydivingVerificationStatus.VERIFIED
                    } else {
                        SkydivingVerificationStatus.ATTEMPTED
                    },
                    screenChanged = diff.screenChanged,
                    afterScreen = afterSummary,
                    executedActionLabel = plan.actionLabel,
                    screenDiff = diff,
                    observationStatus = afterObs.status
                )
            }

            is SkydivingActionPlan.ClickElement -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val snapshot = obs.snapshot
                val beforeSummary = obs.summary
                if (snapshot == null || beforeSummary == null) return unavailableObservationOutcome(obs)

                val resolution = observer.resolveClickTarget(
                    snapshot = snapshot,
                    summary = beforeSummary,
                    targetQuery = plan.targetQuery,
                    targetIndex = plan.targetIndex,
                    roleHint = plan.roleHint,
                    ordinalInRole = plan.ordinalInRole
                )
                when (resolution) {
                    is SkydivingElementResolution.NotFound -> SkydivingCommandOutcome(
                        responseText = resolution.reason,
                        statusLine = "Target not found",
                        verificationStatus = SkydivingVerificationStatus.BLOCKED,
                        afterScreen = beforeSummary,
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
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
                            executedActionLabel = plan.actionLabel,
                            observationStatus = obs.status
                        )
                    }
                    is SkydivingElementResolution.Resolved -> {
                        val target = resolution.element
                        if (!target.isEnabled) {
                            return SkydivingCommandOutcome(
                                responseText = "\"${target.label}\" is visible but currently disabled.",
                                statusLine = "Action blocked",
                                verificationStatus = SkydivingVerificationStatus.BLOCKED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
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
                                originPackage = beforeSummary.packageName,
                                originActivity = beforeSummary.activityName,
                                originWindowTitle = beforeSummary.windowTitle,
                                createdAtMs = clockFn()
                            )
                            updateState { it.copy(pendingAuthorization = auth) }
                            return SkydivingCommandOutcome(
                                responseText = "${auth.reason} Approve \"${auth.actionLabel}\"?",
                                statusLine = "Approval needed",
                                verificationStatus = SkydivingVerificationStatus.NOT_APPLICABLE,
                                afterScreen = beforeSummary,
                                observationStatus = obs.status
                            )
                        }

                        val dispatched = driver.performClick(target.nodeId)
                        if (!dispatched) {
                            return SkydivingCommandOutcome(
                                responseText = driver.lastActionError ?: "Couldn't tap \"${target.label}\".",
                                statusLine = "Action failed",
                                verificationStatus = SkydivingVerificationStatus.FAILED,
                                afterScreen = beforeSummary,
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
                        val (afterObs, diff) = observer.awaitTransition(
                            before = beforeSummary,
                            maxWaitMs = SkydivingScreenObserver.DEFAULT_TRANSITION_WAIT_MS,
                            pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                            delayFn = settleFn
                        )
                        val afterSummary = afterObs.summary
                        SkydivingCommandOutcome(
                            responseText = if (diff.screenChanged) {
                                "Tapped \"${target.label}\" and verified screen changed (${diff.summary})."
                            } else {
                                "Tapped \"${target.label}\", but no visible screen change was confirmed yet."
                            },
                            statusLine = if (diff.screenChanged) "Action verified." else "Action attempted",
                            verificationStatus = if (diff.screenChanged) {
                                SkydivingVerificationStatus.VERIFIED
                            } else {
                                SkydivingVerificationStatus.ATTEMPTED
                            },
                            screenChanged = diff.screenChanged,
                            afterScreen = afterSummary,
                            executedActionLabel = "Tap \"${target.label}\"",
                            screenDiff = diff,
                            observationStatus = afterObs.status
                        )
                    }
                }
            }

            is SkydivingActionPlan.TypeText -> {
                val driver = driverProvider() ?: return blockedAccessibilityOutcome()
                val obs = observer.observe(previous = _uiState.value.currentScreen)
                val snapshot = obs.snapshot
                val beforeSummary = obs.summary
                if (snapshot == null || beforeSummary == null) return unavailableObservationOutcome(obs)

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
                        executedActionLabel = plan.actionLabel,
                        observationStatus = obs.status
                    )
                    is SkydivingElementResolution.Ambiguous -> {
                        val names = resolution.candidates.take(3).joinToString(", ") { it.label }
                        SkydivingCommandOutcome(
                            responseText = "I see multiple text fields ($names). Tell me which one to type into.",
                            statusLine = "Clarification needed",
                            verificationStatus = SkydivingVerificationStatus.BLOCKED,
                            afterScreen = beforeSummary,
                            executedActionLabel = plan.actionLabel,
                            observationStatus = obs.status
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
                                executedActionLabel = plan.actionLabel,
                                observationStatus = obs.status
                            )
                        }
                        val (afterObs, diff) = observer.awaitTransition(
                            before = beforeSummary,
                            maxWaitMs = SkydivingScreenObserver.DEFAULT_TRANSITION_WAIT_MS,
                            pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                            delayFn = settleFn,
                            acceptChange = { afterSnap, _, _ ->
                                textVisibleInEditableTarget(afterSnap, target, plan.text)
                            }
                        )
                        val afterSnap = afterObs.snapshot
                        val afterSummary = afterObs.summary
                        val inEditableField = afterSnap != null && textVisibleInEditableTarget(afterSnap, target, plan.text)
                        val anywhereVisible = !inEditableField && afterSnap?.containsText(plan.text) == true
                        SkydivingCommandOutcome(
                            responseText = when {
                                inEditableField -> "Entered \"${plan.text}\" and verified it appears in the input field."
                                anywhereVisible -> "Entered \"${plan.text}\"; text appears on screen, but not confirmed inside the target input field."
                                else -> "Attempted to enter \"${plan.text}\", but couldn't verify the updated text on screen."
                            },
                            statusLine = when {
                                inEditableField -> "Action verified."
                                anywhereVisible -> "Action completed."
                                else -> "Action attempted"
                            },
                            verificationStatus = when {
                                inEditableField -> SkydivingVerificationStatus.VERIFIED
                                anywhereVisible -> SkydivingVerificationStatus.COMPLETED
                                else -> SkydivingVerificationStatus.ATTEMPTED
                            },
                            screenChanged = inEditableField || diff.screenChanged,
                            afterScreen = afterSummary,
                            executedActionLabel = plan.actionLabel,
                            screenDiff = diff,
                            observationStatus = afterObs.status
                        )
                    }
                }
            }
        }
    }

    private fun textVisibleInEditableTarget(
        snapshot: com.example.automation.UiScreenSnapshot,
        target: SkydivingUiElement,
        expectedText: String
    ): Boolean {
        val editableNodes = snapshot.allNodes.filter { it.isVisible && it.isEffectivelyEditable }
        val directMatch = editableNodes.firstOrNull { node ->
            val resMatch = !target.resourceIdShort.isNullOrBlank() &&
                node.viewIdResourceName?.endsWith(target.resourceIdShort, ignoreCase = true) == true
            val boundsMatch = target.bounds.isValid && node.bounds.isValid &&
                kotlin.math.abs(node.bounds.top - target.bounds.top) <= 24 &&
                kotlin.math.abs(node.bounds.left - target.bounds.left) <= 24
            resMatch || boundsMatch
        }
        return if (directMatch != null) {
            directMatch.text?.contains(expectedText, ignoreCase = true) == true
        } else {
            editableNodes.any { it.text?.contains(expectedText, ignoreCase = true) == true }
        }
    }

    private fun findMatchingElement(
        summary: SkydivingScreenSummary,
        target: SkydivingUiElement
    ): SkydivingUiElement? = summary.elements.firstOrNull { el ->
        (!target.resourceIdShort.isNullOrBlank() && el.resourceIdShort == target.resourceIdShort) ||
            (el.role == target.role && el.label.equals(target.label, ignoreCase = true))
    }

    private suspend fun executeDriverGlobalAction(
        actionName: String,
        invoke: suspend (UiAutomationDriver) -> Boolean,
        successLine: String
    ): SkydivingCommandOutcome {
        val driver = driverProvider() ?: return blockedAccessibilityOutcome()
        val beforeObs = observer.observe(previous = _uiState.value.currentScreen)
        val before = beforeObs.summary
        val ok = invoke(driver)
        if (!ok) {
            return SkydivingCommandOutcome(
                responseText = driver.lastActionError ?: "$actionName was rejected by Android.",
                statusLine = "Action blocked",
                verificationStatus = SkydivingVerificationStatus.FAILED,
                afterScreen = before,
                executedActionLabel = actionName,
                observationStatus = beforeObs.status
            )
        }
        val (afterObs, diff) = if (before != null) {
            observer.awaitTransition(
                before = before,
                maxWaitMs = SkydivingScreenObserver.DEFAULT_TRANSITION_WAIT_MS,
                pollIntervalMs = SkydivingScreenObserver.DEFAULT_TRANSITION_POLL_MS,
                delayFn = settleFn
            )
        } else {
            observer.observe() to SkydivingScreenDiff(screenChanged = false)
        }
        val after = afterObs.summary
        return SkydivingCommandOutcome(
            responseText = if (diff.screenChanged) {
                "$successLine and verified screen updated (${diff.summary})."
            } else {
                "$successLine requested, but no visible screen change was confirmed."
            },
            statusLine = if (diff.screenChanged) "Action verified." else "Action attempted",
            verificationStatus = if (diff.screenChanged) {
                SkydivingVerificationStatus.VERIFIED
            } else {
                SkydivingVerificationStatus.ATTEMPTED
            },
            screenChanged = diff.screenChanged,
            afterScreen = after,
            executedActionLabel = actionName,
            screenDiff = diff,
            observationStatus = afterObs.status
        )
    }

    private fun unavailableObservationOutcome(obs: SkydivingObservationResult): SkydivingCommandOutcome =
        SkydivingCommandOutcome(
            responseText = obs.message,
            statusLine = obs.status.label,
            verificationStatus = SkydivingVerificationStatus.BLOCKED,
            observationStatus = obs.status
        )

    private fun blockedAccessibilityOutcome(): SkydivingCommandOutcome = SkydivingCommandOutcome(
        responseText = "Accessibility screen control is unavailable right now. Enable NOVA UI Automation and ensure it is connected.",
        statusLine = "Action blocked",
        verificationStatus = SkydivingVerificationStatus.BLOCKED,
        observationStatus = SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE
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
        val obsStatus = outcome.observationStatus ?: outcome.afterScreen?.observationStatus ?: _uiState.value.observationStatus
        val obsMessage = outcome.afterScreen?.statusDetail?.takeIf { it.isNotBlank() }
            ?: if (obsStatus == SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE || obsStatus == SkydivingObservationStatus.FAILED) {
                outcome.responseText
            } else {
                _uiState.value.observationMessage
            }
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
                currentScreen = when {
                    outcome.afterScreen != null -> outcome.afterScreen
                    obsStatus == SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE ||
                        obsStatus == SkydivingObservationStatus.FAILED -> null
                    else -> it.currentScreen
                },
                observationStatus = obsStatus,
                observationMessage = obsMessage,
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
        const val PENDING_AUTH_MAX_AGE_MS = 60_000L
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
                ttsError = voiceController.ttsError.value,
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
