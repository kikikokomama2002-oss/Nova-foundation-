package com.example.tools.intelligence

import com.example.domain.model.ToolCapabilityMetadata
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition

/**
 * Provides rich capability metadata (tags, preconditions, side-effects, output schema, fallbacks)
 * for every registered NOVA tool without modifying core ToolDefinition signatures destructively.
 */
object ToolCapabilityIndex {

    fun metadataFor(definition: ToolDefinition): ToolCapabilityMetadata {
        return KNOWN_METADATA[definition.id] ?: defaultMetadata(definition)
    }

    fun buildIndex(definitions: List<ToolDefinition>): Map<String, ToolCapabilityMetadata> =
        definitions.associate { it.id to metadataFor(it) }

    fun findByTag(definitions: List<ToolDefinition>, tag: String): List<ToolDefinition> {
        val clean = tag.trim().lowercase()
        return definitions.filter { def ->
            metadataFor(def).capabilityTags.any { it.equals(clean, ignoreCase = true) }
        }
    }

    private fun defaultMetadata(def: ToolDefinition): ToolCapabilityMetadata {
        val tag = def.category.name.lowercase()
        return ToolCapabilityMetadata(
            toolId = def.id,
            capabilityTags = setOf(tag, def.id.lowercase()),
            preconditions = def.requiredPermissionIds.map { "Permission: $it" },
            sideEffectsSummary = if (def.requiresUserConfirmation || def.riskLevel.requiresApprovalByDefault) {
                "May modify device/app state; requires user approval."
            } else {
                "Read-only or low-impact OS query."
            },
            outputSchemaSummary = "Summary string + redacted key-value output map.",
            supportsDryRunOrInspection = !def.requiresUserConfirmation,
            fallbackToolIds = emptyList(),
            expectedLatencyMs = 400L
        )
    }

