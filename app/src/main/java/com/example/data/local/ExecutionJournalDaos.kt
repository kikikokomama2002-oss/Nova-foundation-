package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Dao
interface ExecutionClaimDao {
    @Query("SELECT * FROM execution_claims WHERE taskId = :taskId ORDER BY createdAtMs ASC")
    suspend fun getClaimsForTask(taskId: String): List<ExecutionClaimEntity>

    @Query("SELECT * FROM execution_claims WHERE taskId = :taskId AND stepId = :stepId AND planVersion = :planVersion LIMIT 1")
    suspend fun getClaim(taskId: String, stepId: String, planVersion: Int): ExecutionClaimEntity?

    @Query("SELECT * FROM execution_claims WHERE claimId = :claimId LIMIT 1")
    suspend fun getClaimById(claimId: String): ExecutionClaimEntity?

    @Query("SELECT * FROM execution_claims WHERE taskId = :taskId AND state IN ('DISPATCHED', 'UNCERTAIN', 'UNRECONCILABLE')")
    suspend fun getUncertainOrDispatchedClaims(taskId: String): List<ExecutionClaimEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ExecutionClaimEntity): Long

    @Upsert
    suspend fun upsertClaim(entity: ExecutionClaimEntity)

    @Query(
        """
        UPDATE execution_claims
        SET state = :newState,
            postObservationId = COALESCE(:postObservationId, postObservationId),
            dispatchAttemptId = COALESCE(:dispatchAttemptId, dispatchAttemptId),
            doNotRetry = CASE WHEN :doNotRetry = 1 THEN 1 ELSE doNotRetry END,
            reconciliationNote = COALESCE(:reconciliationNote, reconciliationNote),
            updatedAtMs = :updatedAtMs
        WHERE claimId = :claimId AND state = :expectedState
        """
    )
    suspend fun transitionIfState(
        claimId: String,
        expectedState: String,
        newState: String,
        postObservationId: String?,
        dispatchAttemptId: String?,
        doNotRetry: Boolean,
        reconciliationNote: String?,
        updatedAtMs: Long
    ): Int

    @Query(
        """
        UPDATE execution_claims
        SET state = 'UNCERTAIN',
            doNotRetry = 1,
            reconciliationNote = :note,
            updatedAtMs = :updatedAtMs
        WHERE state = 'DISPATCHED'
        """
    )
    suspend fun markDispatchedAsUncertainOnStartup(note: String, updatedAtMs: Long): Int

    @Query("DELETE FROM execution_claims WHERE taskId = :taskId")
    suspend fun deleteByTask(taskId: String)
}

@Dao
interface ApprovalGrantDao {
    @Query("SELECT * FROM approval_grants WHERE taskId = :taskId ORDER BY createdAtMs DESC")
    suspend fun getGrantsForTask(taskId: String): List<ApprovalGrantEntity>

    @Query(
        """
        SELECT * FROM approval_grants
        WHERE taskId = :taskId
          AND stepId = :stepId
          AND canonicalFingerprint = :fingerprint
          AND explicitUserConsent = 1
          AND revokedAtMs IS NULL
          AND consumedAtMs IS NULL
          AND expiresAtMs > :nowMs
        ORDER BY createdAtMs DESC
        LIMIT 1
        """
    )
    suspend fun findValidGrant(
        taskId: String,
        stepId: String,
        fingerprint: String,
        nowMs: Long
    ): ApprovalGrantEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGrant(entity: ApprovalGrantEntity)

    @Query(
        """
        UPDATE approval_grants
        SET consumedAtMs = :nowMs
        WHERE grantId = :grantId
          AND revokedAtMs IS NULL
          AND consumedAtMs IS NULL
          AND expiresAtMs > :nowMs
        """
    )
    suspend fun consumeGrantIfValid(grantId: String, nowMs: Long): Int

    @Query("UPDATE approval_grants SET revokedAtMs = :nowMs WHERE taskId = :taskId AND revokedAtMs IS NULL")
    suspend fun revokeGrantsForTask(taskId: String, nowMs: Long): Int

    @Transaction
    suspend fun findAndConsumeValidGrant(
        taskId: String,
        stepId: String,
        fingerprint: String,
        nowMs: Long
    ): ApprovalGrantEntity? {
        val grant = findValidGrant(taskId, stepId, fingerprint, nowMs) ?: return null
        val updated = consumeGrantIfValid(grant.grantId, nowMs)
        return if (updated > 0) grant.copy(consumedAtMs = nowMs) else null
    }
}

@Dao
interface ExecutionNoProgressDao {
    @Query("SELECT * FROM execution_no_progress_state WHERE taskId = :taskId LIMIT 1")
    suspend fun getState(taskId: String): ExecutionNoProgressEntity?

    @Upsert
    suspend fun upsertState(entity: ExecutionNoProgressEntity)

    @Query("DELETE FROM execution_no_progress_state WHERE taskId = :taskId")
    suspend fun deleteByTask(taskId: String)
}
