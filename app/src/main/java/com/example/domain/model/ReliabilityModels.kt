package com.example.domain.model

enum class ImprovementCategory(val label: String) {
    STRATEGY_PREFERENCE("Strategy Preference"),
    TOOL_TIMEOUT_BUFFER("Tool Timeout Buffer"),
    TOOL_HEALTH_THRESHOLD("Health Threshold"),
    MEMORY_MAINTENANCE("Memory Maintenance");

    companion object {
        fun fromStorageName(raw: String?): ImprovementCategory =
            entries.find { it.name == raw } ?: STRATEGY_PREFERENCE
    }
}

enum class ImprovementStatus(val label: String) {
    PROPOSED("Proposed"),
    APPROVED_APPLIED("Applied"),
    BLOCKED_REGRESSION("Blocked"),
    DISMISSED("Dismissed"),
    ROLLED_BACK("Rolled Back");

    companion object {
        fun fromStorageName(raw: String?): ImprovementStatus =
            entries.find { it.name == raw } ?: PROPOSED
    }
}

data class ImprovementCandidate(
    val id: String,
    val title: String,
    val rationale: String,
    val category: ImprovementCategory,
    val targetKey: String,
    val proposedValue: String,
    val expectedBenefit: String,
    val status: ImprovementStatus = ImprovementStatus.PROPOSED,
    val baselineScore: Int = 85,
    val requiresUserConfirmation: Boolean = true,
    val statusNote: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class ReliabilitySnapshot(
    val id: String,
    val overallScore: Int,
    val agentSuccessRate: Float,
    val retryRate: Float,
    val replanRate: Float,
    val toolHealthAverage: Int,
    val scheduleSuccessRate: Float,
    val totalRunsEvaluated: Int,
    val totalToolAttempts: Int,
    val summary: String,
    val capturedAt: Long = System.currentTimeMillis()
)

data class AgentPerformanceTelemetry(
    val totalRuns: Int,
    val completedRuns: Int,
    val failedRuns: Int,
    val partialRuns: Int,
    val agentSuccessRate: Float,
    val retryRate: Float,
    val replanRate: Float,
    val toolHealthAverage: Int,
    val totalToolAttempts: Int,
    val averageToolLatencyMs: Long,
    val degradedToolIds: List<String>,
    val totalScheduleRuns: Int,
    val scheduleSuccessRate: Float
)

data class MaintenanceReport(
    val prunedActivityLogs: Int,
    val prunedScheduleExecutions: Int,
    val expiredMemoriesRemoved: Int,
    val consolidatedMemories: Boolean,
    val summary: String
) {
    val totalCleanedRecords: Int
        get() = prunedActivityLogs + prunedScheduleExecutions + expiredMemoriesRemoved
}
