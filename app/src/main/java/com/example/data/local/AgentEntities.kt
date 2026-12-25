package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "agent_runs", indices = [Index("updatedAt"), Index("state")])
data class AgentRunEntity(
    @PrimaryKey val id: String,
    val goal: String,
    val state: String,
    val planVersion: Int,
    val planRationale: String,
    val completionCriteriaJson: String,
    val currentStepIndex: Int,
    val maxPlanSteps: Int,
    val maxIterations: Int,
    val maxRetriesPerStep: Int,
    val maxReplans: Int,
    val maxDurationMs: Long,
    val maxAiRequests: Int,
    val maxTotalTokens: Int,
    val maxEstimatedCostUsd: Double,
    val iterationsUsed: Int,
    val replansUsed: Int,
    val aiRequestsUsed: Int,
    val tokensUsed: Int,
    val estimatedCostUsd: Double,
    val elapsedMs: Long,
    val providerType: String?,
    val modelId: String?,
    val verificationStatus: String,
    val finalReportSummary: String?,
    val stopReason: String?,
    val sourceConversationId: String?,
    val recoveredAfterRestart: Boolean,
    val confidenceLevel: String? = null,
    val reasoningSummary: String? = null,
    val clarificationQuestion: String? = null,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "agent_steps",
    primaryKeys = ["runId", "stepId"],
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("runId"), Index("orderIndex")]
)
data class AgentStepEntity(
    val stepId: String,
    val runId: String,
    val orderIndex: Int,
    val description: String,
    val objective: String,
    val toolId: String,
    val argumentsJson: String,
    val dependsOnJson: String,
    val expectedResult: String,
    val riskLevel: String,
    val approvalStatus: String,
    val status: String,
    val retryCount: Int,
    val maxRetries: Int,
    val resultSummary: String?,
    val resultEvidenceJson: String,
    val errorCategory: String?,
    val errorDetail: String?,
    val verificationStatus: String,
    val startedAt: Long?,
    val finishedAt: Long?,
    val planVersion: Int
)

@Entity(
    tableName = "agent_events",
    foreignKeys = [
        ForeignKey(
            entity = AgentRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["runId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("runId"), Index("timestamp")]
)
data class AgentEventEntity(
    @PrimaryKey val id: String,
    val runId: String,
    val eventType: String,
    val message: String,
    val detail: String?,
    val timestamp: Long
)
