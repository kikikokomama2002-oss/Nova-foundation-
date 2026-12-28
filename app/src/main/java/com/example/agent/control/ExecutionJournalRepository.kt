package com.example.agent.control

import com.example.data.local.ApprovalGrantDao
import com.example.data.local.ApprovalGrantEntity
import com.example.data.local.ExecutionClaimDao
import com.example.data.local.ExecutionClaimEntity
import com.example.data.local.ExecutionNoProgressDao
import com.example.data.local.ExecutionNoProgressEntity
import com.example.security.SecretRedactor
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Explicit durable lifecycle states for every execution claim.
 * Never collapses UNCERTAIN, UNRECONCILABLE, OPENED, COMPOSED, or HANDED_OFF into VERIFIED.
 */
enum class DurableExecutionState {
    PLANNED,
    ADMITTED,
    DISPATCHED,
    OBSERVED,
    VERIFIED,
    UNVERIFIED,
    UNCERTAIN,
    UNRECONCILABLE,
    BLOCKED,
    WAITING_USER,
    FAILED,
    OPENED,
    COMPOSED,
    HANDED_OFF;

    val blocksBlindRetry: Boolean
        get() = this == DISPATCHED || this == UNCERTAIN || this == UNRECONCILABLE
}

/**
 * Snapshot of persisted semantic no-progress and AI budget accounting state for a task.
 */
data class PersistedNoProgressState(
    val taskId: String,
    val consecutiveFailures: Int = 0,
    val lastStepErrorSignatures: Map<String, String> = emptyMap(),
    val seenPlanSignatures: Set<String> = emptySet(),
    val signatureCounts: Map<String, Int> = emptyMap(),
    val reservedAiRequests: Int = 0,
    val reconciledAiRequests: Int = 0,
    val reservedTokens: Int = 0,
    val reconciledTokens: Int = 0,
    val updatedAtMs: Long = 0L
)

/**
 * Outcome of attempting an atomic durable claim on a step before dispatch.
 */
sealed interface ClaimStepResult {
    data class Claimed(val claim: ExecutionClaimEntity) : ClaimStepResult
    data class AlreadyExists(val existing: ExecutionClaimEntity) : ClaimStepResult
}

/**
 * Durable repository backing single-owner dispatch serialization, startup reconciliation,
 * explicit approval grants, and persisted no-progress / budget counters.
 */
interface ExecutionJournalRepository {
    suspend fun claimStepAtomically(
        taskId: String,
        stepId: String,
        planVersion: Int,
        sourceTag: String,
        actionKind: ActionKind,
        toolId: String,
        argFingerprint: String,
        targetIdentity: String?,
        approvalGrantId: String?,
        preObservationId: String?,
        isFinalCommit: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): ClaimStepResult

