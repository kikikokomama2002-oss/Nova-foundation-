package com.example.agent.control

import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.tools.ToolExecutionEngine

/**
 * Grounds and dispatches exactly one admitted action via existing NOVA backends.
 * Separates action dispatch outcome from verified application state change.
 */
interface AndroidAgentMotor {
    suspend fun dispatch(
        proposal: ControlPlaneProposal,
        observation: AndroidAgentObservation?,
        executionContext: ToolExecutionContext
    ): MotorDispatchResult

    suspend fun releaseHeldInputs() {}
}

/**
 * Production AndroidAgentMotor delegating to NOVA's existing ToolExecutionEngine
 * (which already wraps CrossAppExecutionEngine, AccessibilityUiAutomationBridge,
 * ShizukuEnhancedBridge, SAF, and native Android tools).
 */
class NovaToolEngineMotor(
    private val toolExecutionEngine: ToolExecutionEngine,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) : AndroidAgentMotor {

    override suspend fun dispatch(
        proposal: ControlPlaneProposal,
        observation: AndroidAgentObservation?,
        executionContext: ToolExecutionContext
    ): MotorDispatchResult {
        val request = ToolExecutionRequest(
            toolId = proposal.toolId,
            parameters = proposal.arguments,
            requestedByConversationId = executionContext.conversationId,
            userConfirmed = executionContext.userConfirmed,
            context = executionContext
        )

        val result = toolExecutionEngine.execute(request)
        return resultToDispatch(proposal, observation, result, clockFn())
    }

    companion object {
        fun resultToDispatch(
            proposal: ControlPlaneProposal,
            observation: AndroidAgentObservation?,
            result: ToolExecutionResult,
            nowMs: Long = System.currentTimeMillis()
        ): MotorDispatchResult = when (result) {
            is ToolExecutionResult.Succeeded -> {
                val evidence = result.output.filterKeys { !it.startsWith("_") }.toMutableMap()
                observation?.observationId?.let { evidence.putIfAbsent("pre_observation_id", it) }
                val backend = inferBackend(proposal.toolId, evidence)
                val doNotRetry = evidence["do_not_retry"]?.equals("true", ignoreCase = true) == true
                val messageSent = evidence[ExecutionMethod.MESSAGE_SENT_KEY]?.lowercase()
                val alreadySatisfied = evidence["already_satisfied"]?.equals("true", ignoreCase = true) == true
                val dispatchState = when {
                    alreadySatisfied -> ActionDispatchState.ALREADY_SATISFIED
                    messageSent == "uncertain" || doNotRetry && evidence["verified"] == "false" ->
                        ActionDispatchState.UNCERTAIN
                    evidence[ExecutionMethod.REQUIRES_USER_INTERACTION_KEY] == "true" &&
                        evidence["verified"] != "true" -> ActionDispatchState.PARTIAL
                    else -> ActionDispatchState.DISPATCHED
                }
                MotorDispatchResult(
                    dispatchState = dispatchState,
                    backend = backend,
                    executedActionSummary = result.summary,
                    mightHaveAlreadySucceeded = dispatchState.mayHaveTakenEffect,
                    evidence = evidence,
                    dispatchedAtMs = nowMs,
                    usedFallbackBackend = evidence["used_coordinate_fallback"] == "true",
                    rawToolResult = result
                )
            }
            is ToolExecutionResult.NeedsConfirmation -> MotorDispatchResult(
                dispatchState = ActionDispatchState.NOT_DISPATCHED,
                backend = MotorBackend.NONE,
                executedActionSummary = result.reason,
                mightHaveAlreadySucceeded = false,
                errorDetail = result.reason,
                errorCode = ToolErrorType.CONFIRMATION_REQUIRED.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.MissingPermission -> MotorDispatchResult(
                dispatchState = ActionDispatchState.NOT_DISPATCHED,
                backend = MotorBackend.NONE,
                executedActionSummary = result.detail,
                mightHaveAlreadySucceeded = false,
                errorDetail = result.detail,
                errorCode = ToolErrorType.PERMISSION_DENIED.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.Denied -> MotorDispatchResult(
                dispatchState = ActionDispatchState.NOT_DISPATCHED,
                backend = MotorBackend.NONE,
                executedActionSummary = result.reason,
                mightHaveAlreadySucceeded = false,
                errorDetail = result.reason,
                errorCode = ToolErrorType.PERMISSION_DENIED.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.NotImplemented -> MotorDispatchResult(
                dispatchState = ActionDispatchState.NOT_DISPATCHED,
                backend = MotorBackend.NONE,
                executedActionSummary = "Tool \"${result.toolId}\" not implemented.",
                mightHaveAlreadySucceeded = false,
                errorDetail = result.targetPhase,
                errorCode = ToolErrorType.UNSUPPORTED_OPERATION.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.Cancelled -> MotorDispatchResult(
                dispatchState = ActionDispatchState.NOT_DISPATCHED,
                backend = MotorBackend.NONE,
                executedActionSummary = result.reason,
                mightHaveAlreadySucceeded = false,
                errorDetail = result.reason,
                errorCode = ToolErrorType.CANCELLED.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.TimedOut -> MotorDispatchResult(
                dispatchState = ActionDispatchState.UNCERTAIN,
                backend = inferBackend(proposal.toolId, emptyMap()),
                executedActionSummary = "Timed out after ${result.timeoutMs}ms.",
                mightHaveAlreadySucceeded = proposal.actionKind.isFinalCommit,
                errorDetail = "Timed out after ${result.timeoutMs}ms.",
                errorCode = ToolErrorType.TIMEOUT.name,
                dispatchedAtMs = nowMs,
                rawToolResult = result
            )
            is ToolExecutionResult.Failed -> {
                val doNotRetry = result.error.contains("uncertain", ignoreCase = true) ||
                    result.errorType == ToolErrorType.TIMEOUT
                val dispatchState = if (doNotRetry && proposal.actionKind.isFinalCommit) {
                    ActionDispatchState.UNCERTAIN
                } else {
                    ActionDispatchState.NOT_DISPATCHED
                }
                MotorDispatchResult(
                    dispatchState = dispatchState,
                    backend = inferBackend(proposal.toolId, emptyMap()),
                    executedActionSummary = result.error,
                    mightHaveAlreadySucceeded = dispatchState == ActionDispatchState.UNCERTAIN,
                    errorDetail = result.error,
                    errorCode = result.errorType.name,
                    dispatchedAtMs = nowMs,
                    rawToolResult = result
                )
            }
        }

        private fun inferBackend(toolId: String, evidence: Map<String, String>): MotorBackend {
            val source = evidence[ExecutionMethod.EVIDENCE_KEY].orEmpty().lowercase()
            val uiMethods = evidence["ui_execution_methods"].orEmpty().lowercase()
            return when {
                source.contains("shizuku") -> MotorBackend.SHIZUKU_ENHANCED
                uiMethods.contains("gesture") || evidence["used_coordinate_fallback"] == "true" ->
                    MotorBackend.ACCESSIBILITY_GESTURE
                source.contains("accessibility") || toolId == "ui_automation" -> MotorBackend.ACCESSIBILITY_NODE
                toolId == "cross_app_workflow" -> MotorBackend.CROSS_APP_ADAPTER
                source.contains("intent") -> MotorBackend.INTENT_HANDOFF
                else -> MotorBackend.NATIVE_TOOL
            }
        }
    }
}
