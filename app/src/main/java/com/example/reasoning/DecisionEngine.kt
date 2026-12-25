package com.example.reasoning

import com.example.agent.AgentBudgetManager
import com.example.agent.AgentErrorClassifier
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentBudgetUsage
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AmbiguitySeverity
import com.example.domain.model.ChatMessage
import com.example.domain.model.DecisionAssessment
import com.example.domain.model.DecisionConfidenceLevel
import com.example.domain.model.MemoryRecord
import com.example.domain.model.StepEvaluationDecision
import com.example.domain.model.StepOutcomeEvaluation
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionResult
import com.example.tools.CommandPlanner

/**
 * Coordinates Phase 6 goal understanding, bounded context assembly, multi-strategy selection,
 * calibrated confidence estimation, and step-by-step execution outcome evaluation.
 */
class DecisionEngine(
    private val contextBuilder: ReasoningContextBuilder = ReasoningContextBuilder(),
    private val strategyEvaluator: StrategyEvaluator = StrategyEvaluator()
) {

    fun assessGoal(
        goal: String,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState> = emptyList(),
        memories: List<MemoryRecord> = emptyList(),
        hasAiProviderKey: Boolean = false,
        providerSignature: String = "default",
        recentMessages: List<ChatMessage> = emptyList(),
        toolReliabilityScores: Map<String, Int> = emptyMap(),
        useCache: Boolean = true
    ): DecisionAssessment {
        val permSignature = permissions.joinToString(",") { "${it.type.id}:${it.status.name}" }
        val memorySignature = memories.filter { !it.isDemoData }.joinToString(",") { "${it.id}:${it.updatedAt}" }
        val cacheKey = contextBuilder.buildCacheKey(
            goal = goal,
            providerSignature = "$providerSignature:$hasAiProviderKey",
            toolIds = tools.map { it.id },
            permissionSignature = permSignature,
            memorySignature = memorySignature
        )

        if (useCache) {
            contextBuilder.getCachedAssessment(cacheKey)?.let { cached ->
                return cached
            }
        }

        val structuredGoal = GoalUnderstandingEngine.analyze(
            rawGoal = goal,
            tools = tools,
            permissions = permissions,
            memories = memories
        )

        // Build compact redacted snapshot for trace/context readiness
        contextBuilder.buildSnapshot(
            structuredGoal = structuredGoal,
            memories = memories,
            tools = tools,
            permissions = permissions,
            recentMessages = recentMessages
        )

        val (evaluatedStrategies, skippedDeliberation) = strategyEvaluator.generateAndEvaluate(
            goal = structuredGoal,
            tools = tools,
            permissions = permissions,
            memories = memories,
            hasAiProviderKey = hasAiProviderKey,
            toolReliabilityScores = toolReliabilityScores
        )

        val bestEligible = evaluatedStrategies.firstOrNull { it.eligible }
        val (confidence, confidenceRationale) = DecisionConfidenceEstimator.estimateInitialConfidence(
            goal = structuredGoal,
            selectedStrategy = bestEligible
        )

        val shouldPauseClarification = structuredGoal.ambiguitySeverity == AmbiguitySeverity.HIGH_CLARIFICATION_NEEDED ||
            structuredGoal.conflictingInstructions.isNotEmpty() ||
            confidence == DecisionConfidenceLevel.AMBIGUOUS_NEEDS_CLARIFICATION

        val summary = buildString {
            append("${confidence.label}: ")
            if (bestEligible != null) {
                append("Selected \"${bestEligible.candidate.title}\" (score ${bestEligible.totalScore}/100")
                if (skippedDeliberation) append(", fast-path") else append(", ${evaluatedStrategies.size} evaluated")
                append("). ")
            } else {
                append("No eligible execution strategy found. ")
            }
            append(confidenceRationale)
        }.trim()

        val assessment = DecisionAssessment(
            structuredGoal = structuredGoal,
            selectedStrategy = bestEligible,
            evaluatedStrategies = evaluatedStrategies,
            confidenceLevel = confidence,
            confidenceRationale = confidenceRationale,
            shouldPauseForClarification = shouldPauseClarification,
            skippedDeliberation = skippedDeliberation,
            usedCachedReasoning = false,
            reasoningSummary = summary
        )

        if (useCache) {
            contextBuilder.putCachedAssessment(cacheKey, assessment)
        }
        return assessment
    }

    /**
     * Evaluates actual tool output after each execution step to decide:
     * CONTINUE, RETRY_STEP, REPLAN_WITH_ALTERNATIVE, PAUSE_FOR_APPROVAL,
     * PAUSE_FOR_CLARIFICATION, STOP_UNSUPPORTED, or COMPLETE_EARLY.
     */
    fun evaluateStepOutcome(
        run: AgentRun,
        executedStep: AgentPlanStep,
        result: ToolExecutionResult,
        allSteps: List<AgentPlanStep>,
        limits: AgentBudgetLimits = run.budgetLimits,
        usage: AgentBudgetUsage = run.budgetUsage
    ): StepOutcomeEvaluation {
        // Detect identical tool+arguments loops across previously completed or failed steps.
        val signature = "${executedStep.toolId}:${executedStep.arguments.entries.sortedBy { it.key }}"
        val priorSameSignatures = allSteps.count {
            it.stepId != executedStep.stepId &&
                it.status in setOf(AgentStepStatus.COMPLETED, AgentStepStatus.FAILED) &&
                "${it.toolId}:${it.arguments.entries.sortedBy { e -> e.key }}" == signature
        }
        val loopDetected = priorSameSignatures >= 2

        if (loopDetected && result !is ToolExecutionResult.Succeeded) {
            return StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = StepEvaluationDecision.STOP_UNSUPPORTED,
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                loopRiskDetected = true,
                rationale = "Loop guard triggered: ${executedStep.toolId} failed repeatedly with identical parameters.",
                confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
            )
        }

        return when (result) {
            is ToolExecutionResult.Succeeded -> {
                val hasSummary = result.summary.isNotBlank()
                val hasEvidence = result.output.keys.any { !it.startsWith("_") } || hasSummary
                val matchesExpected = matchesExpectedOutcome(executedStep.expectedResult, result)
                val remainingPending = allSteps.count {
                    it.stepId != executedStep.stepId && !it.status.isTerminal
                }

                when {
                    !hasEvidence -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.REPLAN_WITH_ALTERNATIVE,
                        goalAlignmentMet = false,
                        expectedVsActualMatch = false,
                        missingOrAmbiguousInfo = "Tool succeeded without verifiable output evidence.",
                        rationale = "Step reported completion without output data; evaluating alternative.",
                        confidenceLevel = DecisionConfidenceLevel.REASONABLE_WITH_GAPS
                    )
                    !matchesExpected && remainingPending > 0 -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.CONTINUE,
                        goalAlignmentMet = true,
                        expectedVsActualMatch = false,
                        missingOrAmbiguousInfo = "Output differs slightly from expected text; inspect in verification.",
                        rationale = "Tool succeeded with evidence; continuing to remaining $remainingPending step(s).",
                        confidenceLevel = DecisionConfidenceLevel.REASONABLE_WITH_GAPS
                    )
                    else -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.CONTINUE,
                        goalAlignmentMet = true,
                        expectedVsActualMatch = true,
                        rationale = "Step output verified against objective; continuing.",
                        confidenceLevel = DecisionConfidenceLevel.HIGH_CONFIDENCE
                    )
                }
            }

            is ToolExecutionResult.NeedsConfirmation -> StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = StepEvaluationDecision.PAUSE_FOR_APPROVAL,
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                rationale = result.reason,
                confidenceLevel = DecisionConfidenceLevel.HIGH_RISK_REQUIRES_APPROVAL
            )

            is ToolExecutionResult.MissingPermission -> StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = if (AgentBudgetManager.canReplan(usage.replansUsed, limits)) {
                    StepEvaluationDecision.REPLAN_WITH_ALTERNATIVE
                } else {
                    StepEvaluationDecision.STOP_UNSUPPORTED
                },
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                missingOrAmbiguousInfo = result.detail,
                rationale = "Required permission missing (${result.missingPermissionIds.joinToString(", ")}).",
                confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
            )

            is ToolExecutionResult.Denied -> StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = StepEvaluationDecision.STOP_UNSUPPORTED,
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                rationale = result.reason,
                confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
            )

            is ToolExecutionResult.NotImplemented -> StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = StepEvaluationDecision.STOP_UNSUPPORTED,
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                rationale = "Tool ${result.toolId} is not operational (${result.targetPhase}).",
                confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
            )

            is ToolExecutionResult.Cancelled -> StepOutcomeEvaluation(
                stepId = executedStep.stepId,
                decision = StepEvaluationDecision.STOP_UNSUPPORTED,
                goalAlignmentMet = false,
                expectedVsActualMatch = false,
                rationale = result.reason,
                confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
            )

            is ToolExecutionResult.TimedOut,
            is ToolExecutionResult.Failed -> {
                val classified = AgentErrorClassifier.classifyToolResult(result, attempt = executedStep.retryCount)
                val canRetry = classified.retryable &&
                    AgentBudgetManager.canRetryStep(executedStep.retryCount, executedStep.maxRetries, limits)
                val canReplan = classified.shouldReplan &&
                    !loopDetected &&
                    AgentBudgetManager.canReplan(usage.replansUsed, limits)

                when {
                    canRetry -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.RETRY_STEP,
                        goalAlignmentMet = false,
                        expectedVsActualMatch = false,
                        loopRiskDetected = loopDetected,
                        rationale = "Transient/recoverable failure (${classified.category.label}); retrying within budget.",
                        confidenceLevel = DecisionConfidenceLevel.REASONABLE_WITH_GAPS
                    )
                    canReplan -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.REPLAN_WITH_ALTERNATIVE,
                        goalAlignmentMet = false,
                        expectedVsActualMatch = false,
                        loopRiskDetected = loopDetected,
                        rationale = "Step failed (${classified.category.label}); attempting bounded replan.",
                        confidenceLevel = DecisionConfidenceLevel.REASONABLE_WITH_GAPS
                    )
                    else -> StepOutcomeEvaluation(
                        stepId = executedStep.stepId,
                        decision = StepEvaluationDecision.STOP_UNSUPPORTED,
                        goalAlignmentMet = false,
                        expectedVsActualMatch = false,
                        loopRiskDetected = loopDetected,
                        rationale = classified.message,
                        confidenceLevel = DecisionConfidenceLevel.UNSUPPORTED
                    )
                }
            }
        }
    }

    fun invalidateCache() {
        contextBuilder.invalidateCache()
    }

    private fun matchesExpectedOutcome(expected: String, result: ToolExecutionResult.Succeeded): Boolean {
        if (expected.isBlank()) return true
        val lowerSummary = result.summary.lowercase()
        val combined = "$lowerSummary ${result.output.values.joinToString(" ").lowercase()}"
        // Reject disguised error payloads inside Succeeded summaries
        if (lowerSummary.startsWith("error:") || lowerSummary.contains("failed unexpectedly")) {
            return false
        }
        return combined.isNotBlank()
    }

    companion object {
        fun createDefault(commandPlanner: CommandPlanner? = null): DecisionEngine =
            DecisionEngine(
                contextBuilder = ReasoningContextBuilder(),
                strategyEvaluator = StrategyEvaluator(commandPlanner)
            )
    }
}