    private val KNOWN_METADATA: Map<String, ToolCapabilityMetadata> = mapOf(
        "device_info" to ToolCapabilityMetadata(
            toolId = "device_info",
            capabilityTags = setOf("battery", "power", "storage", "memory", "ram", "network", "wifi", "vpn", "system", "diagnostics", "inspect"),
            preconditions = emptyList(),
            sideEffectsSummary = "Read-only system diagnostics query; zero side effects.",
            outputSchemaSummary = "device, android, battery, power_save, storage, memory, display, network, wifi, metered, vpn, abis, service statuses",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("system_settings"),
            expectedLatencyMs = 150L
        ),
        "list_installed_apps" to ToolCapabilityMetadata(
            toolId = "list_installed_apps",
            capabilityTags = setOf("apps", "packages", "launcher", "discover", "inspect"),
            preconditions = listOf("Manifest <queries> launcher visibility"),
            sideEffectsSummary = "Read-only PackageManager query of launchable apps.",
            outputSchemaSummary = "total_apps + app display names and package IDs",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("system_settings"),
            expectedLatencyMs = 250L
        ),
        "app_control" to ToolCapabilityMetadata(
            toolId = "app_control",
            capabilityTags = setOf("apps", "launch", "open", "app_info"),
            preconditions = listOf("Target app must be installed and launchable"),
            sideEffectsSummary = "Starts another app Activity visibly in foreground or opens App Details.",
            outputSchemaSummary = "app_name, package_name",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("list_installed_apps", "system_settings"),
            expectedLatencyMs = 300L
        ),
        "browser_control" to ToolCapabilityMetadata(
            toolId = "browser_control",
            capabilityTags = setOf("browser", "web", "url", "search", "open_link"),
            preconditions = listOf("Valid http:// or https:// URL or search query; installed browser app"),
            sideEffectsSummary = "Launches default web browser via ACTION_VIEW / ACTION_WEB_SEARCH.",
            outputSchemaSummary = "destination",
            supportsDryRunOrInspection = false,
            fallbackToolIds = listOf("clipboard"),
            expectedLatencyMs = 250L
        ),
        "system_settings" to ToolCapabilityMetadata(
            toolId = "system_settings",
            capabilityTags = setOf("settings", "wifi", "bluetooth", "location", "display", "sound", "battery", "storage", "security", "date_time", "notifications", "permissions"),
            preconditions = emptyList(),
            sideEffectsSummary = "Opens official Android Settings screen or panel; never toggles radios silently.",
            outputSchemaSummary = "page, panel_opened",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("device_info"),
            expectedLatencyMs = 200L
        ),
        "device_actions" to ToolCapabilityMetadata(
            toolId = "device_actions",
            capabilityTags = setOf("alarm", "timer", "calendar", "event", "share", "email", "sms", "dial", "call", "camera", "maps", "note", "intent"),
            preconditions = listOf("Compatible handler app installed (checked via resolveActivity)"),
            sideEffectsSummary = "Opens the user's system app pre-filled via safe Android Intent; never sends emails/SMS or dials silently.",
            outputSchemaSummary = "action, intent_action",
            supportsDryRunOrInspection = false,
            fallbackToolIds = listOf("app_control", "system_settings"),
            expectedLatencyMs = 220L
        ),
        "media_control" to ToolCapabilityMetadata(
            toolId = "media_control",
            capabilityTags = setOf("media", "music", "audio", "playback", "volume"),
            preconditions = listOf("AudioManager access; volume changes do not require DND bypass"),
            sideEffectsSummary = "Dispatches standard media key events or adjusts MUSIC stream volume.",
            outputSchemaSummary = "volume_percent / playback status",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("system_settings"),
            expectedLatencyMs = 150L
        ),
        "file_management" to ToolCapabilityMetadata(
            toolId = "file_management",
            capabilityTags = setOf("file", "files", "folder", "saf", "documents", "downloads", "duplicates", "export", "report", "read", "write", "delete"),
            preconditions = listOf("User-granted persistent SAF folder URI (file_access)"),
            sideEffectsSummary = "Read-only for list/search/metadata/read_text/find_duplicates; modifies SAF docs on create/rename/copy/export; delete requires confirmation.",
            outputSchemaSummary = "filenames, mime_type, size_bytes, duplicate_groups, preview, uri",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("device_info", "system_settings"),
            expectedLatencyMs = 500L
        ),
        "clipboard" to ToolCapabilityMetadata(
            toolId = "clipboard",
            capabilityTags = setOf("clipboard", "copy", "paste", "text", "clear"),
            preconditions = listOf("ClipboardManager service; read/set/clear require user confirmation"),
            sideEffectsSummary = "status is read-only; read inspects clip text with redaction; set/clear updates primary clip.",
            outputSchemaSummary = "has_clip, mime_count, char_count, preview (redacted)",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("file_management"),
            expectedLatencyMs = 100L
        ),
        "notifications" to ToolCapabilityMetadata(
            toolId = "notifications",
            capabilityTags = setOf("notifications", "notify", "alert", "reminder", "history"),
            preconditions = listOf("POST_NOTIFICATIONS runtime permission for posting local alerts"),
            sideEffectsSummary = "list_local / status read NOVA history; post displays local NOVA notification.",
            outputSchemaSummary = "posted / count / notification summary",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("system_settings"),
            expectedLatencyMs = 150L
        ),
        "ui_automation" to ToolCapabilityMetadata(
            toolId = "ui_automation",
            capabilityTags = setOf("accessibility", "ui_automation", "click", "tap", "type", "scroll", "inspect", "screen", "touch"),
            preconditions = listOf("NovaAccessibilityService must be registered in the APK, enabled in Android Accessibility Settings, and connected"),
            sideEffectsSummary = "Safe navigation/inspection runs automatically; consequential UI actions (send, delete, purchase, submit, call, coordinate taps) require explicit action-bound user approval.",
            outputSchemaSummary = "action, final_state, reached_stage, used_coordinate_fallback, ui_transitions, service_connected, verified",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("cross_app_workflow", "system_settings", "app_control"),
            expectedLatencyMs = 800L
        ),
        "cross_app_workflow" to ToolCapabilityMetadata(
            toolId = "cross_app_workflow",
            capabilityTags = setOf("cross_app", "note", "share", "message", "whatsapp", "send_message", "email", "automation"),
            preconditions = listOf("Target app installed; verified send/save completion requires connected NovaAccessibilityService and explicit user approval for Send"),
            sideEffectsSummary = "Prepares direct app handoffs bypassing Share Sheets; send_message requires explicit action-bound approval before tapping Send once.",
            outputSchemaSummary = "workflow_stage, strategy_selected, chooser_bypassed, manual_intervention_required, whatsapp_send_state, verified",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("ui_automation", "device_actions"),
            expectedLatencyMs = 1500L
        ),
        "shizuku_status" to ToolCapabilityMetadata(
            toolId = "shizuku_status",
            capabilityTags = setOf("shizuku", "privileged", "diagnostics"),
            preconditions = listOf("Optional external Shizuku app installation"),
            sideEffectsSummary = "Read-only package installation status check.",
            outputSchemaSummary = "installed status",
            supportsDryRunOrInspection = true,
            fallbackToolIds = listOf("device_info"),
            expectedLatencyMs = 80L
        )
    )
}
