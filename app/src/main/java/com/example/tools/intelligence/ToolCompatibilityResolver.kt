package com.example.tools.intelligence

import android.content.ClipboardManager
import android.content.Context
import com.example.domain.model.ToolCompatibilityReport
import com.example.domain.model.ToolCompatibilityStatus
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.repository.SafGrantRepository
import com.example.domain.tool.ToolPermissionManager

/**
 * Checks real OS prerequisites, runtime/SAF permissions, and Creator Program policy status
 * before selecting or invoking a tool.
 */
class ToolCompatibilityResolver(
    private val context: Context?,
    private val permissionManager: ToolPermissionManager,
    private val safGrantRepository: SafGrantRepository? = null
) {

    fun check(definition: ToolDefinition): ToolCompatibilityReport {
        val metadata = ToolCapabilityIndex.metadataFor(definition)
        val fallback = metadata.fallbackToolIds.firstOrNull()

        if (definition.status == ToolImplementationStatus.NOT_IMPLEMENTED) {
            return ToolCompatibilityReport(
                toolId = definition.id,
                status = ToolCompatibilityStatus.UNAVAILABLE,
                isRunnableNow = false,
                missingPreconditions = listOf("Tool not implemented."),
                summary = "Tool ${definition.name} is not implemented.",
                fallbackToolId = fallback
            )
        }

        if (definition.status == ToolImplementationStatus.RESTRICTED_BY_POLICY) {
            return ToolCompatibilityReport(
                toolId = definition.id,
                status = ToolCompatibilityStatus.RESTRICTED_BY_POLICY,
                isRunnableNow = true, // Status check itself works safely
                missingPreconditions = listOf(definition.limitationNote ?: "Restricted by Google Play Creator Program policy."),
                summary = "Compliant status check available; privileged control disabled under Play policy.",
                fallbackToolId = fallback
            )
        }

        val missingPerms = permissionManager.checkMissingPermissions(definition)
        val missingPreconditions = mutableListOf<String>()

        if (definition.id == "file_management" && safGrantRepository != null && !safGrantRepository.hasValidGrant()) {
            missingPreconditions += "Select a working folder in Tools, Settings, or Permissions"
        }

        if (definition.id == "clipboard" && context != null) {
            val cb = runCatching { context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }.getOrNull()
            if (cb == null) {
                missingPreconditions += "ClipboardManager system service unavailable"
            }
        }

        if (missingPerms.isNotEmpty()) {
            val awaitingConnection = missingPerms.filter { permissionManager.isAwaitingServiceConnection(it) }
            val genuinelyMissing = missingPerms - awaitingConnection.toSet()
            val awaitingNotes = awaitingConnection.map { id ->
                permissionManager.getCapabilityNote(id)
                    ?: "$id is enabled in Settings, awaiting live service binder connection."
            }
            if (genuinelyMissing.isNotEmpty()) {
                val permLabels = genuinelyMissing.map { id ->
                    permissionManager.getCapabilityNote(id) ?: id
                }
                return ToolCompatibilityReport(
                    toolId = definition.id,
                    status = ToolCompatibilityStatus.REQUIRES_PERMISSION,
                    isRunnableNow = false,
                    missingPermissions = genuinelyMissing,
                    missingPreconditions = (permLabels + awaitingNotes + missingPreconditions).distinct(),
                    summary = "Missing permission(s): ${genuinelyMissing.joinToString(", ")}",
                    fallbackToolId = fallback
                )
            }
            return ToolCompatibilityReport(
                toolId = definition.id,
                status = ToolCompatibilityStatus.REQUIRES_SYSTEM_SUPPORT,
                isRunnableNow = false,
                missingPermissions = emptyList(),
                missingPreconditions = (awaitingNotes + missingPreconditions).distinct(),
                summary = "Service enabled in Settings, awaiting live binder connection (${awaitingConnection.joinToString(", ")}).",
                fallbackToolId = fallback
            )
        }

        if (missingPreconditions.isNotEmpty()) {
            return ToolCompatibilityReport(
                toolId = definition.id,
                status = ToolCompatibilityStatus.REQUIRES_SYSTEM_SUPPORT,
                isRunnableNow = false,
                missingPreconditions = missingPreconditions,
                summary = missingPreconditions.joinToString("; "),
                fallbackToolId = fallback
            )
        }

        if (definition.requiresUserConfirmation) {
            return ToolCompatibilityReport(
                toolId = definition.id,
                status = ToolCompatibilityStatus.REQUIRES_CONFIRMATION,
                isRunnableNow = true,
                summary = "Ready with explicit user approval (${definition.riskLevel.label}).",
                fallbackToolId = fallback
            )
        }

        return ToolCompatibilityReport(
            toolId = definition.id,
            status = ToolCompatibilityStatus.READY,
            isRunnableNow = true,
            summary = "Ready for execution.",
            fallbackToolId = fallback
        )
    }

    fun checkAll(definitions: List<ToolDefinition>): Map<String, ToolCompatibilityReport> =
        definitions.associate { it.id to check(it) }
}
