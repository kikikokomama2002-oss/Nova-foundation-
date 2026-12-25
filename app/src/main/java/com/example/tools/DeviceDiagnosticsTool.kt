package com.example.tools

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.util.DisplayMetrics
import android.view.Display
import android.hardware.display.DisplayManager
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.tool.NotificationBridge
import com.example.domain.tool.ShizukuBridge
import com.example.domain.tool.ToolHandler
import com.example.domain.tool.UiAutomationBridge
import kotlin.math.roundToInt

/**
 * Pure data container for diagnostics snapshot so parsing/formatting is unit-testable.
 */
data class DiagnosticsSnapshot(
    val batteryPercent: Int?,
    val isCharging: Boolean?,
    val batteryTempCelsius: Float?,
    val availableStorageBytes: Long?,
    val totalStorageBytes: Long?,
    val availableMemoryBytes: Long?,
    val totalMemoryBytes: Long?,
    val deviceModel: String,
    val manufacturer: String,
    val androidVersion: String,
    val sdkInt: Int,
    val displayWidthPx: Int?,
    val displayHeightPx: Int?,
    val networkStatus: String,
    val wifiConnected: Boolean?,
    val accessibilityStatus: String,
    val notificationStatus: String,
    val shizukuStatus: String,
    val isPowerSaveMode: Boolean? = null,
    val batteryHealthLabel: String? = null,
    val isMeteredNetwork: Boolean? = null,
    val isVpnActive: Boolean? = null,
    val supportedAbis: String = Build.SUPPORTED_ABIS.joinToString(", ").ifBlank { "Unavailable" },
    val rootStatus: String = "Not detected (passive check)",
    val capabilityTiers: String = "T1 Built-in: Active | T2 Permission-gated (SAF/Notifications): Optional | T3 Shizuku Enhanced Mode: Optional | T4 Root: Not required"
) {
    fun toFormattedMap(): Map<String, String> = linkedMapOf<String, String>().apply {
        put("device", "$manufacturer $deviceModel")
        put("android", "Android $androidVersion (SDK $sdkInt)")
        put("battery", formatBattery())
        batteryPercent?.let { put("battery_percent", it.toString()) }
        isCharging?.let { put("battery_charging", it.toString()) }
        batteryTempCelsius?.let { put("battery_temp_c", String.format("%.1f", it)) }
        batteryHealthLabel?.let { put("battery_health", it) }
        put(
            "power_save",
            when (isPowerSaveMode) {
                true -> "Enabled"
                false -> "Off"
                null -> "Unavailable"
            }
        )
        put("storage", formatBytesPair(availableStorageBytes, totalStorageBytes))
        if (availableStorageBytes != null && totalStorageBytes != null && totalStorageBytes > 0L) {
            put("storage_free_gb", formatGb(availableStorageBytes))
            put("storage_used_gb", formatGb((totalStorageBytes - availableStorageBytes).coerceAtLeast(0L)))
            put("storage_total_gb", formatGb(totalStorageBytes))
        }
        put("memory", formatBytesPair(availableMemoryBytes, totalMemoryBytes))
        if (availableMemoryBytes != null && totalMemoryBytes != null && totalMemoryBytes > 0L) {
            put("ram_free_gb", formatGb(availableMemoryBytes))
            put("ram_used_gb", formatGb((totalMemoryBytes - availableMemoryBytes).coerceAtLeast(0L)))
            put("ram_total_gb", formatGb(totalMemoryBytes))
        }
        put(
            "display",
            if (displayWidthPx != null && displayHeightPx != null) {
                "${displayWidthPx}x${displayHeightPx} px"
            } else {
                "Unavailable"
            }
        )
        put("network", networkStatus)
        put(
            "wifi",
            when (wifiConnected) {
                true -> "Connected"
                false -> "Not connected"
                null -> "Unavailable"
            }
        )
        put(
            "metered",
            when (isMeteredNetwork) {
                true -> "Metered"
                false -> "Unmetered"
                null -> "Unavailable"
            }
        )
        put(
            "vpn",
            when (isVpnActive) {
                true -> "Active"
                false -> "Inactive"
                null -> "Unavailable"
            }
        )
        put("abis", supportedAbis)
        put("accessibility", accessibilityStatus)
        put("notifications", notificationStatus)
        put("shizuku", shizukuStatus)
        put("root_status", rootStatus)
        put("capability_tiers", capabilityTiers)
        put(
            com.example.domain.model.ExecutionMethod.EVIDENCE_KEY,
            "Android System Service (BatteryManager / StatFs / ActivityManager / DisplayManager / ConnectivityManager)"
        )
        put(com.example.domain.model.ExecutionMethod.VERIFIED_KEY, "true")
    }

    fun toSummary(): String = buildString {
        append("$manufacturer $deviceModel • Android $androidVersion (SDK $sdkInt). ")
        append("Battery: ${formatBattery()}. ")
        append("Storage: ${formatBytesPair(availableStorageBytes, totalStorageBytes)}. ")
        append("Network: $networkStatus.")
    }

    private fun formatBattery(): String {
        val pct = batteryPercent?.let { "$it%" } ?: "Unavailable"
        val chg = when (isCharging) {
            true -> "Charging"
            false -> "Discharging"
            null -> "Unknown"
        }
        val temp = batteryTempCelsius?.let { "${(it * 10).roundToInt() / 10.0}°C" } ?: "Temp unavailable"
        val health = batteryHealthLabel?.let { ", $it" }.orEmpty()
        return "$pct ($chg, $temp$health)"
    }

    private fun formatBytesPair(avail: Long?, total: Long?): String {
        if (avail == null || total == null || total <= 0L) return "Unavailable"
        return "${formatGb(avail)} GB free of ${formatGb(total)} GB"
    }

    private fun formatGb(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return String.format("%.1f", gb)
    }
}

