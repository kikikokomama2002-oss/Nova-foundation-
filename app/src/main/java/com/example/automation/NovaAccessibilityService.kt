package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * User-enabled AccessibilityService implementing live [UiAutomationDriver] support
 * for [UiAutomationStateMachine], [AccessibilityUiAutomationBridge], and [AccessibilitySelfTestRunner].
 *
 * Registered in AndroidManifest.xml with BIND_ACCESSIBILITY_SERVICE for personal
 * sideloaded builds. Remains inactive until the user explicitly enables it in
 * Android Settings -> Accessibility.
 */
class NovaAccessibilityService : AccessibilityService(), UiAutomationDriver {

    private val nodeRegistry = LinkedHashMap<String, AccessibilityNodeInfo>()
    private val snapshotCounter = AtomicLong(0L)

    @Volatile
    private var currentSnapshotGen: Long = 0L

    @Volatile
    private var lastActivityName: String? = null

    @Volatile
    override var lastActionError: String? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        lastActionError = null
        activeRef.set(this)
        _connectionStateFlow.value = AccessibilityConnectionState.CONNECTED
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.className?.toString()?.takeIf { it.isNotBlank() }?.let {
                lastActivityName = it
            }
        }
    }

    override fun onInterrupt() {
        lastActionError = "AccessibilityService interrupted by Android system."
        _connectionStateFlow.value = AccessibilityConnectionState.TEMPORARILY_DISCONNECTED
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearNodeRegistry()
        lastActionError = "AccessibilityService unbound by Android system."
        if (activeRef.compareAndSet(this, null)) {
            _connectionStateFlow.value = if (isServiceEnabledInSettings(this)) {
                AccessibilityConnectionState.TEMPORARILY_DISCONNECTED
            } else {
                AccessibilityConnectionState.DISABLED_IN_SETTINGS
            }
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearNodeRegistry()
        lastActionError = "AccessibilityService destroyed."
        if (activeRef.compareAndSet(this, null)) {
            _connectionStateFlow.value = if (isServiceEnabledInSettings(this)) {
                AccessibilityConnectionState.TEMPORARILY_DISCONNECTED
            } else {
                AccessibilityConnectionState.DISABLED_IN_SETTINGS
            }
        }
        super.onDestroy()
    }

    override val isConnected: Boolean
        get() = activeRef.get() === this

    override val driverLabel: String
        get() = "NovaAccessibilityService (Live Android Accessibility)"

    override suspend fun captureScreen(): UiScreenSnapshot? {
        val root = resolveActiveRoot() ?: run {
            lastActionError = "No active window node tree available (screen may be locked, protected by FLAG_SECURE, or transitioning)."
            return null
        }

        val gen = snapshotCounter.incrementAndGet()
        val collected = LinkedHashMap<String, AccessibilityNodeInfo>()
        var counter = 0

        fun hasAction(info: AccessibilityNodeInfo, actionId: Int): Boolean =
            runCatching { info.actionList.any { it.id == actionId } }.getOrDefault(false)

        fun convert(
            info: AccessibilityNodeInfo,
            pkg: String,
            parentClickable: Boolean,
            depth: Int
        ): AccessibleNode {
            val id = "g${gen}_n${counter++}"
            collected[id] = info
            val rect = Rect()
            info.getBoundsInScreen(rect)
            val nodeClickable = info.isClickable
            val canClick = hasAction(info, AccessibilityNodeInfo.ACTION_CLICK)
            val canSetText = hasAction(info, AccessibilityNodeInfo.ACTION_SET_TEXT)
            val canScrollFwd = hasAction(info, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            val canScrollBack = hasAction(info, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            val canImeEnter = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                hasAction(info, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { info.hintText?.toString() }.getOrNull()
            } else {
                null
            }
            val nextParentClickable = parentClickable || ((nodeClickable || canClick) && info.isEnabled)
            val children = if (depth < MAX_TREE_DEPTH) {
                buildList {
                    val count = info.childCount.coerceAtMost(MAX_CHILDREN_PER_NODE)
                    for (i in 0 until count) {
                        val child = runCatching { info.getChild(i) }.getOrNull() ?: continue
                        add(convert(child, pkg, nextParentClickable, depth + 1))
                    }
                }
            } else {
                emptyList()
            }
            return AccessibleNode(
                nodeId = id,
                packageName = info.packageName?.toString() ?: pkg,
                className = info.className?.toString().orEmpty(),
                viewIdResourceName = info.viewIdResourceName,
                text = if (info.isPassword) "[REDACTED_PASSWORD]" else info.text?.toString(),
                contentDescription = if (info.isPassword) "[REDACTED_PASSWORD]" else info.contentDescription?.toString(),
                bounds = NodeBounds(rect.left, rect.top, rect.right, rect.bottom),
                isClickable = nodeClickable,
                isEditable = info.isEditable,
                isScrollable = info.isScrollable,
                isEnabled = info.isEnabled,
                isVisible = info.isVisibleToUser,
                isFocused = info.isFocused,
                isChecked = info.isCheckable && info.isChecked,
                hintText = hint,
                hasClickableAncestor = parentClickable,
                supportsClick = canClick,
                supportsSetText = canSetText,
                supportsScrollForward = canScrollFwd,
                supportsScrollBackward = canScrollBack,
                supportsImeEnter = canImeEnter,
                children = children
            )
        }

        val rootPkg = root.packageName?.toString().orEmpty()
        val snapshot = UiScreenSnapshot(
            packageName = rootPkg,
            activityName = lastActivityName,
            root = convert(root, rootPkg, parentClickable = false, depth = 0)
        )
        synchronized(nodeRegistry) {
            nodeRegistry.clear()
            nodeRegistry.putAll(collected)
            currentSnapshotGen = gen
        }
        lastActionError = null
        return snapshot
    }

    override suspend fun performClick(nodeId: String): Boolean {
        val target = resolveFreshNode(nodeId) ?: return false
        return runCatching {
            var current: AccessibilityNodeInfo? = target
            var hops = 0
            while (current != null && hops < MAX_PARENT_HOPS) {
                val canClick = current.isClickable || current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                if (canClick && current.isEnabled) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        lastActionError = null
                        return@runCatching true
                    }
                }
                current = current.parent
                hops++
            }
            val direct = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            lastActionError = if (direct) null else "ACTION_CLICK returned false on $nodeId and its clickable ancestors."
            direct
        }.getOrElse { err ->
            lastActionError = "ACTION_CLICK threw ${err.javaClass.simpleName}: ${err.message}"
            false
        }
    }

    override suspend fun performFocus(nodeId: String): Boolean {
        val target = resolveFreshNode(nodeId) ?: return false
        return runCatching {
            val ok = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            lastActionError = if (ok) null else "ACTION_FOCUS returned false on $nodeId."
            ok
        }.getOrElse { err ->
            lastActionError = "ACTION_FOCUS threw ${err.javaClass.simpleName}: ${err.message}"
            false
        }
    }

    override suspend fun performSetText(nodeId: String, text: String): Boolean {
        val target = resolveFreshNode(nodeId) ?: return false
        return runCatching {
            val editableTarget = findEditableTarget(target) ?: run {
                lastActionError = "Node $nodeId is not editable and contains no editable descendant."
                return@runCatching false
            }
            // Some search boxes ignore ACTION_SET_TEXT until clicked/focused first.
            if (!editableTarget.isFocused) {
                runCatching { editableTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                if (!editableTarget.isFocused) {
                    runCatching { editableTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = editableTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!ok) {
                lastActionError = "ACTION_SET_TEXT returned false on ${editableTarget.viewIdResourceName ?: editableTarget.className ?: nodeId}."
                return@runCatching false
            }
            runCatching { editableTarget.refresh() }
            val actualText = editableTarget.text?.toString().orEmpty()
            lastActionError = if (text.isNotEmpty() && !actualText.contains(text, ignoreCase = true)) {
                "ACTION_SET_TEXT returned true, but refreshed node text was \"$actualText\"."
            } else {
                null
            }
            true
        }.getOrElse { err ->
            lastActionError = "ACTION_SET_TEXT threw ${err.javaClass.simpleName}: ${err.message}"
            false
        }
    }

    override suspend fun performImeEnter(nodeId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastActionError = "ACTION_IME_ENTER requires Android 11 (API 30) or higher."
            return false
        }
        val target = resolveFreshNode(nodeId) ?: return false
        return runCatching {
            val editable = findEditableTarget(target) ?: target
            val ok = editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            lastActionError = if (ok) null else "ACTION_IME_ENTER returned false on $nodeId."
            ok
        }.getOrElse { err ->
            lastActionError = "ACTION_IME_ENTER threw ${err.javaClass.simpleName}: ${err.message}"
            false
        }
    }

    override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean {
        val target = resolveFreshNode(nodeId) ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return runCatching {
            val ok = target.performAction(action)
            lastActionError = if (ok) null else "Scroll action (${if (forward) "forward" else "backward"}) returned false on $nodeId."
            ok
        }.getOrElse { err ->
            lastActionError = "Scroll threw ${err.javaClass.simpleName}: ${err.message}"
            false
        }
    }

    override suspend fun performBack(): Boolean = runCatching {
        val ok = performGlobalAction(GLOBAL_ACTION_BACK)
        lastActionError = if (ok) null else "GLOBAL_ACTION_BACK returned false."
        ok
    }.getOrElse { err ->
        lastActionError = "GLOBAL_ACTION_BACK threw ${err.javaClass.simpleName}: ${err.message}"
        false
    }

    override suspend fun performHome(): Boolean = runCatching {
        val ok = performGlobalAction(GLOBAL_ACTION_HOME)
        lastActionError = if (ok) null else "GLOBAL_ACTION_HOME returned false."
        ok
    }.getOrElse { err ->
        lastActionError = "GLOBAL_ACTION_HOME threw ${err.javaClass.simpleName}: ${err.message}"
        false
    }

    override suspend fun performRecents(): Boolean = runCatching {
        val ok = performGlobalAction(GLOBAL_ACTION_RECENTS)
        lastActionError = if (ok) null else "GLOBAL_ACTION_RECENTS returned false."
        ok
    }.getOrElse { err ->
        lastActionError = "GLOBAL_ACTION_RECENTS threw ${err.javaClass.simpleName}: ${err.message}"
        false
    }

    override suspend fun performTapCoordinates(x: Int, y: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastActionError = "Gesture dispatch requires Android 7.0 (API 24) or higher."
            return false
        }
        if (x < 0 || y < 0) {
            lastActionError = "Refused invalid tap coordinates ($x, $y)."
            return false
        }
        val outcome = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val dispatched = runCatching {
                    val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                lastActionError = null
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                lastActionError = "Gesture tap at ($x, $y) was cancelled by Android."
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                }.getOrElse { err ->
                    lastActionError = "dispatchGesture threw ${err.javaClass.simpleName}: ${err.message}"
                    false
                }
                if (!dispatched && cont.isActive) {
                    if (lastActionError == null) {
                        lastActionError = "dispatchGesture returned false at ($x, $y)."
                    }
                    cont.resume(false)
                }
            }
        }
        if (outcome == null) {
            lastActionError = "Gesture tap at ($x, $y) timed out awaiting completion callback."
            return false
        }
        return outcome
    }

    private fun resolveActiveRoot(): AccessibilityNodeInfo? {
        val active = runCatching { rootInActiveWindow }.getOrNull()
        if (active != null && active.packageName?.toString()?.isNotBlank() == true) {
            return active
        }
        val interactiveWindows = runCatching { windows }.getOrNull().orEmpty()
        val focusedApp = interactiveWindows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isActive }
                    .thenByDescending { it.isFocused }
                    .thenByDescending { it.layer }
            )
            .firstNotNullOfOrNull { runCatching { it.root }.getOrNull() }
        return focusedApp ?: active
    }

    private fun resolveFreshNode(nodeId: String): AccessibilityNodeInfo? {
        if (!isConnected) {
            lastActionError = "AccessibilityService is not connected."
            return null
        }
        val target = synchronized(nodeRegistry) {
            val expectedPrefix = "g${currentSnapshotGen}_"
            if (!nodeId.startsWith(expectedPrefix) && nodeRegistry.isNotEmpty()) {
                lastActionError = "Stale node reference \"$nodeId\" from an older screen snapshot; recapture screen before acting."
                return null
            }
            nodeRegistry[nodeId]
        } ?: run {
            lastActionError = "Stale or unknown node reference \"$nodeId\"; recapture screen before acting."
            return null
        }

        val refreshed = runCatching { target.refresh() }.getOrDefault(false)
        if (!refreshed) {
            lastActionError = "Stale node \"$nodeId\" is detached from the active window; recapture screen and retry."
            return null
        }
        return target
    }

    private fun findEditableTarget(root: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        val hasSetText = runCatching {
            root.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
        }.getOrDefault(false)
        val isEditClass = root.className?.toString()?.let {
            it.contains("EditText", ignoreCase = true) || it.contains("AutoCompleteTextView", ignoreCase = true)
        } == true
        if (root.isEditable || hasSetText || isEditClass) {
            return root
        }
        if (depth >= 4) return null
        val count = root.childCount.coerceAtMost(20)
        for (i in 0 until count) {
            val child = runCatching { root.getChild(i) }.getOrNull() ?: continue
            val match = findEditableTarget(child, depth + 1)
            if (match != null) return match
        }
        return null
    }

    private fun clearNodeRegistry() {
        synchronized(nodeRegistry) {
            nodeRegistry.clear()
        }
    }

    enum class AccessibilityConnectionState {
        UNKNOWN,
        NOT_REGISTERED,
        DISABLED_IN_SETTINGS,
        ENABLED_AWAITING_BINDER,
        CONNECTED,
        TEMPORARILY_DISCONNECTED
    }

    companion object {
        private const val MAX_TREE_DEPTH = 30
        private const val MAX_CHILDREN_PER_NODE = 60
        private const val MAX_PARENT_HOPS = 10
        private const val GESTURE_TIMEOUT_MS = 1_500L
        const val DEFAULT_BINDER_POLL_ATTEMPTS = 3
        const val DEFAULT_BINDER_POLL_DELAY_MS = 250L

        private val activeRef = AtomicReference<NovaAccessibilityService?>(null)
        private val _connectionStateFlow = MutableStateFlow(AccessibilityConnectionState.UNKNOWN)
        val connectionStateFlow: StateFlow<AccessibilityConnectionState> = _connectionStateFlow.asStateFlow()

        fun activeInstance(): NovaAccessibilityService? = activeRef.get()

        /**
         * Refreshes and publishes the live Accessibility connection state without
         * conflating enabled-but-disconnected with a missing Android permission.
         */
        fun refreshConnectionState(context: Context): AccessibilityConnectionState {
            val state = when {
                !isServiceDeclared(context) -> AccessibilityConnectionState.NOT_REGISTERED
                activeRef.get() != null -> AccessibilityConnectionState.CONNECTED
                isServiceEnabledInSettings(context) -> {
                    if (_connectionStateFlow.value == AccessibilityConnectionState.TEMPORARILY_DISCONNECTED) {
                        AccessibilityConnectionState.TEMPORARILY_DISCONNECTED
                    } else {
                        AccessibilityConnectionState.ENABLED_AWAITING_BINDER
                    }
                }
                else -> AccessibilityConnectionState.DISABLED_IN_SETTINGS
            }
            _connectionStateFlow.value = state
            return state
        }

        /**
         * Bounded async wait for a live binder connection ONLY when Accessibility is already
         * declared and enabled in Settings. Returns immediately if connected, undeclared, or disabled.
         */
        suspend fun awaitBinderConnection(
            isDeclared: () -> Boolean,
            isEnabledInSettings: () -> Boolean,
            isConnected: () -> Boolean,
            maxPollAttempts: Int = DEFAULT_BINDER_POLL_ATTEMPTS,
            pollDelayMs: Long = DEFAULT_BINDER_POLL_DELAY_MS,
            delayFn: (suspend (Long) -> Unit)? = null
        ): Boolean {
            if (!isDeclared()) return false
            if (isConnected()) return true
            if (!isEnabledInSettings()) return false
            val attempts = maxPollAttempts.coerceIn(1, 5)
            repeat(attempts) { attempt ->
                if (attempt > 0 && pollDelayMs > 0L) {
                    if (delayFn != null) delayFn(pollDelayMs) else delay(pollDelayMs)
                }
                if (isConnected()) return true
                if (!isEnabledInSettings()) return false
            }
            return isConnected()
        }

        suspend fun awaitBinderConnection(
            context: Context,
            maxPollAttempts: Int = DEFAULT_BINDER_POLL_ATTEMPTS,
            pollDelayMs: Long = DEFAULT_BINDER_POLL_DELAY_MS,
            delayFn: (suspend (Long) -> Unit)? = null
        ): Boolean {
            val connected = awaitBinderConnection(
                isDeclared = { isServiceDeclared(context) },
                isEnabledInSettings = { isServiceEnabledInSettings(context) },
                isConnected = { activeRef.get() != null },
                maxPollAttempts = maxPollAttempts,
                pollDelayMs = pollDelayMs,
                delayFn = delayFn
            )
            refreshConnectionState(context)
            return connected
        }

        /**
         * Honestly verifies whether NovaAccessibilityService is actually declared in the APK manifest.
         */
        fun isServiceDeclared(context: Context): Boolean {
            return runCatching {
                val component = ComponentName(context, NovaAccessibilityService::class.java)
                val pm = context.packageManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getServiceInfo(component, 0)
                }
                true
            }.getOrDefault(false)
        }

        /**
         * Checks Android Secure Settings using exact ComponentName matching so similarly
         * named packages or services never produce false positives.
         */
        fun isServiceEnabledInSettings(context: Context): Boolean {
            return runCatching {
                val masterFlag = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED
                )
                if (masterFlag == "0") return@runCatching false

                val expected = ComponentName(context, NovaAccessibilityService::class.java)
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                if (enabled.isBlank()) return@runCatching false

                enabled.split(':')
                    .mapNotNull { entry -> ComponentName.unflattenFromString(entry.trim()) }
                    .any { it == expected }
            }.getOrDefault(false)
        }
    }
}
