package com.example.agent

import com.example.domain.model.AgentFinalReport
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AgentVerificationStatus

/**
 * Verifies actual execution evidence against the original goal and completion criteria.
 * Never treats AI narration as proof that an action succeeded.
 */
object AgentResultVerifier {

    enum class CriterionEvaluation {
        SATISFIED,
        FAILED,
        UNVERIFIABLE
    }

    fun interface CriterionEvaluator {
        fun evaluate(criterion: String, steps: List<AgentPlanStep>): CriterionEvaluation
    }

    fun verify(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        criterionEvaluators: Map<String, CriterionEvaluator> = emptyMap()
    ): AgentVerificationReport {
        if (steps.isEmpty()) {
            return AgentVerificationReport(
                status = AgentVerificationStatus.UNVERIFIABLE,
                summary = "No executable steps were recorded to verify the goal.",
                criteriaResults = run.completionCriteria.associateWith { false },
                completedStepIds = emptyList(),
                failedStepIds = emptyList(),
                remainingStepIds = emptyList(),
                unverifiedStepIds = emptyList()
            )
        }

        val completed = steps.filter { it.status == AgentStepStatus.COMPLETED }
        val completedWithEvidence = completed.filter {
            !it.resultSummary.isNullOrBlank() || it.resultEvidence.isNotEmpty()
        }
        val unverifiedCompleted = completed.filter {
            it.resultSummary.isNullOrBlank() && it.resultEvidence.isEmpty()
        }
        val failed = steps.filter { it.status == AgentStepStatus.FAILED }
        val remaining = steps.filter {
            it.status in setOf(
                AgentStepStatus.PENDING,
                AgentStepStatus.WAITING_FOR_APPROVAL,
                AgentStepStatus.RUNNING,
                AgentStepStatus.RETRYING,
                AgentStepStatus.UNCERTAIN_AFTER_RESTART
            )
        }
        val uncertainSteps = steps.filter {
            it.status == AgentStepStatus.UNCERTAIN_AFTER_RESTART ||
                it.resultEvidence["cp_verification_state"]?.equals("UNCERTAIN", ignoreCase = true) == true
        }

        val allCompleted = completed.size == steps.size
        val hasFailuresOrRemaining = failed.isNotEmpty() || remaining.isNotEmpty()

        val verifiedCompleted = completedWithEvidence.filter { step ->
            val cpVer = step.resultEvidence["cp_verification_state"]?.uppercase()
            step.verificationStatus != AgentVerificationStatus.COMPLETED_UNVERIFIED &&
                step.verificationStatus != AgentVerificationStatus.UNVERIFIED &&
                step.verificationStatus != AgentVerificationStatus.UNVERIFIABLE &&
                step.verificationStatus != AgentVerificationStatus.WAITING_FOR_USER_INTERACTION &&
                step.verificationStatus != AgentVerificationStatus.FAILED &&
                (cpVer == null || cpVer == "VERIFIED")
        }

        val typedCriteriaResults: Map<String, CriterionEvaluation> = run.completionCriteria.associateWith { criterion ->
            val evaluator = criterionEvaluators[criterion]
            when {
                evaluator != null -> evaluator.evaluate(criterion, steps)
                completedWithEvidence.isEmpty() -> CriterionEvaluation.FAILED
                uncertainSteps.isNotEmpty() -> CriterionEvaluation.UNVERIFIABLE
                criterionEvaluators.isNotEmpty() -> CriterionEvaluation.UNVERIFIABLE
                allCompleted && unverifiedCompleted.isEmpty() && verifiedCompleted.size == completed.size ->
                    CriterionEvaluation.SATISFIED
                allCompleted && unverifiedCompleted.isEmpty() -> CriterionEvaluation.UNVERIFIABLE
                else -> {
                    val tokens = AgentContextManager.extractKeywords(criterion)
                    val matchedVerified = verifiedCompleted.any { step ->
                        val stepText = "${step.toolId} ${step.description} ${step.resultSummary.orEmpty()}"
                        val stepTokens = AgentContextManager.extractKeywords(stepText)
                        tokens.isNotEmpty() && tokens.intersect(stepTokens).isNotEmpty()
                    }
                    if (matchedVerified) CriterionEvaluation.SATISFIED else CriterionEvaluation.UNVERIFIABLE
                }
            }
        }
        val criteriaMap = typedCriteriaResults.mapValues { it.value == CriterionEvaluation.SATISFIED }
        val hasFailedCriterion = typedCriteriaResults.values.any { it == CriterionEvaluation.FAILED }
        val hasUnverifiableCriterion = typedCriteriaResults.values.any { it == CriterionEvaluation.UNVERIFIABLE }

        val waitingForUserSteps = completedWithEvidence.filter {
            it.verificationStatus == AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
        }
        val completedUnverifiedByStep = completedWithEvidence.filter { step ->
            val cpVer = step.resultEvidence["cp_verification_state"]?.uppercase()
            step.verificationStatus == AgentVerificationStatus.COMPLETED_UNVERIFIED ||
                step.verificationStatus == AgentVerificationStatus.UNVERIFIED ||
                step.verificationStatus == AgentVerificationStatus.UNVERIFIABLE ||
                (cpVer != null && cpVer != "VERIFIED")
        }
        val allFailedNeedPermission = failed.isNotEmpty() && failed.all {
            it.verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION
        }
        val allFailedUnsupported = failed.isNotEmpty() && failed.all {
            it.verificationStatus == AgentVerificationStatus.UNSUPPORTED
        }

        val status = when {
            uncertainSteps.isNotEmpty() && failed.isEmpty() -> AgentVerificationStatus.UNVERIFIABLE
            unverifiedCompleted.isNotEmpty() && !hasFailuresOrRemaining -> AgentVerificationStatus.UNVERIFIABLE
            allCompleted && waitingForUserSteps.isNotEmpty() ->
                AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
            allCompleted && completedUnverifiedByStep.isNotEmpty() ->
                AgentVerificationStatus.COMPLETED_UNVERIFIED
            allCompleted && hasFailedCriterion -> AgentVerificationStatus.FAILED
            allCompleted && hasUnverifiableCriterion -> AgentVerificationStatus.UNVERIFIABLE
            allCompleted && criteriaMap.values.all { it } ->
                AgentVerificationStatus.VERIFIED_SUCCESS
            completedWithEvidence.isNotEmpty() && hasFailuresOrRemaining -> AgentVerificationStatus.PARTIAL
            completedWithEvidence.isNotEmpty() -> AgentVerificationStatus.PARTIAL
            allFailedNeedPermission -> AgentVerificationStatus.WAITING_FOR_PERMISSION
            allFailedUnsupported -> AgentVerificationStatus.UNSUPPORTED
            failed.isNotEmpty() -> AgentVerificationStatus.FAILED
            else -> AgentVerificationStatus.UNVERIFIABLE
        }

        val summary = when (status) {
            AgentVerificationStatus.VERIFIED_SUCCESS ->
                "All ${completed.size}/${steps.size} steps completed with recorded tool evidence."
            AgentVerificationStatus.WAITING_FOR_USER_INTERACTION ->
                "All ${completed.size}/${steps.size} steps executed; ${waitingForUserSteps.size} require your confirmation or interaction in the opened app."
            AgentVerificationStatus.COMPLETED_UNVERIFIED ->
                "All ${completed.size}/${steps.size} steps executed; ${completedUnverifiedByStep.size} handed off or could not be independently verified."
            AgentVerificationStatus.PARTIAL ->
                "${completedWithEvidence.size}/${steps.size} steps completed; ${failed.size} failed, ${remaining.size} remaining."
            AgentVerificationStatus.FAILED ->
                "Goal not achieved: ${failed.size} step(s) failed and 0 steps completed with evidence."
            AgentVerificationStatus.UNVERIFIABLE ->
                "Outcome could not be verified from tool evidence (${unverifiedCompleted.size} missing output, ${remaining.size} incomplete)."
            AgentVerificationStatus.UNVERIFIED ->
                "Verification has not run yet."
            AgentVerificationStatus.WAITING_FOR_APPROVAL ->
                "Paused awaiting your approval before continuing."
            AgentVerificationStatus.WAITING_FOR_PERMISSION ->
                "Blocked awaiting required Android or Shizuku authorization."
            AgentVerificationStatus.UNSUPPORTED ->
                "Requested operation is unsupported in this Android environment."
            AgentVerificationStatus.CANCELLED ->
                "Run was cancelled before completion."
        }

        return AgentVerificationReport(
            status = status,
            summary = summary,
            criteriaResults = criteriaMap,
            completedStepIds = completedWithEvidence.map { it.stepId },
            failedStepIds = failed.map { it.stepId },
            remainingStepIds = remaining.map { it.stepId },
            unverifiedStepIds = (unverifiedCompleted + waitingForUserSteps + completedUnverifiedByStep)
                .distinctBy { it.stepId }
                .map { it.stepId }
        )
    }

