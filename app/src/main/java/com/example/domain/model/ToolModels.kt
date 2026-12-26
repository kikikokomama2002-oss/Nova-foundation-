package com.example.domain.model

enum class ToolCategory(val label: String) {
    APPLICATION_CONTROL("Application Control"),
    FILE_MANAGEMENT("File Management"),
    BROWSER_CONTROL("Browser Control"),
    NOTIFICATIONS("Notifications"),
    MEDIA_CONTROL("Media Control"),
    DEVICE_INFORMATION("Device Information"),
    SYSTEM_SETTINGS("System Settings"),
    CLIPBOARD("Clipboard"),
    ACCESSIBILITY("UI Automation"),
    SHIZUKU("Shizuku Bridge")
}

enum class ToolRiskLevel(val label: String, val requiresApprovalByDefault: Boolean) {
    LOW("Low Risk", false),
    MODERATE("Moderate", false),
    HIGH("High Risk", true),
    CRITICAL("Critical", true)
}

enum class ToolParameterType(val jsonType: String) {
    STRING("string"),
    INTEGER("integer"),
    BOOLEAN("boolean")
}

data class ToolParameter(
    val name: String,
    val type: ToolParameterType,
    val description: String,
    val required: Boolean = true,
    val enumValues: List<String> = emptyList(),
    val defaultValue: String? = null
)

enum class ToolImplementationStatus(val label: String) {
    OPERATIONAL("Operational"),
    REQUIRES_SETUP("Requires Setup"),
    RESTRICTED_BY_POLICY("Compliant Alt"),
    ARCHITECTURE_READY("Interface Ready"),
    NOT_IMPLEMENTED("Not Implemented"),
    PLANNED_PHASE_2("Planned • Phase 2"),
    PLANNED_PHASE_3("Planned • Phase 3")
}

enum class ToolErrorType(val code: String) {
    UNKNOWN_TOOL("UNKNOWN_TOOL"),
    INVALID_ARGUMENTS("INVALID_ARGUMENTS"),
    PERMISSION_DENIED("PERMISSION_DENIED"),
    CONFIRMATION_REQUIRED("CONFIRMATION_REQUIRED"),
    TARGET_NOT_FOUND("TARGET_NOT_FOUND"),
    UNSUPPORTED_OPERATION("UNSUPPORTED_OPERATION"),
    TIMEOUT("TOOL_TIMEOUT"),
    CANCELLED("TOOL_CANCELLED"),
    EXECUTION_FAILED("EXECUTION_FAILED")
}

data class ToolDefinition(
    val id: String,
    val name: String,
    val category: ToolCategory,
    val description: String,
    val status: ToolImplementationStatus,
    val requiredPermissionIds: List<String>,
    val targetPhase: String = "Phase 3",
    val requiresUserConfirmation: Boolean = true,
    val riskLevel: ToolRiskLevel = ToolRiskLevel.LOW,
    val parameters: List<ToolParameter> = emptyList(),
    val timeoutMs: Long = 10_000L,
    val supportsCancellation: Boolean = true,
    val logOutputToActivity: Boolean = true,
    val limitationNote: String? = null
)

data class ToolCallProposal(
    val callId: String,
    val toolId: String,
    val arguments: Map<String, String>,
    val rationale: String? = null,
    val providerType: AiProviderType? = null
)

data class ToolExecutionContext(
    val conversationId: String? = null,
    val taskId: String? = null,
    val stepIndex: Int = 0,
    val source: String = "USER",
    val userConfirmed: Boolean = false,
    val privacyRedactLogs: Boolean = true,
    val approvedActionFingerprint: String? = null
)

data class ToolExecutionRequest(
    val toolId: String,
    val parameters: Map<String, String>,
    val requestedByConversationId: String?,
    val userConfirmed: Boolean = false,
    val context: ToolExecutionContext = ToolExecutionContext(
        conversationId = requestedByConversationId,
        userConfirmed = userConfirmed
    )
)

data class ToolResult(
    val toolId: String,
    val success: Boolean,
    val summary: String,
    val data: Map<String, String> = emptyMap(),
    val errorType: ToolErrorType? = null,
    val errorMessage: String? = null,
    val durationMs: Long = 0L,
    val requiresUserAction: Boolean = false
)

enum class ToolStepStatus(val label: String) {
    PENDING("Pending"),
    AWAITING_APPROVAL("Awaiting Approval"),
    RUNNING("Running"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
    SKIPPED("Skipped")
}

data class ToolExecutionStep(
    val id: String,
    val taskId: String,
    val stepIndex: Int,
    val toolId: String,
    val toolName: String,
    val argumentsJson: String,
    val status: ToolStepStatus,
    val riskLevel: ToolRiskLevel,
    val requiresApproval: Boolean,
    val resultSummary: String? = null,
    val errorMessage: String? = null,
    val startedAt: Long? = null,
    val finishedAt: Long? = null
)

sealed interface ToolExecutionResult {
    data class Succeeded(val summary: String, val output: Map<String, String> = emptyMap()) :
        ToolExecutionResult

    data class NeedsConfirmation(
        val toolId: String,
        val toolName: String,
        val riskLevel: ToolRiskLevel,
        val reason: String,
        val parameters: Map<String, String>
    ) : ToolExecutionResult

    data class MissingPermission(
        val toolId: String,
        val missingPermissionIds: List<String>,
        val detail: String
    ) : ToolExecutionResult

    data class Denied(val reason: String) : ToolExecutionResult

    data class NotImplemented(val toolId: String, val targetPhase: String) : ToolExecutionResult

    data class Cancelled(val toolId: String, val reason: String = "Cancelled by user.") :
        ToolExecutionResult

    data class TimedOut(val toolId: String, val timeoutMs: Long) : ToolExecutionResult

    data class Failed(
        val error: String,
        val errorType: ToolErrorType = ToolErrorType.EXECUTION_FAILED
    ) : ToolExecutionResult
}

data class InstalledAppInfo(
    val appName: String,
    val packageName: String,
    val canLaunch: Boolean
)

data class SafFileEntry(
    val uri: String,
    val name: String,
    val mimeType: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val lastModified: Long?
)

data class NotificationRecord(
    val id: String,
    val sourcePackage: String,
    val title: String,
    val body: String,
    val timestamp: Long,
    val isLocalNova: Boolean
)
