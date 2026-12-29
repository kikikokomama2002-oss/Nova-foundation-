package com.example.data.repository

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.data.preferences.AppPreferencesDataStore
import com.example.domain.ai.ToolExecutorRegistry
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AppLanguage
import com.example.domain.model.AppPreferences
import com.example.domain.model.AppThemeMode
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.repository.ToolCatalogueRepository
import com.example.shizuku.ShizukuConnectionState
import com.example.shizuku.ShizukuManager
import kotlinx.coroutines.flow.Flow

class DataStorePreferencesRepository(
    private val dataStore: AppPreferencesDataStore
) : PreferencesRepository {
    override val preferencesFlow: Flow<AppPreferences> = dataStore.preferencesFlow
    override suspend fun updateThemeMode(mode: AppThemeMode) = dataStore.setThemeMode(mode)
    override suspend fun updateLanguage(language: AppLanguage) = dataStore.setLanguage(language)
    override suspend fun updateNotificationsEnabled(enabled: Boolean) =
        dataStore.setNotificationsEnabled(enabled)
    override suspend fun updateSaveConversationHistory(enabled: Boolean) =
        dataStore.setSaveConversationHistory(enabled)
    override suspend fun updatePrivacyRedactLogs(enabled: Boolean) =
        dataStore.setPrivacyRedactLogs(enabled)
    override suspend fun updateAutoExtractMemories(enabled: Boolean) =
        dataStore.setAutoExtractMemories(enabled)
    override suspend fun updateRetainTaskExperiences(enabled: Boolean) =
        dataStore.setRetainTaskExperiences(enabled)
    override suspend fun updateMemoryConsolidationEnabled(enabled: Boolean) =
        dataStore.setMemoryConsolidationEnabled(enabled)
    override suspend fun updateBackgroundExecutionEnabled(enabled: Boolean) =
        dataStore.setBackgroundExecutionEnabled(enabled)
    override suspend fun updateProactiveSuggestionsEnabled(enabled: Boolean) =
        dataStore.setProactiveSuggestionsEnabled(enabled)
    override suspend fun updateAiConfig(config: AiProviderConfig) = dataStore.setAiConfig(config)
    override suspend fun updateVoiceSettings(settings: VoiceSettings) =
        dataStore.setVoiceSettings(settings)
}

/**
 * Live, honest permission and capability status repository.
 * Reflects Creator Program-compliant manifest declarations accurately.
 */
