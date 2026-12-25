package com.example.domain.model

enum class ScheduledTriggerType(val label: String) {
    ONE_TIME("One-Time"),
    PERIODIC("Periodic"),
    CONSTRAINT_BASED("Constraint-Based");

    companion object {
        fun fromStorageName(raw: String?): ScheduledTriggerType =
            entries.find { it.name == raw } ?: ONE_TIME
    }
}

enum class ScheduledTaskStatus(val label: String) {
    SCHEDULED("Scheduled"),
    RUNNING("Running"),
    AWAITING_APPROVAL("Awaiting Approval"),
    PAUSED("Paused"),
    NEEDS_RECOVERY("Needs Recovery"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isActiveSchedule: Boolean
        get() = this == SCHEDULED || this == RUNNING

    val isTerminal: Boolean
        get() = this == COMPLETED || this == CANCELLED

    companion object {
        fun fromStorageName(raw: String?): ScheduledTaskStatus =
            entries.find { it.name == raw } ?: SCHEDULED
    }
}

enum class ScheduledExecutionStatus(val label: String) {
    SUCCEEDED("Succeeded"),
    AWAITING_APPROVAL("Awaiting Approval"),
    PAUSED("Paused"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
    SKIPPED_DUPLICATE("Skipped Duplicate"),
    SKIPPED_CONSTRAINT("Skipped Constraint");

    companion object {
        fun fromStorageName(raw: String?): ScheduledExecutionStatus =
            entries.find { it.name == raw } ?: FAILED
    }
}

data class ScheduleConstraintSpec(
    val requiresUnmeteredNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val requiresBatteryNotLow: Boolean = false
) {
    fun summary(): String {
        val parts = buildList {
            if (requiresUnmeteredNetwork) add("Unmetered Wi-Fi")
            if (requiresCharging) add("Charging")
            if (requiresBatteryNotLow) add("Battery not low")
        }
        return if (parts.isEmpty()) "Any condition" else parts.joinToString(" • ")
    }
}

data class ScheduledTask(
    val id: String,
    val title: String,
    val goalOrCommand: String,
    val triggerType: ScheduledTriggerType = ScheduledTriggerType.ONE_TIME,
    val status: ScheduledTaskStatus = ScheduledTaskStatus.SCHEDULED,
    val intervalMinutes: Long = DEFAULT_PERIODIC_INTERVAL_MINUTES,
    val initialDelayMinutes: Long = 0L,
    val constraints: ScheduleConstraintSpec = ScheduleConstraintSpec(),
    val requiresApprovalBeforeExecution: Boolean = true,
    val dedupKey: String,
    val workRequestId: String? = null,
    val nextRunAt: Long? = null,
    val lastRunAt: Long? = null,
    val lastRunSummary: String? = null,
    val lastError: String? = null,
    val lastAgentRunId: String? = null,
    val runCount: Int = 0,
    val failureCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    companion object {
        const val MIN_PERIODIC_INTERVAL_MINUTES = 15L
        const val DEFAULT_PERIODIC_INTERVAL_MINUTES = 60L

        fun buildDedupKey(
            goalOrCommand: String,
            triggerType: ScheduledTriggerType,
            intervalMinutes: Long
        ): String {
            val normalized = goalOrCommand.trim().lowercase().replace(Regex("\\s+"), " ")
            return "${triggerType.name}:${intervalMinutes}:${normalized.hashCode()}"
        }
    }
}

data class ScheduledTaskExecutionRecord(
    val id: String,
    val scheduledTaskId: String,
    val scheduledTaskTitle: String,
    val status: ScheduledExecutionStatus,
    val startedAt: Long,
    val finishedAt: Long,
    val summary: String,
    val errorMessage: String? = null,
    val agentRunId: String? = null,
    val notificationPosted: Boolean = false
)

data class ProactiveSuggestion(
    val id: String,
    val title: String,
    val rationale: String,
    val suggestedGoal: String,
    val suggestedTriggerType: ScheduledTriggerType = ScheduledTriggerType.ONE_TIME,
    val suggestedIntervalMinutes: Long = ScheduledTask.DEFAULT_PERIODIC_INTERVAL_MINUTES,
    val categoryTag: String = "automation",
    val priorityScore: Float = 0.5f,
    val relatedAgentRunId: String? = null
)
