package com.example.shizuku

import com.example.domain.model.ExecutionMethod

enum class ExecutionCapabilityCategory(val label: String) {
    DEVICE_DIAGNOSTICS("Device Diagnostics"),
    SYSTEM_SETTINGS_READ("Read System Settings"),
    SYSTEM_SETTINGS_WRITE_SAFE("Write Safe System Settings"),
    PACKAGE_INSPECT("Package Metadata Inspection"),
    APP_LAUNCH("Application Launch"),
    CONTACT_LOOKUP("Contact Lookup"),
    FILE_OPERATION("File Management"),
    INTENT_ACTION("System App Handoff"),
    MEDIA_CONTROL("Media & Volume Control"),
    CLIPBOARD("Clipboard"),
    NOTIFICATIONS("Notifications")
}

data class ExecutionRoute(
    val category: ExecutionCapabilityCategory,
    val selectedMethod: ExecutionMethod,
    val fallbackMethod: ExecutionMethod,
    val available: Boolean,
    val requiresPermission: String? = null,
    val requiresUserInteraction: Boolean = false,
    val rationale: String
)

/**
 * Extensible, capability-driven router that selects the best legitimate Android execution
 * method for each operation category and distinguishes actual Shizuku binder IPC from
 * standard Android APIs. Never claims privileged access unless actually authorized and used.
 */