class SystemPermissionRepository(
    private val context: Context,
    private val safGrantRepository: SafGrantRepository? = null,
    private val shizukuManager: ShizukuManager? = null
) : PermissionRepository {

    override fun checkAllPermissions(): List<SystemPermissionState> {
        val pkg = context.packageName
        val resolver = context.contentResolver

        val a11yDeclared = com.example.automation.NovaAccessibilityService.isServiceDeclared(context)
        val a11yEnabled = a11yDeclared &&
            com.example.automation.NovaAccessibilityService.isServiceEnabledInSettings(context)
        val a11yConnected = a11yDeclared &&
            com.example.automation.NovaAccessibilityService.activeInstance()?.isConnected == true

        val enabledNotificationListeners = runCatching {
            Settings.Secure.getString(resolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        val hasNotificationListener = enabledNotificationListeners.contains(pkg, ignoreCase = true)

        val canPostNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        val safGrants = safGrantRepository?.getPersistedTreeUris().orEmpty()
        val hasSafGrant = safGrants.isNotEmpty()

        val shizukuInstalled = runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrElse { it !is PackageManager.NameNotFoundException }

        return listOf(
            SystemPermissionState(
                type = PermissionType.PACKAGE_VISIBILITY,
                title = "App Discovery (<queries>)",
                description = "Targeted package visibility for launchable apps, browsers, web search, and music players.",
                rationale = "Avoids broad QUERY_ALL_PACKAGES by using manifest <queries> intent filters.",
                status = PermissionStatus.GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = "Active via targeted <queries> intent declarations.",
                dependentToolIds = listOf("list_installed_apps", "app_control", "browser_control", "media_control")
            ),
            SystemPermissionState(
                type = PermissionType.FILE_ACCESS,
                title = "File Access (SAF)",
                description = "Scoped folder access via Android Storage Access Framework (no MANAGE_EXTERNAL_STORAGE).",
                rationale = "Only folders you explicitly pick are accessible; grants can be revoked anytime.",
                status = if (hasSafGrant) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (hasSafGrant) {
                    "${safGrants.size} persisted SAF folder grant(s) active."
                } else {
                    "No folder granted yet. Tap Select Folder to grant scoped SAF access."
                },
                settingsActionAvailable = true,
                settingsActionLabel = if (hasSafGrant) "Add Folder" else "Select Folder",
                dependentToolIds = listOf("file_management")
            ),
            SystemPermissionState(
                type = PermissionType.POST_NOTIFICATIONS,
                title = "NOVA Local Notifications",
                description = "Allows NOVA to post its own task completion alerts and reminders.",
                rationale = "Requested contextually only when you enable local alerts or test the notification tool.",
                status = if (canPostNotifications) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                targetPhase = "Phase 3",
                checkedLive = true,
                statusDetail = if (canPostNotifications) {
                    "Local notification posting is permitted."
                } else {
                    "Not granted. Grant POST_NOTIFICATIONS to post NOVA reminders."
                },
                settingsActionAvailable = true,
                settingsActionLabel = if (canPostNotifications) "App Alerts" else "Grant Alerts",
                dependentToolIds = listOf("notifications")
            ),
            SystemPermissionState(
                type = PermissionType.ACCESSIBILITY,
                title = "UI Automation (AccessibilityService)",
                description = "Optional system-wide screen inspection and actions across other apps when enabled by the user.",
                rationale = "Used only when direct Android APIs or targeted Intents cannot complete a user-requested cross-app workflow. Disabled by default until enabled in Android Settings → Accessibility.",
                status = when {
                    !a11yDeclared -> PermissionStatus.RESTRICTED_BY_POLICY
                    a11yConnected -> PermissionStatus.GRANTED
                    a11yEnabled -> PermissionStatus.NOT_CONFIGURED
                    else -> PermissionStatus.NOT_GRANTED
                },
                targetPhase = "Optional",
                checkedLive = true,
                statusDetail = when {
                    !a11yDeclared -> "Service not registered in this installed APK."
                    a11yConnected -> "Registered, enabled, and connected — UI Automation available."
                    a11yEnabled -> "Registered and enabled in Settings, awaiting live binder connection."
                    else -> "Registered in this APK, disabled in Android Accessibility Settings."
                },
                settingsActionAvailable = !a11yConnected && a11yDeclared,
                settingsActionLabel = when {
                    !a11yDeclared -> "Not Registered"
                    a11yConnected -> "Connected"
                    a11yEnabled -> "Reconnect / Settings"
                    else -> "Open Accessibility Settings"
                },
                dependentToolIds = listOf("ui_automation", "cross_app_workflow"),
                limitationNote = when {
                    !a11yDeclared -> "This APK does not contain the registered NovaAccessibilityService component."
                    a11yConnected -> "Apps using FLAG_SECURE or non-accessible canvases may limit inspection. Sensitive actions remain confirmation-gated."
                    a11yEnabled -> "Permission is already enabled in Settings — Android has not connected the service binder yet. Wait briefly or toggle \"NOVA UI Automation\" off and back on only if it stays disconnected."
                    else -> "Enable \"NOVA UI Automation\" in Android Settings → Accessibility to activate."
                }
            ),
            SystemPermissionState(
                type = PermissionType.NOTIFICATION_ACCESS,
                title = "External Notification Listener",
                description = "Reading and dismissing notifications from third-party apps.",
                rationale = "BIND_NOTIFICATION_LISTENER_SERVICE is unconditionally prohibited on the Google Play Creator Program. NOVA uses local NotificationManager alerts in this build.",
                status = if (hasNotificationListener) PermissionStatus.GRANTED else PermissionStatus.RESTRICTED_BY_POLICY,
                targetPhase = "Sideload Opt-In",
                checkedLive = true,
                statusDetail = if (hasNotificationListener) {
                    "Listener active in Android Notification Access."
                } else {
                    "Not declared in Creator Program-compliant build."
                },
                settingsActionAvailable = true,
                settingsActionLabel = "Notification Settings",
                dependentToolIds = listOf("notifications"),
                limitationNote = "Request a sideloaded build opt-in if you specifically require NotificationListenerService."
            ),
            run {
                val snap = shizukuManager?.refreshStatus()
                val shizukuStatus = when {
                    snap?.isAuthorized == true -> PermissionStatus.GRANTED
                    snap != null && snap.isInstalled -> PermissionStatus.NOT_CONFIGURED
                    snap != null -> PermissionStatus.NOT_AVAILABLE
                    shizukuInstalled -> PermissionStatus.NOT_CONFIGURED
                    else -> PermissionStatus.NOT_AVAILABLE
                }
                val shizukuDetail = snap?.let {
                    "${it.privilegeLabel} • ${it.statusDetail}"
                } ?: if (shizukuInstalled) {
                    "Shizuku package detected • Binder authorization not configured."
                } else {
                    "Not installed • All standard tools operate without Shizuku."
                }
                val actionLabel = when (snap?.connectionState) {
                    ShizukuConnectionState.AUTHORIZED_ADB,
                    ShizukuConnectionState.AUTHORIZED_ROOT -> "Open Shizuku Settings"
                    ShizukuConnectionState.RUNNING_UNAUTHORIZED -> "Authorize Shizuku"
                    else -> "Setup Shizuku"
                }
                SystemPermissionState(
                    type = PermissionType.SHIZUKU,
                    title = "Shizuku Enhanced Mode (Optional)",
                    description = "Optional official Shizuku binder integration for enhanced diagnostics and package inspection (ADB/Root).",
                    rationale = "Completely optional; standard NOVA tools operate without Shizuku. Arbitrary shell execution remains blocked.",
                    status = shizukuStatus,
                    targetPhase = "Optional",
                    checkedLive = true,
                    statusDetail = shizukuDetail,
                    settingsActionAvailable = true,
                    settingsActionLabel = actionLabel,
                    dependentToolIds = listOf("shizuku_status", "shizuku_environment", "shizuku_package_inspect")
                )
            }
        )
    }
}

/**
 * Legacy Phase 1 catalogue wrapper retained for backward compatibility with Phase 1 unit tests.
 * Production runtime uses [com.example.tools.ToolExecutionEngine].
 */
class ToolRegistryRepository : ToolCatalogueRepository, ToolExecutorRegistry {

    private val tools = listOf(
        ToolDefinition(
            id = "app_control",
            name = "Application Control",
            category = ToolCategory.APPLICATION_CONTROL,
            description = "Launch, inspect foreground status, and switch between explicitly allowlisted Android apps.",
            status = ToolImplementationStatus.PLANNED_PHASE_2,
            requiredPermissionIds = listOf("accessibility"),
            targetPhase = "Phase 2"
        ),
        ToolDefinition(
            id = "file_management",
            name = "File Management",
            category = ToolCategory.FILE_MANAGEMENT,
            description = "Browse, categorize, rename, and inspect documents through scoped SAF folders.",
            status = ToolImplementationStatus.PLANNED_PHASE_2,
            requiredPermissionIds = listOf("file_access"),
            targetPhase = "Phase 2"
        ),
        ToolDefinition(
            id = "browser_control",
            name = "Browser Control",
            category = ToolCategory.BROWSER_CONTROL,
            description = "Open URLs and summarize web workflows through controlled browser intents.",
            status = ToolImplementationStatus.PLANNED_PHASE_3,
            requiredPermissionIds = listOf("accessibility"),
            targetPhase = "Phase 3"
        ),
        ToolDefinition(
            id = "notifications",
            name = "Notifications",
            category = ToolCategory.NOTIFICATIONS,
            description = "Summarize unread notifications and draft safe reply suggestions with confirmation.",
            status = ToolImplementationStatus.PLANNED_PHASE_2,
            requiredPermissionIds = listOf("notification_access"),
            targetPhase = "Phase 2"
        ),
        ToolDefinition(
            id = "media_control",
            name = "Media Control",
            category = ToolCategory.MEDIA_CONTROL,
            description = "Play, pause, skip tracks, and adjust active media volume via system MediaSession APIs.",
            status = ToolImplementationStatus.NOT_IMPLEMENTED,
            requiredPermissionIds = listOf("notification_access"),
            targetPhase = "Phase 2"
        ),
        ToolDefinition(
            id = "device_info",
            name = "Device Information",
            category = ToolCategory.DEVICE_INFORMATION,
            description = "Read non-sensitive battery, storage, thermal, and OS diagnostics for troubleshooting.",
            status = ToolImplementationStatus.ARCHITECTURE_READY,
            requiredPermissionIds = emptyList(),
            targetPhase = "Phase 2",
            requiresUserConfirmation = false
        ),
        ToolDefinition(
            id = "system_settings",
            name = "System Settings",
            category = ToolCategory.SYSTEM_SETTINGS,
            description = "Guide or toggle brightness, Wi-Fi panels, and Do Not Disturb via safe Android intents.",
            status = ToolImplementationStatus.PLANNED_PHASE_3,
            requiredPermissionIds = listOf("shizuku"),
            targetPhase = "Phase 3"
        )
    )

    override fun getToolCatalogue(): List<ToolDefinition> = tools

    override fun listRegisteredTools(): List<ToolDefinition> = tools

    override fun findTool(toolId: String): ToolDefinition? = tools.find { it.id == toolId }

    override suspend fun execute(request: ToolExecutionRequest): ToolExecutionResult {
        val tool = findTool(request.toolId)
            ?: return ToolExecutionResult.Denied(
                "Tool \"${request.toolId}\" is not registered. Arbitrary execution is blocked."
            )
        return ToolExecutionResult.NotImplemented(
            toolId = tool.id,
            targetPhase = tool.targetPhase
        )
    }
}