    suspend fun transitionClaim(
        claimId: String,
        expectedState: DurableExecutionState,
        newState: DurableExecutionState,
        postObservationId: String? = null,
        dispatchAttemptId: String? = null,
        doNotRetry: Boolean = false,
        reconciliationNote: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean

    suspend fun getClaimsForTask(taskId: String): List<ExecutionClaimEntity>
    suspend fun getUncertainOrDispatchedClaims(taskId: String): List<ExecutionClaimEntity>
    suspend fun reconcileDispatchedOnStartup(note: String, nowMs: Long = System.currentTimeMillis()): Int

    suspend fun recordApprovalGrant(
        taskId: String,
        stepId: String,
        scope: String,
        canonicalFingerprint: String,
        resolvedArgsSummary: String,
        targetIdentity: String?,
        actionKind: ActionKind,
        planVersion: Int,
        userVisibleSummary: String,
        explicitUserConsent: Boolean,
        ttlMs: Long = TaskApprovalPolicy.DEFAULT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): ApprovalGrantEntity

    suspend fun findAndConsumeValidGrant(
        taskId: String,
        stepId: String,
        canonicalFingerprint: String,
        nowMs: Long = System.currentTimeMillis()
    ): ApprovalGrantEntity?

    suspend fun getGrantsForTask(taskId: String): List<ApprovalGrantEntity>
    suspend fun revokeGrantsForTask(taskId: String, nowMs: Long = System.currentTimeMillis()): Int

    suspend fun getNoProgressState(taskId: String): PersistedNoProgressState?
    suspend fun saveNoProgressState(state: PersistedNoProgressState)
}

class RoomExecutionJournalRepository(
    private val claimDao: ExecutionClaimDao,
    private val grantDao: ApprovalGrantDao,
    private val noProgressDao: ExecutionNoProgressDao
) : ExecutionJournalRepository {

    override suspend fun claimStepAtomically(
        taskId: String,
        stepId: String,
        planVersion: Int,
        sourceTag: String,
        actionKind: ActionKind,
        toolId: String,
        argFingerprint: String,
        targetIdentity: String?,
        approvalGrantId: String?,
        preObservationId: String?,
        isFinalCommit: Boolean,
        nowMs: Long
    ): ClaimStepResult {
        val candidate = ExecutionClaimEntity(
            claimId = "clm_${UUID.randomUUID().toString().replace("-", "").take(16)}",
            taskId = taskId,
            stepId = stepId,
            planVersion = planVersion,
            sourceTag = sourceTag.take(64),
            actionKind = actionKind.name,
            toolId = toolId.take(80),
            argFingerprint = argFingerprint.take(128),
            targetIdentity = targetIdentity?.let { SecretRedactor.redact(it).take(120) },
            approvalGrantId = approvalGrantId,
            preObservationId = preObservationId ?: PRE_STATE_UNAVAILABLE,
            postObservationId = null,
            dispatchAttemptId = null,
            state = DurableExecutionState.ADMITTED.name,
            doNotRetry = false,
            isFinalCommit = isFinalCommit,
            reconciliationNote = null,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        val rowId = claimDao.insertIfAbsent(candidate)
        return if (rowId != -1L) {
            ClaimStepResult.Claimed(candidate)
        } else {
            val existing = claimDao.getClaim(taskId, stepId, planVersion)
            if (existing != null) ClaimStepResult.AlreadyExists(existing) else ClaimStepResult.Claimed(candidate)
        }
    }

    override suspend fun transitionClaim(
        claimId: String,
        expectedState: DurableExecutionState,
        newState: DurableExecutionState,
        postObservationId: String?,
        dispatchAttemptId: String?,
        doNotRetry: Boolean,
        reconciliationNote: String?,
        nowMs: Long
    ): Boolean {
        val rows = claimDao.transitionIfState(
            claimId = claimId,
            expectedState = expectedState.name,
            newState = newState.name,
            postObservationId = postObservationId,
            dispatchAttemptId = dispatchAttemptId,
            doNotRetry = doNotRetry,
            reconciliationNote = reconciliationNote?.let { SecretRedactor.redact(it).take(240) },
            updatedAtMs = nowMs
        )
        return rows > 0
    }

    override suspend fun getClaimsForTask(taskId: String): List<ExecutionClaimEntity> =
        claimDao.getClaimsForTask(taskId)

    override suspend fun getUncertainOrDispatchedClaims(taskId: String): List<ExecutionClaimEntity> =
        claimDao.getUncertainOrDispatchedClaims(taskId)

    override suspend fun reconcileDispatchedOnStartup(note: String, nowMs: Long): Int =
        claimDao.markDispatchedAsUncertainOnStartup(SecretRedactor.redact(note).take(240), nowMs)

    override suspend fun recordApprovalGrant(
        taskId: String,
        stepId: String,
        scope: String,
        canonicalFingerprint: String,
        resolvedArgsSummary: String,
        targetIdentity: String?,
        actionKind: ActionKind,
        planVersion: Int,
        userVisibleSummary: String,
        explicitUserConsent: Boolean,
        ttlMs: Long,
        nowMs: Long
    ): ApprovalGrantEntity {
        val entity = ApprovalGrantEntity(
            grantId = "gr_${UUID.randomUUID().toString().replace("-", "").take(16)}",
            taskId = taskId,
            stepId = stepId,
            scope = scope.take(64),
            canonicalFingerprint = canonicalFingerprint,
            resolvedArgsSummary = SecretRedactor.redact(resolvedArgsSummary).take(400),
            targetIdentity = targetIdentity?.let { SecretRedactor.redact(it).take(120) },
            actionKind = actionKind.name,
            planVersion = planVersion,
            userVisibleSummary = SecretRedactor.redact(userVisibleSummary).take(240),
            explicitUserConsent = explicitUserConsent,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs.coerceAtLeast(1_000L),
            revokedAtMs = null,
            consumedAtMs = null
        )
        grantDao.upsertGrant(entity)
        return entity
    }

    override suspend fun findAndConsumeValidGrant(
        taskId: String,
        stepId: String,
        canonicalFingerprint: String,
        nowMs: Long
    ): ApprovalGrantEntity? = grantDao.findAndConsumeValidGrant(taskId, stepId, canonicalFingerprint, nowMs)

    override suspend fun getGrantsForTask(taskId: String): List<ApprovalGrantEntity> =
        grantDao.getGrantsForTask(taskId)

    override suspend fun revokeGrantsForTask(taskId: String, nowMs: Long): Int =
        grantDao.revokeGrantsForTask(taskId, nowMs)

    override suspend fun getNoProgressState(taskId: String): PersistedNoProgressState? {
        val entity = noProgressDao.getState(taskId) ?: return null
        return PersistedNoProgressState(
            taskId = entity.taskId,
            consecutiveFailures = entity.consecutiveFailures,
            lastStepErrorSignatures = decodeStringMap(entity.lastStepErrorSignaturesJson),
            seenPlanSignatures = decodeStringSet(entity.seenPlanSignaturesJson),
            signatureCounts = decodeIntMap(entity.signatureCountsJson),
            reservedAiRequests = entity.reservedAiRequests,
            reconciledAiRequests = entity.reconciledAiRequests,
            reservedTokens = entity.reservedTokens,
            reconciledTokens = entity.reconciledTokens,
            updatedAtMs = entity.updatedAtMs
        )
    }

    override suspend fun saveNoProgressState(state: PersistedNoProgressState) {
        noProgressDao.upsertState(
            ExecutionNoProgressEntity(
                taskId = state.taskId,
                consecutiveFailures = state.consecutiveFailures,
                lastStepErrorSignaturesJson = encodeStringMap(state.lastStepErrorSignatures),
                seenPlanSignaturesJson = encodeStringSet(state.seenPlanSignatures),
                signatureCountsJson = encodeIntMap(state.signatureCounts),
                reservedAiRequests = state.reservedAiRequests,
                reconciledAiRequests = state.reconciledAiRequests,
                reservedTokens = state.reservedTokens,
                reconciledTokens = state.reconciledTokens,
                updatedAtMs = state.updatedAtMs
            )
        )
    }

    companion object {
        const val PRE_STATE_UNAVAILABLE = "PRE_STATE_UNAVAILABLE"

        private fun encodeStringMap(map: Map<String, String>): String {
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, SecretRedactor.redact(v).take(180)) }
            return obj.toString()
        }

        private fun decodeStringMap(json: String): Map<String, String> = runCatching {
            val obj = JSONObject(json)
            val result = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = obj.optString(k)
            }
            result
        }.getOrDefault(emptyMap())

