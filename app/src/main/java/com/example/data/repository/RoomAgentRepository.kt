package com.example.data.repository

import com.example.data.local.AgentEventDao
import com.example.data.local.AgentEventEntity
import com.example.data.local.AgentRunDao
import com.example.data.local.AgentRunEntity
import com.example.data.local.AgentStepDao
import com.example.data.local.AgentStepEntity
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderType
import com.example.domain.model.DecisionConfidenceLevel
import com.example.domain.model.ToolRiskLevel
import com.example.domain.repository.AgentRepository
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

class RoomAgentRepository(
    private val runDao: AgentRunDao,
    private val stepDao: AgentStepDao,
    private val eventDao: AgentEventDao
) : AgentRepository {

    override fun observeRuns(): Flow<List<AgentRun>> =
        runDao.observeRuns().map { list -> list.map { it.toDomain() } }

    override fun observeRun(runId: String): Flow<AgentRun?> =
        runDao.observeRun(runId).map { it?.toDomain() }

    override fun observeSteps(runId: String): Flow<List<AgentPlanStep>> =
        stepDao.observeSteps(runId).map { list -> list.map { it.toDomain() } }

    override fun observeEvents(runId: String): Flow<List<AgentEventRecord>> =
        eventDao.observeEvents(runId).map { list -> list.map { it.toDomain() } }

    override suspend fun getRun(runId: String): AgentRun? = runDao.getRun(runId)?.toDomain()

    override suspend fun getSteps(runId: String): List<AgentPlanStep> =
        stepDao.getSteps(runId).map { it.toDomain() }

    override suspend fun getEvents(runId: String): List<AgentEventRecord> =
        eventDao.getEvents(runId).map { it.toDomain() }

    override suspend fun upsertRun(run: AgentRun) {
        runDao.upsertRun(run.toEntity())
    }

    override suspend fun upsertStep(step: AgentPlanStep) {
        stepDao.upsertStep(step.toEntity())
    }

    override suspend fun upsertSteps(steps: List<AgentPlanStep>) {
        if (steps.isEmpty()) return
        stepDao.upsertSteps(steps.map { it.toEntity() })
    }

    override suspend fun replaceSteps(runId: String, steps: List<AgentPlanStep>) {
        stepDao.replaceSteps(runId, steps.map { it.toEntity() })
    }

    override suspend fun appendEvent(event: AgentEventRecord) {
        eventDao.insertEvent(
            AgentEventEntity(
                id = event.id,
                runId = event.runId,
                eventType = event.eventType,
                message = SecretRedactor.redact(event.message),
                detail = event.detail?.let { SecretRedactor.redact(it) },
                timestamp = event.timestamp
            )
        )
    }

    override suspend fun recoverInterruptedRuns(): Int {
        val now = System.currentTimeMillis()
        stepDao.markInFlightStepsUncertain(
            "Interrupted by app restart before completion was confirmed. Review before retrying."
        )
        return runDao.recoverInterruptedRuns(
            reason = "Paused safely after app restart. Review uncertain steps before resuming.",
            updatedAt = now
        )
    }

    override suspend fun deleteRun(runId: String) {
        runDao.deleteById(runId)
    }

    override suspend fun clearAll() {
        eventDao.clearAll()
        stepDao.clearAll()
        runDao.clearAll()
    }

    private fun AgentRunEntity.toDomain(): AgentRun = AgentRun(
        id = id,
        goal = goal,
        state = AgentTaskState.fromStorageName(state),
        planVersion = planVersion,
        planRationale = planRationale,
        completionCriteria = decodeStringList(completionCriteriaJson),
        currentStepIndex = currentStepIndex,
        budgetLimits = AgentBudgetLimits(
            maxPlanSteps = maxPlanSteps,
            maxIterations = maxIterations,
            maxRetriesPerStep = maxRetriesPerStep,
            maxReplans = maxReplans,
            maxDurationMs = maxDurationMs,
            maxAiRequests = maxAiRequests,
            maxTotalTokens = maxTotalTokens,
            maxEstimatedCostUsd = maxEstimatedCostUsd
        ),
        budgetUsage = AgentBudgetUsage(
            iterationsUsed = iterationsUsed,
            replansUsed = replansUsed,
            aiRequestsUsed = aiRequestsUsed,
            tokensUsed = tokensUsed,
            estimatedCostUsd = estimatedCostUsd,
            elapsedMs = elapsedMs
        ),
        providerType = providerType?.let { AiProviderType.fromStorageName(it) },
        modelId = modelId,
        verificationStatus = AgentVerificationStatus.fromStorageName(verificationStatus),
        finalReportSummary = finalReportSummary,
        stopReason = stopReason,
        sourceConversationId = sourceConversationId,
        recoveredAfterRestart = recoveredAfterRestart,
        confidenceLevel = DecisionConfidenceLevel.fromStorageName(confidenceLevel),
        reasoningSummary = reasoningSummary,
        clarificationQuestion = clarificationQuestion,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun AgentRun.toEntity(): AgentRunEntity = AgentRunEntity(
        id = id,
        goal = SecretRedactor.redact(goal),
        state = state.name,
        planVersion = planVersion,
        planRationale = SecretRedactor.redact(planRationale),
        completionCriteriaJson = encodeStringList(completionCriteria),
        currentStepIndex = currentStepIndex,
        maxPlanSteps = budgetLimits.maxPlanSteps,
        maxIterations = budgetLimits.maxIterations,
        maxRetriesPerStep = budgetLimits.maxRetriesPerStep,
        maxReplans = budgetLimits.maxReplans,
        maxDurationMs = budgetLimits.maxDurationMs,
        maxAiRequests = budgetLimits.maxAiRequests,
        maxTotalTokens = budgetLimits.maxTotalTokens,
        maxEstimatedCostUsd = budgetLimits.maxEstimatedCostUsd,
        iterationsUsed = budgetUsage.iterationsUsed,
        replansUsed = budgetUsage.replansUsed,
        aiRequestsUsed = budgetUsage.aiRequestsUsed,
        tokensUsed = budgetUsage.tokensUsed,
        estimatedCostUsd = budgetUsage.estimatedCostUsd,
        elapsedMs = budgetUsage.elapsedMs,
        providerType = providerType?.name,
        modelId = modelId,
        verificationStatus = verificationStatus.name,
        finalReportSummary = finalReportSummary?.let { SecretRedactor.redact(it) },
        stopReason = stopReason?.let { SecretRedactor.redact(it) },
        sourceConversationId = sourceConversationId,
        recoveredAfterRestart = recoveredAfterRestart,
        confidenceLevel = confidenceLevel?.name,
        reasoningSummary = reasoningSummary?.let { SecretRedactor.redact(it) },
        clarificationQuestion = clarificationQuestion?.let { SecretRedactor.redact(it) },
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    private fun AgentStepEntity.toDomain(): AgentPlanStep = AgentPlanStep(
        stepId = stepId,
        runId = runId,
        orderIndex = orderIndex,
        description = description,
        objective = objective,
        toolId = toolId,
        arguments = decodeStringMap(argumentsJson),
        dependsOn = decodeStringList(dependsOnJson),
        expectedResult = expectedResult,
        riskLevel = runCatching { ToolRiskLevel.valueOf(riskLevel) }.getOrDefault(ToolRiskLevel.LOW),
        approvalStatus = AgentApprovalStatus.fromStorageName(approvalStatus),
        status = AgentStepStatus.fromStorageName(status),
        retryCount = retryCount,
        maxRetries = maxRetries,
        resultSummary = resultSummary,
        resultEvidence = decodeStringMap(resultEvidenceJson),
        errorCategory = AgentErrorCategory.fromStorageName(errorCategory),
        errorDetail = errorDetail,
        verificationStatus = AgentVerificationStatus.fromStorageName(verificationStatus),
        startedAt = startedAt,
        finishedAt = finishedAt,
        planVersion = planVersion
    )

    private fun AgentPlanStep.toEntity(): AgentStepEntity = AgentStepEntity(
        stepId = stepId,
        runId = runId,
        orderIndex = orderIndex,
        description = SecretRedactor.redact(description),
        objective = SecretRedactor.redact(objective),
        toolId = toolId,
        argumentsJson = encodeStringMap(arguments.mapValues { SecretRedactor.redact(it.value) }),
        dependsOnJson = encodeStringList(dependsOn),
        expectedResult = SecretRedactor.redact(expectedResult),
        riskLevel = riskLevel.name,
        approvalStatus = approvalStatus.name,
        status = status.name,
        retryCount = retryCount,
        maxRetries = maxRetries,
        resultSummary = resultSummary?.let { SecretRedactor.redact(it) },
        resultEvidenceJson = encodeStringMap(resultEvidence.mapValues { SecretRedactor.redact(it.value) }),
        errorCategory = errorCategory?.name,
        errorDetail = errorDetail?.let { SecretRedactor.redact(it) },
        verificationStatus = verificationStatus.name,
        startedAt = startedAt,
        finishedAt = finishedAt,
        planVersion = planVersion
    )

    private fun AgentEventEntity.toDomain(): AgentEventRecord = AgentEventRecord(
        id = id,
        runId = runId,
        eventType = eventType,
        message = message,
        detail = detail,
        timestamp = timestamp
    )

    companion object {
        fun encodeStringList(items: List<String>): String {
            val arr = JSONArray()
            items.forEach { arr.put(it) }
            return arr.toString()
        }

        fun decodeStringList(raw: String): List<String> = runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "")
                    if (v.isNotEmpty()) add(v)
                }
            }
        }.getOrDefault(emptyList())

        fun encodeStringMap(map: Map<String, String>): String {
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, v) }
            return obj.toString()
        }

        fun decodeStringMap(raw: String): Map<String, String> = runCatching {
            val obj = JSONObject(raw)
            val map = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k, "")
            }
            map
        }.getOrDefault(emptyMap())
    }
}
