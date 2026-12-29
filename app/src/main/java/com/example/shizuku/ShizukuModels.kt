package com.example.shizuku

import com.example.domain.model.ToolRiskLevel

/**
 * Live connection and authorization states for optional Shizuku Enhanced Mode.
 */
enum class ShizukuConnectionState(val label: String, val isOperational: Boolean) {
    NOT_INSTALLED("Not Installed", false),
    INSTALLED_NOT_RUNNING("Installed (Stopped)", false),
    RUNNING_PRE_V11("Unsupported Version (<v11)", false),
    RUNNING_UNAUTHORIZED("Permission Needed", false),
    AUTHORIZED_ADB("Active (ADB Mode)", true),
    AUTHORIZED_ROOT("Active (Root Mode)", true),
    SERVICE_INTERRUPTED("Interrupted (Reconnecting)", false)
}

/**
 * Effective device access tier exposed to tools, agents, and UI diagnostics.
 */
enum class DeviceAccessMode(val label: String, val isEnhanced: Boolean) {
    STANDARD("Standard Mode", false),
    SHIZUKU_ADB("Shizuku Enhanced (ADB)", true),
    SHIZUKU_ROOT("Shizuku Enhanced (Root)", true)
}

/**
 * Point-in-time snapshot of Shizuku health, binder state, privilege level, and setup info.
 */
data class ShizukuStatusSnapshot(
    val isInstalled: Boolean = false,
    val isBinderAlive: Boolean = false,
    val isAuthorized: Boolean = false,
    val isPreV11: Boolean = false,
    val shizukuVersion: Int? = null,
    val serverUid: Int? = null,
    val seLinuxContext: String? = null,
    val shouldShowRationale: Boolean = false,
    val permissionDeniedOnce: Boolean = false,
    val serviceInterrupted: Boolean = false,
    val connectionState: ShizukuConnectionState = ShizukuConnectionState.NOT_INSTALLED,
    val accessMode: DeviceAccessMode = DeviceAccessMode.STANDARD,
    val reconnectAttempts: Int = 0,
    val lastCheckedAt: Long = 0L,
    val lastError: String? = null
) {
    val isRootMode: Boolean
        get() = serverUid == 0 && isAuthorized && isBinderAlive

    val isAdbMode: Boolean
        get() = serverUid == 2000 && isAuthorized && isBinderAlive

    val privilegeLabel: String
        get() = when {
            !isInstalled -> "Standard Android (Shizuku not installed)"
            !isBinderAlive && serviceInterrupted -> "Standard Android (Shizuku interrupted)"
            !isBinderAlive -> "Standard Android (Shizuku not running)"
            isPreV11 -> "Standard Android (Shizuku server too old)"
            !isAuthorized -> "Standard Android (Authorization required)"
            isRootMode -> "Shizuku Enhanced (Root UID 0)"
            isAdbMode -> "Shizuku Enhanced (ADB Shell UID 2000)"
            else -> "Shizuku Enhanced (UID ${serverUid ?: "unknown"})"
        }

    val statusDetail: String
        get() = when (connectionState) {
            ShizukuConnectionState.NOT_INSTALLED ->
                "Shizuku app is not installed. Standard NOVA tools remain fully operational."
            ShizukuConnectionState.INSTALLED_NOT_RUNNING ->
                "Shizuku is installed, but its background binder service is stopped. Start it via Wireless Debugging or Root."
            ShizukuConnectionState.RUNNING_PRE_V11 ->
                "Detected a legacy Shizuku server (<v11). Update Shizuku to v11+ to authorize NOVA."
            ShizukuConnectionState.RUNNING_UNAUTHORIZED ->
                if (permissionDeniedOnce) {
                    "Shizuku is running, but permission was denied. Grant access in Shizuku or tap Request Permission."
                } else {
                    "Shizuku is running and ready. Tap Request Permission to enable Enhanced Mode."
                }
            ShizukuConnectionState.AUTHORIZED_ADB ->
                "Connected to Shizuku v${shizukuVersion ?: "?"} in ADB mode (UID 2000). Enhanced diagnostics & inspection are active."
            ShizukuConnectionState.AUTHORIZED_ROOT ->
                "Connected to Shizuku v${shizukuVersion ?: "?"} in Root mode (UID 0). Enhanced diagnostics & inspection are active."
            ShizukuConnectionState.SERVICE_INTERRUPTED ->
                "Shizuku binder disconnected. Falling back safely to Standard Mode while checking for reconnection."
        }
}

enum class CapabilityAvailability(val label: String, val isUsableNow: Boolean) {
    AVAILABLE("Available", true),
    REQUIRES_PERMISSION("Permission Needed", false),
    REQUIRES_SHIZUKU_INSTALL("Install Shizuku", false),
    REQUIRES_SHIZUKU_START("Start Shizuku", false),
    REQUIRES_SHIZUKU_AUTH("Authorize Shizuku", false),
    AWAITING_CONNECTION("Awaiting Connection", false),
    RESTRICTED_BY_POLICY("Restricted (Policy)", false),
    UNSUPPORTED("Unsupported", false)
}

enum class CapabilityVerificationMethod(val label: String) {
    READBACK("Live Readback"),
    SYSTEM_STATE("System State Check"),
    INTENT_HANDOFF("Intent Handoff Only"),
    BINDER_METADATA("Binder Metadata"),
    NONE("Not Applicable")
}

/**
 * Unified descriptor for every capability exposed in NOVA across Standard & Shizuku Enhanced modes.
 */
data class DeviceCapabilitySpec(
    val id: String,
    val title: String,
    val description: String,
    val category: String,
    val inputSchema: Map<String, String>,
    val requiredPermissions: List<String>,
    val requiredAccessMode: DeviceAccessMode,
    val supportsEnhancedMode: Boolean,
    val availability: CapabilityAvailability,
    val availabilityReason: String,
    val riskLevel: ToolRiskLevel,
    val requiresApproval: Boolean,
    val verificationMethod: CapabilityVerificationMethod,
    val timeoutMs: Long = 10_000L,
    val supportsCancellation: Boolean = true,
    val linkedToolId: String? = null
)

data class CapabilitySummaryCounts(
    val total: Int = 0,
    val availableNow: Int = 0,
    val needsPermission: Int = 0,
    val needsShizukuSetup: Int = 0,
    val restrictedOrUnsupported: Int = 0
)

data class SetupGuideStep(
    val number: Int,
    val title: String,
    val detail: String
)
