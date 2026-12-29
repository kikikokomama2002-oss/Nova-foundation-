package com.example.agent.control

import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.NovaAccessibilityService
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.repository.PermissionRepository
import com.example.shizuku.ShizukuConnectionState
import com.example.shizuku.ShizukuManager
import kotlinx.coroutines.delay

/**
 * Explicit runtime capability states distinguishing granted permissions,
 * enabled settings flags, live binder connections, and executable backends.
 */
enum class RuntimeCapabilityState(val label: String) {
    AVAILABLE("Available"),
    AVAILABLE_WITH_LIMITATIONS("Available (With Limitations)"),
    NEEDS_USER_PERMISSION("Needs User Permission"),
    NEEDS_SERVICE_CONNECTION("Needs Service Connection"),
    UNSUPPORTED("Unsupported"),
    TEMPORARILY_UNAVAILABLE("Temporarily Unavailable"),
    FAILED("Failed");

    val isExecutable: Boolean
        get() = this == AVAILABLE || this == AVAILABLE_WITH_LIMITATIONS
}

data class CapabilityAssessment(
    val capabilityId: String,
    val state: RuntimeCapabilityState,
    val permissionGranted: Boolean,
    val serviceEnabled: Boolean,
    val serviceConnected: Boolean,
    val backendExecutable: Boolean,
    val summary: String,
    val missingRequirement: String? = null,
    val setupAction: String? = null
)

data class RuntimeCapabilitySnapshot(
    val accessibility: CapabilityAssessment,
    val shizuku: CapabilityAssessment,
    val safStorage: CapabilityAssessment,
    val notifications: CapabilityAssessment,
    val androidApiLevel: Int,
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    fun assessmentForTool(toolId: String, arguments: Map<String, String> = emptyMap()): CapabilityAssessment? = when (toolId) {
        "ui_automation" -> accessibility
        "cross_app_workflow" -> {
            val action = arguments["action"]?.trim()?.lowercase().orEmpty()
            val capability = arguments["capability"]?.trim()?.uppercase().orEmpty()
            val needsA11y = action == "send_message" ||
                (action == "execute_strategy" && capability == "SEND_MESSAGE") ||
                arguments["accessibility_only"].equals("true", ignoreCase = true) ||
                !arguments["automation_steps_json"].isNullOrBlank()
            if (needsA11y) accessibility else null
        }
        "shizuku_status", "shizuku_environment", "shizuku_package_inspect" -> shizuku
        "file_management" -> safStorage
        "notifications" -> notifications
        else -> null
    }

    fun toCompactSummary(): String =
        "a11y=${accessibility.state.name}(en=${accessibility.serviceEnabled},conn=${accessibility.serviceConnected}) " +
            "shizuku=${shizuku.state.name}(conn=${shizuku.serviceConnected}) " +
            "saf=${safStorage.state.name} api=$androidApiLevel"
}

/**
 * Dynamic runtime capability negotiator reusing NOVA's existing bridges without hardcoding availability.
 */
interface CapabilityNegotiator {
    fun assess(): RuntimeCapabilitySnapshot

    /**
     * Attempts a bounded recovery when a capability is already permitted/enabled in Settings
     * but its live service binder is not yet connected. Never requests user permissions.
     */
    suspend fun tryRecoverServiceConnection(capabilityId: String): Boolean = false
}