class DeviceExecutionRouter(
    private val shizukuManager: ShizukuManager,
    private val canWriteSettingsProvider: () -> Boolean = { false },
    private val hasContactsPermissionProvider: () -> Boolean = { false },
    private val hasSafGrantProvider: () -> Boolean = { false }
) {
    fun resolveRoute(category: ExecutionCapabilityCategory): ExecutionRoute {
        val snap = shizukuManager.statusFlow.value
        val shizukuMethod = when {
            snap.isAuthorized && snap.isRootMode -> ExecutionMethod.SHIZUKU_ROOT
            snap.isAuthorized -> ExecutionMethod.SHIZUKU_ADB
            else -> null
        }

        return when (category) {
            ExecutionCapabilityCategory.DEVICE_DIAGNOSTICS -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.SYSTEM_SERVICE,
                fallbackMethod = ExecutionMethod.STANDARD_API,
                available = true,
                rationale = "Reads live BatteryManager, StatFs, ActivityManager, DisplayManager, and ConnectivityManager telemetry directly."
            )

            ExecutionCapabilityCategory.SYSTEM_SETTINGS_READ -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.CONTENT_PROVIDER,
                fallbackMethod = ExecutionMethod.STANDARD_API,
                available = true,
                rationale = if (shizukuMethod != null) {
                    "Public diagnostic keys read via ContentResolver; Shizuku (${shizukuMethod.label}) provides binder/UID/SELinux environment metadata."
                } else {
                    "Public diagnostic keys read via ContentResolver (Standard Mode)."
                }
            )

            ExecutionCapabilityCategory.SYSTEM_SETTINGS_WRITE_SAFE -> {
                val canWrite = runCatching { canWriteSettingsProvider() }.getOrDefault(false)
                when {
                    canWrite -> ExecutionRoute(
                        category = category,
                        selectedMethod = ExecutionMethod.CONTENT_PROVIDER,
                        fallbackMethod = ExecutionMethod.INTENT_HANDOFF,
                        available = true,
                        rationale = "WRITE_SETTINGS granted; safe allowlisted Settings.System keys can be updated and verified by read-back."
                    )
                    shizukuMethod != null -> ExecutionRoute(
                        category = category,
                        selectedMethod = ExecutionMethod.INTENT_HANDOFF,
                        fallbackMethod = ExecutionMethod.UNAVAILABLE,
                        available = false,
                        requiresPermission = "WRITE_SETTINGS",
                        requiresUserInteraction = true,
                        rationale = "Shizuku (${shizukuMethod.label}) is connected, but NOVA does not run arbitrary shell commands; grant Modify System Settings (WRITE_SETTINGS) to write allowlisted keys directly."
                    )
                    else -> ExecutionRoute(
                        category = category,
                        selectedMethod = ExecutionMethod.INTENT_HANDOFF,
                        fallbackMethod = ExecutionMethod.UNAVAILABLE,
                        available = false,
                        requiresPermission = "WRITE_SETTINGS",
                        requiresUserInteraction = true,
                        rationale = "Direct Settings.System writes require Android Modify System Settings permission."
                    )
                }
            }

            ExecutionCapabilityCategory.PACKAGE_INSPECT -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.STANDARD_API,
                fallbackMethod = ExecutionMethod.UNAVAILABLE,
                available = true,
                rationale = if (shizukuMethod != null) {
                    "Uses Standard PackageManager for visible packages; Shizuku (${shizukuMethod.label}) status is recorded separately (no hidden IPC claimed)."
                } else {
                    "Uses Standard PackageManager with targeted <queries> visibility."
                }
            )

            ExecutionCapabilityCategory.APP_LAUNCH -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.INTENT_HANDOFF,
                fallbackMethod = ExecutionMethod.UNAVAILABLE,
                available = true,
                rationale = "Resolves launchable apps and starts them via standard Android launcher Intents."
            )

            ExecutionCapabilityCategory.CONTACT_LOOKUP -> {
                val granted = runCatching { hasContactsPermissionProvider() }.getOrDefault(false)
                ExecutionRoute(
                    category = category,
                    selectedMethod = if (granted) ExecutionMethod.CONTENT_PROVIDER else ExecutionMethod.UNAVAILABLE,
                    fallbackMethod = ExecutionMethod.INTENT_HANDOFF,
                    available = granted,
                    requiresPermission = if (granted) null else "android.permission.READ_CONTACTS",
                    requiresUserInteraction = !granted,
                    rationale = if (granted) {
                        "READ_CONTACTS granted; resolves contact names directly to phone numbers or emails."
                    } else {
                        "READ_CONTACTS not granted; provide a phone number/email or grant Contacts permission to resolve names automatically."
                    }
                )
            }

            ExecutionCapabilityCategory.FILE_OPERATION -> {
                val granted = runCatching { hasSafGrantProvider() }.getOrDefault(false)
                ExecutionRoute(
                    category = category,
                    selectedMethod = if (granted) ExecutionMethod.SAF_PROVIDER else ExecutionMethod.UNAVAILABLE,
                    fallbackMethod = ExecutionMethod.UNAVAILABLE,
                    available = granted,
                    requiresPermission = if (granted) null else "SAF_FOLDER_GRANT",
                    requiresUserInteraction = !granted,
                    rationale = if (granted) {
                        "Scoped Storage Access Framework folder grant is active with read-back verification."
                    } else {
                        "Grant a folder via Android Storage Access Framework (SAF) before file operations."
                    }
                )
            }

            ExecutionCapabilityCategory.INTENT_ACTION -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.INTENT_HANDOFF,
                fallbackMethod = ExecutionMethod.UNAVAILABLE,
                available = true,
                requiresUserInteraction = true,
                rationale = "Launches official Android system app editors/pickers (final Send/Save/Call requires user confirmation inside that app)."
            )

            ExecutionCapabilityCategory.MEDIA_CONTROL -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.SYSTEM_SERVICE,
                fallbackMethod = ExecutionMethod.INTENT_HANDOFF,
                available = true,
                rationale = "Uses AudioManager directly for volume control/read-back and standard media key dispatch."
            )

            ExecutionCapabilityCategory.CLIPBOARD -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.SYSTEM_SERVICE,
                fallbackMethod = ExecutionMethod.UNAVAILABLE,
                available = true,
                rationale = "Uses Android ClipboardManager API within foreground visibility restrictions."
            )

            ExecutionCapabilityCategory.NOTIFICATIONS -> ExecutionRoute(
                category = category,
                selectedMethod = ExecutionMethod.STANDARD_API,
                fallbackMethod = ExecutionMethod.UNAVAILABLE,
                available = true,
                rationale = "Manages NOVA's local notifications and history without restricted NotificationListenerService."
            )
        }
    }

    fun resolveAllRoutes(): List<ExecutionRoute> =
        ExecutionCapabilityCategory.entries.map { resolveRoute(it) }
}
