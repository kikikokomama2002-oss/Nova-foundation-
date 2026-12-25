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
import java.util.concurrent.atomic.AtomicReference

/**
 * User-enabled AccessibilityService implementing live [UiAutomationDriver] support
 * for [UiAutomationStateMachine] and [AccessibilityUiAutomationBridge].
 *
 * Registered in AndroidManifest.xml with BIND_ACCESSIBILITY_SERVICE for this personal
 * sideloaded build. Remains inactive until the user explicitly enables it in
 * Android Settings -> Accessibility.
 * Call [isServiceDeclared], [isServiceEnabledInSettings], and [activeInstance] to report live state.
 */
class NovaAccessibilityService : AccessibilityService(), UiAutomationDriver {

    private val nodeRegistry = LinkedHashMap<String, AccessibilityNodeInfo>()
    @Volatile
    private var lastActivityName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeRef.set(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            lastActivityName = event.className?.toString()
        }
    }

    override fun onInterrupt() {
        // No queued audio/feedback interruption needed; state machine checks live nodes.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearNodeRegistry()
        activeRef.compareAndSet(this, null)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearNodeRegistry()
        activeRef.compareAndSet(this, null)
        super.onDestroy()
    }

    override val isConnected: Boolean
        get() = activeRef.get() === this

    override val driverLabel: String
        get() = "NovaAccessibilityService (Live Android Accessibility)"

    override suspend fun captureScreen(): UiScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val collected = LinkedHashMap<String, AccessibilityNodeInfo>()
        var counter = 0
        fun convert(info: AccessibilityNodeInfo, pkg: String): AccessibleNode {
            val id = "node_${counter++}"
            collected[id] = info
            val rect = Rect()
            info.getBoundsInScreen(rect)
            val children = buildList {
                for (i in 0 until info.childCount) {
                    val child = info.getChild(i) ?: continue
                    add(convert(child, pkg))
                }
            }
            return AccessibleNode(
                nodeId = id,
                packageName = info.packageName?.toString() ?: pkg,
                className = info.className?.toString().orEmpty(),
                viewIdResourceName = info.viewIdResourceName,
                text = info.text?.toString(),
                contentDescription = info.contentDescription?.toString(),
                bounds = NodeBounds(rect.left, rect.top, rect.right, rect.bottom),
                isClickable = info.isClickable,
                isEditable = info.isEditable,
                isScrollable = info.isScrollable,
                isEnabled = info.isEnabled,
                isVisible = info.isVisibleToUser,
                isFocused = info.isFocused,
                isChecked = info.isChecked,
                children = children
            )
        }
        val rootPkg = root.packageName?.toString().orEmpty()
        val snapshot = UiScreenSnapshot(
            packageName = rootPkg,
            activityName = lastActivityName,
            root = convert(root, rootPkg)
        )
        synchronized(nodeRegistry) {
            nodeRegistry.clear()
            nodeRegistry.putAll(collected)
        }
        return snapshot
    }

    override suspend fun performClick(nodeId: String): Boolean {
        val target = synchronized(nodeRegistry) { nodeRegistry[nodeId] } ?: return false
        return runCatching {
            var current: AccessibilityNodeInfo? = target
            while (current != null) {
                if (current.isClickable && current.isEnabled) {
                    return@runCatching current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                current = current.parent
            }
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    override suspend fun performSetText(nodeId: String, text: String): Boolean {
        val target = synchronized(nodeRegistry) { nodeRegistry[nodeId] } ?: return false
        return runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean {
        val target = synchronized(nodeRegistry) { nodeRegistry[nodeId] } ?: return false
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return runCatching { target.performAction(action) }.getOrDefault(false)
    }

    override suspend fun performBack(): Boolean =
        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }.getOrDefault(false)

    override suspend fun performTapCoordinates(x: Int, y: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }.getOrDefault(false)
    }

    private fun clearNodeRegistry() {
        synchronized(nodeRegistry) {
            nodeRegistry.clear()
        }
    }

    companion object {
        private val activeRef = AtomicReference<NovaAccessibilityService?>(null)

        fun activeInstance(): NovaAccessibilityService? = activeRef.get()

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
