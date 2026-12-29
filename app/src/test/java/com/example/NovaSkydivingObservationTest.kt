package com.example

import com.example.automation.AccessibleNode
import com.example.automation.NodeBounds
import com.example.automation.UiAutomationDriver
import com.example.automation.UiScreenSnapshot
import com.example.skydiving.SkydivingActionPlan
import com.example.skydiving.SkydivingAppLauncher
import com.example.skydiving.SkydivingCapabilityStatus
import com.example.skydiving.SkydivingCommandEngine
import com.example.skydiving.SkydivingElementResolution
import com.example.skydiving.SkydivingObservationSource
import com.example.skydiving.SkydivingObservationStatus
import com.example.skydiving.SkydivingScreenKind
import com.example.skydiving.SkydivingScreenObserver
import com.example.skydiving.SkydivingSessionManager
import com.example.skydiving.SkydivingSpeechEvent
import com.example.skydiving.SkydivingVerificationStatus
import com.example.skydiving.SkydivingVoiceController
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaSkydivingObservationTest {

    private class SilentVoiceController : SkydivingVoiceController {
        private val _listening = MutableStateFlow(false)
        override val isListening: StateFlow<Boolean> = _listening
        private val _speaking = MutableStateFlow(false)
        override val isSpeaking: StateFlow<Boolean> = _speaking
        private val _ttsReady = MutableStateFlow(false)
        override val isTtsReady: StateFlow<Boolean> = _ttsReady
        override fun isRecognitionAvailable(): Boolean = true
        override fun startListening(languageCode: String, onEvent: (SkydivingSpeechEvent) -> Unit) { _listening.value = true }
        override fun stopListening() { _listening.value = false }
        override fun speak(text: String, speechRate: Float, languageCode: String, onComplete: () -> Unit) { onComplete() }
        override fun interruptSpeech() {}
        override fun release() {}
    }

    private class SequenceDriver(
        override var isConnected: Boolean = true,
        private val captureQueue: MutableList<UiScreenSnapshot?> = mutableListOf(),
        private val throwOnCapture: Boolean = false
    ) : UiAutomationDriver {
        override val driverLabel: String = "SequenceDriver"
        override var lastActionError: String? = null
        val clickedIds = mutableListOf<String>()
        val setTextCalls = mutableListOf<Pair<String, String>>()
        var captureCount = 0

        override suspend fun captureScreen(): UiScreenSnapshot? {
            captureCount++
            if (!isConnected) return null
            if (throwOnCapture) throw IllegalStateException("Binder died")
            if (captureQueue.isEmpty()) return null
            return if (captureQueue.size == 1) captureQueue[0] else captureQueue.removeAt(0)
        }

        override suspend fun performClick(nodeId: String): Boolean {
            clickedIds.add(nodeId)
            return true
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean {
            setTextCalls.add(nodeId to text)
            return true
        }

        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = false
    }

    private fun readyCaps() = SkydivingCapabilityStatus(
        recordAudioGranted = true,
        overlayPermissionGranted = false,
        accessibilityDeclared = true,
        accessibilityEnabledInSettings = true,
        accessibilityConnected = true,
        speechRecognizerAvailable = true,
        ttsReady = false
    )

    @Test
    fun `observer extracts rich roles, states, hierarchy, disabled nodes, and resource-id icon fallback`() = runTest {
        val snapshot = UiScreenSnapshot(
            packageName = "com.example.notes",
            activityName = "NoteEditorActivity",
            windowTitle = "Edit Note",
            changeSequence = 7L,
            root = AccessibleNode(
                nodeId = "root",
                packageName = "com.example.notes",
                className = "android.widget.LinearLayout",
                depth = 0,
                children = listOf(
                    AccessibleNode(
                        nodeId = "hdr",
                        packageName = "com.example.notes",
                        className = "android.widget.TextView",
                        text = "My Note",
                        isHeading = true,
                        depth = 1,
                        parentNodeId = "root"
                    ),
                    AccessibleNode(
                        nodeId = "icon_search",
                        packageName = "com.example.notes",
                        className = "android.widget.ImageButton",
                        viewIdResourceName = "com.example.notes:id/action_search",
                        isClickable = true,
                        depth = 1,
                        parentNodeId = "root",
                        bounds = NodeBounds(900, 20, 1020, 120)
                    ),
                    AccessibleNode(
                        nodeId = "tab_all",
                        packageName = "com.example.notes",
                        className = "android.widget.TabWidget",
                        text = "All",
                        isClickable = true,
                        isSelected = true,
                        depth = 1,
                        parentNodeId = "root"
                    ),
                    AccessibleNode(
                        nodeId = "sw_sync",
                        packageName = "com.example.notes",
                        className = "android.widget.Switch",
                        text = "Cloud Sync",
                        isClickable = true,
                        isCheckable = true,
                        isChecked = true,
                        stateDescription = "On",
                        depth = 1,
                        parentNodeId = "root"
                    ),
                    AccessibleNode(
                        nodeId = "btn_save",
                        packageName = "com.example.notes",
                        className = "android.widget.Button",
                        text = "Save",
                        isClickable = true,
                        isEnabled = false,
                        depth = 1,
                        parentNodeId = "root"
                    )
                )
            )
        )

        val driver = SequenceDriver(captureQueue = mutableListOf(snapshot))
        val observer = SkydivingScreenObserver(driverProvider = { driver }, clockFn = { 12345L })
        val obs = observer.observe()

        assertEquals(SkydivingObservationStatus.OBSERVED, obs.status)
        assertEquals(SkydivingObservationSource.ACCESSIBILITY_LIVE, obs.source)
        val sum = obs.summary!!
        assertEquals(12345L, sum.capturedAtMs)
        assertEquals("Edit Note", sum.windowTitle)
        assertEquals(7L, sum.screenChangeSequence)

        val searchEl = sum.elements.first { it.nodeId == "icon_search" }
        assertEquals("search", searchEl.label)
        assertTrue(searchEl.labelFromResourceId)
        assertEquals("button", searchEl.role)

        val tabEl = sum.elements.first { it.nodeId == "tab_all" }
        assertEquals("tab", tabEl.role)
        assertTrue(tabEl.isSelected)

        val swEl = sum.elements.first { it.nodeId == "sw_sync" }
        assertEquals("switch", swEl.role)
        assertTrue(swEl.isCheckable && swEl.isChecked)
        assertEquals("On", swEl.stateDescription)

        val saveEl = sum.elements.first { it.nodeId == "btn_save" }
        assertFalse(saveEl.isEnabled)
        assertTrue(saveEl.toCompactLine().contains("disabled"))
        assertEquals(1, saveEl.depth)
        assertEquals("root", saveEl.parentNodeId)
    }

    @Test
    fun `observer detects partial truncated trees, transitioning screens, error screens, and multilingual permission prompts`() = runTest {
        val truncated = UiScreenSnapshot(
            packageName = "com.example.big",
            isTruncated = true,
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.big",
                children = listOf(AccessibleNode(nodeId = "c", packageName = "com.example.big", text = "Header"))
            )
        )
        val truncatedObs = SkydivingScreenObserver({ SequenceDriver(captureQueue = mutableListOf(truncated)) }).observe()
        assertEquals(SkydivingObservationStatus.PARTIAL, truncatedObs.status)
        assertTrue(truncatedObs.summary!!.isTruncated)

        val loading = UiScreenSnapshot(
            packageName = "com.example.app",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.app",
                children = listOf(
                    AccessibleNode(nodeId = "p", packageName = "com.example.app", className = "android.widget.ProgressBar"),
                    AccessibleNode(nodeId = "t", packageName = "com.example.app", text = "Loading...")
                )
            )
        )
        val loadingObs = SkydivingScreenObserver({ SequenceDriver(captureQueue = mutableListOf(loading)) }).observe()
        assertEquals(SkydivingObservationStatus.TRANSITIONING, loadingObs.status)
        assertEquals(SkydivingScreenKind.LOADING, loadingObs.summary!!.screenKind)

        val errorSnap = UiScreenSnapshot(
            packageName = "com.example.app",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.app",
                children = listOf(
                    AccessibleNode(nodeId = "e", packageName = "com.example.app", text = "Something went wrong"),
                    AccessibleNode(nodeId = "b", packageName = "com.example.app", text = "Try again", isClickable = true)
                )
            )
        )
        val errorObs = SkydivingScreenObserver({ SequenceDriver(captureQueue = mutableListOf(errorSnap)) }).observe()
        assertTrue(errorObs.summary!!.isError)
        assertEquals(SkydivingScreenKind.ERROR, errorObs.summary!!.screenKind)

        val arabicPerm = UiScreenSnapshot(
            packageName = "com.google.android.permissioncontroller",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.google.android.permissioncontroller",
                children = listOf(
                    AccessibleNode(nodeId = "a", packageName = "com.google.android.permissioncontroller", text = "سماح", isClickable = true),
                    AccessibleNode(nodeId = "d", packageName = "com.google.android.permissioncontroller", text = "رفض", isClickable = true)
                )
            )
        )
        assertTrue(arabicPerm.isPermissionPrompt())
    }

    @Test
    fun `observer redacts passwords, OTP codes even before keyword node, and card numbers`() = runTest {
        val sensitive = UiScreenSnapshot(
            packageName = "com.example.bank",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.bank",
                children = listOf(
                    AccessibleNode(nodeId = "otp", packageName = "com.example.bank", text = "482910"),
                    AccessibleNode(nodeId = "card", packageName = "com.example.bank", text = "4111 1111 1111 1234"),
                    AccessibleNode(nodeId = "kw", packageName = "com.example.bank", text = "Enter verification code"),
                    AccessibleNode(nodeId = "pw", packageName = "com.example.bank", className = "android.widget.EditText", isPassword = true, isEditable = true, text = "s3cr3t")
                )
            )
        )
        val obs = SkydivingScreenObserver({ SequenceDriver(captureQueue = mutableListOf(sensitive)) }).observe()
        val sum = obs.summary!!
        assertTrue(sum.isSensitive)
        assertEquals(SkydivingScreenKind.SENSITIVE, sum.screenKind)

        val prompt = sum.toPromptContext()
        val spoken = sum.spokenSummary()
        assertFalse(prompt.contains("482910"))
        assertFalse(prompt.contains("4111 1111 1111 1234"))
        assertFalse(prompt.contains("s3cr3t"))
        assertFalse(spoken.contains("482910"))
        assertFalse(spoken.contains("s3cr3t"))
        assertTrue(spoken.contains("Sensitive fields were hidden"))
    }

    @Test
    fun `multilingual semantic matching and consequential safety classification work across scripts`() = runTest {
        val arabicScreen = UiScreenSnapshot(
            packageName = "com.example.notes",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.notes",
                children = listOf(
                    AccessibleNode(nodeId = "btn_ar_search", packageName = "com.example.notes", className = "android.widget.ImageButton", contentDescription = "بحث", isClickable = true),
                    AccessibleNode(nodeId = "btn_ar_save", packageName = "com.example.notes", className = "android.widget.Button", text = "حفظ", isClickable = true),
                    AccessibleNode(nodeId = "btn_ar_send", packageName = "com.example.notes", className = "android.widget.Button", text = "إرسال", isClickable = true)
                )
            )
        )
        val observer = SkydivingScreenObserver({ SequenceDriver(captureQueue = mutableListOf(arabicScreen)) })
        val obs = observer.observe()
        val sum = obs.summary!!

        val searchRes = observer.resolveClickTarget(obs.snapshot!!, sum, targetQuery = "search", roleHint = "icon")
        assertTrue(searchRes is SkydivingElementResolution.Resolved)
        assertEquals("btn_ar_search", (searchRes as SkydivingElementResolution.Resolved).element.nodeId)

        val saveRes = observer.resolveClickTarget(obs.snapshot!!, sum, targetQuery = "save", roleHint = "button")
        assertTrue(saveRes is SkydivingElementResolution.Resolved)
        assertEquals("btn_ar_save", (saveRes as SkydivingElementResolution.Resolved).element.nodeId)

        val arabicSend = SkydivingCommandEngine.applySafetyClassification(
            SkydivingActionPlan.ClickElement(targetQuery = "إرسال")
        )
        assertTrue(arabicSend.isConsequential)
        val germanDelete = SkydivingCommandEngine.applySafetyClassification(
            SkydivingActionPlan.ClickElement(targetQuery = "löschen")
        )
        assertTrue(germanDelete.isConsequential)
    }

    @Test
    fun `open second conversation resolves ordinal list item instead of OpenApp and respects tabs`() = runTest {
        val chatList = UiScreenSnapshot(
            packageName = "com.whatsapp",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.whatsapp",
                children = listOf(
                    AccessibleNode(nodeId = "tab_chats", packageName = "com.whatsapp", className = "android.widget.TabWidget", text = "Chats", isClickable = true),
                    AccessibleNode(nodeId = "c1", packageName = "com.whatsapp", text = "Alice", isClickable = true, depth = 2, parentNodeId = "r"),
                    AccessibleNode(nodeId = "c2", packageName = "com.whatsapp", text = "Bob", isClickable = true, depth = 2, parentNodeId = "r")
                )
            )
        )
        val chatDetail = UiScreenSnapshot(
            packageName = "com.whatsapp",
            activityName = "ConversationActivity",
            root = AccessibleNode(
                nodeId = "r2",
                packageName = "com.whatsapp",
                children = listOf(AccessibleNode(nodeId = "m", packageName = "com.whatsapp", text = "Hey from Bob"))
            )
        )
        val driver = SequenceDriver(captureQueue = mutableListOf(chatList, chatList, chatDetail))
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { false to "should not launch app" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )

        val outcome = manager.handleVoiceCommand("open the second conversation")
        assertEquals(listOf("c2"), driver.clickedIds)
        assertEquals(SkydivingVerificationStatus.VERIFIED, outcome.verificationStatus)
    }

    @Test
    fun `stale detection invalidates cached screen when sequence advances or time expires`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var nowMs = 1_000L
        var liveSeq = 5L
        val seqFlow = MutableStateFlow(5L)
        val snap = UiScreenSnapshot(
            packageName = "com.android.settings",
            changeSequence = 5L,
            root = AccessibleNode(nodeId = "r", packageName = "com.android.settings", children = listOf(AccessibleNode(nodeId = "b", packageName = "com.android.settings", text = "Display", isClickable = true)))
        )
        val observer = SkydivingScreenObserver(
            driverProvider = { SequenceDriver(captureQueue = mutableListOf(snap)) },
            clockFn = { nowMs },
            screenChangeSequenceProvider = { liveSeq }
        )
        val initial = observer.observe().summary!!
        assertFalse(observer.isStale(initial))

        // Sequence advance marks stale
        liveSeq = 6L
        assertTrue(observer.isStale(initial))

        // Time expiry marks stale even with same sequence
        liveSeq = 5L
        nowMs += SkydivingScreenObserver.STALE_THRESHOLD_MS + 1L
        assertTrue(observer.isStale(initial))

        // Session manager marks cached currentScreen stale upon live screenChangeSequenceFlow emission
        nowMs = 1_000L
        val manager = SkydivingSessionManager(
            observer = observer,
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { SequenceDriver(captureQueue = mutableListOf(snap)) },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = scope,
            screenChangeSequenceFlow = seqFlow
        )
        manager.startSession()
        scope.advanceUntilIdle()
        assertEquals(SkydivingObservationStatus.OBSERVED, manager.uiState.value.observationStatus)

        seqFlow.value = 9L
        scope.advanceUntilIdle()
        assertEquals(SkydivingObservationStatus.STALE, manager.uiState.value.observationStatus)
        assertTrue(manager.uiState.value.currentScreen!!.isStale)
        manager.stopSession()
    }

    @Test
    fun `unavailable Accessibility and capture exception clear stale screen and report exact failure`() = runTest {
        val goodSnap = UiScreenSnapshot(
            packageName = "com.android.settings",
            root = AccessibleNode(nodeId = "r", packageName = "com.android.settings", children = listOf(AccessibleNode(nodeId = "b", packageName = "com.android.settings", text = "Battery", isClickable = true)))
        )
        var driver: SequenceDriver? = SequenceDriver(captureQueue = mutableListOf(goodSnap))
        val observer = SkydivingScreenObserver({ driver })
        val manager = SkydivingSessionManager(
            observer = observer,
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps( ) },
            settleFn = {},
            scope = this
        )

        val read1 = manager.handleVoiceCommand("what is currently on my screen?")
        assertEquals(SkydivingVerificationStatus.VERIFIED, read1.verificationStatus)
        assertNotNull(manager.uiState.value.currentScreen)

        // Disconnect Accessibility -> must clear stale screen and report ACCESSIBILITY_UNAVAILABLE
        driver = null
        val read2 = manager.handleVoiceCommand("what is currently on my screen?")
        assertEquals(SkydivingVerificationStatus.BLOCKED, read2.verificationStatus)
        assertEquals(SkydivingObservationStatus.ACCESSIBILITY_UNAVAILABLE, manager.uiState.value.observationStatus)
        assertNull(manager.uiState.value.currentScreen)

        // Capture exception -> FAILED
        driver = SequenceDriver(throwOnCapture = true)
        val read3 = manager.handleVoiceCommand("read screen")
        assertEquals(SkydivingVerificationStatus.BLOCKED, read3.verificationStatus)
        assertEquals(SkydivingObservationStatus.FAILED, manager.uiState.value.observationStatus)
        assertTrue(read3.responseText.contains("Binder died"))
    }

    @Test
    fun `toggle command skips already-off switch, verifies flip on delayed transition, and reports ATTEMPTED if unchanged`() = runTest {
        fun switchSnap(checked: Boolean) = UiScreenSnapshot(
            packageName = "com.android.settings",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.android.settings",
                children = listOf(
                    AccessibleNode(
                        nodeId = "sw_bt",
                        packageName = "com.android.settings",
                        className = "android.widget.Switch",
                        viewIdResourceName = "com.android.settings:id/switch_bt",
                        text = "Bluetooth",
                        isClickable = true,
                        isCheckable = true,
                        isChecked = checked
                    )
                )
            )
        )

        // Already off -> zero clicks, VERIFIED
        val alreadyOffDriver = SequenceDriver(captureQueue = mutableListOf(switchSnap(false)))
        val alreadyOffManager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ alreadyOffDriver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { alreadyOffDriver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val skipped = alreadyOffManager.handleVoiceCommand("turn this setting off")
        assertTrue(alreadyOffDriver.clickedIds.isEmpty())
        assertEquals(SkydivingVerificationStatus.VERIFIED, skipped.verificationStatus)
        assertTrue(skipped.responseText.contains("already off"))

        // On -> delayed flip on 2nd post-action poll -> VERIFIED
        val delayedFlipDriver = SequenceDriver(
            captureQueue = mutableListOf(switchSnap(true), switchSnap(true), switchSnap(true), switchSnap(false))
        )
        val flipManager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ delayedFlipDriver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { delayedFlipDriver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val flipped = flipManager.handleVoiceCommand("turn this setting off")
        assertEquals(listOf("sw_bt"), delayedFlipDriver.clickedIds)
        assertEquals(SkydivingVerificationStatus.VERIFIED, flipped.verificationStatus)

        // On -> click succeeds but switch remains on -> ATTEMPTED (never claims turned off)
        val stuckDriver = SequenceDriver(captureQueue = mutableListOf(switchSnap(true)))
        val stuckManager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ stuckDriver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { stuckDriver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val stuck = stuckManager.handleVoiceCommand("turn this setting off")
        assertEquals(SkydivingVerificationStatus.ATTEMPTED, stuck.verificationStatus)
        assertTrue(stuck.responseText.contains("couldn't confirm"))
    }

    @Test
    fun `TypeText distinguishes text verified in target editable field from text only elsewhere on screen`() = runTest {
        fun searchSnap(inputText: String?, suggestionText: String? = null) = UiScreenSnapshot(
            packageName = "com.android.settings",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.android.settings",
                children = buildList {
                    add(
                        AccessibleNode(
                            nodeId = "et_search",
                            packageName = "com.android.settings",
                            className = "android.widget.EditText",
                            viewIdResourceName = "com.android.settings:id/search_input",
                            hintText = "Search",
                            text = inputText,
                            isEditable = true,
                            supportsSetText = true,
                            bounds = NodeBounds(0, 10, 1000, 90)
                        )
                    )
                    if (suggestionText != null) {
                        add(AccessibleNode(nodeId = "tv_s", packageName = "com.android.settings", text = suggestionText))
                    }
                }
            )
        )

        // Verified inside editable field
        val okDriver = SequenceDriver(captureQueue = mutableListOf(searchSnap(null), searchSnap(null), searchSnap("battery")))
        val okManager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ okDriver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { okDriver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val okRes = okManager.handleVoiceCommand("type battery")
        assertEquals(SkydivingVerificationStatus.VERIFIED, okRes.verificationStatus)

        // Only visible in a non-editable text node -> COMPLETED, NOT VERIFIED
        val weakDriver = SequenceDriver(captureQueue = mutableListOf(searchSnap(null), searchSnap(null), searchSnap(null, suggestionText = "battery")))
        val weakManager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ weakDriver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { weakDriver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val weakRes = weakManager.handleVoiceCommand("type battery")
        assertEquals(SkydivingVerificationStatus.COMPLETED, weakRes.verificationStatus)
    }

    @Test
    fun `find command locates visible element without clicking and reports disabled state`() = runTest {
        val snap = UiScreenSnapshot(
            packageName = "com.example.notes",
            root = AccessibleNode(
                nodeId = "r",
                packageName = "com.example.notes",
                children = listOf(
                    AccessibleNode(
                        nodeId = "btn_save",
                        packageName = "com.example.notes",
                        className = "android.widget.Button",
                        text = "Save",
                        isClickable = true,
                        isEnabled = false
                    )
                )
            )
        )
        val driver = SequenceDriver(captureQueue = mutableListOf(snap))
        val manager = SkydivingSessionManager(
            observer = SkydivingScreenObserver({ driver }),
            voiceController = SilentVoiceController(),
            commandEngine = SkydivingCommandEngine(),
            appLauncher = SkydivingAppLauncher { true to "ok" },
            driverProvider = { driver },
            capabilityProvider = { readyCaps() },
            settleFn = {},
            scope = this
        )
        val outcome = manager.handleVoiceCommand("find the Save button")
        assertTrue(driver.clickedIds.isEmpty())
        assertEquals(SkydivingVerificationStatus.VERIFIED, outcome.verificationStatus)
        assertTrue(outcome.responseText.contains("Save"))
        assertTrue(outcome.responseText.contains("disabled"))

        // Attempting to tap the disabled button refuses honestly
        val tapDisabled = manager.handleVoiceCommand("tap Save")
        assertTrue(driver.clickedIds.isEmpty())
        assertEquals(SkydivingVerificationStatus.BLOCKED, tapDisabled.verificationStatus)
    }
}
