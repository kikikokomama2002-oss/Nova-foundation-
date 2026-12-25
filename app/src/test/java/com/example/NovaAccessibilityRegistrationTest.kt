package com.example

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.automation.AccessibleNode
import com.example.automation.AppIntegrationRegistry
import com.example.automation.CrossAppExecutionEngine
import com.example.automation.NovaAccessibilityService
import com.example.automation.UiAutomationAction
import com.example.automation.UiAutomationDriver
import com.example.automation.UiAutomationStateMachine
import com.example.automation.UiAutomationStepSpec
import com.example.automation.UiNodeSelector
import com.example.automation.UiScreenSnapshot
import com.example.automation.WorkflowStage
import com.example.data.repository.SystemPermissionRepository
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NovaAccessibilityRegistrationTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
    }

    @Test
    fun manifest_declaresNovaAccessibilityServiceOnceWithRequiredPermissionAndMetadata() {
        val component = ComponentName(app, NovaAccessibilityService::class.java)
        val pm = app.packageManager
        val serviceInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getServiceInfo(
                component,
                PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getServiceInfo(component, PackageManager.GET_META_DATA)
        }

        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
        assertFalse(serviceInfo.exported)
        assertTrue(serviceInfo.enabled)
        assertNotNull(serviceInfo.metaData)
        assertEquals(R.xml.nova_accessibility_service, serviceInfo.metaData.getInt("android.accessibilityservice"))
        assertTrue(NovaAccessibilityService.isServiceDeclared(app))

        // Verify intent-filter matches android.accessibilityservice.AccessibilityService with no duplicates
        val queryIntent = Intent("android.accessibilityservice.AccessibilityService").setPackage(app.packageName)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(queryIntent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(queryIntent, 0)
        }
        assertEquals(1, matches.size)
        assertEquals(NovaAccessibilityService::class.java.name, matches[0].serviceInfo.name)
    }

    @Test
    fun accessibilityConfigXml_containsRequiredCapabilitiesAndFlags() {
        val candidates = listOf(
            File("src/main/res/xml/nova_accessibility_service.xml"),
            File("app/src/main/res/xml/nova_accessibility_service.xml")
        )
        val xmlFile = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected nova_accessibility_service.xml to exist", xmlFile)

        val doc = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(xmlFile!!)
        val root = doc.documentElement
        assertEquals("accessibility-service", root.tagName)

        val androidNs = "http://schemas.android.com/apk/res/android"
        val eventTypes = root.getAttributeNS(androidNs, "accessibilityEventTypes")
        assertTrue(eventTypes.contains("typeWindowStateChanged"))
        assertTrue(eventTypes.contains("typeWindowContentChanged"))
        assertTrue(eventTypes.contains("typeViewClicked"))
        assertTrue(eventTypes.contains("typeViewTextChanged"))

        val flags = root.getAttributeNS(androidNs, "accessibilityFlags")
        assertTrue(flags.contains("flagDefault"))
        assertTrue(flags.contains("flagRetrieveInteractiveWindows"))
        assertTrue(flags.contains("flagReportViewIds"))

        assertEquals("feedbackGeneric", root.getAttributeNS(androidNs, "accessibilityFeedbackType"))
        assertEquals("true", root.getAttributeNS(androidNs, "canRetrieveWindowContent"))
        assertEquals("true", root.getAttributeNS(androidNs, "canPerformGestures"))
        assertEquals("@string/nova_accessibility_service_description", root.getAttributeNS(androidNs, "description"))
    }

    @Test
    fun serviceEnabledDetection_usesExactComponentMatchingAndRespectsMasterToggle() {
        val component = ComponentName(app, NovaAccessibilityService::class.java)
        assertFalse(NovaAccessibilityService.isServiceEnabledInSettings(app))

        // Full flattened component name
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToString()
        )
        assertTrue(NovaAccessibilityService.isServiceEnabledInSettings(app))

        // Short flattened component name
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.other.app/.OtherService:${component.flattenToShortString()}"
        )
        assertTrue(NovaAccessibilityService.isServiceEnabledInSettings(app))

        // Similarly named imposter must NOT match
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${app.packageName}.fake/com.fake.NovaAccessibilityService"
        )
        assertFalse(NovaAccessibilityService.isServiceEnabledInSettings(app))

        // Master Accessibility toggle off must return false
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToString()
        )
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, "0")
        assertFalse(NovaAccessibilityService.isServiceEnabledInSettings(app))
    }

    @Test
    fun bridgeStatus_reportsAllFourLifecycleStatesAccurately() = runTest {
        // 1. Not registered in APK
        val unregistered = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { false },
            enabledChecker = { false }
        ).getServiceStatus()
        assertFalse(unregistered.isServiceRegistered)
        assertFalse(unregistered.isPermissionEnabled)
        assertFalse(unregistered.isServiceConnected)
        assertFalse(unregistered.isUiAutomationAvailable)
        assertTrue(unregistered.detailMessage.contains("does not contain", ignoreCase = true))

        // 2. Registered, disabled in Settings
        val disabled = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { false }
        ).getServiceStatus()
        assertTrue(disabled.isServiceRegistered)
        assertFalse(disabled.isPermissionEnabled)
        assertFalse(disabled.isServiceConnected)
        assertFalse(disabled.isUiAutomationAvailable)

        // 3. Registered, enabled in Settings, awaiting live binder
        val awaitingBinder = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { true }
        ).getServiceStatus()
        assertTrue(awaitingBinder.isServiceRegistered)
        assertTrue(awaitingBinder.isPermissionEnabled)
        assertFalse(awaitingBinder.isServiceConnected)
        assertFalse(awaitingBinder.isUiAutomationAvailable)
        assertTrue(awaitingBinder.statusSummary.contains("awaiting binder", ignoreCase = true))

        // 4. Registered, enabled, and connected
        val connectedDriver = FakeDriver(isConnected = true, screens = emptyList())
        val bridgeConnected = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { connectedDriver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val active = bridgeConnected.getServiceStatus()
        assertTrue(active.isServiceRegistered)
        assertTrue(active.isPermissionEnabled)
        assertTrue(active.isServiceConnected)
        assertTrue(active.isUiAutomationAvailable)
        assertNotNull(bridgeConnected.currentDriver())

        // Connected driver with null window root must fail honestly
        val nullRootResult = bridgeConnected.inspectActiveUi(null)
        assertFalse(nullRootResult.success)
        assertEquals("true", nullRootResult.data["service_connected"])
        assertEquals("false", nullRootResult.data["verified"])
    }

    @Test
    fun bridgeDriverIntegration_drivesStateMachineAndReportsUnavailableHonestly() = runTest {
        val unavailableBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { null },
            declaredChecker = { true },
            enabledChecker = { false }
        )
        assertNull(unavailableBridge.currentDriver())

        val engine = CrossAppExecutionEngine(
            context = app,
            integrationRegistry = AppIntegrationRegistry(),
            uiAutomationBridge = unavailableBridge
        )
        val readiness = engine.describeAutomationReadiness()
        assertEquals("true", readiness["accessibility_declared"])
        assertEquals("false", readiness["accessibility_enabled_in_settings"])
        assertEquals("false", readiness["accessibility_connected"])

        val pkg = "org.example.editor"
        val driver = FakeDriver(
            isConnected = true,
            screens = listOf(
                UiScreenSnapshot(
                    pkg,
                    root = AccessibleNode(
                        "root", pkg,
                        children = listOf(
                            AccessibleNode("btn", pkg, text = "Confirm", isClickable = true)
                        )
                    )
                ),
                UiScreenSnapshot(
                    pkg,
                    root = AccessibleNode("root2", pkg, children = listOf(AccessibleNode("ok", pkg, text = "Confirmed")))
                )
            )
        )
        val connectedBridge = AccessibilityUiAutomationBridge(
            context = app,
            driverProvider = { driver },
            declaredChecker = { true },
            enabledChecker = { true }
        )
        val report = UiAutomationStateMachine(connectedBridge.currentDriver()!!, delayFn = {}).executeWorkflow(
            listOf(
                UiAutomationStepSpec(
                    stepId = "confirm",
                    description = "Tap Confirm",
                    action = UiAutomationAction.Click(UiNodeSelector(exactText = "Confirm", requireClickable = true)),
                    expectedPackageBefore = pkg,
                    expectedPackageAfter = pkg,
                    expectedTextAfter = "Confirmed",
                    milestoneOnSuccess = WorkflowStage.FINAL_VERIFIED
                )
            )
        )
        assertTrue(report.completed)
        assertEquals(WorkflowStage.FINAL_VERIFIED, report.reachedStage)
        assertEquals(listOf("btn"), driver.clickedIds)
    }

    @Test
    fun systemPermissionRepository_reflectsRegisteredDisabledAndEnabledStates() {
        val repo = SystemPermissionRepository(app)
        val disabledState = repo.checkAllPermissions().first { it.type == PermissionType.ACCESSIBILITY }
        assertEquals(PermissionStatus.NOT_GRANTED, disabledState.status)
        assertTrue(disabledState.statusDetail.contains("Registered", ignoreCase = true))
        assertTrue(disabledState.settingsActionAvailable)

        val component = ComponentName(app, NovaAccessibilityService::class.java)
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToString()
        )
        val enabledAwaitingBinder = repo.checkAllPermissions().first { it.type == PermissionType.ACCESSIBILITY }
        assertEquals(PermissionStatus.NOT_CONFIGURED, enabledAwaitingBinder.status)
        assertTrue(enabledAwaitingBinder.statusDetail.contains("awaiting live binder", ignoreCase = true))
    }

    private class FakeDriver(
        override var isConnected: Boolean,
        private val screens: List<UiScreenSnapshot>
    ) : UiAutomationDriver {
        override val driverLabel: String = "FakeAccessibilityDriver"
        val clickedIds = mutableListOf<String>()
        private var idx = 0

        override suspend fun captureScreen(): UiScreenSnapshot? =
            if (screens.isEmpty()) null else screens[idx.coerceAtMost(screens.lastIndex)]

        override suspend fun performClick(nodeId: String): Boolean {
            clickedIds.add(nodeId)
            if (idx < screens.lastIndex) idx++
            return true
        }

        override suspend fun performSetText(nodeId: String, text: String): Boolean = true
        override suspend fun performScroll(nodeId: String, forward: Boolean): Boolean = true
        override suspend fun performBack(): Boolean = true
        override suspend fun performTapCoordinates(x: Int, y: Int): Boolean = true
    }
}
