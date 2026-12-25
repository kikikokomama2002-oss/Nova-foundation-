package com.example.domain.model

enum class TaskStatus(val label: String) {
    DRAFT("Draft"),
    AWAITING_APPROVAL("Awaiting Approval"),
    READY("Ready"),
    ACTIVE("Active"),
    RUNNING("Running"),
    PENDING("Pending"),
    PAUSED("Paused"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    val isActiveOrRunning: Boolean
        get() = this == ACTIVE || this == RUNNING

    companion object {
        fun fromStorageName(raw: String?): TaskStatus =
            entries.find { it.name == raw } ?: PENDING
    }
}

data class NovaTask(
    val id: String,
    val title: String,
    val description: String,
    val status: TaskStatus,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long,
    val isDemoData: Boolean = false,
    val errorDetail: String? = null,
    val riskLevel: ToolRiskLevel = ToolRiskLevel.LOW,
    val requiredPermissionIds: List<String> = emptyList(),
    val estimatedSteps: Int = 0,
    val completedSteps: Int = 0,
    val sourceConversationId: String? = null,
    val summaryOutput: String? = null,
    val recoveredAfterRestart: Boolean = false
)
