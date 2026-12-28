package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Durable Room record representing an atomic execution claim and lifecycle state
 * for one step or manual tool dispatch across process death and restarts.
 */
@Entity(
    tableName = "execution_claims",
    indices = [
        Index("taskId"),
        Index("state"),
        Index("updatedAtMs"),
        Index(value = ["taskId", "stepId", "planVersion"], unique = true)
    ]
)
data class ExecutionClaimEntity(
    @PrimaryKey val claimId: String,
    val taskId: String,
    val stepId: String,
    val planVersion: Int,
    val sourceTag: String,
    val actionKind: String,
    val toolId: String,
    val argFingerprint: String,
    val targetIdentity: String?,
    val approvalGrantId: String?,
    val preObservationId: String?,
    val postObservationId: String?,
    val dispatchAttemptId: String?,
    val state: String,
    val doNotRetry: Boolean,
    val isFinalCommit: Boolean,
    val reconciliationNote: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long
)

/**
 * Durable persisted approval grant binding explicit user consent to a canonical
 * action fingerprint, target identity, plan version, and bounded expiry window.
 */
@Entity(
    tableName = "approval_grants",
    indices = [
        Index("taskId"),
        Index("stepId"),
        Index("canonicalFingerprint"),
        Index("expiresAtMs")
    ]
)
data class ApprovalGrantEntity(
    @PrimaryKey val grantId: String,
    val taskId: String,
    val stepId: String,
    val scope: String,
    val canonicalFingerprint: String,
    val resolvedArgsSummary: String,
    val targetIdentity: String?,
    val actionKind: String,
    val planVersion: Int,
    val userVisibleSummary: String,
    val explicitUserConsent: Boolean,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val revokedAtMs: Long?,
    val consumedAtMs: Long?
)

/**
 * Persisted semantic no-progress, loop-guard, and budget-accounting state
 * surviving resume and process death.
 */
@Entity(tableName = "execution_no_progress_state")
data class ExecutionNoProgressEntity(
    @PrimaryKey val taskId: String,
    val consecutiveFailures: Int,
    val lastStepErrorSignaturesJson: String,
    val seenPlanSignaturesJson: String,
    val signatureCountsJson: String,
    val reservedAiRequests: Int,
    val reconciledAiRequests: Int,
    val reservedTokens: Int,
    val reconciledTokens: Int,
    val updatedAtMs: Long
)
