package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        UsageRecordEntity::class,
        TaskEntity::class,
        ToolExecutionStepEntity::class,
        NotificationRecordEntity::class,
        MemoryEntity::class,
        RejectedMemoryEntity::class,
        ActivityLogEntity::class,
        AgentRunEntity::class,
        AgentStepEntity::class,
        AgentEventEntity::class,
        ToolHealthEntity::class,
        ScheduledTaskEntity::class,
        ScheduledTaskExecutionEntity::class,
        ImprovementCandidateEntity::class,
        ReliabilitySnapshotEntity::class,
        CustomProviderEntity::class,
        CustomModelEntity::class,
        ExecutionClaimEntity::class,
        ApprovalGrantEntity::class,
        ExecutionNoProgressEntity::class
    ],
    version = 11,
    exportSchema = true
)
abstract class NovaDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun usageDao(): UsageDao
    abstract fun taskDao(): TaskDao
    abstract fun toolExecutionStepDao(): ToolExecutionStepDao
    abstract fun notificationHistoryDao(): NotificationHistoryDao
    abstract fun memoryDao(): MemoryDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun agentRunDao(): AgentRunDao
    abstract fun agentStepDao(): AgentStepDao
    abstract fun agentEventDao(): AgentEventDao
    abstract fun toolHealthDao(): ToolHealthDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun scheduledTaskExecutionDao(): ScheduledTaskExecutionDao
    abstract fun improvementCandidateDao(): ImprovementCandidateDao
    abstract fun reliabilitySnapshotDao(): ReliabilitySnapshotDao
    abstract fun customProviderDao(): CustomProviderDao
    abstract fun customModelDao(): CustomModelDao
    abstract fun executionClaimDao(): ExecutionClaimDao
    abstract fun approvalGrantDao(): ApprovalGrantDao
    abstract fun executionNoProgressDao(): ExecutionNoProgressDao

    companion object {
        const val DB_NAME = "nova_database"

        /**
         * Preserves all Phase 1 conversations, messages, tasks, memories, and activity logs
         * while adding `providerUsed` and `usage_records`.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN providerUsed TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `usage_records` (
                        `id` TEXT NOT NULL,
                        `providerType` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `inputTokens` INTEGER,
                        `outputTokens` INTEGER,
                        `totalTokens` INTEGER,
                        `isEstimated` INTEGER NOT NULL,
                        `success` INTEGER NOT NULL,
                        `streamingMode` INTEGER NOT NULL,
                        `estimatedCostUsd` REAL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_usage_records_timestamp` ON `usage_records` (`timestamp`)"
                )
            }
        }

        /**
         * Preserves all Phase 1 & Phase 2 records while extending `tasks` and adding
         * `tool_execution_steps` and `notification_history`.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tasks ADD COLUMN riskLevel TEXT NOT NULL DEFAULT 'LOW'")
                db.execSQL("ALTER TABLE tasks ADD COLUMN requiredPermissionsCsv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE tasks ADD COLUMN estimatedSteps INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN completedSteps INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tasks ADD COLUMN sourceConversationId TEXT")
                db.execSQL("ALTER TABLE tasks ADD COLUMN summaryOutput TEXT")
                db.execSQL("ALTER TABLE tasks ADD COLUMN recoveredAfterRestart INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tool_execution_steps` (
                        `id` TEXT NOT NULL,
                        `taskId` TEXT NOT NULL,
                        `stepIndex` INTEGER NOT NULL,
                        `toolId` TEXT NOT NULL,
                        `toolName` TEXT NOT NULL,
                        `argumentsJson` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `riskLevel` TEXT NOT NULL,
                        `requiresApproval` INTEGER NOT NULL,
                        `resultSummary` TEXT,
                        `errorMessage` TEXT,
                        `startedAt` INTEGER,
                        `finishedAt` INTEGER,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tool_execution_steps_taskId` ON `tool_execution_steps` (`taskId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tool_execution_steps_stepIndex` ON `tool_execution_steps` (`stepIndex`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `notification_history` (
                        `id` TEXT NOT NULL,
                        `sourcePackage` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `body` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `isLocalNova` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_notification_history_timestamp` ON `notification_history` (`timestamp`)"
                )
            }
        }

        /**
         * Preserves all Phase 1–3 data while adding autonomous agent orchestration tables.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `agent_runs` (
                        `id` TEXT NOT NULL,
                        `goal` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `planVersion` INTEGER NOT NULL,
                        `planRationale` TEXT NOT NULL,
                        `completionCriteriaJson` TEXT NOT NULL,
                        `currentStepIndex` INTEGER NOT NULL,
                        `maxPlanSteps` INTEGER NOT NULL,
                        `maxIterations` INTEGER NOT NULL,
                        `maxRetriesPerStep` INTEGER NOT NULL,
                        `maxReplans` INTEGER NOT NULL,
                        `maxDurationMs` INTEGER NOT NULL,
                        `maxAiRequests` INTEGER NOT NULL,
                        `maxTotalTokens` INTEGER NOT NULL,
                        `maxEstimatedCostUsd` REAL NOT NULL,
                        `iterationsUsed` INTEGER NOT NULL,
                        `replansUsed` INTEGER NOT NULL,
                        `aiRequestsUsed` INTEGER NOT NULL,
                        `tokensUsed` INTEGER NOT NULL,
                        `estimatedCostUsd` REAL NOT NULL,
                        `elapsedMs` INTEGER NOT NULL,
                        `providerType` TEXT,
                        `modelId` TEXT,
                        `verificationStatus` TEXT NOT NULL,
                        `finalReportSummary` TEXT,
                        `stopReason` TEXT,
                        `sourceConversationId` TEXT,
                        `recoveredAfterRestart` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_runs_updatedAt` ON `agent_runs` (`updatedAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_runs_state` ON `agent_runs` (`state`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `agent_steps` (
                        `stepId` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `orderIndex` INTEGER NOT NULL,
                        `description` TEXT NOT NULL,
                        `objective` TEXT NOT NULL,
                        `toolId` TEXT NOT NULL,
                        `argumentsJson` TEXT NOT NULL,
                        `dependsOnJson` TEXT NOT NULL,
                        `expectedResult` TEXT NOT NULL,
                        `riskLevel` TEXT NOT NULL,
                        `approvalStatus` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `retryCount` INTEGER NOT NULL,
                        `maxRetries` INTEGER NOT NULL,
                        `resultSummary` TEXT,
                        `resultEvidenceJson` TEXT NOT NULL,
                        `errorCategory` TEXT,
                        `errorDetail` TEXT,
                        `verificationStatus` TEXT NOT NULL,
                        `startedAt` INTEGER,
                        `finishedAt` INTEGER,
                        `planVersion` INTEGER NOT NULL,
                        PRIMARY KEY(`runId`, `stepId`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_steps_runId` ON `agent_steps` (`runId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_steps_orderIndex` ON `agent_steps` (`orderIndex`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `agent_events` (
                        `id` TEXT NOT NULL,
                        `runId` TEXT NOT NULL,
                        `eventType` TEXT NOT NULL,
                        `message` TEXT NOT NULL,
                        `detail` TEXT,
                        `timestamp` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`runId`) REFERENCES `agent_runs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_events_runId` ON `agent_events` (`runId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_agent_events_timestamp` ON `agent_events` (`timestamp`)"
                )
            }
        }

        /**
         * Preserves all Phase 1–4 data while extending `memories` with Phase 5 provenance,
         * confirmation, privacy, conflict, and consolidation columns and adding `rejected_memories`.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE memories ADD COLUMN provenance TEXT NOT NULL DEFAULT 'EXPLICIT_USER_STATEMENT'")
                db.execSQL("ALTER TABLE memories ADD COLUMN confirmationStatus TEXT NOT NULL DEFAULT 'CONFIRMED'")
                db.execSQL("ALTER TABLE memories ADD COLUMN privacyLevel TEXT NOT NULL DEFAULT 'STANDARD'")
                db.execSQL("ALTER TABLE memories ADD COLUMN confidence REAL NOT NULL DEFAULT 0.95")
                db.execSQL("ALTER TABLE memories ADD COLUMN relevanceWeight REAL NOT NULL DEFAULT 1.0")
                db.execSQL("ALTER TABLE memories ADD COLUMN tagsJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE memories ADD COLUMN projectId TEXT")
                db.execSQL("ALTER TABLE memories ADD COLUMN sourceConversationId TEXT")
                db.execSQL("ALTER TABLE memories ADD COLUMN sourceTaskId TEXT")
                db.execSQL("ALTER TABLE memories ADD COLUMN sourceSummary TEXT")
                db.execSQL("ALTER TABLE memories ADD COLUMN accessCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memories ADD COLUMN lastAccessedAt INTEGER")
                db.execSQL("ALTER TABLE memories ADD COLUMN positiveFeedbackCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memories ADD COLUMN negativeFeedbackCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memories ADD COLUMN expiresAt INTEGER")
                db.execSQL("ALTER TABLE memories ADD COLUMN conflictGroupId TEXT")
                db.execSQL("ALTER TABLE memories ADD COLUMN conflictingIdsJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE memories ADD COLUMN mergedFromIdsJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE memories ADD COLUMN isConsolidated INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memories ADD COLUMN contentHash TEXT NOT NULL DEFAULT ''")
                db.execSQL("UPDATE memories SET provenance = 'DEMO_SEED' WHERE isDemoData = 1")

                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_category` ON `memories` (`category`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_confirmationStatus` ON `memories` (`confirmationStatus`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_updatedAt` ON `memories` (`updatedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_memories_contentHash` ON `memories` (`contentHash`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rejected_memories` (
                        `signatureHash` TEXT NOT NULL,
                        `normalizedText` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `reason` TEXT,
                        `rejectedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`signatureHash`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_rejected_memories_rejectedAt` ON `rejected_memories` (`rejectedAt`)"
                )
            }
        }

        /**
         * Preserves all Phase 1–5 data while adding Phase 6 reasoning trace columns to `agent_runs`.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agent_runs ADD COLUMN confidenceLevel TEXT")
                db.execSQL("ALTER TABLE agent_runs ADD COLUMN reasoningSummary TEXT")
                db.execSQL("ALTER TABLE agent_runs ADD COLUMN clarificationQuestion TEXT")
            }
        }

        /**
         * Preserves all Phase 1–6 data while adding Phase 7 persistent tool health table.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tool_health` (
                        `toolId` TEXT NOT NULL,
                        `totalAttempts` INTEGER NOT NULL,
                        `successCount` INTEGER NOT NULL,
                        `failureCount` INTEGER NOT NULL,
                        `timeoutCount` INTEGER NOT NULL,
                        `consecutiveFailures` INTEGER NOT NULL,
                        `lastSuccessAt` INTEGER,
                        `lastFailureAt` INTEGER,
                        `lastFailureReason` TEXT,
                        `averageLatencyMs` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`toolId`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Preserves all Phase 1–7 data while adding Phase 8 background scheduling and execution tables.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `scheduled_tasks` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `goalOrCommand` TEXT NOT NULL,
                        `triggerType` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `intervalMinutes` INTEGER NOT NULL,
                        `initialDelayMinutes` INTEGER NOT NULL,
                        `requiresUnmeteredNetwork` INTEGER NOT NULL,
                        `requiresCharging` INTEGER NOT NULL,
                        `requiresBatteryNotLow` INTEGER NOT NULL,
                        `requiresApprovalBeforeExecution` INTEGER NOT NULL,
                        `dedupKey` TEXT NOT NULL,
                        `workRequestId` TEXT,
                        `nextRunAt` INTEGER,
                        `lastRunAt` INTEGER,
                        `lastRunSummary` TEXT,
                        `lastError` TEXT,
                        `lastAgentRunId` TEXT,
                        `runCount` INTEGER NOT NULL,
                        `failureCount` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_tasks_status` ON `scheduled_tasks` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_tasks_dedupKey` ON `scheduled_tasks` (`dedupKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_tasks_updatedAt` ON `scheduled_tasks` (`updatedAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `scheduled_task_executions` (
                        `id` TEXT NOT NULL,
                        `scheduledTaskId` TEXT NOT NULL,
                        `scheduledTaskTitle` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `startedAt` INTEGER NOT NULL,
                        `finishedAt` INTEGER NOT NULL,
                        `summary` TEXT NOT NULL,
                        `errorMessage` TEXT,
                        `agentRunId` TEXT,
                        `notificationPosted` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`scheduledTaskId`) REFERENCES `scheduled_tasks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_task_executions_scheduledTaskId` ON `scheduled_task_executions` (`scheduledTaskId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scheduled_task_executions_finishedAt` ON `scheduled_task_executions` (`finishedAt`)")
            }
        }

        /**
         * Preserves all Phase 1–8 data while adding Phase 9 reliability snapshots and improvement candidates.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `improvement_candidates` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `rationale` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `targetKey` TEXT NOT NULL,
                        `proposedValue` TEXT NOT NULL,
                        `expectedBenefit` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `baselineScore` INTEGER NOT NULL,
                        `requiresUserConfirmation` INTEGER NOT NULL,
                        `statusNote` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_improvement_candidates_status` ON `improvement_candidates` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_improvement_candidates_targetKey` ON `improvement_candidates` (`targetKey`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `reliability_snapshots` (
                        `id` TEXT NOT NULL,
                        `overallScore` INTEGER NOT NULL,
                        `agentSuccessRate` REAL NOT NULL,
                        `retryRate` REAL NOT NULL,
                        `replanRate` REAL NOT NULL,
                        `toolHealthAverage` INTEGER NOT NULL,
                        `scheduleSuccessRate` REAL NOT NULL,
                        `totalRunsEvaluated` INTEGER NOT NULL,
                        `totalToolAttempts` INTEGER NOT NULL,
                        `summary` TEXT NOT NULL,
                        `capturedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reliability_snapshots_capturedAt` ON `reliability_snapshots` (`capturedAt`)")
            }
        }

        /**
         * Preserves all Phase 1–9 data while adding Universal Custom API Provider & Model Discovery tables.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `custom_providers` (
                        `id` TEXT NOT NULL,
                        `displayName` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `protocol` TEXT NOT NULL,
                        `authType` TEXT NOT NULL,
                        `customAuthHeaderName` TEXT NOT NULL,
                        `customHeadersJson` TEXT NOT NULL,
                        `discoveryEndpointOverride` TEXT NOT NULL,
                        `chatEndpointOverride` TEXT NOT NULL,
                        `streamingEndpointOverride` TEXT NOT NULL,
                        `timeoutSeconds` INTEGER NOT NULL,
                        `allowInsecureLocalHttp` INTEGER NOT NULL,
                        `defaultTemperature` REAL,
                        `maxOutputTokens` INTEGER NOT NULL,
                        `defaultModelId` TEXT NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `lastTestedAt` INTEGER,
                        `lastTestStatus` TEXT NOT NULL,
                        `lastTestError` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_custom_providers_updatedAt` ON `custom_providers` (`updatedAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_custom_providers_isEnabled` ON `custom_providers` (`isEnabled`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `custom_models` (
                        `id` TEXT NOT NULL,
                        `providerId` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `displayName` TEXT NOT NULL,
                        `contextWindow` INTEGER,
                        `maxOutputTokens` INTEGER,
                        `supportsTextGeneration` INTEGER,
                        `supportsStreaming` INTEGER,
                        `supportsToolCalling` INTEGER,
                        `supportsJsonOutput` INTEGER,
                        `supportsSystemPrompt` INTEGER,
                        `compatibilityStatus` TEXT NOT NULL,
                        `discoverySource` TEXT NOT NULL,
                        `lastTestedAt` INTEGER,
                        `lastTestSummary` TEXT,
                        `detectedResponseFormat` TEXT,
                        `customParametersJson` TEXT NOT NULL,
                        `isUserAdded` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`providerId`) REFERENCES `custom_providers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_custom_models_providerId` ON `custom_models` (`providerId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_custom_models_providerId_modelId` ON `custom_models` (`providerId`, `modelId`)")
            }
        }

        /**
         * Additive v10 -> v11 migration adding durable execution claims, explicit approval grants,
         * and persisted no-progress/budget state. Preserves all v10 rows, IDs, and foreign keys.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `execution_claims` (
                        `claimId` TEXT NOT NULL,
                        `taskId` TEXT NOT NULL,
                        `stepId` TEXT NOT NULL,
                        `planVersion` INTEGER NOT NULL,
                        `sourceTag` TEXT NOT NULL,
                        `actionKind` TEXT NOT NULL,
                        `toolId` TEXT NOT NULL,
                        `argFingerprint` TEXT NOT NULL,
                        `targetIdentity` TEXT,
                        `approvalGrantId` TEXT,
                        `preObservationId` TEXT,
                        `postObservationId` TEXT,
                        `dispatchAttemptId` TEXT,
                        `state` TEXT NOT NULL,
                        `doNotRetry` INTEGER NOT NULL,
                        `isFinalCommit` INTEGER NOT NULL,
                        `reconciliationNote` TEXT,
                        `createdAtMs` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`claimId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_execution_claims_taskId` ON `execution_claims` (`taskId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_execution_claims_state` ON `execution_claims` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_execution_claims_updatedAtMs` ON `execution_claims` (`updatedAtMs`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_execution_claims_taskId_stepId_planVersion` ON `execution_claims` (`taskId`, `stepId`, `planVersion`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `approval_grants` (
                        `grantId` TEXT NOT NULL,
                        `taskId` TEXT NOT NULL,
                        `stepId` TEXT NOT NULL,
                        `scope` TEXT NOT NULL,
                        `canonicalFingerprint` TEXT NOT NULL,
                        `resolvedArgsSummary` TEXT NOT NULL,
                        `targetIdentity` TEXT,
                        `actionKind` TEXT NOT NULL,
                        `planVersion` INTEGER NOT NULL,
                        `userVisibleSummary` TEXT NOT NULL,
                        `explicitUserConsent` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `expiresAtMs` INTEGER NOT NULL,
                        `revokedAtMs` INTEGER,
                        `consumedAtMs` INTEGER,
                        PRIMARY KEY(`grantId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_approval_grants_taskId` ON `approval_grants` (`taskId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_approval_grants_stepId` ON `approval_grants` (`stepId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_approval_grants_canonicalFingerprint` ON `approval_grants` (`canonicalFingerprint`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_approval_grants_expiresAtMs` ON `approval_grants` (`expiresAtMs`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `execution_no_progress_state` (
                        `taskId` TEXT NOT NULL,
                        `consecutiveFailures` INTEGER NOT NULL,
                        `lastStepErrorSignaturesJson` TEXT NOT NULL,
                        `seenPlanSignaturesJson` TEXT NOT NULL,
                        `signatureCountsJson` TEXT NOT NULL,
                        `reservedAiRequests` INTEGER NOT NULL,
                        `reconciledAiRequests` INTEGER NOT NULL,
                        `reservedTokens` INTEGER NOT NULL,
                        `reconciledTokens` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`taskId`)
                    )
                    """.trimIndent()
                )
            }
        }

        val ALL_MIGRATIONS: Array<Migration>
            get() = arrayOf(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11
            )

        @Volatile
        private var INSTANCE: NovaDatabase? = null

        fun getInstance(context: Context): NovaDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    NovaDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
