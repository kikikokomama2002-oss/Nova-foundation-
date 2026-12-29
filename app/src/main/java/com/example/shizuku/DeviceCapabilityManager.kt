package com.example.shizuku

import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.PermissionRepository

/**
 * Unified registry that dynamically determines what NOVA can execute right now
 * in Standard Mode vs Shizuku Enhanced Mode (ADB/Root), honestly reporting
 * permission requirements, risk levels, verification strategies, and unsupported actions.
 */
class DeviceCapabilityManager(
    private val shizukuManager: ShizukuManager,
    private val permissionRepository: PermissionRepository,
    private val uiAutomationBridge: com.example.domain.tool.UiAutomationBridge? = null
) {

    fun evaluateAll(): List<DeviceCapabilitySpec> {
        val shizuku = shizukuManager.refreshStatus()
        val perms = permissionRepository.checkAllPermissions().associateBy { it.type }
        val hasSaf = perms[PermissionType.FILE_ACCESS]?.status == PermissionStatus.GRANTED
        val hasNotif = perms[PermissionType.POST_NOTIFICATIONS]?.status == PermissionStatus.GRANTED

        val shizukuUnavailable = when (shizuku.connectionState) {
            ShizukuConnectionState.NOT_INSTALLED ->
                CapabilityAvailability.REQUIRES_SHIZUKU_INSTALL to "Install Shizuku to unlock Enhanced Mode."
            ShizukuConnectionState.INSTALLED_NOT_RUNNING,
            ShizukuConnectionState.SERVICE_INTERRUPTED ->
                CapabilityAvailability.REQUIRES_SHIZUKU_START to "Start Shizuku via Wireless Debugging or Root."
            ShizukuConnectionState.RUNNING_PRE_V11 ->
                CapabilityAvailability.UNSUPPORTED to "Update Shizuku to v11+."
            ShizukuConnectionState.RUNNING_UNAUTHORIZED ->
                CapabilityAvailability.REQUIRES_SHIZUKU_AUTH to "Tap Request Permission to authorize NOVA in Shizuku."
            ShizukuConnectionState.AUTHORIZED_ADB,
            ShizukuConnectionState.AUTHORIZED_ROOT ->
                CapabilityAvailability.AVAILABLE to "Active via ${shizuku.accessMode.label}."
        }

        return listOf(
            // Standard Mode — Always Available
            DeviceCapabilitySpec(
                id = "device_diagnostics",
                title = "Device Diagnostics",
                description = "Read live battery level/temperature, storage, RAM, and network connectivity.",
                category = "Diagnostics",
                inputSchema = mapOf("metric" to "all|battery|storage|memory|network"),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = true,
                availability = CapabilityAvailability.AVAILABLE,
                availabilityReason = "Standard Android APIs available.",
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.SYSTEM_STATE,
                linkedToolId = "device_diagnostics"
            ),
            DeviceCapabilitySpec(
                id = "app_discovery_launch",
                title = "App Discovery & Launch",
                description = "List visible launchable apps (<queries>) and launch apps by name or package.",
                category = "Applications",
                inputSchema = mapOf("app_name" to "string", "package_name" to "string?"),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = true,
                availability = CapabilityAvailability.AVAILABLE,
                availabilityReason = "Targeted manifest <queries> active.",
                riskLevel = ToolRiskLevel.MODERATE,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.INTENT_HANDOFF,
                linkedToolId = "app_control"
            ),
            DeviceCapabilitySpec(
                id = "browser_and_settings",
                title = "Browser, Search & Settings Panels",
                description = "Open HTTPS URLs, web searches, Wi-Fi/Bluetooth/Display/App Settings panels.",
                category = "System",
                inputSchema = mapOf("url_or_query" to "string", "setting" to "string"),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.AVAILABLE,
                availabilityReason = "Standard Android Intents available.",
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.INTENT_HANDOFF,
                linkedToolId = "browser_control"
            ),
            DeviceCapabilitySpec(
                id = "clock_calendar_camera_notes",
                title = "Alarms, Timers, Calendar, Camera & Notes",
                description = "Create alarms/timers, open pre-filled calendar events, launch camera, open Samsung Notes or compose SMS/Email/WhatsApp drafts.",
                category = "Actions",
                inputSchema = mapOf("action" to "create_alarm|create_timer|add_calendar_event|open_camera|open_notes|compose_whatsapp|compose_sms|compose_email|dial|open_maps"),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.AVAILABLE,
                availabilityReason = "Intent handoffs available; external apps require user confirmation before sending/saving.",
                riskLevel = ToolRiskLevel.MODERATE,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.INTENT_HANDOFF,
                linkedToolId = "device_actions"
            ),
            DeviceCapabilitySpec(
                id = "media_playback",
                title = "Media Playback Controls",
                description = "Send play, pause, toggle, next, or previous media button events.",
                category = "Media",
                inputSchema = mapOf("action" to "play|pause|toggle|next|previous"),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.AVAILABLE,
                availabilityReason = "AudioManager media key dispatch available.",
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.SYSTEM_STATE,
                linkedToolId = "media_control"
            ),
            DeviceCapabilitySpec(
                id = "saf_file_management",
                title = "SAF File Management",
                description = "List, read, create, edit, copy, rename, and delete files inside your granted Working Folder with readback verification.",
                category = "Files",
                inputSchema = mapOf("action" to "list|read_text|create_text|write_text|delete|rename|mkdir|search", "name" to "string"),
                requiredPermissions = listOf("file_access"),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = if (hasSaf) CapabilityAvailability.AVAILABLE else CapabilityAvailability.REQUIRES_PERMISSION,
                availabilityReason = if (hasSaf) "Persisted SAF Working Folder grant active." else "Select a Working Folder in Settings or Permissions.",
                riskLevel = ToolRiskLevel.HIGH,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.READBACK,
                linkedToolId = "file_management"
            ),
            DeviceCapabilitySpec(
                id = "local_notifications",
                title = "NOVA Local Notifications",
                description = "Post and cancel NOVA's own task alerts and reminders.",
                category = "Notifications",
                inputSchema = mapOf("action" to "status|post_local|list_local", "title" to "string", "body" to "string"),
                requiredPermissions = listOf("post_notifications"),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = if (hasNotif) CapabilityAvailability.AVAILABLE else CapabilityAvailability.REQUIRES_PERMISSION,
                availabilityReason = if (hasNotif) "POST_NOTIFICATIONS granted." else "Grant notification permission in Permissions.",
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.SYSTEM_STATE,
                linkedToolId = "notifications"
            ),

            // Shizuku Enhanced Mode Capabilities
            DeviceCapabilitySpec(
                id = "shizuku_binder_diagnostics",
                title = "Shizuku Binder & Privilege Diagnostics",
                description = "Inspect live Shizuku server version, UID (ADB 2000 vs Root 0), SELinux context, and connection health.",
                category = "Shizuku Enhanced",
                inputSchema = mapOf("action" to "status|capabilities|diagnostics"),
                requiredPermissions = listOf("shizuku"),
                requiredAccessMode = DeviceAccessMode.SHIZUKU_ADB,
                supportsEnhancedMode = true,
                availability = shizukuUnavailable.first,
                availabilityReason = shizukuUnavailable.second,
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.BINDER_METADATA,
                linkedToolId = ShizukuEnvironmentTool.TOOL_ID
            ),
            DeviceCapabilitySpec(
                id = "shizuku_system_settings_read",
                title = "Read-Only System Settings Audit",
                description = "Read non-sensitive Global, Secure, and System settings (ADB, Wi-Fi, airplane, animation scales, brightness, screen timeout).",
                category = "Shizuku Enhanced",
                inputSchema = mapOf("action" to "diagnostics"),
                requiredPermissions = listOf("shizuku"),
                requiredAccessMode = DeviceAccessMode.SHIZUKU_ADB,
                supportsEnhancedMode = true,
                availability = shizukuUnavailable.first,
                availabilityReason = shizukuUnavailable.second,
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.SYSTEM_STATE,
                linkedToolId = ShizukuEnvironmentTool.TOOL_ID
            ),
            DeviceCapabilitySpec(
                id = "shizuku_package_inspect",
                title = "Detailed Package Metadata Inspector",
                description = "Inspect package version, target SDK, UID, installer source, enabled state, and launcher component availability.",
                category = "Shizuku Enhanced",
                inputSchema = mapOf("action" to "inspect|list_packages", "package_name" to "string"),
                requiredPermissions = listOf("shizuku"),
                requiredAccessMode = DeviceAccessMode.SHIZUKU_ADB,
                supportsEnhancedMode = true,
                availability = shizukuUnavailable.first,
                availabilityReason = shizukuUnavailable.second,
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.SYSTEM_STATE,
                linkedToolId = ShizukuPackageInspectTool.TOOL_ID
            ),
            DeviceCapabilitySpec(
                id = "shizuku_root_diagnostics",
                title = "Root-Level Privilege Indicator (UID 0)",
                description = "Detects whether Shizuku is operating in Root mode (UID 0) vs ADB mode (UID 2000). Does not execute arbitrary root commands.",
                category = "Shizuku Enhanced",
                inputSchema = mapOf("action" to "status"),
                requiredPermissions = listOf("shizuku"),
                requiredAccessMode = DeviceAccessMode.SHIZUKU_ROOT,
                supportsEnhancedMode = true,
                availability = when {
                    shizuku.isRootMode -> CapabilityAvailability.AVAILABLE
                    shizuku.isAdbMode -> CapabilityAvailability.UNSUPPORTED
                    else -> shizukuUnavailable.first
                },
                availabilityReason = when {
                    shizuku.isRootMode -> "Shizuku running with Root UID 0."
                    shizuku.isAdbMode -> "Shizuku is in ADB mode (UID 2000); Root mode requires a rooted device."
                    else -> shizukuUnavailable.second
                },
                riskLevel = ToolRiskLevel.LOW,
                requiresApproval = false,
                verificationMethod = CapabilityVerificationMethod.BINDER_METADATA,
                linkedToolId = ShizukuEnvironmentTool.TOOL_ID
            ),

            // Policy-restricted / Impossible capabilities (honestly documented)
            DeviceCapabilitySpec(
                id = "arbitrary_shell_exec",
                title = "Arbitrary Shell / Code Execution",
                description = "Unrestricted shell commands, adb shell strings, or dynamic code execution from AI prompts.",
                category = "Unsupported / Restricted",
                inputSchema = emptyMap(),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.SHIZUKU_ROOT,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.UNSUPPORTED,
                availabilityReason = "Permanently blocked for user safety and Google Play policy compliance.",
                riskLevel = ToolRiskLevel.CRITICAL,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.NONE
            ),
            run {
                val a11yPerm = perms.entries.find { it.key.id == "accessibility" }?.value
                val a11yDeclared = uiAutomationBridge?.isServiceDeclared
                    ?: (a11yPerm != null && a11yPerm.status != PermissionStatus.RESTRICTED_BY_POLICY)
                val a11yConnected = uiAutomationBridge?.let { it.isServiceDeclared && it.isServiceConnected }
                    ?: (a11yPerm?.status == PermissionStatus.GRANTED)
                val a11yEnabled = uiAutomationBridge?.let { it.isServiceDeclared && it.isEnabledInSettings }
                    ?: (a11yConnected || a11yPerm?.status == PermissionStatus.NOT_CONFIGURED)

                val (a11yAvailability, a11yReason) = when {
                    !a11yDeclared -> CapabilityAvailability.RESTRICTED_BY_POLICY to
                        "BIND_ACCESSIBILITY_SERVICE is not declared in this installed APK build."
                    a11yConnected -> CapabilityAvailability.AVAILABLE to
                        "NovaAccessibilityService is enabled and live-connected for semantic UI inspection and approval-gated actions."
                    a11yEnabled -> CapabilityAvailability.AWAITING_CONNECTION to
                        "Enabled in Android Accessibility Settings, but awaiting live binder connection (not a permission denial). Toggle off/on in Accessibility Settings if it stays disconnected."
                    else -> CapabilityAvailability.REQUIRES_PERMISSION to
                        "Registered in this APK. Enable \"NOVA UI Automation\" in Android Settings → Accessibility (on Android 13+ sideloaded APKs, unlock via App Info → ⋮ → Allow restricted settings)."
                }
                DeviceCapabilitySpec(
                    id = "system_accessibility_automation",
                    title = "Cross-App Screen Reading & Clicking",
                    description = "AccessibilityService UI inspection, semantic element actions, and approval-gated cross-app completion.",
                    category = if (a11yDeclared) "Automation" else "Unsupported / Restricted",
                    inputSchema = if (a11yDeclared) mapOf("action" to "status|inspect|click|set_text|focus|ime_enter|scroll_forward|scroll_backward|back|home|recents|tap_coordinates|test_settings_battery") else emptyMap(),
                    requiredPermissions = listOf("accessibility"),
                    requiredAccessMode = DeviceAccessMode.STANDARD,
                    supportsEnhancedMode = false,
                    availability = a11yAvailability,
                    availabilityReason = a11yReason,
                    riskLevel = if (a11yDeclared) ToolRiskLevel.MODERATE else ToolRiskLevel.CRITICAL,
                    requiresApproval = true,
                    verificationMethod = if (a11yDeclared) CapabilityVerificationMethod.SYSTEM_STATE else CapabilityVerificationMethod.NONE,
                    linkedToolId = "ui_automation"
                )
            },
            DeviceCapabilitySpec(
                id = "third_party_notification_reading",
                title = "Third-Party Notification Reading",
                description = "Reading or dismissing notifications posted by other apps.",
                category = "Unsupported / Restricted",
                inputSchema = emptyMap(),
                requiredPermissions = listOf("notification_access"),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.RESTRICTED_BY_POLICY,
                availabilityReason = "BIND_NOTIFICATION_LISTENER_SERVICE is prohibited in Google Play Creator Program builds.",
                riskLevel = ToolRiskLevel.HIGH,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.NONE
            ),
            DeviceCapabilitySpec(
                id = "unrestricted_storage_and_silent_install",
                title = "All-Files Access & Silent APK Install/Uninstall",
                description = "Bypassing SAF for /sdcard root access or silently installing/removing apps without user consent.",
                category = "Unsupported / Restricted",
                inputSchema = emptyMap(),
                requiredPermissions = emptyList(),
                requiredAccessMode = DeviceAccessMode.STANDARD,
                supportsEnhancedMode = false,
                availability = CapabilityAvailability.RESTRICTED_BY_POLICY,
                availabilityReason = "MANAGE_EXTERNAL_STORAGE and silent package mutations are excluded for policy and safety compliance.",
                riskLevel = ToolRiskLevel.CRITICAL,
                requiresApproval = true,
                verificationMethod = CapabilityVerificationMethod.NONE
            )
        )
    }

    fun summaryCounts(specs: List<DeviceCapabilitySpec> = evaluateAll()): CapabilitySummaryCounts {
        return CapabilitySummaryCounts(
            total = specs.size,
            availableNow = specs.count { it.availability == CapabilityAvailability.AVAILABLE },
            needsPermission = specs.count { it.availability == CapabilityAvailability.REQUIRES_PERMISSION },
            needsShizukuSetup = specs.count {
                it.availability in setOf(
                    CapabilityAvailability.REQUIRES_SHIZUKU_INSTALL,
                    CapabilityAvailability.REQUIRES_SHIZUKU_START,
                    CapabilityAvailability.REQUIRES_SHIZUKU_AUTH
                )
            },
            restrictedOrUnsupported = specs.count {
                it.availability in setOf(
                    CapabilityAvailability.RESTRICTED_BY_POLICY,
                    CapabilityAvailability.UNSUPPORTED
                )
            }
        )
    }
}
