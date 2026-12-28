package com.example.agent.control

import com.example.automation.AccessibilitySelfTestReport
import com.example.automation.AccessibilityUiAutomationBridge
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolRiskLevel
import com.example.security.SecretRedactor
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Single app-scoped dispatch gateway wrapping NOVA's existing AgentExecutionController,
 * ToolExecutionEngine, durable ExecutionJournalRepository, and Accessibility self-test runner.
 *
 * Guarantees:
 * - Every production tool, agent step, task queue step, and UI diagnostic shares one Mutex.
 * - Every dispatch records a durable execution claim before touching the motor/engine.
 * - Startup reconciliation marks interrupted DISPATCHED claims UNCERTAIN (doNotRetry = true).
 * - Never claims verified success from dispatch alone; delegates verification to AgentTaskVerifier.
 */
class ExecutionDispatchGateway(
    val toolExecutionEngine: ToolExecutionEngine,
    val controller: AgentExecutionController,
    val journalRepository: ExecutionJournalRepository,
    val dispatchMutex: Mutex = Mutex(),
    private val uiAutomationBridge: AccessibilityUiAutomationBridge? = null,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {

    /**
     * Reconciles any in-flight DISPATCHED claims left behind by a crash or process death.
     * Marks them UNCERTAIN with doNotRetry = true before any new dispatch is permitted.
     */
    suspend fun reconcileOnStartup(reason: String = "Process restarted while action was in flight; manual check required before retrying."): Int =
        dispatchMutex.withLock {
            journalRepository.reconcileDispatchedOnStartup(reason, clockFn())
        }

    /**
     * Serialized gateway entry point for manual/UI/auto single-tool dispatches
     * (Chat manual/low-risk auto, Tools UI, Tasks queue fallback, ToolCompositionEngine).
     */
    suspend fun dispatchToolAction(
        request: ToolExecutionRequest,
        sourceTag: String,
        taskId: String = request.context.taskId ?: "direct_${UUID.randomUUID().toString().take(8)}",
        stepId: String = "step_${request.context.stepIndex ?: 0}_${request.toolId}",
        planVersion: Int = 1,
        objective: String = "Execute ${request.toolId}",
        requireExplicitConsentForSensitive: Boolean = true
    ): ToolExecutionResult = dispatchMutex.withLock {
        val now = clockFn()
        val def = toolExecutionEngine.findTool(request.toolId)
        val riskLevel = def?.riskLevel ?: ToolRiskLevel.MODERATE
        val actionKind = ControlPlaneProposal.inferActionKind(request.toolId, request.parameters)
        val fingerprint = toolExecutionEngine.canonicalApprovalFingerprint(request.toolId, request.parameters)
        val targetIdentity = request.parameters["target_app"]
            ?: request.parameters["target_package"]
            ?: request.parameters["contact"]
            ?: request.parameters["target"]
            ?: request.toolId

        // 1. Reconcile any prior uncertain/dispatched claim for the exact same task+step+planVersion.
        val existingClaims = journalRepository.getClaimsForTask(taskId)
        val blockingClaim = existingClaims.firstOrNull {
            it.stepId == stepId &&
                it.planVersion == planVersion &&
                DurableExecutionState.entries.find { s -> s.name == it.state }?.blocksBlindRetry == true
        }
        if (blockingClaim != null) {
            return@withLock ToolExecutionResult.Failed(
                error = "Blocked blind retry of ${request.toolId}: prior attempt (${blockingClaim.state}) may already have taken effect. Check the app before retrying.",
                errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
            )
        }

        // 2. Enforce explicit approval gate for sensitive / high-risk / irreversible actions.
        val engineNeedsApproval = toolExecutionEngine.requiresApproval(request.toolId, request.parameters)
        val sensitiveCommit = actionKind.isFinalCommit && actionKind.isPotentiallyIrreversible
        val needsApproval = requireExplicitConsentForSensitive &&
            (engineNeedsApproval || sensitiveCommit || riskLevel == ToolRiskLevel.HIGH || riskLevel == ToolRiskLevel.CRITICAL)
        val hasValidFingerprint = request.userConfirmed &&
            (request.context.approvedActionFingerprint == null || request.context.approvedActionFingerprint == fingerprint)

        if (needsApproval && !hasValidFingerprint) {
            return@withLock ToolExecutionResult.NeedsConfirmation(
                toolId = request.toolId,
                toolName = def?.name ?: request.toolId,
                riskLevel = riskLevel,
                reason = "Approval required via ExecutionDispatchGateway for ${def?.name ?: request.toolId} (${actionKind.name}).",
                parameters = request.parameters
            )
        }

        // 3. Persist explicit approval grant when the user confirmed a sensitive action.
        val approvalGrantId = if (request.userConfirmed) {
            journalRepository.recordApprovalGrant(
                taskId = taskId,
                stepId = stepId,
                scope = sourceTag,
                canonicalFingerprint = fingerprint,
                resolvedArgsSummary = request.parameters.entries.sortedBy { it.key }
                    .joinToString(", ") { "${it.key}=${SecretRedactor.redact(it.value).take(60)}" },
                targetIdentity = targetIdentity,
                actionKind = actionKind,
                planVersion = planVersion,
                userVisibleSummary = objective,
                explicitUserConsent = true,
                nowMs = now
            ).grantId
        } else {
            null
        }

        // 4. Atomic claim before dispatch so concurrent or duplicate invocations cannot double-fire.
        val claimResult = journalRepository.claimStepAtomically(
            taskId = taskId,
            stepId = stepId,
            planVersion = planVersion,
            sourceTag = sourceTag,
            actionKind = actionKind,
            toolId = request.toolId,
            argFingerprint = fingerprint,
            targetIdentity = targetIdentity,
            approvalGrantId = approvalGrantId,
            preObservationId = RoomExecutionJournalRepository.PRE_STATE_UNAVAILABLE,
            isFinalCommit = actionKind.isFinalCommit,
            nowMs = now
        )
        val claim = when (claimResult) {
            is ClaimStepResult.Claimed -> claimResult.claim
            is ClaimStepResult.AlreadyExists -> {
                val existingState = DurableExecutionState.entries.find { it.name == claimResult.existing.state }
                if (existingState?.blocksBlindRetry == true) {
                    return@withLock ToolExecutionResult.Failed(
                        error = "Duplicate dispatch prevented: step is already ${claimResult.existing.state}.",
                        errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
                    )
                }
                claimResult.existing
            }
        }

        val attemptId = "att_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        journalRepository.transitionClaim(
            claimId = claim.claimId,
            expectedState = DurableExecutionState.ADMITTED,
            newState = DurableExecutionState.DISPATCHED,
            dispatchAttemptId = attemptId,
            nowMs = clockFn()
        )

        // 5. Execute through the single ToolExecutionEngine while holding dispatchMutex.
        val enrichedRequest = request.copy(
            context = request.context.copy(
                taskId = taskId,
                source = sourceTag,
                approvedActionFingerprint = request.context.approvedActionFingerprint ?: if (request.userConfirmed) fingerprint else null
            )
        )
        val result = try {
            toolExecutionEngine.execute(enrichedRequest)
        } catch (t: Throwable) {
            journalRepository.transitionClaim(
                claimId = claim.claimId,
                expectedState = DurableExecutionState.DISPATCHED,
                newState = if (actionKind.isFinalCommit) DurableExecutionState.UNCERTAIN else DurableExecutionState.FAILED,
                doNotRetry = actionKind.isFinalCommit,
                reconciliationNote = t.message ?: "Exception during dispatch.",
                nowMs = clockFn()
            )
            throw t
        }

        // 6. Persist honest post-dispatch durable state (never overclaim VERIFIED on final commits).
        val postState = classifyDurableState(actionKind, result)
        journalRepository.transitionClaim(
            claimId = claim.claimId,
            expectedState = DurableExecutionState.DISPATCHED,
            newState = postState,
            doNotRetry = postState == DurableExecutionState.UNCERTAIN || postState == DurableExecutionState.UNRECONCILABLE,
            reconciliationNote = when (result) {
                is ToolExecutionResult.Succeeded -> SecretRedactor.redact(result.summary).take(200)
                is ToolExecutionResult.Failed -> SecretRedactor.redact(result.error).take(200)
                is ToolExecutionResult.TimedOut -> "Timed out after ${result.timeoutMs}ms."
                else -> null
            },
            nowMs = clockFn()
        )
        result
    }

    /**
     * Serialized passthrough for AgentExecutionController authoritative step execution.
     * Both gateway and controller share the exact same [dispatchMutex].
     */
    suspend fun executeControllerStep(
        taskId: String,
        objective: String,
        proposal: ControlPlaneProposal,
        executionContext: ToolExecutionContext,
        settleDelayMs: Long = 200L,
        expectedTopologyHash: String? = null,
        maxIterations: Int = 16,
        maxDurationMs: Long = 120_000L,
        elapsedMsOverride: Long? = null
    ): AgentExecutionController.ControllerStepOutcome =
        controller.executeAuthoritativeStep(
            taskId = taskId,
            objective = objective,
            proposal = proposal,
            executionContext = executionContext,
            settleDelayMs = settleDelayMs,
            expectedTopologyHash = expectedTopologyHash,
            maxIterations = maxIterations,
            maxDurationMs = maxDurationMs,
            elapsedMsOverride = elapsedMsOverride
        )

    /**
     * Serialized manual diagnostic self-test policy for Settings -> Search -> Battery.
     * Acquires the shared [dispatchMutex] so it cannot race with active agent or tool UI actions,
     * and records a bounded durable claim with sourceTag = SETTINGS_DIAGNOSTIC_SELF_TEST.
     */
    suspend fun runAccessibilitySelfTest(
        isCancelled: () -> Boolean = { false }
    ): AccessibilitySelfTestReport {
        val bridge = uiAutomationBridge
            ?: throw IllegalStateException("AccessibilityUiAutomationBridge is not configured on ExecutionDispatchGateway.")
        return dispatchMutex.withLock {
            val taskId = "diag_a11y_${UUID.randomUUID().toString().take(8)}"
            val now = clockFn()
            val claim = when (
                val c = journalRepository.claimStepAtomically(
                    taskId = taskId,
                    stepId = "settings_battery_self_test",
                    planVersion = 1,
                    sourceTag = SOURCE_SETTINGS_SELF_TEST,
                    actionKind = ActionKind.NAVIGATE,
                    toolId = "ui_automation",
                    argFingerprint = "settings_battery_self_test",
                    targetIdentity = "com.android.settings",
                    approvalGrantId = null,
                    preObservationId = RoomExecutionJournalRepository.PRE_STATE_UNAVAILABLE,
                    isFinalCommit = false,
                    nowMs = now
                )
            ) {
                is ClaimStepResult.Claimed -> c.claim
                is ClaimStepResult.AlreadyExists -> c.existing
            }
            journalRepository.transitionClaim(
                claimId = claim.claimId,
                expectedState = DurableExecutionState.ADMITTED,
                newState = DurableExecutionState.DISPATCHED,
                dispatchAttemptId = "diag_${UUID.randomUUID().toString().take(8)}",
                nowMs = clockFn()
            )
            val report = try {
                bridge.runSettingsBatterySelfTest(isCancelled = isCancelled)
            } catch (t: Throwable) {
                journalRepository.transitionClaim(
                    claimId = claim.claimId,
                    expectedState = DurableExecutionState.DISPATCHED,
                    newState = DurableExecutionState.FAILED,
                    reconciliationNote = t.message ?: "Diagnostic self-test threw an exception.",
                    nowMs = clockFn()
                )
                throw t
            }
            journalRepository.transitionClaim(
                claimId = claim.claimId,
                expectedState = DurableExecutionState.DISPATCHED,
                newState = if (report.passed) DurableExecutionState.VERIFIED else DurableExecutionState.FAILED,
                reconciliationNote = report.summary.take(200),
                nowMs = clockFn()
            )
            report
        }
    }

    private fun classifyDurableState(actionKind: ActionKind, result: ToolExecutionResult): DurableExecutionState =
        when (result) {
            is ToolExecutionResult.Succeeded -> {
                val out = result.output
                val msgSent = out["message_sent"]?.lowercase()
                val requiresUser = out["requires_user_interaction"]?.equals("true", ignoreCase = true) == true
                val verifiedFlag = out["verified"]?.lowercase()
                val stage = out["workflow_stage_code"]?.uppercase().orEmpty()
                when {
                    msgSent == "uncertain" || (out["do_not_retry"] == "true" && verifiedFlag == "false") ->
                        DurableExecutionState.UNCERTAIN
                    requiresUser -> DurableExecutionState.WAITING_USER
                    stage == "APP_OPENED" -> DurableExecutionState.OPENED
                    stage == "CONTENT_COMPOSED" -> DurableExecutionState.COMPOSED
                    stage == "HANDED_OFF" || stage == "SHARE_SHEET_OPENED" -> DurableExecutionState.HANDED_OFF
                    verifiedFlag == "true" && (!actionKind.isFinalCommit || out["ui_transitions_count"] != null || out["persistence_evidence"] != null) ->
                        DurableExecutionState.VERIFIED
                    verifiedFlag == "false" || actionKind.isFinalCommit -> DurableExecutionState.UNVERIFIED
                    else -> DurableExecutionState.OBSERVED
                }
            }
            is ToolExecutionResult.NeedsConfirmation -> DurableExecutionState.WAITING_USER
            is ToolExecutionResult.MissingPermission, is ToolExecutionResult.Denied -> DurableExecutionState.BLOCKED
            is ToolExecutionResult.TimedOut ->
                if (actionKind.isFinalCommit) DurableExecutionState.UNCERTAIN else DurableExecutionState.FAILED
            is ToolExecutionResult.Failed ->
                if (actionKind.isFinalCommit && result.errorType == com.example.domain.model.ToolErrorType.TIMEOUT) {
                    DurableExecutionState.UNCERTAIN
                } else {
                    DurableExecutionState.FAILED
                }
            is ToolExecutionResult.NotImplemented, is ToolExecutionResult.Cancelled -> DurableExecutionState.FAILED
        }

    companion object {
        const val SOURCE_CHAT_MANUAL = "CHAT_MANUAL_TOOL"
        const val SOURCE_CHAT_AUTO_LOW_RISK = "CHAT_AUTO_LOW_RISK"
        const val SOURCE_TOOLS_UI = "TOOLS_UI"
        const val SOURCE_TASKS_QUEUE = "TASKS_QUEUE_GATEWAY"
        const val SOURCE_TOOL_COMPOSITION = "TOOL_COMPOSITION_GATEWAY"
        const val SOURCE_SETTINGS_SELF_TEST = "SETTINGS_DIAGNOSTIC_SELF_TEST"
    }
}
