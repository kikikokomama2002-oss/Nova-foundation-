package com.example.domain.model

enum class ActivityStatus(val label: String) {
    SUCCESS("Success"),
    FAILED("Failed"),
    INFO("Info"),
    PENDING("Pending")
}

data class ActivityLog(
    val id: String,
    val action: String,
    val description: String,
    val status: ActivityStatus,
    val timestamp: Long,
    val taskId: String? = null,
    val errorDetail: String? = null
)