class DeviceDiagnosticsTool(
    private val context: Context,
    private val uiAutomationBridge: UiAutomationBridge,
    private val notificationBridge: NotificationBridge,
    private val shizukuBridge: ShizukuBridge
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Device Diagnostics",
        category = ToolCategory.DEVICE_INFORMATION,
        description = "Inspects real battery, storage, RAM, display, OS, network, and NOVA service status without exposing sensitive device identifiers.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "section",
                type = ToolParameterType.STRING,
                description = "Optional focus section",
                required = false,
                enumValues = listOf("all", "battery", "storage", "memory", "network", "services", "system"),
                defaultValue = "all"
            )
        ),
        limitationNote = "Does not expose IMEI, serial numbers, or MAC addresses. Unexposed metrics report 'Unavailable' instead of 0."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        return try {
            val snapshot = captureSnapshot()
            val section = parameters["section"] ?: "all"
            val fullMap = snapshot.toFormattedMap()
            val filtered = when (section) {
                "battery" -> fullMap.filterKeys { it.startsWith("battery") || it == "power_save" || it == "execution_source" || it == "verified" }
                "storage" -> fullMap.filterKeys { it.startsWith("storage") || it == "execution_source" || it == "verified" }
                "memory" -> fullMap.filterKeys { it == "memory" || it.startsWith("ram_") || it == "execution_source" || it == "verified" }
                "network" -> fullMap.filterKeys { it == "network" || it == "wifi" || it == "metered" || it == "vpn" || it == "execution_source" || it == "verified" }
                "services" -> fullMap.filterKeys {
                    it == "accessibility" || it == "notifications" || it == "shizuku" || it == "root_status" || it == "capability_tiers" || it == "execution_source" || it == "verified"
                }
                "system" -> fullMap.filterKeys { it == "device" || it == "android" || it == "abis" || it == "display" || it == "execution_source" || it == "verified" }
                else -> fullMap
            }
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = if (section == "all") snapshot.toSummary() else filtered.filterKeys { it != "execution_source" && it != "verified" }.entries.joinToString(" • ") { "${it.key}: ${it.value}" },
                data = filtered
            )
        } catch (t: Throwable) {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Failed to inspect device diagnostics.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = t.message ?: "System query error."
            )
        }
    }

    internal fun captureSnapshot(): DiagnosticsSnapshot {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)?.takeIf { it >= 0 }
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1)?.takeIf { it > 0 }
        val batteryPct = if (level != null && scale != null) (level * 100) / scale else null
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING,
            BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING,
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> null
        }
        val rawTemp = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val tempC = if (rawTemp != null && rawTemp != Int.MIN_VALUE && rawTemp > 0) rawTemp / 10f else null

        val storagePair = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            stat.availableBytes to stat.totalBytes
        }.getOrNull()

        val memoryPair = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                info.availMem to info.totalMem
            } else null
        }.getOrNull()

        val displayPair = runCatching {
            val dm = context.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    metrics.widthPixels to metrics.heightPixels
                } else null
            } else null
        }.getOrNull()

        val (networkLabel, wifiConnected) = readNetworkState()
        val powerSave = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isPowerSaveMode
        }.getOrNull()
        val batteryHealth = when (batteryIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Health Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> null
        }
        val (metered, vpn) = readNetworkExtras()

        return DiagnosticsSnapshot(
            batteryPercent = batteryPct,
            isCharging = isCharging,
            batteryTempCelsius = tempC,
            availableStorageBytes = storagePair?.first,
            totalStorageBytes = storagePair?.second,
            availableMemoryBytes = memoryPair?.first,
            totalMemoryBytes = memoryPair?.second,
            deviceModel = Build.MODEL ?: "Unknown",
            manufacturer = Build.MANUFACTURER ?: "Unknown",
            androidVersion = Build.VERSION.RELEASE ?: "Unknown",
            sdkInt = Build.VERSION.SDK_INT,
            displayWidthPx = displayPair?.first,
            displayHeightPx = displayPair?.second,
            networkStatus = networkLabel,
            wifiConnected = wifiConnected,
            accessibilityStatus = uiAutomationBridge.statusSummary,
            notificationStatus = notificationBridge.statusSummary,
            shizukuStatus = shizukuBridge.statusSummary,
            isPowerSaveMode = powerSave,
            batteryHealthLabel = batteryHealth,
            isMeteredNetwork = metered,
            isVpnActive = vpn,
            rootStatus = detectPassiveRootStatus(),
            capabilityTiers = buildCapabilityTiersSummary()
        )
    }

    private fun buildCapabilityTiersSummary(): String {
        val t3 = when {
            shizukuBridge.isAuthorized -> "Shizuku Enhanced Mode active (${shizukuBridge.statusSummary})"
            shizukuBridge.isBinderAvailable -> "Shizuku running (awaiting authorization)"
            shizukuBridge.isInstalled -> "Shizuku installed (service stopped)"
            else -> "Standard Mode (Shizuku optional / not installed)"
        }
        val t4 = detectPassiveRootStatus()
        return "T1 Built-in: Active | T2 SAF/Notifications: Permission-gated | T3 Enhanced Mode: $t3 | T4 Root: $t4"
    }

    companion object {
        const val TOOL_ID = "device_info"

        /**
         * Strictly passive, read-only root heuristic. Never invokes `su`, shells, or elevated commands.
         */
        fun detectPassiveRootStatus(
            buildTags: String? = Build.TAGS,
            fileExists: (String) -> Boolean = { path -> runCatching { java.io.File(path).exists() }.getOrDefault(false) }
        ): String {
            val commonSuPaths = listOf(
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/system/app/Superuser.apk",
                "/data/local/su",
                "/data/local/bin/su"
            )
            val foundPath = commonSuPaths.firstOrNull { fileExists(it) }
            val testKeys = buildTags?.contains("test-keys") == true
            return when {
                foundPath != null -> "Root binary indicator present (NOVA never executes su)"
                testKeys -> "Test-keys build detected (unprivileged mode only)"
                else -> "Standard non-rooted device (NOVA never requires root)"
            }
        }
    }

    private fun readNetworkExtras(): Pair<Boolean?, Boolean?> {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null to null
            val active = cm.activeNetwork ?: return null to null
            val caps = cm.getNetworkCapabilities(active) ?: return null to null
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            metered to vpn
        }.getOrDefault(null to null)
    }

    private fun readNetworkState(): Pair<String, Boolean?> {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "Unavailable" to null
            val active = cm.activeNetwork ?: return "Offline" to false
            val caps = cm.getNetworkCapabilities(active) ?: return "Offline" to false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val onCell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val label = when {
                onWifi && hasInternet -> "Connected (Wi-Fi)"
                onCell && hasInternet -> "Connected (Cellular)"
                hasInternet -> "Connected"
                else -> "Limited / Offline"
            }
            label to onWifi
        }.getOrDefault("Unavailable" to null)
    }

}