        private fun encodeIntMap(map: Map<String, Int>): String {
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(SecretRedactor.redact(k).take(180), v) }
            return obj.toString()
        }

        private fun decodeIntMap(json: String): Map<String, Int> = runCatching {
            val obj = JSONObject(json)
            val result = linkedMapOf<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                result[k] = obj.optInt(k)
            }
            result
        }.getOrDefault(emptyMap())

        private fun encodeStringSet(set: Set<String>): String {
            val arr = JSONArray()
            set.forEach { arr.put(SecretRedactor.redact(it).take(180)) }
            return arr.toString()
        }

        private fun decodeStringSet(json: String): Set<String> = runCatching {
            val arr = JSONArray(json)
            val out = linkedSetOf<String>()
            for (i in 0 until arr.length()) {
                out.add(arr.optString(i))
            }
            out
        }.getOrDefault(emptySet())
    }
}

/**
 * Thread-safe in-memory journal repository for pure unit tests.
 */
class InMemoryExecutionJournalRepository : ExecutionJournalRepository {
    private val claimsById = ConcurrentHashMap<String, ExecutionClaimEntity>()
    private val claimIdByKey = ConcurrentHashMap<String, String>()
    private val grantsById = ConcurrentHashMap<String, ApprovalGrantEntity>()
    private val noProgressByTask = ConcurrentHashMap<String, PersistedNoProgressState>()

