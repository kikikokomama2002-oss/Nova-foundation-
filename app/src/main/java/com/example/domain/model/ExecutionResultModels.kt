package com.example.domain.model

/**
 * Identifies the exact Android execution mechanism that actually carried out an operation.
 * Tools must report the real mechanism used — never claim Shizuku IPC when a standard API ran.
 */
enum class ExecutionMethod(val label: String, val isPrivileged: Boolean = false) {
    STANDARD_API("Standard Android API"),
    SYSTEM_SERVICE("Android System Service"),
    INTENT_HANDOFF("Android Intent Handoff"),
    CONTENT_PROVIDER("Content Provider"),
    SAF_PROVIDER("Scoped SAF DocumentProvider"),
    SHIZUKU_ADB("Shizuku Enhanced (ADB, UID 2000)", isPrivileged = true),
    SHIZUKU_ROOT("Shizuku Enhanced (Root, UID 0)", isPrivileged = true),
    ACCESSIBILITY_SERVICE("Android AccessibilityService"),
    LOCAL_REGISTRY("Local Tool Registry"),
    UNAVAILABLE("Unavailable");

    companion object {
        const val EVIDENCE_KEY = "execution_source"
        const val TARGET_KEY = "target_resource"
        const val REQUIRES_USER_INTERACTION_KEY = "requires_user_interaction"
        const val VERIFIED_KEY = "verified"
        const val LIMITATION_KEY = "limitation"
        const val MESSAGE_SENT_KEY = "message_sent"
        const val MESSAGE_COMPOSED_KEY = "message_composed"
        const val TARGET_RESOLVED_KEY = "target_resolved"
        const val REMAINING_ACTION_KEY = "remaining_user_action"

        fun fromEvidence(raw: String?): ExecutionMethod {
            if (raw.isNullOrBlank()) return STANDARD_API
            val lower = raw.lowercase()
            return when {
                lower.contains("shizuku") && (lower.contains("root") || lower.contains("uid 0")) -> SHIZUKU_ROOT
                lower.contains("shizuku") && lower.contains("adb") -> SHIZUKU_ADB
                lower.contains("shizuku") && lower.contains("binder") -> SHIZUKU_ADB
                lower.contains("accessibility") -> ACCESSIBILITY_SERVICE
                lower.contains("intent") -> INTENT_HANDOFF
                lower.contains("saf") || lower.contains("documentprovider") -> SAF_PROVIDER
                lower.contains("contentresolver") || lower.contains("content provider") -> CONTENT_PROVIDER
                lower.contains("system service") || lower.contains("audiomanager") || lower.contains("batterymanager") -> SYSTEM_SERVICE
                lower.contains("local") -> LOCAL_REGISTRY
                lower.contains("unavailable") -> UNAVAILABLE
                else -> STANDARD_API
            }
        }
    }
}

/**
 * Full, auditable execution record for a single step/tool invocation.
 * Preserves actual returned data, real execution method, verification status,
 * permission/approval needs, and limitations so the final response never drops real results.
 */
data class StructuredExecutionResult(
    val stepId: String,
    val taskId: String,
    val operation: String,
    val toolId: String,
    val targetResource: String?,
    val executionMethodLabel: String,
    val executionMethod: ExecutionMethod,
    val returnedData: Map<String, String>,
    val executionStatus: AgentStepStatus,
    val verificationStatus: AgentVerificationStatus,
    val errorDetail: String? = null,
    val permissionOrApprovalNote: String? = null,
    val limitations: List<String> = emptyList()
)