class NovaRuntimeCapabilityNegotiator(
    private val uiAutomationBridge: AccessibilityUiAutomationBridge?,
    private val shizukuManager: ShizukuManager?,
    private val permissionRepository: PermissionRepository?,
    private val apiLevelProvider: () -> Int = { android.os.Build.VERSION.SDK_INT },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val delayFn: (suspend (Long) -> Unit)? = null,
    private val binderPollAttempts: Int = NovaAccessibilityService.DEFAULT_BINDER_POLL_ATTEMPTS,
    private val binderPollDelayMs: Long = NovaAccessibilityService.DEFAULT_BINDER_POLL_DELAY_MS
) : CapabilityNegotiator {

    override suspend fun tryRecoverServiceConnection(capabilityId: String): Boolean {
        if (capabilityId != "accessibility") return false
        val bridge = uiAutomationBridge ?: return false
        val status = bridge.getServiceStatus()
        if (!status.isServiceRegistered || !status.isPermissionEnabled) return false
        if (status.isServiceConnected) return true
        return NovaAccessibilityService.awaitBinderConnection(
            isDeclared = { bridge.isServiceDeclared },
            isEnabledInSettings = { bridge.isEnabledInSettings },
            isConnected = { bridge.isServiceConnected },
            maxPollAttempts = binderPollAttempts,
            pollDelayMs = binderPollDelayMs,
            delayFn = delayFn
        )
    }

    override fun assess(): RuntimeCapabilitySnapshot {
        val perms = runCatching { permissionRepository?.checkAllPermissions().orEmpty() }
            .getOrDefault(emptyList())
            .associateBy { it.type }

        val accessibility = assessAccessibility()
        val shizuku = assessShizuku()
        val hasSaf = perms[PermissionType.FILE_ACCESS]?.status == PermissionStatus.GRANTED
        val hasNotif = perms[PermissionType.POST_NOTIFICATIONS]?.status == PermissionStatus.GRANTED

        val saf = CapabilityAssessment(
            capabilityId = "saf_storage",
            state = if (hasSaf) RuntimeCapabilityState.AVAILABLE else RuntimeCapabilityState.NEEDS_USER_PERMISSION,
            permissionGranted = hasSaf,
            serviceEnabled = hasSaf,
            serviceConnected = hasSaf,
            backendExecutable = hasSaf,
            summary = if (hasSaf) "Persisted SAF Working Folder grant active." else "No SAF Working Folder granted.",
            missingRequirement = if (hasSaf) null else "Working Folder SAF permission",
            setupAction = if (hasSaf) null else "Select a Working Folder in Settings or Permissions."
        )
        val notif = CapabilityAssessment(
            capabilityId = "post_notifications",
            state = if (hasNotif) RuntimeCapabilityState.AVAILABLE else RuntimeCapabilityState.NEEDS_USER_PERMISSION,
            permissionGranted = hasNotif,
            serviceEnabled = hasNotif,
            serviceConnected = hasNotif,
            backendExecutable = hasNotif,
            summary = if (hasNotif) "POST_NOTIFICATIONS granted." else "Notification permission not granted.",
            missingRequirement = if (hasNotif) null else "POST_NOTIFICATIONS permission",
            setupAction = if (hasNotif) null else "Grant Notifications in Permissions."
        )

        return RuntimeCapabilitySnapshot(
            accessibility = accessibility,
            shizuku = shizuku,
            safStorage = saf,
            notifications = notif,
            androidApiLevel = apiLevelProvider(),
            capturedAtMs = clockFn()
        )
    }

    private fun assessAccessibility(): CapabilityAssessment {
        val bridge = uiAutomationBridge ?: return CapabilityAssessment(
            capabilityId = "accessibility",
            state = RuntimeCapabilityState.UNSUPPORTED,
            permissionGranted = false,
            serviceEnabled = false,
            serviceConnected = false,
            backendExecutable = false,
            summary = "Accessibility bridge is not wired.",
            missingRequirement = "AccessibilityUiAutomationBridge"
        )
        val status = bridge.getServiceStatus()
        return when {
            !status.isServiceRegistered -> CapabilityAssessment(
                capabilityId = "accessibility",
                state = RuntimeCapabilityState.UNSUPPORTED,
                permissionGranted = false,
                serviceEnabled = false,
                serviceConnected = false,
                backendExecutable = false,
                summary = status.statusSummary,
                missingRequirement = "NovaAccessibilityService manifest declaration"
            )
            status.isServiceConnected -> CapabilityAssessment(
                capabilityId = "accessibility",
                state = RuntimeCapabilityState.AVAILABLE_WITH_LIMITATIONS,
                permissionGranted = true,
                serviceEnabled = status.isPermissionEnabled,
                serviceConnected = true,
                backendExecutable = true,
                summary = "Accessibility connected (FLAG_SECURE or custom canvas apps may still limit inspection)."
            )
            status.isPermissionEnabled -> CapabilityAssessment(
                capabilityId = "accessibility",
                state = RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION,
                permissionGranted = true,
                serviceEnabled = true,
                serviceConnected = false,
                backendExecutable = false,
                summary = "Enabled in Android Accessibility Settings, but live binder is not connected yet (not a permission denial).",
                missingRequirement = "Live NovaAccessibilityService binder connection",
                setupAction = "Toggle \"NOVA UI Automation\" off and back on in Android Accessibility Settings."
            )
            else -> CapabilityAssessment(
                capabilityId = "accessibility",
                state = RuntimeCapabilityState.NEEDS_USER_PERMISSION,
                permissionGranted = false,
                serviceEnabled = false,
                serviceConnected = false,
                backendExecutable = false,
                summary = status.statusSummary,
                missingRequirement = "Android Accessibility enablement",
                setupAction = "Open Android Settings → Accessibility and enable \"NOVA UI Automation\"."
            )
        }
    }

    private fun assessShizuku(): CapabilityAssessment {
        val manager = shizukuManager ?: return CapabilityAssessment(
            capabilityId = "shizuku",
            state = RuntimeCapabilityState.UNSUPPORTED,
            permissionGranted = false,
            serviceEnabled = false,
            serviceConnected = false,
            backendExecutable = false,
            summary = "Shizuku manager not configured."
        )
        val s = runCatching { manager.refreshStatus() }.getOrNull() ?: return CapabilityAssessment(
            capabilityId = "shizuku",
            state = RuntimeCapabilityState.FAILED,
            permissionGranted = false,
            serviceEnabled = false,
            serviceConnected = false,
            backendExecutable = false,
            summary = "Failed to query Shizuku runtime status."
        )
        return when (s.connectionState) {
            ShizukuConnectionState.AUTHORIZED_ADB,
            ShizukuConnectionState.AUTHORIZED_ROOT -> CapabilityAssessment(
                capabilityId = "shizuku",
                state = RuntimeCapabilityState.AVAILABLE_WITH_LIMITATIONS,
                permissionGranted = true,
                serviceEnabled = true,
                serviceConnected = true,
                backendExecutable = true,
                summary = "Shizuku authorized (${s.accessMode.label}); does not replace Accessibility for arbitrary app UI clicks."
            )
            ShizukuConnectionState.RUNNING_UNAUTHORIZED -> CapabilityAssessment(
                capabilityId = "shizuku",
                state = RuntimeCapabilityState.NEEDS_USER_PERMISSION,
                permissionGranted = false,
                serviceEnabled = true,
                serviceConnected = true,
                backendExecutable = false,
                summary = "Shizuku service is running, waiting for permission grant.",
                missingRequirement = "Shizuku permission grant",
                setupAction = "Tap Request Permission in Shizuku settings."
            )
            ShizukuConnectionState.INSTALLED_NOT_RUNNING,
            ShizukuConnectionState.SERVICE_INTERRUPTED -> CapabilityAssessment(
                capabilityId = "shizuku",
                state = RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION,
                permissionGranted = false,
                serviceEnabled = false,
                serviceConnected = false,
                backendExecutable = false,
                summary = "Shizuku installed but service is not running (${s.connectionState.label}).",
                missingRequirement = "Running Shizuku service",
                setupAction = "Start Shizuku via Wireless Debugging or Root."
            )
            ShizukuConnectionState.RUNNING_PRE_V11 -> CapabilityAssessment(
                capabilityId = "shizuku",
                state = RuntimeCapabilityState.UNSUPPORTED,
                permissionGranted = false,
                serviceEnabled = true,
                serviceConnected = true,
                backendExecutable = false,
                summary = "Shizuku version is older than v11.",
                missingRequirement = "Shizuku v11+"
            )
            ShizukuConnectionState.NOT_INSTALLED -> CapabilityAssessment(
                capabilityId = "shizuku",
                state = RuntimeCapabilityState.UNSUPPORTED,
                permissionGranted = false,
                serviceEnabled = false,
                serviceConnected = false,
                backendExecutable = false,
                summary = "Shizuku is not installed."
            )
        }
    }
}
