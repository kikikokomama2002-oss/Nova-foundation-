package com.example.shizuku

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.domain.tool.ShizukuBridge

data class InspectedPackageMetadata(
    val packageName: String,
    val appLabel: String,
    val versionName: String?,
    val versionCode: Long,
    val targetSdk: Int,
    val uid: Int,
    val enabled: Boolean,
    val isSystemApp: Boolean,
    val hasLauncherIntent: Boolean,
    val installerPackage: String?,
    val lastUpdateTimeMs: Long,
    val accessModeUsed: DeviceAccessMode,
    val executionSource: String = "Standard Android API (PackageManager)",
    val shizukuActive: Boolean = false
)

/**
 * Real ShizukuBridge backed by ShizukuManager.
 * Gracefully reports Standard Mode when Shizuku is absent, stopped, unauthorized, or interrupted.
 */
class ShizukuEnhancedBridge(
    private val context: Context,
    val manager: ShizukuManager
) : ShizukuBridge {

    fun snapshot(): ShizukuStatusSnapshot = manager.refreshStatus()

    override val isInstalled: Boolean
        get() = manager.statusFlow.value.isInstalled || manager.refreshStatus().isInstalled

    override val isBinderAvailable: Boolean
        get() = manager.refreshStatus().isBinderAlive

    override val isAuthorized: Boolean
        get() = manager.refreshStatus().isAuthorized

    override val statusSummary: String
        get() = manager.refreshStatus().let { snap ->
            "${snap.connectionState.label} • ${snap.accessMode.label}"
        }

    override fun explainCapabilities(): String {
        val snap = manager.refreshStatus()
        return when {
            snap.isAuthorized && snap.isRootMode ->
                "Shizuku Enhanced Mode (Root, UID 0) is active. NOVA can verify privileged binder health, SELinux context, read-only system settings, and detailed package metadata. Arbitrary shell execution remains disabled."
            snap.isAuthorized ->
                "Shizuku Enhanced Mode (ADB, UID 2000) is active. NOVA can verify privileged binder health, SELinux context, read-only system settings, and detailed package metadata. Arbitrary shell execution remains disabled."
            snap.isBinderAlive ->
                "Shizuku is running (v${snap.shizukuVersion ?: "?"}) but not yet authorized for NOVA. Authorize it in Shizuku Settings to enable Enhanced Mode."
            snap.isInstalled ->
                "Shizuku is installed but not running. Standard NOVA tools remain fully usable; start Shizuku via Wireless Debugging or Root for Enhanced Mode."
            else ->
                "Shizuku is optional and not installed. All Standard Mode NOVA tools (Diagnostics, Apps, Browser, Settings, Media, Alarms, Calendar, SAF Files, Notifications) work normally."
        }
    }

    fun inspectPackage(packageName: String): InspectedPackageMetadata? {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return null
        val snap = manager.refreshStatus()
        val pm = context.packageManager
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(cleanPkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(cleanPkg, 0)
            }
            val appInfo = info.applicationInfo
            val label = appInfo?.let { pm.getApplicationLabel(it).toString() } ?: cleanPkg
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pm.getInstallSourceInfo(cleanPkg).installingPackageName
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(cleanPkg)
                }
            }.getOrNull()
            val isSystem = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            InspectedPackageMetadata(
                packageName = cleanPkg,
                appLabel = label,
                versionName = info.versionName,
                versionCode = versionCode,
                targetSdk = appInfo?.targetSdkVersion ?: 0,
                uid = appInfo?.uid ?: -1,
                enabled = appInfo?.enabled ?: true,
                isSystemApp = isSystem,
                hasLauncherIntent = pm.getLaunchIntentForPackage(cleanPkg) != null,
                installerPackage = installer,
                lastUpdateTimeMs = info.lastUpdateTime,
                accessModeUsed = snap.accessMode,
                executionSource = "Standard Android API (PackageManager)",
                shizukuActive = snap.isAuthorized
            )
        }.getOrNull()
    }
}
