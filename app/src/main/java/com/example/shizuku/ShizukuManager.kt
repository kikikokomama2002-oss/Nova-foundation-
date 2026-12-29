package com.example.shizuku

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates official Shizuku binder lifecycle, authorization checks, death detection,
 * bounded automatic reconnection, and honest status reporting with crash-free fallback.
 */
class ShizukuManager(
    private val backend: ShizukuBackend,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val autoReconnectDelayMs: Long = DEFAULT_RECONNECT_DELAY_MS
) {
    private val _statusFlow = MutableStateFlow(ShizukuStatusSnapshot())
    val statusFlow: StateFlow<ShizukuStatusSnapshot> = _statusFlow.asStateFlow()

    private var permissionDeniedOnce: Boolean = false
    private var serviceInterrupted: Boolean = false
    private var reconnectAttempts: Int = 0
    private var initialized: Boolean = false
    private var reconnectJob: Job? = null

    private val binderReceivedListener: () -> Unit = {
        serviceInterrupted = false
        reconnectAttempts = 0
        reconnectJob?.cancel()
        refreshStatus()
    }

    private val binderDeadListener: () -> Unit = {
        onBinderDisconnected()
    }

    private val permissionResultListener: (Int, Boolean) -> Unit = { requestCode, granted ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            permissionDeniedOnce = !granted
            refreshStatus(
                explicitError = if (granted) null
                else "Shizuku permission was denied. You can grant it anytime from Shizuku Manager or tap Request Permission."
            )
        }
    }

    fun initialize() {
        if (initialized) {
            refreshStatus()
            return
        }
        initialized = true
        runCatching {
            backend.addBinderReceivedListenerSticky(binderReceivedListener)
            backend.addBinderDeadListener(binderDeadListener)
            backend.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshStatus()
    }

    fun dispose() {
        if (!initialized) return
        initialized = false
        reconnectJob?.cancel()
        reconnectJob = null
        runCatching {
            backend.removeBinderReceivedListener(binderReceivedListener)
            backend.removeBinderDeadListener(binderDeadListener)
            backend.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun refreshStatus(explicitError: String? = null): ShizukuStatusSnapshot {
        val now = clockFn()
        val installed = runCatching { backend.isPackageInstalled() }.getOrDefault(false)
        val binderAlive = if (installed) {
            runCatching { backend.pingBinder() }.getOrDefault(false)
        } else {
            // Even if package visibility were restricted, pingBinder still detects a live binder.
            runCatching { backend.pingBinder() }.getOrDefault(false)
        }

        if (binderAlive) {
            serviceInterrupted = false
            reconnectAttempts = 0
            reconnectJob?.cancel()
        }

        val preV11 = if (binderAlive) runCatching { backend.isPreV11() }.getOrDefault(false) else false
        val version = if (binderAlive) runCatching { backend.getVersion() }.getOrNull() else null
        val uid = if (binderAlive) runCatching { backend.getUid() }.getOrNull() else null
        val authorized = if (binderAlive && !preV11) {
            runCatching { backend.isPermissionGranted() }.getOrDefault(false)
        } else {
            false
        }
        if (authorized) {
            permissionDeniedOnce = false
        }
        val rationale = if (binderAlive && !preV11 && !authorized) {
            runCatching { backend.shouldShowRequestPermissionRationale() }.getOrDefault(false)
        } else {
            false
        }
        val seLinux = if (authorized) {
            runCatching { backend.getSeLinuxContext() }.getOrNull()
        } else {
            null
        }

        val connectionState = when {
            !installed && !binderAlive -> ShizukuConnectionState.NOT_INSTALLED
            !binderAlive && serviceInterrupted -> ShizukuConnectionState.SERVICE_INTERRUPTED
            !binderAlive -> ShizukuConnectionState.INSTALLED_NOT_RUNNING
            preV11 -> ShizukuConnectionState.RUNNING_PRE_V11
            !authorized -> ShizukuConnectionState.RUNNING_UNAUTHORIZED
            uid == 0 -> ShizukuConnectionState.AUTHORIZED_ROOT
            else -> ShizukuConnectionState.AUTHORIZED_ADB
        }

        val accessMode = when (connectionState) {
            ShizukuConnectionState.AUTHORIZED_ROOT -> DeviceAccessMode.SHIZUKU_ROOT
            ShizukuConnectionState.AUTHORIZED_ADB -> DeviceAccessMode.SHIZUKU_ADB
            else -> DeviceAccessMode.STANDARD
        }

        val snapshot = ShizukuStatusSnapshot(
            isInstalled = installed || binderAlive,
            isBinderAlive = binderAlive,
            isAuthorized = authorized,
            isPreV11 = preV11,
            shizukuVersion = version,
            serverUid = uid,
            seLinuxContext = seLinux,
            shouldShowRationale = rationale,
            permissionDeniedOnce = permissionDeniedOnce,
            serviceInterrupted = serviceInterrupted && !binderAlive,
            connectionState = connectionState,
            accessMode = accessMode,
            reconnectAttempts = reconnectAttempts,
            lastCheckedAt = now,
            lastError = explicitError
        )
        _statusFlow.value = snapshot
        return snapshot
    }

    @Volatile
    private var lastPermissionRequestAtMs: Long = 0L

    /**
     * Triggers the official Shizuku runtime permission prompt when available.
     * Never throws if the binder disconnects mid-request, never re-requests when
     * already authorized, and deduplicates repeated requests after denial or cooldown.
     */
    fun requestPermission(userInitiatedRetry: Boolean = false): Pair<Boolean, String> {
        val current = refreshStatus()
        return when (current.connectionState) {
            ShizukuConnectionState.NOT_INSTALLED ->
                false to "Shizuku is not installed. Install Shizuku first to enable Enhanced Mode."
            ShizukuConnectionState.INSTALLED_NOT_RUNNING,
            ShizukuConnectionState.SERVICE_INTERRUPTED ->
                false to "Shizuku service is not running. Start it via Wireless Debugging or Root, then retry."
            ShizukuConnectionState.RUNNING_PRE_V11 ->
                false to "Your Shizuku server is below v11. Update Shizuku to authorize NOVA."
            ShizukuConnectionState.AUTHORIZED_ADB,
            ShizukuConnectionState.AUTHORIZED_ROOT -> {
                lastPermissionRequestAtMs = 0L
                true to "Shizuku Enhanced Mode is already authorized (${current.accessMode.label})."
            }
            ShizukuConnectionState.RUNNING_UNAUTHORIZED -> {
                if (permissionDeniedOnce && !userInitiatedRetry) {
                    return false to "Shizuku permission was previously denied. Open Shizuku settings to grant it explicitly instead of retrying automatically."
                }
                val now = clockFn()
                if (!userInitiatedRetry && lastPermissionRequestAtMs > 0L && (now - lastPermissionRequestAtMs) < PERMISSION_REQUEST_COOLDOWN_MS) {
                    return false to "Shizuku permission prompt is already pending. Respond to the prompt or wait before retrying."
                }
                val dispatched = runCatching {
                    backend.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                }.getOrDefault(false)
                if (dispatched) {
                    lastPermissionRequestAtMs = now
                    true to "Permission prompt sent to Shizuku."
                } else {
                    refreshStatus(explicitError = "Failed to open Shizuku permission prompt.")
                    false to "Could not reach Shizuku binder to request permission. Ensure Shizuku is running."
                }
            }
        }
    }

    /**
     * Read-only system settings snapshot (non-sensitive diagnostic keys only).
     */
    fun readDiagnosticSettings(): Map<String, String> =
        readDiagnosticSettingRecords()
            .filter { it.value != null }
            .associate { it.qualifiedKey to (it.value ?: "") }

    /**
     * Returns every allowlisted diagnostic setting with its exact value, read status,
     * and honest execution source so unavailable keys are never silently dropped.
     */
    fun readDiagnosticSettingRecords(): List<SettingReadRecord> {
        val records = mutableListOf<SettingReadRecord>()
        val source = "Standard Android API (ContentResolver)"
        SAFE_GLOBAL_KEYS.forEach { key ->
            val v = runCatching { backend.readGlobalSetting(key) }.getOrNull()
            records.add(
                SettingReadRecord(
                    qualifiedKey = "global.$key",
                    value = v,
                    readStatus = if (v != null) SettingReadStatus.READ_OK else SettingReadStatus.UNAVAILABLE,
                    executionSource = source
                )
            )
        }
        SAFE_SECURE_KEYS.forEach { key ->
            val v = runCatching { backend.readSecureSetting(key) }.getOrNull()
            records.add(
                SettingReadRecord(
                    qualifiedKey = "secure.$key",
                    value = v,
                    readStatus = if (v != null) SettingReadStatus.READ_OK else SettingReadStatus.UNAVAILABLE,
                    executionSource = source
                )
            )
        }
        SAFE_SYSTEM_KEYS.forEach { key ->
            val v = runCatching { backend.readSystemSetting(key) }.getOrNull()
            records.add(
                SettingReadRecord(
                    qualifiedKey = "system.$key",
                    value = v,
                    readStatus = if (v != null) SettingReadStatus.READ_OK else SettingReadStatus.UNAVAILABLE,
                    executionSource = source
                )
            )
        }
        return records
    }

    /**
     * Safely writes only strictly allowlisted non-security Settings.System keys.
     * Refuses arbitrary keys or shell commands. Verifies result by reading the value back.
     */
    fun writeSafeSetting(key: String, rawValue: String): SafeSettingWriteResult {
        val cleanKey = key.trim().removePrefix("system.")
        val cleanValue = rawValue.trim()
        val qualified = "system.$cleanKey"
        if (cleanKey !in SAFE_WRITABLE_SYSTEM_KEYS) {
            return SafeSettingWriteResult(
                qualifiedKey = qualified,
                requestedValue = cleanValue,
                verifiedValue = null,
                status = SafeSettingWriteStatus.UNSUPPORTED_KEY,
                verified = false,
                executionSource = "Policy Guard (Not Executed)",
                message = "Setting \"$qualified\" is not in the safe writable allowlist (${SAFE_WRITABLE_SYSTEM_KEYS.joinToString(", ")})."
            )
        }
        val validationError = validateSafeSettingValue(cleanKey, cleanValue)
        if (validationError != null) {
            return SafeSettingWriteResult(
                qualifiedKey = qualified,
                requestedValue = cleanValue,
                verifiedValue = null,
                status = SafeSettingWriteStatus.INVALID_VALUE,
                verified = false,
                executionSource = "Input Validator (Not Executed)",
                message = validationError
            )
        }
        val previous = runCatching { backend.readSystemSetting(cleanKey) }.getOrNull()
        val canWrite = runCatching { backend.canWriteSystemSettings() }.getOrDefault(false)
        if (!canWrite) {
            return SafeSettingWriteResult(
                qualifiedKey = qualified,
                requestedValue = cleanValue,
                verifiedValue = previous,
                status = SafeSettingWriteStatus.WRITE_DENIED,
                verified = false,
                executionSource = "Standard Android API (WRITE_SETTINGS Not Granted)",
                message = "Permission required: grant \"Modify system settings\" (WRITE_SETTINGS) to NOVA to update $qualified directly."
            )
        }
        val wrote = runCatching { backend.writeSystemSetting(cleanKey, cleanValue) }.getOrDefault(false)
        if (!wrote) {
            return SafeSettingWriteResult(
                qualifiedKey = qualified,
                requestedValue = cleanValue,
                verifiedValue = previous,
                status = SafeSettingWriteStatus.WRITE_FAILED,
                verified = false,
                executionSource = "Standard Android API (ContentResolver)",
                message = "Android rejected updating $qualified to $cleanValue."
            )
        }
        val readBack = runCatching { backend.readSystemSetting(cleanKey) }.getOrNull()
        val matched = readBack == cleanValue
        return SafeSettingWriteResult(
            qualifiedKey = qualified,
            requestedValue = cleanValue,
            verifiedValue = readBack,
            status = if (matched) SafeSettingWriteStatus.VERIFIED else SafeSettingWriteStatus.WRITTEN_UNVERIFIED,
            verified = matched,
            executionSource = "Standard Android API (ContentResolver / Settings.System)",
            previousValue = previous,
            message = if (matched) {
                "Updated $qualified from ${previous ?: "unset"} to $readBack (verified by read-back)."
            } else {
                "Requested $qualified=$cleanValue, but read-back returned ${readBack ?: "unavailable"}."
            }
        )
    }

    private fun validateSafeSettingValue(key: String, value: String): String? {
        val parsed = value.toIntOrNull() ?: return "Value for $key must be an integer."
        return when (key) {
            "screen_brightness" -> if (parsed in 0..255) null else "screen_brightness must be between 0 and 255."
            "screen_brightness_mode" -> if (parsed == 0 || parsed == 1) null else "screen_brightness_mode must be 0 (manual) or 1 (auto)."
            "accelerometer_rotation" -> if (parsed == 0 || parsed == 1) null else "accelerometer_rotation must be 0 (locked) or 1 (auto-rotate)."
            "screen_off_timeout" -> if (parsed in 15_000..1_800_000) null else "screen_off_timeout must be between 15000 and 1800000 ms."
            else -> "Unsupported setting key: $key"
        }
    }

    internal fun onBinderDisconnected() {
        serviceInterrupted = true
        reconnectAttempts += 1
        refreshStatus(
            explicitError = "Shizuku binder disconnected. NOVA switched safely to Standard Mode."
        )
        scheduleReconnectCheck()
    }

    private fun scheduleReconnectCheck() {
        if (reconnectAttempts > MAX_RECONNECT_ATTEMPTS) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(autoReconnectDelayMs * reconnectAttempts.coerceAtLeast(1))
            if (serviceInterrupted) {
                val alive = runCatching { backend.pingBinder() }.getOrDefault(false)
                if (alive) {
                    serviceInterrupted = false
                    reconnectAttempts = 0
                    refreshStatus()
                } else if (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                    reconnectAttempts += 1
                    refreshStatus(
                        explicitError = "Waiting for Shizuku service to restart (attempt $reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)."
                    )
                    scheduleReconnectCheck()
                }
            }
        }
    }

    companion object {
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 9417
        const val MAX_RECONNECT_ATTEMPTS = 3
        const val DEFAULT_RECONNECT_DELAY_MS = 2_500L
        const val PERMISSION_REQUEST_COOLDOWN_MS = 10_000L

        private val SAFE_GLOBAL_KEYS = listOf(
            "adb_enabled",
            "wifi_on",
            "airplane_mode_on",
            "bluetooth_on",
            "stay_on_while_plugged_in",
            "animator_duration_scale",
            "transition_animation_scale",
            "window_animation_scale",
            "auto_time",
            "auto_time_zone"
        )
        private val SAFE_SECURE_KEYS = listOf(
            "accessibility_enabled",
            "doze_enabled"
        )
        private val SAFE_SYSTEM_KEYS = listOf(
            "screen_brightness",
            "screen_brightness_mode",
            "screen_off_timeout",
            "accelerometer_rotation"
        )

        val SAFE_WRITABLE_SYSTEM_KEYS = setOf(
            "screen_brightness",
            "screen_brightness_mode",
            "screen_off_timeout",
            "accelerometer_rotation"
        )

        fun wirelessDebuggingGuideSteps(): List<SetupGuideStep> = listOf(
            SetupGuideStep(
                1,
                "Install Shizuku",
                "Install the official Shizuku app (moe.shizuku.privileged.api) from GitHub Releases or Google Play."
            ),
            SetupGuideStep(
                2,
                "Enable Developer Options",
                "Open Android Settings → About phone → Software information → tap Build number 7 times."
            ),
            SetupGuideStep(
                3,
                "Enable Wireless Debugging",
                "Connect to Wi-Fi, open Developer options, and turn on Wireless debugging (Android 11 / 13+)."
            ),
            SetupGuideStep(
                4,
                "Pair Shizuku",
                "Open Shizuku → Start via Wireless debugging → Pairing → enter the 6-digit pairing code shown in the system notification."
            ),
            SetupGuideStep(
                5,
                "Start & Authorize NOVA",
                "Tap Start in Shizuku, then return to NOVA → Shizuku Settings → Request Permission and tap Allow."
            )
        )

        fun rootModeGuideSteps(): List<SetupGuideStep> = listOf(
            SetupGuideStep(
                1,
                "Root Environment Required",
                "Root mode is only available on rooted devices (e.g., Magisk / KernelSU)."
            ),
            SetupGuideStep(
                2,
                "Start Shizuku as Root",
                "Open Shizuku → tap Start under Root and grant superuser access to Shizuku."
            ),
            SetupGuideStep(
                3,
                "Authorize NOVA",
                "Return to NOVA → Shizuku Settings → Check Status → Request Permission. NOVA will report Active (Root Mode, UID 0)."
            )
        )

        fun postRebootNote(): String =
            "On non-rooted Android devices, Wireless Debugging and the Shizuku service stop after every reboot. " +
                "NOVA safely falls back to Standard Mode and never crashes; re-start Shizuku and re-check status after rebooting."
    }
}

enum class SettingReadStatus(val label: String) {
    READ_OK("OK"),
    UNAVAILABLE("Unavailable")
}

data class SettingReadRecord(
    val qualifiedKey: String,
    val value: String?,
    val readStatus: SettingReadStatus,
    val executionSource: String
)

enum class SafeSettingWriteStatus(val label: String) {
    VERIFIED("Verified"),
    WRITTEN_UNVERIFIED("Written (Unverified)"),
    WRITE_DENIED("Permission Required"),
    UNSUPPORTED_KEY("Unsupported"),
    INVALID_VALUE("Invalid Value"),
    WRITE_FAILED("Write Failed")
}

data class SafeSettingWriteResult(
    val qualifiedKey: String,
    val requestedValue: String,
    val verifiedValue: String?,
    val status: SafeSettingWriteStatus,
    val verified: Boolean,
    val executionSource: String,
    val message: String,
    val previousValue: String? = null
)
