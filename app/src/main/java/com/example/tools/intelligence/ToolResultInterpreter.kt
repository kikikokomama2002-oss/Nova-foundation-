package com.example.tools.intelligence

import com.example.domain.model.InterpretedToolOutcome
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolOutcomeCategory
import com.example.security.SecretRedactor

/**
 * Interprets raw ToolExecutionResult values into structured outcome categories,
 * distinguishing user cancellations/confirmations from genuine tool failures.
 */
object ToolResultInterpreter {

    fun interpret(toolId: String, result: ToolExecutionResult): InterpretedToolOutcome {
        return when (result) {
            is ToolExecutionResult.Succeeded -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.VERIFIED_SUCCESS,
                shouldRetry = false,
                shouldTriggerFallback = false,
                suggestedNextStep = null,
                redactedSummary = SecretRedactor.redact(result.summary),
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.NeedsConfirmation -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.REQUIRES_CONFIRMATION,
                shouldRetry = false,
                shouldTriggerFallback = false,
                suggestedNextStep = "Request explicit user approval for $toolId.",
                redactedSummary = SecretRedactor.redact(result.reason),
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.MissingPermission -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.MISSING_PERMISSION,
                shouldRetry = false,
                shouldTriggerFallback = true,
                suggestedNextStep = "Guide user to grant ${result.missingPermissionIds.joinToString(", ")} or switch to fallback tool.",
                redactedSummary = SecretRedactor.redact(result.detail),
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.Cancelled -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.CANCELLED,
                shouldRetry = false,
                shouldTriggerFallback = false,
                suggestedNextStep = "Stopped per user cancellation.",
                redactedSummary = SecretRedactor.redact(result.reason),
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.TimedOut -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.TRANSIENT_FAILURE,
                shouldRetry = true,
                shouldTriggerFallback = true,
                suggestedNextStep = "Retry once or try fallback tool.",
                redactedSummary = "Timed out after ${result.timeoutMs} ms.",
                countsTowardHealthFailure = true
            )

            is ToolExecutionResult.Denied -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.UNSUPPORTED_OR_RESTRICTED,
                shouldRetry = false,
                shouldTriggerFallback = true,
                suggestedNextStep = "Use permitted alternative tool.",
                redactedSummary = SecretRedactor.redact(result.reason),
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.NotImplemented -> InterpretedToolOutcome(
                toolId = toolId,
                category = ToolOutcomeCategory.UNSUPPORTED_OR_RESTRICTED,
                shouldRetry = false,
                shouldTriggerFallback = true,
                suggestedNextStep = "Select an operational tool.",
                redactedSummary = "Tool $toolId unavailable (${result.targetPhase}).",
                countsTowardHealthFailure = false
            )

            is ToolExecutionResult.Failed -> {
                val transient = result.errorType == ToolErrorType.TIMEOUT ||
                    result.errorType == ToolErrorType.EXECUTION_FAILED
                val permOrUnsupported = result.errorType == ToolErrorType.PERMISSION_DENIED ||
                    result.errorType == ToolErrorType.UNSUPPORTED_OPERATION
                val category = when {
                    permOrUnsupported -> ToolOutcomeCategory.UNSUPPORTED_OR_RESTRICTED
                    transient -> ToolOutcomeCategory.TRANSIENT_FAILURE
                    else -> ToolOutcomeCategory.NON_RETRYABLE_ERROR
                }
                val countsHealth = result.errorType == ToolErrorType.EXECUTION_FAILED ||
                    result.errorType == ToolErrorType.TIMEOUT
                InterpretedToolOutcome(
                    toolId = toolId,
                    category = category,
                    shouldRetry = transient,
                    shouldTriggerFallback = true,
                    suggestedNextStep = when (result.errorType) {
                        ToolErrorType.INVALID_ARGUMENTS -> "Fix arguments before re-running $toolId."
                        ToolErrorType.TARGET_NOT_FOUND -> "Inspect targets first or verify item name."
                        else -> "Consider fallback tool if repeated."
                    },
                    redactedSummary = SecretRedactor.redact(result.error),
                    countsTowardHealthFailure = countsHealth
                )
            }
        }
    }
}
