package com.example.domain.model

enum class PermissionType(val id: String) {
    ACCESSIBILITY("accessibility"),
    NOTIFICATION_ACCESS("notification_access"),
    POST_NOTIFICATIONS("post_notifications"),
    FILE_ACCESS("file_access"),
    PACKAGE_VISIBILITY("package_visibility"),
    SHIZUKU("shizuku")
}

enum class PermissionStatus(val label: String) {
    GRANTED("Granted"),
    NOT_GRANTED("Not Granted"),
    NOT_CONFIGURED("Not Configured"),
    NOT_AVAILABLE("Not Detected"),
    RESTRICTED_BY_POLICY("Compliant Alt"),
    DEFERRED_PHASE_2("Deferred • Phase 2")
}

data class SystemPermissionState(
    val type: PermissionType,
    val title: String,
    val description: String,
    val rationale: String,
    val status: PermissionStatus,
    val targetPhase: String,
    val checkedLive: Boolean,
    val statusDetail: String,
    val settingsActionAvailable: Boolean = false,
    val settingsActionLabel: String? = null,
    val dependentToolIds: List<String> = emptyList(),
    val limitationNote: String? = null
)
