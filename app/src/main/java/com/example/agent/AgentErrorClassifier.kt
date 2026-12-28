package com.example.agent

import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AiChatError
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionResult

data class ClassifiedAgentError(
    val category: AgentErrorCategory,
    val message: String,
    val retryable: Boolean,
    val shouldReplan: Boolean,
    val recommendedBackoffMs: Long = 0L
)

/**
 * Structured error analyzer governing retry, backoff, replan, and hard-stop decisions.
 * Never retries invalid credentials, quota exhaustion, denied permissions, or cancellations.
 */
object AgentErrorClassifier {

    fun classifyAiError(error: AiChatError, attempt: Int = 0): ClassifiedAgentError {
        val category = when (error) {
            is AiChatError.MissingCredentials,
            is AiChatError.InvalidCredentials,
            is AiChatError.Unauthorized,
            is AiChatError.Forbidden -> AgentErrorCategory.INVALID_CREDENTIALS
            is AiChatError.BillingQuotaExceeded -> AgentErrorCategory.BILLING_QUOTA
            is AiChatError.RateLimited -> AgentErrorCategory.RATE_LIMIT
            is AiChatError.NetworkUnavailable,
            is AiChatError.DnsFailure,
            is AiChatError.NetworkError,
            is AiChatError.StreamingInterrupted,
            is AiChatError.ServerError -> AgentErrorCategory.TEMPORARY_NETWORK
            is AiChatError.Timeout,
            is AiChatError.RequestTimeout -> AgentErrorCategory.TIMEOUT
            is AiChatError.MalformedResponse,
            is AiChatError.EmptyStream,
            is AiChatError.InvalidRequest -> AgentErrorCategory.INVALID_PLAN_OR_ARGS
            is AiChatError.UnsupportedProvider -> AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION
            is AiChatError.Cancelled -> AgentErrorCategory.USER_CANCELLED
            is AiChatError.TlsFailure,
            is AiChatError.InsecureEndpoint -> AgentErrorCategory.UNKNOWN
            is AiChatError.ModelNotFound -> AgentErrorCategory.INVALID_PLAN_OR_ARGS
            is AiChatError.ProviderSpecificError -> if (error.retryable) {
                AgentErrorCategory.TEMPORARY_NETWORK
            } else {
                AgentErrorCategory.UNKNOWN
            }
        }
        val retryable = error.isRetryable && category.isRetryableByPolicy
        return ClassifiedAgentError(
            category = category,
            message = error.userMessage,
            retryable = retryable,
            shouldReplan = false,
            recommendedBackoffMs = if (retryable) computeBackoffMs(attempt) else 0L
        )
    }

    fun classifyToolResult(
        result: ToolExecutionResult,
        attempt: Int = 0,
        isFinalCommit: Boolean = false
    ): ClassifiedAgentError {
        return when (result) {
            is ToolExecutionResult.MissingPermission -> ClassifiedAgentError(
                category = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                message = result.detail,
                retryable = false,
                shouldReplan = false
            )
            is ToolExecutionResult.Denied -> ClassifiedAgentError(
                category = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                message = result.reason,
                retryable = false,
                shouldReplan = false
            )
            is ToolExecutionResult.NotImplemented -> ClassifiedAgentError(
                category = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                message = "Tool \"${result.toolId}\" is not available (${result.targetPhase}).",
                retryable = false,
                shouldReplan = false
            )
            is ToolExecutionResult.TimedOut -> ClassifiedAgentError(
                category = AgentErrorCategory.TIMEOUT,
                message = if (isFinalCommit) {
                    "Timed out after ${result.timeoutMs} ms during final commit; outcome is uncertain and was not retried."
                } else {
                    "Timed out after ${result.timeoutMs} ms."
                },
                retryable = !isFinalCommit,
                shouldReplan = false,
                recommendedBackoffMs = if (!isFinalCommit) computeBackoffMs(attempt) else 0L
            )
            is ToolExecutionResult.Cancelled -> ClassifiedAgentError(
                category = AgentErrorCategory.USER_CANCELLED,
                message = result.reason,
                retryable = false,
                shouldReplan = false
            )
            is ToolExecutionResult.Failed -> {
                val category = when (result.errorType) {
                    ToolErrorType.UNKNOWN_TOOL,
                    ToolErrorType.INVALID_ARGUMENTS -> AgentErrorCategory.INVALID_PLAN_OR_ARGS
                    ToolErrorType.PERMISSION_DENIED,
                    ToolErrorType.UNSUPPORTED_OPERATION -> AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION
                    ToolErrorType.TARGET_NOT_FOUND -> AgentErrorCategory.UNEXPECTED_RESULT
                    ToolErrorType.CONFIRMATION_REQUIRED -> AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION
                    ToolErrorType.TIMEOUT -> AgentErrorCategory.TIMEOUT
                    ToolErrorType.CANCELLED -> AgentErrorCategory.USER_CANCELLED
                    ToolErrorType.EXECUTION_FAILED -> AgentErrorCategory.TOOL_FAILURE
                }
                val retryable = if (isFinalCommit) {
                    false
                } else {
                    category == AgentErrorCategory.TIMEOUT ||
                        (category == AgentErrorCategory.TOOL_FAILURE && attempt < 1)
                }
                val shouldReplan = !isFinalCommit && (
                    category == AgentErrorCategory.UNEXPECTED_RESULT ||
                        category == AgentErrorCategory.INVALID_PLAN_OR_ARGS
                    )
                ClassifiedAgentError(
                    category = category,
                    message = result.error,
                    retryable = retryable,
                    shouldReplan = shouldReplan,
                    recommendedBackoffMs = if (retryable) computeBackoffMs(attempt) else 0L
                )
            }
            is ToolExecutionResult.NeedsConfirmation -> ClassifiedAgentError(
                category = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                message = result.reason,
                retryable = false,
                shouldReplan = false
            )
            is ToolExecutionResult.Succeeded -> ClassifiedAgentError(
                category = AgentErrorCategory.UNKNOWN,
                message = result.summary,
                retryable = false,
                shouldReplan = false
            )
        }
    }

    /**
     * Bounded exponential backoff (max 4s) for retryable transient errors.
     */
    fun computeBackoffMs(attempt: Int): Long {
        val clamped = attempt.coerceIn(0, 4)
        return (500L * (1L shl clamped)).coerceAtMost(4_000L)
    }
}
