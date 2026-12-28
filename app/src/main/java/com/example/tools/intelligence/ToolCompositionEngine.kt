package com.example.tools.intelligence

import com.example.domain.model.ToolCompositionResult
import com.example.domain.model.ToolCompositionStep
import com.example.domain.model.ToolCompositionStepResult
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.security.SecretRedactor
import com.example.tools.ToolExecutionEngine

/**
 * Executes ordered multi-tool pipelines cleanly through ToolExecutionEngine.
 * Passes safe previous step outputs into bounded placeholders ({{prev.summary}}, {{prev.<key>}}),
 * interprets each outcome, and stops immediately on permission/confirmation/policy/fatal errors.
 */
class ToolCompositionEngine(
    private val toolExecutionEngine: ToolExecutionEngine,
    private val dispatchGateway: com.example.agent.control.ExecutionDispatchGateway? = null
) {

    suspend fun executeChain(
        steps: List<ToolCompositionStep>,
        baseContext: ToolExecutionContext,
        userConfirmed: Boolean = baseContext.userConfirmed
    ): ToolCompositionResult {
        if (steps.isEmpty()) {
            return ToolCompositionResult(
                success = false,
                completedSteps = 0,
                totalSteps = 0,
                stepResults = emptyList(),
                haltedReason = "No composition steps provided.",
                summary = "Tool chain was empty."
            )
        }

        val stepResults = mutableListOf<ToolCompositionStepResult>()
        var prevResult: ToolExecutionResult.Succeeded? = null

        steps.forEachIndexed { index, step ->
            val resolvedArgs = resolvePlaceholders(step.arguments, prevResult)
            val request = ToolExecutionRequest(
                toolId = step.toolId,
                parameters = resolvedArgs,
                requestedByConversationId = baseContext.conversationId,
                userConfirmed = userConfirmed,
                context = baseContext.copy(stepIndex = index, userConfirmed = userConfirmed)
            )
            val result = if (dispatchGateway != null) {
                dispatchGateway.dispatchToolAction(
                    request = request,
                    sourceTag = com.example.agent.control.ExecutionDispatchGateway.SOURCE_TOOL_COMPOSITION,
                    stepId = "comp_${index}_${step.toolId}",
                    objective = "Composed tool step ${step.toolId}"
                )
            } else {
                toolExecutionEngine.execute(request)
            }
            val interpreted = ToolResultInterpreter.interpret(step.toolId, result)
            stepResults += ToolCompositionStepResult(
                stepIndex = index,
                toolId = step.toolId,
                arguments = resolvedArgs,
                result = result,
                interpretedOutcome = interpreted
            )

            if (result is ToolExecutionResult.Succeeded) {
                prevResult = result
            } else if (step.stopOnFailure || result is ToolExecutionResult.NeedsConfirmation ||
                result is ToolExecutionResult.MissingPermission || result is ToolExecutionResult.Denied ||
                result is ToolExecutionResult.Cancelled
            ) {
                return ToolCompositionResult(
                    success = false,
                    completedSteps = stepResults.count { it.result is ToolExecutionResult.Succeeded },
                    totalSteps = steps.size,
                    stepResults = stepResults,
                    haltedAtStepIndex = index,
                    haltedReason = interpreted.redactedSummary,
                    summary = "Stopped at step ${index + 1}/${steps.size} (${step.toolId}): ${interpreted.redactedSummary}"
                )
            }
        }

        val completed = stepResults.count { it.result is ToolExecutionResult.Succeeded }
        val finalSummary = stepResults.lastOrNull()?.interpretedOutcome?.redactedSummary ?: "Chain completed."
        return ToolCompositionResult(
            success = completed == steps.size,
            completedSteps = completed,
            totalSteps = steps.size,
            stepResults = stepResults,
            summary = "Completed $completed/${steps.size} chained tool steps. Final: $finalSummary"
        )
    }

    internal fun resolvePlaceholders(
        rawArgs: Map<String, String>,
        prev: ToolExecutionResult.Succeeded?
    ): Map<String, String> {
        if (prev == null) return rawArgs
        return rawArgs.mapValues { (_, value) ->
            var updated = value
            if (updated.contains("{{prev.summary}}")) {
                updated = updated.replace("{{prev.summary}}", SecretRedactor.redact(prev.summary.take(1500)))
            }
            PLACEHOLDER_REGEX.replace(updated) { match ->
                val key = match.groupValues[1]
                SecretRedactor.redact(prev.output[key].orEmpty().take(1500))
            }
        }
    }

    companion object {
        private val PLACEHOLDER_REGEX = Regex("""\{\{prev\.([a-zA-Z0-9_]+)\}\}""")
    }
}
