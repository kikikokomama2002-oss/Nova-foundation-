package com.example.reliability

import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementStatus
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.MemoryRepository
import com.example.domain.repository.ReliabilityRepository
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Applies user-approved bounded strategy adjustments and supports deterministic rollback.
 */
class StrategyLearningManager(
    private val reliabilityRepository: ReliabilityRepository,
    private val memoryRepository: MemoryRepository,
    private val activityRepository: ActivityRepository,
    private val regressionGuard: RegressionGuard
) {
    private val activeTuningParameters = ConcurrentHashMap<String, String>()

    fun getParameter(key: String, defaultValue: String): String =
        activeTuningParameters[key] ?: defaultValue

    suspend fun applyCandidate(
        candidateId: String,
        currentScore: Int,
        userConfirmed: Boolean
    ): ImprovementCandidate? {
        val candidate = reliabilityRepository.getCandidate(candidateId) ?: return null
        val now = System.currentTimeMillis()

        return when (val guard = regressionGuard.validateApplication(candidate, currentScore, userConfirmed)) {
            is RegressionCheckResult.Blocked -> {
                val blocked = candidate.copy(
                    status = ImprovementStatus.BLOCKED_REGRESSION,
                    statusNote = guard.reason,
                    updatedAt = now
                )
                reliabilityRepository.upsertCandidate(blocked)
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Improvement Blocked",
                        description = "${candidate.title}: ${guard.reason}",
                        status = ActivityStatus.FAILED,
                        timestamp = now
                    )
                )
                blocked
            }

            is RegressionCheckResult.Approved -> {
                activeTuningParameters[candidate.targetKey] = candidate.proposedValue
                val applied = candidate.copy(
                    status = ImprovementStatus.APPROVED_APPLIED,
                    statusNote = "Applied bounded parameter ${candidate.targetKey}=${candidate.proposedValue}",
                    updatedAt = now
                )
                reliabilityRepository.upsertCandidate(applied)

                memoryRepository.upsertMemory(
                    MemoryRecord(
                        id = "tuning_${candidate.targetKey}",
                        title = "Adaptive Strategy: ${candidate.title}",
                        content = "Applied ${candidate.targetKey}=${candidate.proposedValue} (${candidate.expectedBenefit})",
                        category = MemoryCategory.WORKFLOW,
                        provenance = MemoryProvenance.VERIFIED_TASK_EXPERIENCE,
                        confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                        confidence = 0.9f,
                        sourceSummary = "Phase 9 approved improvement",
                        createdAt = now,
                        updatedAt = now
                    )
                )
                activityRepository.log(
                    ActivityLog(
                        id = UUID.randomUUID().toString(),
                        action = "Improvement Applied",
                        description = "${candidate.title} (${candidate.targetKey}=${candidate.proposedValue})",
                        status = ActivityStatus.SUCCESS,
                        timestamp = now
                    )
                )
                applied
            }
        }
    }

    suspend fun rollbackCandidate(candidateId: String): ImprovementCandidate? {
        val candidate = reliabilityRepository.getCandidate(candidateId) ?: return null
        activeTuningParameters.remove(candidate.targetKey)
        val now = System.currentTimeMillis()
        val rolledBack = candidate.copy(
            status = ImprovementStatus.ROLLED_BACK,
            statusNote = "Reverted ${candidate.targetKey} to default baseline.",
            updatedAt = now
        )
        reliabilityRepository.upsertCandidate(rolledBack)
        memoryRepository.deleteMemory("tuning_${candidate.targetKey}")
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = "Improvement Rolled Back",
                description = "Reverted ${candidate.title} (${candidate.targetKey}) to baseline default.",
                status = ActivityStatus.INFO,
                timestamp = now
            )
        )
        return rolledBack
    }

    suspend fun dismissCandidate(candidateId: String): ImprovementCandidate? {
        val candidate = reliabilityRepository.getCandidate(candidateId) ?: return null
        val updated = candidate.copy(
            status = ImprovementStatus.DISMISSED,
            statusNote = "Dismissed by user.",
            updatedAt = System.currentTimeMillis()
        )
        reliabilityRepository.upsertCandidate(updated)
        return updated
    }
}
