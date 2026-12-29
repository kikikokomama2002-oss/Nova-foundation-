package com.example

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.automation.AccessibleNode
import com.example.automation.NodeBounds
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.navigation.NovaDestination
import com.example.presentation.skydiving.SkydivingScreen
import com.example.presentation.skydiving.SkydivingViewModel
import com.example.skydiving.SkydivingAppLauncher
import com.example.skydiving.SkydivingCapabilityStatus
import com.example.skydiving.SkydivingCommandEngine
import com.example.skydiving.SkydivingObservationStatus
import com.example.skydiving.SkydivingScreenObserver
import com.example.skydiving.SkydivingSessionManager
import com.example.skydiving.SkydivingSessionState
import com.example.skydiving.SkydivingSpeechEvent
import com.example.skydiving.SkydivingVerificationStatus
import com.example.skydiving.SkydivingVoiceController
import com.example.ui.theme.NovaTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaSkydivingForensicRegressionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private class FakeVoiceController(
        var recognitionAvailable: Boolean = true,
        ttsReadyInitial: Boolean = true,
        ttsErrorInitial: String? = null
    ) : SkydivingVoiceController {
        private val _listening = MutableStateFlow(false)
        override val isListening: StateFlow<Boolean> = _listening

        private val _speaking = MutableStateFlow(false)
        override val isSpeaking: StateFlow<Boolean> = _speaking

        private val _ttsReady = MutableStateFlow(ttsReadyInitial)
        override val isTtsReady: StateFlow<Boolean> = _ttsReady

        private val _ttsError = MutableStateFlow(ttsErrorInitial)
        override val ttsError: StateFlow<String?> = _ttsError

        var startListeningCalls = 0
        var stopListeningCalls = 0
        var lastEventCallback: ((SkydivingSpeechEvent) -> Unit)? = null
        var lastSpeakDone: (() -> Unit)? = null

        override fun isRecognitionAvailable(): Boolean = recognitionAvailable

        override fun startListening(languageCode: String, onEvent: (SkydivingSpeechEvent) -> Unit) {
            startListeningCalls++
            _listening.value = true
            lastEventCallback = onEvent
        }

        override fun stopListening() {
            stopListeningCalls++
            _listening.value = false
        }

        override fun speak(
            text: String,
            speechRate: Float,
            languageCode: String,
            onComplete: () -> Unit
        ) {
            _speaking.value = true
            lastSpeakDone = onComplete
        }

        override fun interruptSpeech() {
            _speaking.value = false
        }

        override fun release() {
            _listening.value = false
            _speaking.value = false
        }

        fun finishSpeaking() {
            _speaking.value = false
            val cb = lastSpeakDone
            lastSpeakDone = null
            cb?.invoke()
        }
    }

    private class MutableScreenDriver(
        var snapshot: UiScreenSnapshot?
    ) : UiAutomationDriver {
        override val isConnected: Boolean = true
        override val driverLabel: String = "MutableScreenDriver"
        val clickedNodeIds = mutableListOf<String>()

        override suspend fun captureScreen(): UiScreenSnapshot? = snapshot
        override suspend fun performClick(nodeId: String): Boolean {
            clickedNodeIds.add(nodeId)
            return true
        }
        override suspend fun performSetText(nodeId: String, text: String): Boolean = true
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performHome(): Boolean = true
        override suspend fun performRecents(): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = false
    }

    private fun screenWithButton(
        pkg: String,
        activity: String,
        buttonId: String,
        buttonLabel: String
    ): UiScreenSnapshot = UiScreenSnapshot(
        packageName = pkg,
        activityName = activity,
        root = AccessibleNode(
            nodeId = "root",
            packageName = pkg,
            className = "android.widget.FrameLayout",
            text = null,
            contentDescription = null,
            viewIdResourceName = null,
            bounds = NodeBounds(0, 0, 1080, 2400),
            isClickable = false,
            isScrollable = false,
            isEditable = false,
            isEnabled = true,
            isChecked = false,
            isVisible = true,
            children = listOf(
                AccessibleNode(
                    nodeId = buttonId,
                    packageName = pkg,
                    className = "android.widget.Button",
                    text = buttonLabel,
                    contentDescription = buttonLabel,
                    viewIdResourceName = "$pkg:id/action",
                    bounds = NodeBounds(100, 500, 400, 620),
                    isClickable = true,
                    isScrollable = false,
                    isEditable = false,
                    isEnabled = true,
                    isChecked = false,
                    isVisible = true
                )
            )
        )
    )

    private fun TestScope.buildManager(
        driver: UiAutomationDriver,
        voice: FakeVoiceController,
        capsProvider: suspend () -> SkydivingCapabilityStatus,
        clock: () -> Long = { 10_000L }
    ): SkydivingSessionManager {
        val observer = SkydivingScreenObserver(driverProvider = { driver }, ownPackageName = "com.aistudio.novaai.kqvtxm")
        return SkydivingSessionManager(
            observer = observer,
            voiceController = voice,
            commandEngine = SkydivingCommandEngine(aiPlanner = null),
            appLauncher = SkydivingAppLauncher { true to "Launched" },
            driverProvider = { driver },
            capabilityProvider = capsProvider,
            settleFn = {},
            scope = this,
            clockFn = clock
        )
    }

    @Test
    fun startSession_missingSpeechRecognizer_doesNotLaunchOverlay() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(screenWithButton("com.android.settings", "Main", "b1", "Wi-Fi"))
        val voice = FakeVoiceController(recognitionAvailable = false)
        var overlayStarted = false
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    overlayPermissionGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = false,
                    ttsReady = true
                )
            }
        ).apply {
            onStartOverlayRequested = { overlayStarted = true }
        }

        val started = manager.startSession(launchOverlayIfPermitted = true)
        advanceUntilIdle()

        assertFalse(started)
        assertFalse(overlayStarted)
        assertEquals(SkydivingSessionState.BLOCKED, manager.uiState.value.sessionState)
        assertEquals(0, voice.startListeningCalls)
        assertTrue(manager.uiState.value.blockerMessage.orEmpty().contains("speech recognition", ignoreCase = true))
    }

    @Test
    fun resumeSession_micPermissionRevoked_blocksInsteadOfListening() = runTest(StandardTestDispatcher()) {
        var micGranted = true
        val driver = MutableScreenDriver(screenWithButton("com.android.settings", "Main", "b1", "Wi-Fi"))
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = micGranted,
                    overlayPermissionGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            }
        )

        assertTrue(manager.startSession())
        advanceUntilIdle()
        val callsBeforePause = voice.startListeningCalls

        manager.pauseSession()
        micGranted = false
        manager.resumeSession()
        advanceUntilIdle()

        assertEquals(SkydivingSessionState.BLOCKED, manager.uiState.value.sessionState)
        assertEquals(callsBeforePause, voice.startListeningCalls)
        assertTrue(manager.uiState.value.blockerMessage.orEmpty().contains("Microphone", ignoreCase = true))
    }

    @Test
    fun lateSpeechEventsAfterStop_doNotReactivateSession() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(screenWithButton("com.android.settings", "Main", "b1", "Wi-Fi"))
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            }
        )

        manager.startSession()
        advanceUntilIdle()
        manager.stopSession()

        manager.onSpeechEvent(SkydivingSpeechEvent.FinalResult("tap Wi-Fi"))
        manager.onSpeechEvent(SkydivingSpeechEvent.Error(8, "Busy", isNoMatchOrTimeout = false))
        advanceUntilIdle()

        assertEquals(SkydivingSessionState.STOPPED, manager.uiState.value.sessionState)
        assertTrue(driver.clickedNodeIds.isEmpty())
    }

    @Test
    fun approvePendingAuthorization_screenChanged_refusesToExecute() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(screenWithButton("com.whatsapp", "ChatActivity", "send_btn", "Send"))
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            }
        )

        manager.handleVoiceCommand("tap Send")
        assertNotNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())

        // User switches to a different app before approving
        driver.snapshot = screenWithButton("com.android.settings", "SettingsActivity", "send_btn", "Delete all")
        val outcome = manager.approvePendingAuthorization()
        advanceUntilIdle()

        assertNotNull(outcome)
        assertEquals(SkydivingVerificationStatus.BLOCKED, outcome?.verificationStatus)
        assertNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())
        assertTrue(outcome?.responseText.orEmpty().contains("Screen changed", ignoreCase = true))
    }

    @Test
    fun approvePendingAuthorization_expired_refusesToExecute() = runTest(StandardTestDispatcher()) {
        var nowMs = 1_000L
        val driver = MutableScreenDriver(screenWithButton("com.whatsapp", "ChatActivity", "send_btn", "Send"))
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            },
            clock = { nowMs }
        )

        manager.handleVoiceCommand("tap Send")
        assertNotNull(manager.uiState.value.pendingAuthorization)

        nowMs += SkydivingSessionManager.PENDING_AUTH_MAX_AGE_MS + 1_000L
        val outcome = manager.approvePendingAuthorization()
        advanceUntilIdle()

        assertEquals(SkydivingVerificationStatus.CANCELLED, outcome?.verificationStatus)
        assertNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())
        assertTrue(outcome?.responseText.orEmpty().contains("expired", ignoreCase = true))
    }

    @Test
    fun speakAndMaybeListen_invokesStartListeningExactlyOnce() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(screenWithButton("com.android.settings", "Main", "b1", "Battery"))
        val voice = FakeVoiceController(ttsReadyInitial = true)
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            }
        )

        manager.startSession()
        advanceUntilIdle()
        val callsAfterStart = voice.startListeningCalls
        assertEquals(1, callsAfterStart)

        manager.handleVoiceCommand("read screen")
        advanceUntilIdle()
        voice.finishSpeaking()
        advanceUntilIdle()

        assertEquals(callsAfterStart + 1, voice.startListeningCalls)
    }

    @Test
    fun newNonApprovalCommand_clearsStalePendingAuthorization() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(screenWithButton("com.whatsapp", "ChatActivity", "send_btn", "Send"))
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = true
                )
            }
        )

        manager.handleVoiceCommand("tap Send")
        assertNotNull(manager.uiState.value.pendingAuthorization)

        manager.handleVoiceCommand("read screen")
        advanceUntilIdle()

        assertNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())
    }

    @Test
    fun reportMicPermissionDenied_andOverlayUnavailable_setClearBlockers() = runTest(StandardTestDispatcher()) {
        val driver = MutableScreenDriver(null)
        val voice = FakeVoiceController()
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = { SkydivingCapabilityStatus() }
        )

        manager.reportMicPermissionDenied(permanentlyDenied = true)
        assertEquals(SkydivingSessionState.BLOCKED, manager.uiState.value.sessionState)
        assertTrue(manager.uiState.value.blockerMessage.orEmpty().contains("App Info", ignoreCase = true))

        val manager2 = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = { SkydivingCapabilityStatus() }
        )
        manager2.reportOverlayUnavailable("Overlay denied by system")
        assertFalse(manager2.uiState.value.isOverlayShowing)
        assertEquals("Overlay denied by system", manager2.uiState.value.blockerMessage)
    }

    @Test
    fun navigation_nineMainSectionsIncludesSkydivingInsteadOfVoice() {
        val sections = NovaDestination.nineMainSections
        assertTrue(sections.contains(NovaDestination.SKYDIVING))
        assertFalse(sections.contains(NovaDestination.VOICE))
        assertEquals(sections.size, sections.distinct().size)
    }

    @Test
    @Config(qualifiers = "w412dp-h2200dp-xxhdpi")
    fun skydivingScreen_showsObservationCard_blockerRecovery_andPauseContentDescription() = runTest {
        val driver = MutableScreenDriver(screenWithButton("com.android.settings", "Main", "b1", "Battery"))
        val voice = FakeVoiceController(ttsReadyInitial = false, ttsErrorInitial = "TTS engine missing")
        val manager = buildManager(
            driver = driver,
            voice = voice,
            capsProvider = {
                SkydivingCapabilityStatus(
                    recordAudioGranted = true,
                    accessibilityDeclared = true,
                    accessibilityEnabledInSettings = true,
                    accessibilityConnected = true,
                    speechRecognizerAvailable = true,
                    ttsReady = false,
                    ttsError = "TTS engine missing"
                )
            }
        )
        // Start session so Pause/Resume button and live observation are active
        manager.startSession()
        advanceUntilIdle()

        val vm = SkydivingViewModel(manager)

        composeTestRule.setContent {
            NovaTheme {
                SkydivingScreen(
                    viewModel = vm,
                    onBack = {},
                    onOpenPermissions = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        assertEquals(SkydivingObservationStatus.OBSERVED, manager.uiState.value.observationStatus)
        assertEquals(SkydivingSessionState.LISTENING, manager.uiState.value.sessionState)

        // Verify Pause/Resume button and Refresh Observation button expose TalkBack contentDescriptions
        composeTestRule.onNodeWithTag("skydiving_pause_resume_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Pause SKYDIVING")
        composeTestRule.onNodeWithTag("skydiving_observation_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("skydiving_refresh_observation_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals("Refresh live screen observation")
        composeTestRule.onNodeWithTag("skydiving_observation_detail").assertIsDisplayed()
        composeTestRule.onNodeWithText("TTS engine missing", substring = true).assertIsDisplayed()
    }
}