    fun buildFinalReport(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        verification: AgentVerificationReport,
        finalState: AgentTaskState,
        limitations: List<String> = emptyList()
    ): AgentFinalReport {
        val accomplishments = steps
            .filter { it.status == AgentStepStatus.COMPLETED }
            .map { step ->
                val via = step.actualExecutionMethod?.let { " [via $it]" }.orEmpty()
                "${step.description}: ${step.resultSummary ?: "(no output recorded)"}$via"
            }
        val failures = steps
            .filter { it.status == AgentStepStatus.FAILED || it.status == AgentStepStatus.UNCERTAIN_AFTER_RESTART }
            .map { step ->
                val statusTag = step.verificationStatus.label
                "${step.description} ($statusTag): ${step.errorDetail ?: step.errorCategory?.label ?: step.status.label}"
            }
        val remaining = steps
            .filter { it.status in setOf(AgentStepStatus.PENDING, AgentStepStatus.WAITING_FOR_APPROVAL, AgentStepStatus.CANCELLED) }
            .map { "${it.description} (${it.status.label})" }

        return AgentFinalReport(
            runId = run.id,
            goal = run.goal,
            finalState = finalState,
            verificationStatus = verification.status,
            headline = "${finalState.label} (${verification.status.label}): ${verification.summary}",
            accomplishments = accomplishments,
            failures = failures,
            remaining = remaining,
            limitations = limitations.ifEmpty {
                listOf("Results reflect only operations executed through NOVA's registered Android tools.")
            },
            retryCountTotal = steps.sumOf { it.retryCount },
            replanCount = run.budgetUsage.replansUsed
        )
    }
}
