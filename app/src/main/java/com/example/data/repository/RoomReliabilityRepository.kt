package com.example.data.repository

import com.example.data.local.ImprovementCandidateDao
import com.example.data.local.ImprovementCandidateEntity
import com.example.data.local.ReliabilitySnapshotDao
import com.example.data.local.ReliabilitySnapshotEntity
import com.example.domain.model.ImprovementCandidate
import com.example.domain.model.ImprovementCategory
import com.example.domain.model.ImprovementStatus
import com.example.domain.model.ReliabilitySnapshot
import com.example.domain.repository.ReliabilityRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class RoomReliabilityRepository(
    private val candidateDao: ImprovementCandidateDao,
    private val snapshotDao: ReliabilitySnapshotDao
) : ReliabilityRepository {

    override fun observeImprovementCandidates(): Flow<List<ImprovementCandidate>> =
        candidateDao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override suspend fun getImprovementCandidatesSnapshot(): List<ImprovementCandidate> =
        candidateDao.getAll().map { it.toDomain() }

    override suspend fun getCandidate(id: String): ImprovementCandidate? =
        candidateDao.getById(id)?.toDomain()

    override suspend fun upsertCandidate(candidate: ImprovementCandidate) =
        candidateDao.upsert(candidate.toEntity())

    override suspend fun deleteCandidate(id: String) =
        candidateDao.deleteById(id)

    override fun observeReliabilitySnapshots(limit: Int): Flow<List<ReliabilitySnapshot>> =
        snapshotDao.observeRecent(limit).map { rows -> rows.map { it.toDomain() } }

    override suspend fun getLatestSnapshot(): ReliabilitySnapshot? =
        snapshotDao.getLatest()?.toDomain()

    override suspend fun recordSnapshot(snapshot: ReliabilitySnapshot) {
        snapshotDao.upsert(snapshot.toEntity())
        snapshotDao.pruneOlderThanCount(30)
    }

    override suspend fun clearAll() {
        candidateDao.clearAll()
        snapshotDao.clearAll()
    }

    private fun ImprovementCandidateEntity.toDomain() = ImprovementCandidate(
        id = id,
        title = title,
        rationale = rationale,
        category = ImprovementCategory.fromStorageName(category),
        targetKey = targetKey,
        proposedValue = proposedValue,
        expectedBenefit = expectedBenefit,
        status = ImprovementStatus.fromStorageName(status),
        baselineScore = baselineScore,
        requiresUserConfirmation = requiresUserConfirmation,
        statusNote = statusNote,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun ImprovementCandidate.toEntity() = ImprovementCandidateEntity(
        id = id,
        title = title,
        rationale = rationale,
        category = category.name,
        targetKey = targetKey,
        proposedValue = proposedValue,
        expectedBenefit = expectedBenefit,
        status = status.name,
        baselineScore = baselineScore,
        requiresUserConfirmation = requiresUserConfirmation,
        statusNote = statusNote,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun ReliabilitySnapshotEntity.toDomain() = ReliabilitySnapshot(
        id = id,
        overallScore = overallScore,
        agentSuccessRate = agentSuccessRate,
        retryRate = retryRate,
        replanRate = replanRate,
        toolHealthAverage = toolHealthAverage,
        scheduleSuccessRate = scheduleSuccessRate,
        totalRunsEvaluated = totalRunsEvaluated,
        totalToolAttempts = totalToolAttempts,
        summary = summary,
        capturedAt = capturedAt
    )

    private fun ReliabilitySnapshot.toEntity() = ReliabilitySnapshotEntity(
        id = id,
        overallScore = overallScore,
        agentSuccessRate = agentSuccessRate,
        retryRate = retryRate,
        replanRate = replanRate,
        toolHealthAverage = toolHealthAverage,
        scheduleSuccessRate = scheduleSuccessRate,
        totalRunsEvaluated = totalRunsEvaluated,
        totalToolAttempts = totalToolAttempts,
        summary = summary,
        capturedAt = capturedAt
    )
}