    private fun key(taskId: String, stepId: String, planVersion: Int) = "$taskId|$stepId|$planVersion"

    override suspend fun claimStepAtomically(
        taskId: String,
        stepId: String,
        planVersion: Int,
        sourceTag: String,
        actionKind: ActionKind,
        toolId: String,
        argFingerprint: String,
        targetIdentity: String?,
        approvalGrantId: String?,
        preObservationId: String?,
        isFinalCommit: Boolean,
        nowMs: Long
    ): ClaimStepResult {
        val k = key(taskId, stepId, planVersion)
        val candidate = ExecutionClaimEntity(
            claimId = "clm_${UUID.randomUUID().toString().replace("-", "").take(16)}",
            taskId = taskId,
            stepId = stepId,
            planVersion = planVersion,
            sourceTag = sourceTag,
            actionKind = actionKind.name,
            toolId = toolId,
            argFingerprint = argFingerprint,
            targetIdentity = targetIdentity?.let { SecretRedactor.redact(it).take(120) },
            approvalGrantId = approvalGrantId,
            preObservationId = preObservationId ?: RoomExecutionJournalRepository.PRE_STATE_UNAVAILABLE,
            postObservationId = null,
            dispatchAttemptId = null,
            state = DurableExecutionState.ADMITTED.name,
            doNotRetry = false,
            isFinalCommit = isFinalCommit,
            reconciliationNote = null,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        val prevId = claimIdByKey.putIfAbsent(k, candidate.claimId)
        return if (prevId == null) {
            claimsById[candidate.claimId] = candidate
            ClaimStepResult.Claimed(candidate)
        } else {
            val existing = claimsById[prevId] ?: candidate
            ClaimStepResult.AlreadyExists(existing)
        }
    }

    override suspend fun transitionClaim(
        claimId: String,
        expectedState: DurableExecutionState,
        newState: DurableExecutionState,
        postObservationId: String?,
        dispatchAttemptId: String?,
        doNotRetry: Boolean,
        reconciliationNote: String?,
        nowMs: Long
    ): Boolean {
        var updated = false
        claimsById.computeIfPresent(claimId) { _, cur ->
            if (cur.state != expectedState.name) return@computeIfPresent cur
            updated = true
            cur.copy(
                state = newState.name,
                postObservationId = postObservationId ?: cur.postObservationId,
                dispatchAttemptId = dispatchAttemptId ?: cur.dispatchAttemptId,
                doNotRetry = cur.doNotRetry || doNotRetry,
                reconciliationNote = reconciliationNote?.let { SecretRedactor.redact(it).take(240) } ?: cur.reconciliationNote,
                updatedAtMs = nowMs
            )
        }
        return updated
    }

    override suspend fun getClaimsForTask(taskId: String): List<ExecutionClaimEntity> =
        claimsById.values.filter { it.taskId == taskId }.sortedBy { it.createdAtMs }

    override suspend fun getUncertainOrDispatchedClaims(taskId: String): List<ExecutionClaimEntity> =
        claimsById.values.filter {
            it.taskId == taskId && it.state in setOf("DISPATCHED", "UNCERTAIN", "UNRECONCILABLE")
        }

    override suspend fun reconcileDispatchedOnStartup(note: String, nowMs: Long): Int {
        var count = 0
        claimsById.keys.forEach { id ->
            claimsById.computeIfPresent(id) { _, cur ->
                if (cur.state == DurableExecutionState.DISPATCHED.name) {
                    count++
                    cur.copy(
                        state = DurableExecutionState.UNCERTAIN.name,
                        doNotRetry = true,
                        reconciliationNote = SecretRedactor.redact(note).take(240),
                        updatedAtMs = nowMs
                    )
                } else cur
            }
        }
        return count
    }

    override suspend fun recordApprovalGrant(
        taskId: String,
        stepId: String,
        scope: String,
        canonicalFingerprint: String,
        resolvedArgsSummary: String,
        targetIdentity: String?,
        actionKind: ActionKind,
        planVersion: Int,
        userVisibleSummary: String,
        explicitUserConsent: Boolean,
        ttlMs: Long,
        nowMs: Long
    ): ApprovalGrantEntity {
        val entity = ApprovalGrantEntity(
            grantId = "gr_${UUID.randomUUID().toString().replace("-", "").take(16)}",
            taskId = taskId,
            stepId = stepId,
            scope = scope,
            canonicalFingerprint = canonicalFingerprint,
            resolvedArgsSummary = SecretRedactor.redact(resolvedArgsSummary).take(400),
            targetIdentity = targetIdentity?.let { SecretRedactor.redact(it).take(120) },
            actionKind = actionKind.name,
            planVersion = planVersion,
            userVisibleSummary = SecretRedactor.redact(userVisibleSummary).take(240),
            explicitUserConsent = explicitUserConsent,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs.coerceAtLeast(1_000L),
            revokedAtMs = null,
            consumedAtMs = null
        )
        grantsById[entity.grantId] = entity
        return entity
    }

    override suspend fun findAndConsumeValidGrant(
        taskId: String,
        stepId: String,
        canonicalFingerprint: String,
        nowMs: Long
    ): ApprovalGrantEntity? {
        val candidate = grantsById.values
            .filter {
                it.taskId == taskId &&
                    it.stepId == stepId &&
                    it.canonicalFingerprint == canonicalFingerprint &&
                    it.explicitUserConsent &&
                    it.revokedAtMs == null &&
                    it.consumedAtMs == null &&
                    it.expiresAtMs > nowMs
            }
            .maxByOrNull { it.createdAtMs } ?: return null
        var consumed: ApprovalGrantEntity? = null
        grantsById.computeIfPresent(candidate.grantId) { _, cur ->
            if (cur.revokedAtMs == null && cur.consumedAtMs == null && cur.expiresAtMs > nowMs) {
                consumed = cur.copy(consumedAtMs = nowMs)
                consumed
            } else cur
        }
        return consumed
    }

    override suspend fun getGrantsForTask(taskId: String): List<ApprovalGrantEntity> =
        grantsById.values.filter { it.taskId == taskId }.sortedByDescending { it.createdAtMs }

    override suspend fun revokeGrantsForTask(taskId: String, nowMs: Long): Int {
        var count = 0
        grantsById.keys.forEach { id ->
            grantsById.computeIfPresent(id) { _, cur ->
                if (cur.taskId == taskId && cur.revokedAtMs == null) {
                    count++
                    cur.copy(revokedAtMs = nowMs)
                } else cur
            }
        }
        return count
    }

    override suspend fun getNoProgressState(taskId: String): PersistedNoProgressState? = noProgressByTask[taskId]

    override suspend fun saveNoProgressState(state: PersistedNoProgressState) {
        noProgressByTask[state.taskId] = state
    }
}
