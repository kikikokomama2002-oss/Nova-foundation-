package com.example.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import rikka.shizuku.Shizuku

/**
 * Abstraction over official Shizuku static APIs so ShizukuManager is deterministic
 * and fully testable on JVM/Robolectric without a live privileged binder.
 */
interface ShizukuBackend {
    fun isPackageInstalled(): Boolean
    fun pingBinder(): Boolean
    fun isPreV11(): Boolean
    fun getVersion(): Int?
    fun getUid(): Int?
    fun getSeLinuxContext(): String?
    fun isPermissionGranted(): Boolean
    fun shouldShowRequestPermissionRationale(): Boolean
    fun requestPermission(requestCode: Int): Boolean
    fun addBinderReceivedListenerSticky(onReceived: () -> Unit)
    fun removeBinderReceivedListener(onReceived: () -> Unit)
    fun addBinderDeadListener(onDead: () -> Unit)
    fun removeBinderDeadListener(onDead: () -> Unit)
    fun addRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit)
    fun removeRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit)
    fun readGlobalSetting(key: String): String?
    fun readSecureSetting(key: String): String?
    fun readSystemSetting(key: String): String?
    fun canWriteSystemSettings(): Boolean = false
    fun writeSystemSetting(key: String, value: String): Boolean = false
    fun getLaunchIntentPackageAvailable(): Boolean
}

/**
 * Production implementation backed by the official dev.rikka.shizuku:api SDK.
 * Every binder call is wrapped safely so service death or IPC exceptions never crash NOVA.
 */
class DefaultRikkaShizukuBackend(
    private val context: Context
) : ShizukuBackend {

    private val receivedAdapters = mutableMapOf<() -> Unit, Shizuku.OnBinderReceivedListener>()
    private val deadAdapters = mutableMapOf<() -> Unit, Shizuku.OnBinderDeadListener>()
    private val permAdapters = mutableMapOf<(Int, Boolean) -> Unit, Shizuku.OnRequestPermissionResultListener>()

    override fun isPackageInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    override fun pingBinder(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    override fun isPreV11(): Boolean = runCatching { Shizuku.isPreV11() }.getOrDefault(false)

    override fun getVersion(): Int? = runCatching {
        if (Shizuku.pingBinder()) Shizuku.getVersion() else null
    }.getOrNull()

    override fun getUid(): Int? = runCatching {
        if (Shizuku.pingBinder()) Shizuku.getUid() else null
    }.getOrNull()

    override fun getSeLinuxContext(): String? = runCatching {
        if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            Shizuku.getSELinuxContext()
        } else {
            null
        }
    }.getOrNull()

    override fun isPermissionGranted(): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun shouldShowRequestPermissionRationale(): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
        Shizuku.shouldShowRequestPermissionRationale()
    }.getOrDefault(false)

    override fun requestPermission(requestCode: Int): Boolean = runCatching {
        if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
        Shizuku.requestPermission(requestCode)
        true
    }.getOrDefault(false)

    override fun addBinderReceivedListenerSticky(onReceived: () -> Unit) {
        synchronized(receivedAdapters) {
            if (receivedAdapters.containsKey(onReceived)) return
            val listener = Shizuku.OnBinderReceivedListener { onReceived() }
            receivedAdapters[onReceived] = listener
            runCatching { Shizuku.addBinderReceivedListenerSticky(listener) }
        }
    }

    override fun removeBinderReceivedListener(onReceived: () -> Unit) {
        synchronized(receivedAdapters) {
            val listener = receivedAdapters.remove(onReceived) ?: return
            runCatching { Shizuku.removeBinderReceivedListener(listener) }
        }
    }

    override fun addBinderDeadListener(onDead: () -> Unit) {
        synchronized(deadAdapters) {
            if (deadAdapters.containsKey(onDead)) return
            val listener = Shizuku.OnBinderDeadListener { onDead() }
            deadAdapters[onDead] = listener
            runCatching { Shizuku.addBinderDeadListener(listener) }
        }
    }

    override fun removeBinderDeadListener(onDead: () -> Unit) {
        synchronized(deadAdapters) {
            val listener = deadAdapters.remove(onDead) ?: return
            runCatching { Shizuku.removeBinderDeadListener(listener) }
        }
    }

    override fun addRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit) {
        synchronized(permAdapters) {
            if (permAdapters.containsKey(onResult)) return
            val listener = Shizuku.OnRequestPermissionResultListener { code, result ->
                onResult(code, result == PackageManager.PERMISSION_GRANTED)
            }
            permAdapters[onResult] = listener
            runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        }
    }

    override fun removeRequestPermissionResultListener(onResult: (requestCode: Int, granted: Boolean) -> Unit) {
        synchronized(permAdapters) {
            val listener = permAdapters.remove(onResult) ?: return
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
    }

    override fun readGlobalSetting(key: String): String? =
        runCatching { Settings.Global.getString(context.contentResolver, key) }.getOrNull()

    override fun readSecureSetting(key: String): String? =
        runCatching { Settings.Secure.getString(context.contentResolver, key) }.getOrNull()

    override fun readSystemSetting(key: String): String? =
        runCatching { Settings.System.getString(context.contentResolver, key) }.getOrNull()

    override fun canWriteSystemSettings(): Boolean =
        runCatching { Settings.System.canWrite(context) }.getOrDefault(false)

    override fun writeSystemSetting(key: String, value: String): Boolean {
        if (key !in ShizukuManager.SAFE_WRITABLE_SYSTEM_KEYS) return false
        if (!canWriteSystemSettings()) return false
        return runCatching {
            Settings.System.putString(context.contentResolver, key, value)
        }.getOrDefault(false)
    }

    override fun getLaunchIntentPackageAvailable(): Boolean = runCatching {
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null
    }.getOrDefault(false)

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }
}
