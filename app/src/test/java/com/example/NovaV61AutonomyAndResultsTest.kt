package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AgentExecutionLoop
import com.example.agent.AgentResponseSynthesizer
import com.example.agent.AgentResultVerifier
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionResult
import com.example.shizuku.DeviceAccessMode
import com.example.shizuku.DeviceExecutionRouter
import com.example.shizuku.ExecutionCapabilityCategory
import com.example.shizuku.SafeSettingWriteStatus
import com.example.shizuku.SettingReadStatus
import com.example.shizuku.ShizukuBackend
import com.example.shizuku.ShizukuEnhancedBridge
import com.example.shizuku.ShizukuEnvironmentTool
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuPackageInspectTool
import com.example.tools.AppResolver
import com.example.tools.CommandPlanner
import com.example.tools.ContactLookupResult
import com.example.tools.ContactResolver
import com.example.tools.DeviceDiagnosticsTool
import com.example.tools.DiagnosticsSnapshot
import com.example.tools.ToolExecutionEngine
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
class NovaV61AutonomyAndResultsTest {

    private class FakeShizukuBackend(
        var installed: Boolean = false,
        var binderAlive: Boolean = false,
        var authorized: Boolean = false,
        var uid: Int = 2000,
        var version: Int = 13,
        var seLinux: String? = "u:r:shell:s0",
        var allowWriteSettings: Boolean = false,
        val globalSettings: MutableMap<String, String> = mutableMapOf(
            "adb_enabled" to "1",
            "wifi_on" to "1",
            "airplane_mode_on" to "0"
        ),
        val secureSettings: MutableMap<String, String> = mutableMapOf(
            "accessibility_enabled" to "0"
        ),
        val systemSettings: MutableMap<String, String> = mutableMapOf(
            "screen_brightness" to "120",
            "accelerometer_rotation" to "1"
        )
    ) : ShizukuBackend {
        override fun isPackageInstalled(): Boolean = installed
        override fun pingBinder(): Boolean = binderAlive
        override fun isPreV11(): Boolean = false
        override fun getVersion(): Int? = if (binderAlive) version else null
        override fun getUid(): Int? = if (binderAlive) uid else null
        override fun getSeLinuxContext(): String? = if (authorized) seLinux else null
        override fun isPermissionGranted(): Boolean = authorized
        override fun shouldShowRequestPermissionRationale(): Boolean = false
        override fun requestPermission(requestCode: Int): Boolean = binderAlive
        override fun addBinderReceivedListenerSticky(onReceived: () -> Unit) {}
        override fun removeBinderReceivedListener(onReceived: () -> Unit) {}
        override fun addBinderDeadListener(onDead: () -> Unit) {}
        override fun removeBinderDeadListener(onDead: () -> Unit) {}
        override fun addRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) {}
        override fun removeRequestPermissionResultListener(onResult: (Int, Boolean) -> Unit) {}
        override fun readGlobalSetting(key: String): String? = globalSettings[key]
        override fun readSecureSetting(key: String): String? = secureSettings[key]
        override fun readSystemSetting(key: String): String? = systemSettings[key]
        override fun canWriteSystemSettings(): Boolean = allowWriteSettings
        override fun writeSystemSetting(key: String, value: String): Boolean {
            if (!allowWriteSettings || key !in ShizukuManager.SAFE_WRITABLE_SYSTEM_KEYS) return false
            systemSettings[key] = value
            return true
        }
        override fun getLaunchIntentPackageAvailable(): Boolean = installed
    }

    private fun testRun(goal: String = "Test goal") = AgentRun(
        id = "run_v61",
        goal = goal,
        state = AgentTaskState.VERIFYING,
        completionCriteria = listOf("Execute tool and return real values")
    )

    @Test
    fun deviceDiagnostics_synthesizesRealBatteryStorageRamAndNetworkValues() {
        val snapshot = DiagnosticsSnapshot(
            batteryPercent = 74,
            isCharging = true,
            batteryTempCelsius = 31.5f,
            availableStorageBytes = 42L * 1024L * 1024L * 1024L,
            totalStorageBytes = 128L * 1024L * 1024L * 1024L,
            availableMemoryBytes = 3L * 1024L * 1024L * 1024L,
            totalMemoryBytes = 8L * 1024L * 1024L * 1024L,
            deviceModel = "SM-S928B",
            manufacturer = "Samsung",
            androidVersion = "15",
            sdkInt = 35,
            displayWidthPx = 1440,
            displayHeightPx = 3120,
            networkStatus = "Connected (Wi-Fi)",
            wifiConnected = true,
            accessibilityStatus = "Disabled",
            notificationStatus = "Allowed",
            shizukuStatus = "Authorized • Shizuku Enhanced (ADB)",
            isPowerSaveMode = false,
            batteryHealthLabel = "Health Good",
            isMeteredNetwork = false,
            isVpnActive = false
        )
        val map = snapshot.toFormattedMap()
        assertEquals("74", map["battery_percent"])
        assertEquals("42.0", map["storage_free_gb"])
        assertEquals("86.0", map["storage_used_gb"])
        assertEquals("128.0", map["storage_total_gb"])
        assertTrue(map[ExecutionMethod.EVIDENCE_KEY].orEmpty().contains("System Service"))

        val step = AgentPlanStep(
            stepId = "s1",
            runId = "run_v61",
            orderIndex = 0,
            description = "Check device diagnostics",
            objective = "Inspect battery, storage, RAM, and network",
            toolId = DeviceDiagnosticsTool.TOOL_ID,
            status = AgentStepStatus.COMPLETED,
            resultSummary = snapshot.toSummary(),
            resultEvidence = map,
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS
        )
        val report = AgentResultVerifier.verify(testRun(), listOf(step))
        val text = AgentResponseSynthesizer.synthesize(testRun(), listOf(step), report, AgentTaskState.COMPLETED)

        assertTrue(text.contains("74%"))
        assertTrue(text.contains("Charging"))
        assertTrue(text.contains("42.0 GB free of 128.0 GB"))
        assertTrue(text.contains("86.0 GB used"))
        assertTrue(text.contains("3.0 GB free of 8.0 GB"))
        assertTrue(text.contains("Connected (Wi-Fi)"))
        assertTrue(text.contains("Source:"))
    }

    @Test
    fun shizukuEnvironmentDiagnostics_returnsExactSettingValuesUnavailableKeysAndHonestSource() = runTest {
        val backend = FakeShizukuBackend(installed = true, binderAlive = true, authorized = true, uid = 2000)
        val manager = ShizukuManager(backend)
        manager.refreshStatus()
        val tool = ShizukuEnvironmentTool(manager)

        val records = manager.readDiagnosticSettingRecords()
        assertTrue(records.any { it.qualifiedKey == "global.adb_enabled" && it.value == "1" && it.readStatus == SettingReadStatus.READ_OK })
        assertTrue(records.any { it.qualifiedKey == "global.bluetooth_on" && it.readStatus == SettingReadStatus.UNAVAILABLE })

        val result = tool.execute(mapOf("action" to "diagnostics"), ToolExecutionContext())
        assertTrue(result.success)
        assertEquals("1", result.data["global.adb_enabled"])
        assertEquals("120", result.data["system.screen_brightness"])
        assertTrue(result.data["unavailable_keys"].orEmpty().contains("global.bluetooth_on"))
        assertTrue(result.data[ExecutionMethod.EVIDENCE_KEY].orEmpty().contains("ContentResolver"))

        val step = AgentPlanStep(
            stepId = "s_diag",
            runId = "run_v61",
            orderIndex = 0,
            description = "Inspect system settings",
            objective = "Read real setting values",
            toolId = ShizukuEnvironmentTool.TOOL_ID,
            arguments = mapOf("action" to "diagnostics"),
            status = AgentStepStatus.COMPLETED,
            resultSummary = result.summary,
            resultEvidence = result.data,
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS
        )
        val report = AgentResultVerifier.verify(testRun(), listOf(step))
        val text = AgentResponseSynthesizer.synthesize(testRun(), listOf(step), report, AgentTaskState.COMPLETED)

        assertTrue(text.contains("global.adb_enabled = 1"))
        assertTrue(text.contains("system.screen_brightness = 120"))
        assertTrue(text.contains("Unavailable keys:"))
        assertTrue(text.contains("ContentResolver"))
        assertTrue(text.contains("Source:"))
    }

    @Test
    fun shizukuSafeSettingWrite_verifiesReadbackDeniesUnauthorizedAndBlocksArbitraryKeys() = runTest {
        val backend = FakeShizukuBackend(allowWriteSettings = false)
        val manager = ShizukuManager(backend)
        val tool = ShizukuEnvironmentTool(manager)

        // 1. Blocked non-allowlisted key
        val blocked = manager.writeSafeSetting("adb_enabled", "0")
        assertEquals(SafeSettingWriteStatus.UNSUPPORTED_KEY, blocked.status)
        assertFalse(blocked.verified)

        val blockedToolRes = tool.execute(
            mapOf("action" to "set_setting", "key" to "adb_enabled", "value" to "0"),
            ToolExecutionContext()
        )
        assertFalse(blockedToolRes.success)

        // 2. Denied when WRITE_SETTINGS not granted
        val denied = manager.writeSafeSetting("screen_brightness", "200")
        assertEquals(SafeSettingWriteStatus.WRITE_DENIED, denied.status)
        assertFalse(denied.verified)
        assertEquals("120", backend.systemSettings["screen_brightness"])

        // 3. Allowed and verified by read-back
        backend.allowWriteSettings = true
        val okRes = tool.execute(
            mapOf("action" to "set_setting", "key" to "screen_brightness", "value" to "180"),
            ToolExecutionContext()
        )
        assertTrue(okRes.success)
        assertEquals("true", okRes.data[ExecutionMethod.VERIFIED_KEY])
        assertEquals("180", okRes.data["verified_value"])
        assertEquals("120", okRes.data["previous_value"])
    }

    @Test
    fun shizukuPackageInspect_neverClaimsShizukuIpcForStandardPackageManagerCall() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val backend = FakeShizukuBackend(installed = true, binderAlive = true, authorized = true, uid = 0)
        val manager = ShizukuManager(backend)
        manager.refreshStatus()
        val bridge = ShizukuEnhancedBridge(ctx, manager)
        val tool = ShizukuPackageInspectTool(bridge, AppResolver(ctx))

        val res = tool.execute(
            mapOf("action" to "inspect", "package_name" to ctx.packageName),
            ToolExecutionContext()
        )
        assertTrue(res.success)
        assertEquals("Standard Android API (PackageManager)", res.data[ExecutionMethod.EVIDENCE_KEY])
        assertEquals("true", res.data["shizuku_active"])
        assertEquals(ctx.packageName, res.data["package_name"])

        val step = AgentPlanStep(
            stepId = "s_pkg",
            runId = "run_v61",
            orderIndex = 0,
            description = "Inspect NOVA package",
            objective = "Read package metadata",
            toolId = ShizukuPackageInspectTool.TOOL_ID,
            arguments = mapOf("action" to "inspect", "package_name" to ctx.packageName),
            status = AgentStepStatus.COMPLETED,
            resultSummary = res.summary,
            resultEvidence = res.data,
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS
        )
        val report = AgentResultVerifier.verify(testRun(), listOf(step))
        val text = AgentResponseSynthesizer.synthesize(testRun(), listOf(step), report, AgentTaskState.COMPLETED)
        assertTrue(text.contains(ctx.packageName))
        assertTrue(text.contains("Standard Android API (PackageManager)"))
        assertTrue(text.contains("Shizuku active during call: true"))
    }

    @Test
    fun whatsappHandoff_honestlyReportsComposedNotSentAndWaitingForUserInteraction() {
        val step = AgentPlanStep(
            stepId = "s_wa",
            runId = "run_v61",
            orderIndex = 0,
            description = "Compose WhatsApp message to John",
            objective = "Open WhatsApp compose screen",
            toolId = "device_actions",
            arguments = mapOf("action" to "compose_whatsapp", "target" to "+15551234567", "body" to "On my way"),
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Opened WhatsApp compose screen for +15551234567 (not sent automatically).",
            resultEvidence = mapOf(
                "action" to "compose_whatsapp",
                "target_package" to "com.whatsapp",
                ExecutionMethod.EVIDENCE_KEY to ExecutionMethod.INTENT_HANDOFF.label,
                ExecutionMethod.TARGET_KEY to "+15551234567",
                ExecutionMethod.TARGET_RESOLVED_KEY to "true",
                ExecutionMethod.MESSAGE_COMPOSED_KEY to "true",
                ExecutionMethod.MESSAGE_SENT_KEY to "false",
                ExecutionMethod.REQUIRES_USER_INTERACTION_KEY to "true",
                ExecutionMethod.REMAINING_ACTION_KEY to "Review the pre-filled message and tap Send inside WhatsApp.",
                ExecutionMethod.VERIFIED_KEY to "false"
            ),
            verificationStatus = AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
        )

        val classified = AgentExecutionLoop.classifyStepVerificationStatus(
            "device_actions",
            ToolExecutionResult.Succeeded(step.resultSummary!!, step.resultEvidence)
        )
        assertEquals(AgentVerificationStatus.WAITING_FOR_USER_INTERACTION, classified)

        val report = AgentResultVerifier.verify(testRun(), listOf(step))
        assertEquals(AgentVerificationStatus.WAITING_FOR_USER_INTERACTION, report.status)

        val text = AgentResponseSynthesizer.synthesize(testRun(), listOf(step), report, AgentTaskState.COMPLETED)
        assertTrue(text.contains("Target: +15551234567 (resolved)"))
        assertTrue(text.contains("Message composed: Yes"))
        assertTrue(text.contains("Message sent automatically: No"))
        assertTrue(text.contains("tap Send inside WhatsApp"))
        assertTrue(text.contains("Android Intent Handoff"))
    }

    @Test
    fun partialSuccessAndPermissionBlocked_reportedSeparatelyAndHonestly() {
        val okStep = AgentPlanStep(
            stepId = "s1",
            runId = "run_v61",
            orderIndex = 0,
            description = "Check battery",
            objective = "Inspect battery",
            toolId = DeviceDiagnosticsTool.TOOL_ID,
            status = AgentStepStatus.COMPLETED,
            resultSummary = "Battery 62% (Discharging)",
            resultEvidence = mapOf(
                "battery" to "62% (Discharging)",
                "power_save" to "Off",
                ExecutionMethod.EVIDENCE_KEY to "Android System Service"
            ),
            verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS
        )
        val blockedStep = AgentPlanStep(
            stepId = "s2",
            runId = "run_v61",
            orderIndex = 1,
            description = "Set screen brightness to 200",
            objective = "Write screen_brightness",
            toolId = ShizukuEnvironmentTool.TOOL_ID,
            status = AgentStepStatus.FAILED,
            errorDetail = "WRITE_SETTINGS not granted",
            verificationStatus = AgentVerificationStatus.WAITING_FOR_PERMISSION
        )

        val report = AgentResultVerifier.verify(testRun(), listOf(okStep, blockedStep))
        assertEquals(AgentVerificationStatus.PARTIAL, report.status)

        val text = AgentResponseSynthesizer.synthesize(testRun(), listOf(okStep, blockedStep), report, AgentTaskState.PARTIALLY_COMPLETED)
        assertTrue(text.contains("Confirmed results:"))
        assertTrue(text.contains("62% (Discharging)"))
        assertTrue(text.contains("Permission required"))
        assertTrue(text.contains("WRITE_SETTINGS not granted"))

        // Single permission-blocked failure resolves to WAITING_FOR_PERMISSION
        val onlyBlocked = AgentResultVerifier.verify(testRun(), listOf(blockedStep))
        assertEquals(AgentVerificationStatus.WAITING_FOR_PERMISSION, onlyBlocked.status)
    }

    @Test
    fun deviceExecutionRouter_selectsHonestMethodsAcrossModes() {
        val backend = FakeShizukuBackend(installed = true, binderAlive = true, authorized = true, uid = 2000)
        val manager = ShizukuManager(backend)
        manager.refreshStatus()
        assertEquals(DeviceAccessMode.SHIZUKU_ADB, manager.statusFlow.value.accessMode)

        val router = DeviceExecutionRouter(
            shizukuManager = manager,
            canWriteSettingsProvider = { false },
            hasContactsPermissionProvider = { false },
            hasSafGrantProvider = { true }
        )

        val writeRoute = router.resolveRoute(ExecutionCapabilityCategory.SYSTEM_SETTINGS_WRITE_SAFE)
        assertFalse(writeRoute.available)
        assertEquals("WRITE_SETTINGS", writeRoute.requiresPermission)

        val pkgRoute = router.resolveRoute(ExecutionCapabilityCategory.PACKAGE_INSPECT)
        assertEquals(ExecutionMethod.STANDARD_API, pkgRoute.selectedMethod)

        val fileRoute = router.resolveRoute(ExecutionCapabilityCategory.FILE_OPERATION)
        assertTrue(fileRoute.available)
        assertEquals(ExecutionMethod.SAF_PROVIDER, fileRoute.selectedMethod)

        val contactRoute = router.resolveRoute(ExecutionCapabilityCategory.CONTACT_LOOKUP)
        assertFalse(contactRoute.available)
        assertEquals("android.permission.READ_CONTACTS", contactRoute.requiresPermission)
    }

    @Test
    fun commandPlanner_routesSettingsDiagnosticsPackageInspectAndSafeSettingWrites() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val backend = FakeShizukuBackend()
        val manager = ShizukuManager(backend)
        val bridge = ShizukuEnhancedBridge(ctx, manager)
        val resolver = AppResolver(ctx)
        val fakePerms = object : com.example.domain.repository.PermissionRepository {
            override fun checkAllPermissions(): List<com.example.domain.model.SystemPermissionState> = emptyList()
        }
        val fakeActivity = object : com.example.domain.repository.ActivityRepository {
            override fun observeActivityLogs() = kotlinx.coroutines.flow.flowOf(emptyList<com.example.domain.model.ActivityLog>())
            override suspend fun log(entry: com.example.domain.model.ActivityLog) {}
            override suspend fun clearAll() {}
        }
        val engine = ToolExecutionEngine(
            handlers = listOf(
                ShizukuEnvironmentTool(manager),
                ShizukuPackageInspectTool(bridge, resolver)
            ),
            permissionManager = com.example.tools.DefaultToolPermissionManager(fakePerms),
            activityRepository = fakeActivity
        )
        val planner = CommandPlanner(engine, resolver)

        val settingsPlan = planner.extractDeterministicProposals("inspect system settings")
        assertEquals(1, settingsPlan.size)
        assertEquals(ShizukuEnvironmentTool.TOOL_ID, settingsPlan.first().toolId)
        assertEquals("diagnostics", settingsPlan.first().arguments["action"])

        val pkgPlan = planner.extractDeterministicProposals("inspect Samsung Notes")
        assertEquals(1, pkgPlan.size)
        assertEquals(ShizukuPackageInspectTool.TOOL_ID, pkgPlan.first().toolId)
        assertEquals("Samsung Notes", pkgPlan.first().arguments["package_name"])

        val brightnessPlan = planner.extractDeterministicProposals("set screen brightness to 160")
        assertEquals(1, brightnessPlan.size)
        assertEquals("set_setting", brightnessPlan.first().arguments["action"])
        assertEquals("screen_brightness", brightnessPlan.first().arguments["key"])
        assertEquals("160", brightnessPlan.first().arguments["value"])

        val contactResolver = ContactResolver(ctx)
        val lookup = contactResolver.resolvePhone("John")
        assertTrue(lookup is ContactLookupResult.PermissionRequired)
    }
}
