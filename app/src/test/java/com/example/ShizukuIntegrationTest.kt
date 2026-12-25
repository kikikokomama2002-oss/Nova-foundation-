package com.example

import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolExecutionContext
import com.example.domain.repository.PermissionRepository
import com.example.shizuku.CapabilityAvailability
import com.example.shizuku.DeviceAccessMode
import com.example.shizuku.DeviceCapabilityManager
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuConnectionState
import com.example.shizuku.ShizukuEnvironmentTool
import com.example.shizuku.ShizukuManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShizukuIntegrationTest {

    private class FakeShizukuBackend : ShizukuBackend {
        var installed = false
        var binderAlive = false
        var preV11 = false
        var permissionGranted = false
        var rationale = false
        var serverVersion: Int? = 13
        var serverUid: Int? = 2000
        var seLinux: String? = "u:r:shell:s0"
        var lastRequestCode: Int? = null

        val receivedListeners = mutableListOf<() -> Unit>()
        val deadListeners = mutableListOf<() -> Unit>()
        val permissionListeners = mutableListOf<(Int, Boolean) -> Unit>()

        override fun isPackageInstalled(): Boolean = installed
        override fun getLaunchIntentPackageAvailable(): Boolean = installed
        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = preV11
        override fun getVersion(): Int? = serverVersion
        override fun getUid(): Int? = serverUid
        override fun isPermissionGranted(): Boolean = permissionGranted
        override fun shouldShowRequestPermissionRationale(): Boolean = rationale
        override fun requestPermission(requestCode: Int): Boolean {
            lastRequestCode = requestCode
            return binderAlive
        }
        override fun getSeLinuxContext(): String? = seLinux
        override fun readGlobalSetting(key: String): String? =
            if (key == "adb_enabled") "1" else null
        override fun readSecureSetting(key: String): String? = null
        override fun readSystemSetting(key: String): String? = null
        override fun addBinderReceivedListenerSticky(listener: () -> Unit) {
            receivedListeners += listener
        }
        override fun removeBinderReceivedListener(listener: () -> Unit) {
            receivedListeners -= listener
        }
        override fun addBinderDeadListener(listener: () -> Unit) {
            deadListeners += listener
        }
        override fun removeBinderDeadListener(listener: () -> Unit) {
            deadListeners -= listener
        }
        override fun addRequestPermissionResultListener(listener: (Int, Boolean) -> Unit) {
            permissionListeners += listener
        }
        override fun removeRequestPermissionResultListener(listener: (Int, Boolean) -> Unit) {
            permissionListeners -= listener
        }
    }

    private fun fakePerms(hasSaf: Boolean = false, hasNotif: Boolean = false) = object : PermissionRepository {
        override fun checkAllPermissions(): List<SystemPermissionState> = listOf(
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "SAF",
                description = "",
                rationale = "",
                status = if (hasSaf) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (hasSaf) "Granted" else "Not granted"
            ),
            SystemPermissionState(
                type = PermissionType.POST_NOTIFICATIONS,
                title = "Notif",
                description = "",
                rationale = "",
                status = if (hasNotif) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (hasNotif) "Granted" else "Not granted"
            )
        )
    }

    @Test
    fun manager_evaluatesAllConnectionStatesAndAccessModes() {
        val backend = FakeShizukuBackend()
        val manager = ShizukuManager(backend, scope = CoroutineScope(SupervisorJob()))

        // NOT_INSTALLED
        var snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.NOT_INSTALLED, snap.connectionState)
        assertEquals(DeviceAccessMode.STANDARD, snap.accessMode)

        // INSTALLED_NOT_RUNNING
        backend.installed = true
        snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.INSTALLED_NOT_RUNNING, snap.connectionState)
        assertEquals(DeviceAccessMode.STANDARD, snap.accessMode)

        // RUNNING_PRE_V11
        backend.binderAlive = true
        backend.preV11 = true
        snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.RUNNING_PRE_V11, snap.connectionState)
        assertEquals(DeviceAccessMode.STANDARD, snap.accessMode)

        // RUNNING_UNAUTHORIZED
        backend.preV11 = false
        backend.permissionGranted = false
        snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.RUNNING_UNAUTHORIZED, snap.connectionState)
        assertFalse(snap.isAuthorized)

        // Request permission dispatches code
        val (sent, _) = manager.requestPermission()
        assertTrue(sent)
        assertEquals(ShizukuManager.SHIZUKU_PERMISSION_REQUEST_CODE, backend.lastRequestCode)

        // AUTHORIZED_ADB
        backend.permissionGranted = true
        backend.serverUid = 2000
        snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.AUTHORIZED_ADB, snap.connectionState)
        assertEquals(DeviceAccessMode.SHIZUKU_ADB, snap.accessMode)
        assertTrue(snap.isAdbMode)
        assertFalse(snap.isRootMode)

        // AUTHORIZED_ROOT
        backend.serverUid = 0
        snap = manager.refreshStatus()
        assertEquals(ShizukuConnectionState.AUTHORIZED_ROOT, snap.connectionState)
        assertEquals(DeviceAccessMode.SHIZUKU_ROOT, snap.accessMode)
        assertTrue(snap.isRootMode)
    }

    @Test
    fun manager_handlesPermissionDenialAndBinderDeathReconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backend = FakeShizukuBackend().apply {
            installed = true
            binderAlive = true
            permissionGranted = false
        }
        val manager = ShizukuManager(
            backend = backend,
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            autoReconnectDelayMs = 100L
        )
        manager.initialize()

        // Permission denied callback updates honest state
        backend.permissionListeners.toList().forEach {
            it(ShizukuManager.SHIZUKU_PERMISSION_REQUEST_CODE, false)
        }
        assertTrue(manager.statusFlow.value.permissionDeniedOnce)
        assertEquals(ShizukuConnectionState.RUNNING_UNAUTHORIZED, manager.statusFlow.value.connectionState)

        // Grant then simulate binder death
        backend.permissionGranted = true
        manager.refreshStatus()
        assertEquals(ShizukuConnectionState.AUTHORIZED_ADB, manager.statusFlow.value.connectionState)

        backend.binderAlive = false
        backend.deadListeners.toList().forEach { it() }
        assertEquals(ShizukuConnectionState.SERVICE_INTERRUPTED, manager.statusFlow.value.connectionState)
        assertEquals(DeviceAccessMode.STANDARD, manager.statusFlow.value.accessMode)

        // Simulate binder coming back before reconnect check
        backend.binderAlive = true
        advanceTimeBy(150L)
        assertEquals(ShizukuConnectionState.AUTHORIZED_ADB, manager.statusFlow.value.connectionState)
        manager.dispose()
    }

    @Test
    fun capabilityManager_andEnvironmentTool_reflectLiveShizukuMode() = runBlocking {
        val backend = FakeShizukuBackend().apply {
            installed = true
            binderAlive = false
        }
        val manager = ShizukuManager(backend, scope = CoroutineScope(SupervisorJob()))
        val capManager = DeviceCapabilityManager(manager, fakePerms(hasSaf = true, hasNotif = false))

        // Stopped => Shizuku capabilities require start
        val stoppedSpecs = capManager.evaluateAll()
        assertTrue(stoppedSpecs.any { it.availability == CapabilityAvailability.REQUIRES_SHIZUKU_START })
        assertTrue(stoppedSpecs.any { it.availability == CapabilityAvailability.REQUIRES_PERMISSION })

        // Authorized ADB => Enhanced capabilities become AVAILABLE
        backend.binderAlive = true
        backend.permissionGranted = true
        backend.serverUid = 2000
        val activeSpecs = capManager.evaluateAll()
        assertTrue(activeSpecs.none { it.availability == CapabilityAvailability.REQUIRES_SHIZUKU_START })
        assertTrue(activeSpecs.none { it.availability == CapabilityAvailability.REQUIRES_SHIZUKU_AUTH })

        val tool = ShizukuEnvironmentTool(manager, capManager)
        val statusRes = tool.execute(mapOf("action" to "status"), ToolExecutionContext())
        assertTrue(statusRes.success)
        assertEquals("true", statusRes.data["authorized"])
        assertEquals("true", statusRes.data["verified"])

        val diagRes = tool.execute(mapOf("action" to "diagnostics"), ToolExecutionContext())
        assertTrue(diagRes.success)
        assertEquals("1", diagRes.data["global.adb_enabled"])
    }
}
