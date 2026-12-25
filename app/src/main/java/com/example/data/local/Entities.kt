package com.example.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val providerType: String,
    val modelId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastMessagePreview: String
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("conversationId"), Index("timestamp")]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val deliveryState: String,
    val errorMessage: String?,
    val modelUsed: String?,
    val providerUsed: String? = null
)

@Entity(tableName = "usage_records", indices = [Index("timestamp")])
data class UsageRecordEntity(
    @PrimaryKey val id: String,
    val providerType: String,
    val modelId: String,
    val timestamp: Long,
    val inputTokens: Int?,
    val outputTokens: Int?,
    val totalTokens: Int?,
    val isEstimated: Boolean,
    val success: Boolean,
    val streamingMode: Boolean,
    val estimatedCostUsd: Double?
)

@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val description: String,
    val status: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long,
    val isDemoData: Boolean,
    val errorDetail: String?,
    val riskLevel: String = "LOW",
    val requiredPermissionsCsv: String = "",
    val estimatedSteps: Int = 0,
    val completedSteps: Int = 0,
    val sourceConversationId: String? = null,
    val summaryOutput: String? = null,
    val recoveredAfterRestart: Boolean = false
)

@Entity(
    tableName = "tool_execution_steps",
    foreignKeys = [
        ForeignKey(
            entity = TaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("taskId"), Index("stepIndex")]
)
data class ToolExecutionStepEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val stepIndex: Int,
    val toolId: String,
    val toolName: String,
    val argumentsJson: String,
    val status: String,
    val riskLevel: String,
    val requiresApproval: Boolean,
    val resultSummary: String?,
    val errorMessage: String?,
    val startedAt: Long?,
    val finishedAt: Long?
)

@Entity(tableName = "notification_history", indices = [Index("timestamp")])
data class NotificationRecordEntity(
    @PrimaryKey val id: String,
    val sourcePackage: String,
    val title: String,
    val body: String,
    val timestamp: Long,
    val isLocalNova: Boolean
)

@Entity(
    tableName = "memories",
    indices = [
        Index("category"),
        Index("confirmationStatus"),
        Index("updatedAt"),
        Index("contentHash")
    ]
)
data class MemoryEntity(
    @PrimaryKey val id: String,
    val title: String,
    val content: String,
    val category: String,
    val createdAt: Long,
    val updatedAt: Long,
    val isPinned: Boolean,
    val isDemoData: Boolean,
    val provenance: String = "EXPLICIT_USER_STATEMENT",
    val confirmationStatus: String = "CONFIRMED",
    val privacyLevel: String = "STANDARD",
    val confidence: Float = 0.95f,
    val relevanceWeight: Float = 1.0f,
    val tagsJson: String = "[]",
    val projectId: String? = null,
    val sourceConversationId: String? = null,
    val sourceTaskId: String? = null,
    val sourceSummary: String? = null,
    val accessCount: Int = 0,
    val lastAccessedAt: Long? = null,
    val positiveFeedbackCount: Int = 0,
    val negativeFeedbackCount: Int = 0,
    val expiresAt: Long? = null,
    val conflictGroupId: String? = null,
    val conflictingIdsJson: String = "[]",
    val mergedFromIdsJson: String = "[]",
    val isConsolidated: Boolean = false,
    val contentHash: String = ""
)

@Entity(tableName = "rejected_memories", indices = [Index("rejectedAt")])
data class RejectedMemoryEntity(
    @PrimaryKey val signatureHash: String,
    val normalizedText: String,
    val category: String,
    val reason: String? = null,
    val rejectedAt: Long
)

@Entity(tableName = "activity_logs", indices = [Index("timestamp")])
data class ActivityLogEntity(
    @PrimaryKey val id: String,
    val action: String,
    val description: String,
    val status: String,
    val timestamp: Long,
    val taskId: String?,
    val errorDetail: String?
)
