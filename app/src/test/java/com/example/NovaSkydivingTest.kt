package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.automation.AccessibleNode
import com.example.automation.NodeBounds
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.skydiving.ScrollDirection
import com.example.skydiving.SkydivingActionPlan
import com.example.skydiving.SkydivingAiPlanner
import com.example.skydiving.SkydivingAppLauncher
import com.example.skydiving.SkydivingCapabilityStatus
import com.example.skydiving.SkydivingCommandEngine
import com.example.skydiving.SkydivingFloatingIndicator
import com.example.skydiving.SkydivingMarkVisualState
import com.example.skydiving.SkydivingOverlayState
import com.example.skydiving.SkydivingPendingAuthorization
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
class NovaSkydivingTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private class FakeVoiceController(
        var recognitionAvailable: Boolean = true,
        ttsReadyInitial: Boolean = true
    ) : SkydivingVoiceController {
        private val _listening = MutableStateFlow(false)
        override val isListening: StateFlow<Boolean> = _listening

        private val _speaking = MutableStateFlow(false)
        override val isSpeaking: StateFlow<Boolean> = _speaking

        private val _ttsReady = MutableStateFlow(ttsReadyInitial)
        override val isTtsReady: StateFlow<Boolean> = _ttsReady

        var startListeningCalls = 0
        var stopListeningCalls = 0
        var interruptCalls = 0
        var releaseCalls = 0
        val spokenTexts = mutableListOf<String>()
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
            spokenTexts.add(text)
            _speaking.value = true
            lastSpeakDone = onComplete
        }

        override fun interruptSpeech() {
            interruptCalls++
            _speaking.value = false
        }

        override fun release() {
            releaseCalls++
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

    private class FakeDriver(
        override var isConnected: Boolean = true,
        private val screens: MutableList<UiScreenSnapshot> = mutableListOf()
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeDriver"
        val clickedNodeIds = mutableListOf<String>()
        val setTextCalls = mutableListOf<Pair<String, String>>()
        val scrollCalls = mutableListOf<Pair<String, Boolean>>()
        var backCalls = 0
        var homeCalls = 0
        var recentsCalls = 0
        private var currentIndex = 0
        var advanceScreenOnAction = true

        override suspend fun captureScreen(): UiScreenSnapshot? {
            if (!isConnected || screens.isEmpty()) return null
            return screens[currentIndex.coerceAtMost(screens.lastIndex)]
        }

        private fun advance() {
            if (advanceScreenOnAction && currentIndex < screens.lastIndex) {
                currentIndex++
            }
        }

        override suspend fun performClick(nodeId: String): Boolean {
            clickedNodeIds.add(nodeId)
            advance()
            return true
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean {
            setTextCalls.add(nodeId to text)
            advance()
            return true
        }

        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean {
            scrollCalls.add(nodeId to forward)
            advance()
            return true
        }

        override suspend fun performBack(): Boolean {
            backCalls++
            advance()
            return true
        }

        override suspend fun performHome(): Boolean {
            homeCalls++
            advance()
            return true
        }

        override suspend fun performRecents(): Boolean {
            recentsCalls++
            advance()
            return true
        }

        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = false
    }

    private fun settingsSnapshot(
        batteryTitle: String = "Battery",
        includeSendButton: Boolean = false
    ): UiScreenSnapshot = UiScreenSnapshot(
        packageName = "com.android.settings",
        activityName = "SettingsActivity",
        root = AccessibleNode(
            nodeId = "root",
            packageName = "com.android.settings",
            className = "android.widget.ScrollView",
            isScrollable = true,
            supportsScrollForward = true,
            supportsScrollBackward = true,
            children = buildList {
                add(
                    AccessibleNode(
                        nodeId = "n_wifi",
                        packageName = "com.android.settings",
                        className = "android.widget.Button",
                        text = "Network",
                        isClickable = true,
                        bounds = NodeBounds(0, 100, 1080, 220)
                    )
                )
                add(
                    AccessibleNode(
                        nodeId = "n_battery",
                        packageName = "com.android.settings",
                        className = "android.widget.Button",
                        text = batteryTitle,
                        isClickable = true,
                        bounds = NodeBounds(0, 230, 1080, 350)
                    )
                )
                add(
                    AccessibleNode(
                        nodeId = "n_search",
                        packageName = "com.android.settings",
                        className = "android.widget.EditText",
                        hintText = "Search settings",
                        isEditable = true,
                        supportsSetText = true,
                        bounds = NodeBounds(0, 10, 1080, 90)
                    )
                )
                add(
                    AccessibleNode(
                        nodeId = "n_pw",
                        packageName = "com.android.settings",
                        className = "android.widget.EditText",
                        text = "[REDACTED_PASSWORD]",
                        isEditable = true,
                        bounds = NodeBounds(0, 360, 1080, 440)
                    )
                )
                if (includeSendButton) {
                    add(
                        AccessibleNode(
                            nodeId = "n_send",
                            packageName = "com.android.settings",
                            className = "android.widget.Button",
                            text = "Send",
                            isClickable = true,
                            bounds = NodeBounds(0, 450, 400, 540)
                        )
                    )
                }
            }
        )
    )

    private fun batteryDetailSnapshot(): UiScreenSnapshot = UiScreenSnapshot(
        packageName = "com.android.settings",
        activityName = "PowerUsageSummary",
        root = AccessibleNode(
            nodeId = "root2",
            packageName = "com.android.settings",
            children = listOf(
                AccessibleNode(
                    nodeId = "n_pct",
                    packageName = "com.android.settings",
                    text = "82% remaining"
                )
            )
        )
    )

    private fun readyCaps(
        mic: Boolean = true,
        overlay: Boolean = true,
        a11yConnected: Boolean = true,
        sttAvailable: Boolean = true
    ) = SkydivingCapabilityStatus(
        recordAudioGranted = mic,
        overlayPermissionGranted = overlay,
        accessibilityDeclared = true,
        accessibilityEnabledInSettings = a11yConnected,
        accessibilityConnected = a11yConnected,
        speechRecognizerAvailable = sttAvailable,
        ttsReady = true
    )

    @Test
    fun `startSession blocks honestly without mic permission and never starts overlay`() = runTest {
        val voice = FakeVoiceController()
        val driver = FakeDriver(screens = mutableListOf(settingsSnapshot()))
        var overlayStarted = false
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = voice,
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { false to "no" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps(mic = false) },
            settleFn = {},
            scope = this
        ).also { it.onStartOverlayRequested = { overlayStarted = true } }

        val started = manager.startSession()
        assertFalse(started)
        assertEquals(SkydivingSessionState.BLOCKED, manager.uiState.value.sessionState)
        assertEquals(SkydivingVerificationStatus.BLOCKED, manager.uiState.value.verificationStatus)
        assertFalse(overlayStarted)
        assertEquals(0, voice.startListeningCalls)
    }

    @Test
    fun `session lifecycle covers listening, partial transcript, tts interrupt, pause, dismiss without stop, and stop`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val voice = FakeVoiceController()
        val driver = FakeDriver(screens = mutableListOf(settingsSnapshot(), batteryDetailSnapshot()))
        var overlayStarted = 0
        var overlayStopped = 0

        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = voice,
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "Launched" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = scope
        ).also {
            it.onStartOverlayRequested = { overlayStarted++ }
            it.onStopOverlayRequested = { overlayStopped++ }
        }

        assertTrue(manager.startSession())
        scope.advanceUntilIdle()

        assertEquals(1, overlayStarted)
        assertEquals(SkydivingSessionState.LISTENING, manager.uiState.value.sessionState)
        assertEquals(SkydivingMarkVisualState.LISTENING, manager.overlayState.value.markState)

        // Partial transcript updates live overlay text
        voice.lastEventCallback?.invoke(SkydivingSpeechEvent.PartialResult("tap battery"))
        assertEquals("tap battery", manager.overlayState.value.partialTranscript)

        // Dismissing response area must NOT stop SKYDIVING
        manager.dismissResponseArea()
        assertTrue(manager.overlayState.value.isResponseDismissed)
        assertTrue(manager.uiState.value.sessionState.isRunning)

        // Pause stops mic & sets PAUSED mark state
        manager.pauseSession()
        assertEquals(SkydivingSessionState.PAUSED, manager.uiState.value.sessionState)
        assertEquals(SkydivingMarkVisualState.PAUSED, manager.overlayState.value.markState)

        // Speaking barge-in interrupt
        manager.handleVoiceCommand("resume")
        scope.advanceUntilIdle()
        voice.speak("Reading screen aloud") {}
        manager.interruptSpeech()
        assertTrue(voice.interruptCalls >= 1)

        // Stop shuts down overlay and mic
        manager.stopSession()
        assertEquals(SkydivingSessionState.STOPPED, manager.uiState.value.sessionState)
        assertEquals(SkydivingMarkVisualState.STOPPED, manager.overlayState.value.markState)
        assertEquals(1, overlayStopped)
    }

    @Test
    fun `quiet speech timeouts stop auto-listening after bounded retries instead of looping`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val voice = FakeVoiceController()
        val driver = FakeDriver(screens = mutableListOf(settingsSnapshot()))
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = voice,
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = scope
        )

        manager.startSession()
        scope.advanceUntilIdle()
        assertEquals(1, voice.startListeningCalls)

        // First quiet timeout retries once
        voice.lastEventCallback?.invoke(SkydivingSpeechEvent.Error(7, "No match", isNoMatchOrTimeout = true))
        scope.advanceUntilIdle()
        assertEquals(2, voice.startListeningCalls)

        // Second quiet timeout backs off to ACTIVE standby (does NOT loop forever)
        voice.lastEventCallback?.invoke(SkydivingSpeechEvent.Error(6, "Timeout", isNoMatchOrTimeout = true))
        scope.advanceUntilIdle()
        assertEquals(2, voice.startListeningCalls)
        assertEquals(SkydivingSessionState.ACTIVE, manager.uiState.value.sessionState)
        assertTrue(manager.uiState.value.statusLine.contains("Standby"))
    }

    @Test
    fun `screen observation redacts password labels and resolves click by ordinal index and verifies change`() = runTest {
        val driver = FakeDriver(screens = mutableListOf(settingsSnapshot(), batteryDetailSnapshot()))
        val observer = SkydivingScreenObserver({ driver })
        val summary = observer.observeScreen().second!!

        assertFalse(summary.elements.any { it.label.contains("REDACTED_PASSWORD") })
        assertTrue(summary.elements.any { it.label == "Battery" && it.isClickable })

        val manager = SkydivingSessionManager(
            observer = observer,
            voiceController = FakeVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )

        // Tap by natural ordinal ("tap the second one" -> Network is [1], Battery is [2] or scrollable root is [1]...)
        val batteryIndex = summary.elements.first { it.label == "Battery" }.index
        val outcome = manager.handleVoiceCommand("tap item $batteryIndex")
        assertEquals(listOf("n_battery"), driver.clickedNodeIds)
        assertEquals(SkydivingVerificationStatus.VERIFIED, outcome.verificationStatus)
        assertTrue(outcome.screenChanged)
    }

    @Test
    fun `action with no visible screen change reports ATTEMPTED instead of VERIFIED`() = runTest {
        val driver = FakeDriver(screens = mutableListOf(settingsSnapshot())).apply {
            advanceScreenOnAction = false
        }
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = FakeVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )

        val outcome = manager.handleVoiceCommand("scroll down")
        assertEquals(1, driver.scrollCalls.size)
        assertEquals(SkydivingVerificationStatus.ATTEMPTED, outcome.verificationStatus)
    }

    @Test
    fun `consequential actions require explicit user approval before clicking`() = runTest {
        val driver = FakeDriver(
            screens = mutableListOf(settingsSnapshot(includeSendButton = true), batteryDetailSnapshot())
        )
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = FakeVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )

        manager.handleVoiceCommand("tap Send")
        assertEquals(SkydivingSessionState.AWAITING_AUTHORIZATION, manager.uiState.value.sessionState)
        assertNotNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())

        // Deny cancels safely with zero clicks
        manager.denyPendingAuthorization()
        assertNull(manager.uiState.value.pendingAuthorization)
        assertTrue(driver.clickedNodeIds.isEmpty())

        // Ask again and approve explicitly -> now executes and verifies
        manager.handleVoiceCommand("tap Send")
        assertNotNull(manager.uiState.value.pendingAuthorization)
        val approved = manager.approvePendingAuthorization()
        assertNotNull(approved)
        assertEquals(listOf("n_send"), driver.clickedNodeIds)
        assertEquals(SkydivingVerificationStatus.VERIFIED, approved?.verificationStatus)
    }

    @Test
    fun `ambient chatter is ignored and AI fallback still passes consequential guard`() = runTest {
        val engineWithAi = SkydivingCommandEngine(
            aiPlanner = SkydivingAiPlanner { utterance, _, _ ->
                if (utterance.contains("finish")) {
                    SkydivingActionPlan.ClickElement(targetQuery = "Delete Account")
                } else null
            }
        )
        assertNull(engineWithAi.interpret("um", null, emptyList()))
        assertNull(engineWithAi.interpret("yeah", null, emptyList()))
        assertNull(
            engineWithAi.interpret(
                "i was talking to my friend yesterday about going to the store and getting coffee later",
                null,
                emptyList()
            )
        )

        // Follow-up inherits last scroll action
        val scrollFollowUp = engineWithAi.interpret(
            "scroll more",
            null,
            emptyList(),
            lastActionPlan = SkydivingActionPlan.Scroll(ScrollDirection.UP)
        )
        assertEquals(SkydivingActionPlan.Scroll(ScrollDirection.UP), scrollFollowUp)

        // AI-planned click still gets flagged consequential
        val aiPlan = engineWithAi.interpret("nova finish removing it", null, emptyList())
        assertTrue(aiPlan is SkydivingActionPlan.ClickElement)
        assertTrue((aiPlan as SkydivingActionPlan.ClickElement).isConsequential)
    }

    @Test
    fun `floating indicator renders mark, connected response panel, and auth buttons`() {
        var dismissClicks = 0
        var approveClicks = 0
        var stopClicks = 0

        composeTestRule.setContent {
            NovaTheme {
                SkydivingFloatingIndicator(
                    state = SkydivingOverlayState(
                        isOverlayShowing = true,
                        isResponseDismissed = false,
                        markState = SkydivingMarkVisualState.ACTIVE,
                        sessionState = SkydivingSessionState.AWAITING_AUTHORIZATION,
                        statusLine = "Approval needed",
                        responseText = "Sending a message requires your explicit approval.",
                        pendingAuthorization = SkydivingPendingAuthorization(
                            id = "a1",
                            commandText = "tap Send",
                            actionLabel = "Tap \"Send\"",
                            targetSummary = "Send",
                            reason = "Sending requires approval.",
                            plan = SkydivingActionPlan.ClickElement(targetQuery = "Send", isConsequential = true)
                        )
                    ),
                    onToggleResponse = {},
                    onToggleExpanded = {},
                    onDismissResponse = { dismissClicks++ },
                    onToggleMicOrInterrupt = {},
                    onTogglePauseResume = {},
                    onStopSession = { stopClicks++ },
                    onApproveAuth = { approveClicks++ },
                    onDenyAuth = {}
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("skydiving_floating_mark").assertIsDisplayed()
        composeTestRule.onNodeWithTag("skydiving_response_panel").assertIsDisplayed()
        composeTestRule.onNodeWithTag("skydiving_overlay_approve_button").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("skydiving_dismiss_response_button").performClick()
        composeTestRule.onNodeWithTag("skydiving_overlay_stop_button").performClick()

        assertEquals(1, approveClicks)
        assertEquals(1, dismissClicks)
        assertEquals(1, stopClicks)
    }
}
