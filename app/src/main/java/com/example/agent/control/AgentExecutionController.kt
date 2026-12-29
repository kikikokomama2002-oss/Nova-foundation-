package com.example.agent.control

import com.example.domain.model.ToolExecutionContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Callback interface supplying fresh proposals one step at a time or replanning after state drift.
 */
interface ControllerProposalSource {
    suspend fun nextProposal(
        taskId: String,
        generation: Int,
        observation: AndroidAgentObservation,
        ledger: TaskLedger
    ): ControlPlaneProposal?

    suspend fun replan(
        taskId: String,
        nextGeneration: Int,
        observation: AndroidAgentObservation,
        reason: String,
        ledger: TaskLedger
    ): List<ControlPlaneProposal> = emptyList()
}

data class ActiveTaskSession(
    val taskId: String,
    val ledger: TaskLedger,
    val maxIterations: Int = 16,
    val maxDurationMs: Long = 120_000L,
    val maxReplans: Int = 2,
    val settlementDelayMs: Long = 250L,
    val startedAtMs: Long,
    var iterationsUsed: Int = 0,
    var replansUsed: Int = 0,
    var isHumanTakeover: Boolean = false,
    val isPaused: AtomicBoolean = AtomicBoolean(false),
    val isCancelled: AtomicBoolean = AtomicBoolean(false),
    val generation: AtomicInteger = AtomicInteger(1),
    var lastConfirmedFingerprint: String? = null,
    var lastConfirmedStepId: String? = null,
    var approvalPolicy: TaskApprovalPolicy? = null,
    val seenPlanSignatures: MutableSet<String> = mutableSetOf()
)

/**
 * Authoritative DeskDive-inspired Owner / Agent Execution Controller for NOVA.
 *
 * Enforces:
 * - Single active task execution (prevents overlapping conflicting actions).
 * - Revocable planner generation epochs (rejects stale proposals).
 * - Explicit Observe -> Admit -> Act -> Settle -> Re-observe -> Verify -> Recover/Replan loop.
 * - Deterministic admission gate (LLM cannot declare completion or bypass safety).
 * - Explicit final-commit tracking (compose != send, open != save).
 * - Repeated-action loop prevention and uncertain-outcome no-retry guard.
 * - Safe pause, resume, cancellation, and human takeover with fresh re-observation.
 */
class AgentExecutionController(
    private val observationProvider: ObservationProvider,
    private val motor: AndroidAgentMotor,
    private val admission: AgentActionAdmission = AgentActionAdmission(),
    private val capabilityNegotiator: CapabilityNegotiator? = null,
    private val settleFn: suspend (Long) -> Unit = { ms -> if (ms > 0) delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val onLedgerEvent: (suspend (taskId: String, eventType: String, message: String, detail: String?) -> Unit)? = null,
    val hasLiveObservationProvider: Boolean = true,
    private val executionMutex: Mutex = Mutex(),
    val journalRepository: ExecutionJournalRepository? = null
) {
    private val sessions = ConcurrentHashMap<String, ActiveTaskSession>()

    @Volatile
    private var activeTaskId: String? = null

    val failureDeduplicator: FailureDeduplicator = FailureDeduplicator()

    fun activeTaskSession(): ActiveTaskSession? = activeTaskId?.let { sessions[it] }
    fun getLedger(taskId: String): TaskLedger? = sessions[taskId]?.ledger
    fun getApprovalPolicy(taskId: String): TaskApprovalPolicy? = sessions[taskId]?.approvalPolicy
    fun exportDiagnosticsTrace(taskId: String): String? = sessions[taskId]?.ledger?.exportTrace()

    fun registerApprovalPolicy(policy: TaskApprovalPolicy) {
        val session = sessions.getOrPut(policy.taskId) {
            ActiveTaskSession(
                taskId = policy.taskId,
                ledger = TaskLedger(taskId = policy.taskId, userObjective = policy.approvedObjective, createdAtMs = clockFn()),
                startedAtMs = clockFn()
            )
        }
        session.approvalPolicy = policy
        session.generation.set(maxOf(session.generation.get(), policy.approvedPlanVersion))
        session.ledger.bumpGeneration(policy.approvedPlanVersion)
    }

    fun syncPlanGeneration(
        taskId: String,
        objective: String,
        planVersion: Int,
        stepIds: List<String>,
        requiresFinalCommit: Boolean = false,
        plannedActionKinds: Set<ActionKind> = emptySet(),
        maxRiskLevel: com.example.domain.model.ToolRiskLevel = com.example.domain.model.ToolRiskLevel.LOW,
        maxIterations: Int = 16,
        maxDurationMs: Long = 120_000L
    ): Boolean {
        val session = sessions.getOrPut(taskId) {
            ActiveTaskSession(
                taskId = taskId,
                ledger = TaskLedger(taskId = taskId, userObjective = objective, createdAtMs = clockFn()),
                maxIterations = maxIterations,
                maxDurationMs = maxDurationMs,
                startedAtMs = clockFn()
            )
        }
        if (planVersion >= session.generation.get()) {
            session.generation.set(planVersion)
        }
        session.ledger.setPlannedSteps(stepIds, session.generation.get(), requiresFinalCommit)
        val policy = session.approvalPolicy
        val isReplan = policy != null && planVersion > policy.approvedPlanVersion
        val objectiveChanged = policy != null &&
            objective.trim().lowercase() != policy.approvedObjective.trim().lowercase()
        val policyExpiredOrCancelled = policy != null && (policy.cancelled || policy.isExpiredAt(clockFn()))
        val scopeExpandedOnReplan = policy != null && isReplan && !policy.isValidForPlan(
            objective = objective,
            plannedActionKinds = plannedActionKinds,
            maxRiskLevel = maxRiskLevel,
            nowMs = clockFn()
        )
        val policyStillValid = policy == null || (!objectiveChanged && !policyExpiredOrCancelled && !scopeExpandedOnReplan)
        if (policy != null && !policyStillValid) {
            session.approvalPolicy = policy.withCancelled()
        }
        return policyStillValid
    }

    fun recordPlanSignatureAndCheckDuplicate(taskId: String, signature: String): Boolean {
        val session = sessions[taskId] ?: return false
        return !session.seenPlanSignatures.add(signature)
    }

    fun clearPauseForResume(taskId: String) {
        val session = sessions[taskId] ?: return
        session.isPaused.set(false)
        session.isHumanTakeover = false
    }

    fun clearPermissionBlockers(taskId: String) {
        sessions[taskId]?.ledger?.clearAllPermissionBlockers()
    }

    fun assessCapabilities(): RuntimeCapabilitySnapshot? =
        runCatching { capabilityNegotiator?.assess() }.getOrNull()

    suspend fun tryRecoverCapability(capabilityId: String): Boolean =
        runCatching { capabilityNegotiator?.tryRecoverServiceConnection(capabilityId) ?: false }
            .getOrDefault(false)

    fun recordAndShouldEmitFailure(event: StructuredFailureEvent): Boolean =
        failureDeduplicator.recordAndShouldEmitToUi(event)

    fun failureEventsForTask(taskId: String): List<StructuredFailureEvent> =
        failureDeduplicator.eventsForTask(taskId)

    /**
     * Checks whether any durable DISPATCHED/UNCERTAIN/UNRECONCILABLE claims exist for [taskId].
     * Transitions interrupted DISPATCHED claims to UNCERTAIN (doNotRetry = true) so resume cannot double-fire.
     */
    suspend fun reconcileTaskOnResume(taskId: String): List<com.example.data.local.ExecutionClaimEntity> {
        val repo = journalRepository ?: return emptyList()
        val existing = repo.getUncertainOrDispatchedClaims(taskId)
        val now = clockFn()
        existing.forEach { claim ->
            if (claim.state == DurableExecutionState.DISPATCHED.name) {
                repo.transitionClaim(
                    claimId = claim.claimId,
                    expectedState = DurableExecutionState.DISPATCHED,
                    newState = DurableExecutionState.UNCERTAIN,
                    doNotRetry = true,
                    reconciliationNote = "Interrupted while in DISPATCHED state; verify before retrying.",
                    nowMs = now
                )
            }
        }
        return repo.getUncertainOrDispatchedClaims(taskId)
    }

    suspend fun revokeTaskApprovals(taskId: String) {
        sessions[taskId]?.let { session ->
            session.approvalPolicy = session.approvalPolicy?.withCancelled()
            session.lastConfirmedStepId = null
            session.lastConfirmedFingerprint = null
        }
        journalRepository?.revokeGrantsForTask(taskId, clockFn())
    }

    data class AdmittedStepTicket(
        val session: ActiveTaskSession,
        val proposal: ControlPlaneProposal,
        val decision: AdmissionDecision,
        val preObservation: AndroidAgentObservation,
        val admittedAtMs: Long
    )

    data class ControllerStepOutcome(
        val proposal: ControlPlaneProposal,
        val decision: AdmissionDecision,
        val preObservation: AndroidAgentObservation,
        val postObservation: AndroidAgentObservation?,
        val dispatch: MotorDispatchResult?,
        val verification: VerificationOutcome,
        val effectiveGeneration: Int
    ) {
        val wasDispatched: Boolean get() = decision.isAllowed && dispatch != null
    }

    /**
     * Step 1 of authoritative two-phase execution for callers that need the raw backend result.
     * Captures a fresh observation, runs deterministic admission, and records blocked/rejected attempts.
     */
    suspend fun admitAndObserve(
        taskId: String,
        objective: String,
        proposal: ControlPlaneProposal,
        maxIterations: Int = 16,
        maxDurationMs: Long = 120_000L,
        expectedTopologyHash: String? = null
    ): AdmittedStepTicket = executionMutex.withLock {
        val session = sessions.getOrPut(taskId) {
            ActiveTaskSession(
                taskId = taskId,
                ledger = TaskLedger(taskId = taskId, userObjective = objective, createdAtMs = clockFn()),
                maxIterations = maxIterations,
                maxDurationMs = maxDurationMs,
                startedAtMs = clockFn()
            )
        }
        val ledger = session.ledger
        val nowBefore = clockFn()
        ledger.setCurrentStep(proposal.stepId)
        val caps = runCatching { capabilityNegotiator?.assess() }.getOrNull()

        ledger.recordTransition(ControlPlaneTaskState.OBSERVING, "Observing before ${proposal.stepId}", nowBefore)
        val preObs = runCatching { observationProvider.captureObservation() }
            .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Observation failed", nowBefore) }
        ledger.setCurrentObservation(preObs.observationId)

        val boundProposal = if (proposal.requiresObservation && proposal.observationId == null && preObs.isAvailable) {
            proposal.copy(observationId = preObs.observationId)
        } else {
            proposal
        }
        val effectiveProposal = if (session.lastConfirmedStepId == proposal.stepId && session.lastConfirmedFingerprint != null) {
            boundProposal.copy(approvedFingerprint = session.lastConfirmedFingerprint)
        } else {
            boundProposal
        }

        val decision = admission.evaluate(
            effectiveProposal,
            AdmissionContext(
                taskId = taskId,
                taskState = ledger.currentState,
                activeGeneration = session.generation.get(),
                observation = preObs,
                capabilities = caps,
                ledger = ledger,
                iterationsUsed = session.iterationsUsed,
                maxIterations = session.maxIterations,
                elapsedMs = (nowBefore - session.startedAtMs).coerceAtLeast(0L),
                maxDurationMs = session.maxDurationMs,
                nowMs = nowBefore,
                isCancelled = session.isCancelled.get(),
                isHumanTakeoverActive = session.isHumanTakeover,
                expectedTopologyHash = expectedTopologyHash,
                approvalPolicy = session.approvalPolicy
            )
        )
        emitEvent(taskId, "ADMISSION_${decision.verdict.name}", "${proposal.stepId}: ${decision.reason}", decision.ruleId)

        if (decision.isAllowed) {
            session.iterationsUsed++
            ledger.recordTransition(ControlPlaneTaskState.EXECUTING, "Dispatching ${proposal.stepId}", nowBefore)
        } else {
            val targetState = when (decision.verdict) {
                AdmissionVerdict.REQUIRE_CONFIRMATION -> ControlPlaneTaskState.WAITING_FOR_USER
                AdmissionVerdict.BLOCKED_BY_CAPABILITY -> ControlPlaneTaskState.BLOCKED
                AdmissionVerdict.REPLAN -> ControlPlaneTaskState.REPLANNING
                AdmissionVerdict.REOBSERVE -> ControlPlaneTaskState.OBSERVING
                else -> ControlPlaneTaskState.FAILED
            }
            ledger.recordTransition(targetState, decision.reason, nowBefore)
            ledger.recordAction(
                LedgerActionEntry(
                    taskId = taskId,
                    stepId = effectiveProposal.stepId,
                    proposalId = effectiveProposal.proposalId,
                    generation = effectiveProposal.generation,
                    preObservationId = preObs.observationId,
                    postObservationId = null,
                    actionKind = effectiveProposal.actionKind,
                    actionSignature = effectiveProposal.actionSignature(),
                    targetIdentity = effectiveProposal.targetDescription ?: effectiveProposal.targetPackage,
                    backend = MotorBackend.NONE,
                    admissionVerdict = decision.verdict,
                    admissionReason = decision.reason,
                    dispatchState = ActionDispatchState.NOT_DISPATCHED,
                    verificationState = if (decision.verdict == AdmissionVerdict.REQUIRE_CONFIRMATION) {
                        ActionVerificationState.NOT_CHECKED
                    } else {
                        ActionVerificationState.FAILED
                    },
                    verificationSummary = decision.reason,
                    mightHaveAlreadySucceeded = false,
                    timestampMs = nowBefore
                )
            )
        }
        return AdmittedStepTicket(session, effectiveProposal, decision, preObs, nowBefore)
    }

    /**
     * Step 2 of authoritative two-phase execution: waits for settlement, captures fresh post-action
     * observation, runs AgentTaskVerifier, and records full lineage into the TaskLedger.
     */
    suspend fun settleAndVerify(
        ticket: AdmittedStepTicket,
        dispatch: MotorDispatchResult,
        settleDelayMs: Long = 0L
    ): VerificationOutcome {
        val ledger = ticket.session.ledger
        ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_SETTLEMENT, "Settling after ${ticket.proposal.stepId}", clockFn())
        if (settleDelayMs > 0L) settleFn(settleDelayMs)
        val postObs = runCatching { observationProvider.captureObservation() }
            .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Post-action observation failed", clockFn()) }
        ledger.setCurrentObservation(postObs.observationId)

        ledger.recordTransition(ControlPlaneTaskState.VERIFYING, "Verifying ${ticket.proposal.stepId}", clockFn())
        val verification = AgentTaskVerifier.verifyAction(
            proposal = ticket.proposal,
            dispatch = dispatch,
            preObservation = ticket.preObservation,
            postObservation = postObs,
            appSettled = true,
            nowMs = clockFn()
        )
        ledger.recordEvidence(verification.evidence)
        ledger.recordAction(
            LedgerActionEntry(
                taskId = ticket.session.taskId,
                stepId = ticket.proposal.stepId,
                proposalId = ticket.proposal.proposalId,
                generation = ticket.proposal.generation,
                preObservationId = ticket.preObservation.observationId,
                postObservationId = postObs.observationId,
                actionKind = ticket.proposal.actionKind,
                actionSignature = ticket.proposal.actionSignature(),
                targetIdentity = ticket.proposal.targetDescription ?: ticket.proposal.targetPackage,
                backend = dispatch.backend,
                admissionVerdict = ticket.decision.verdict,
                admissionReason = ticket.decision.reason,
                dispatchState = dispatch.dispatchState,
                verificationState = verification.state,
                verificationSummary = verification.summary,
                mightHaveAlreadySucceeded = dispatch.mightHaveAlreadySucceeded,
                timestampMs = clockFn()
            )
        )
        when (verification.state) {
            ActionVerificationState.VERIFIED ->
                ledger.markStepCompleted(ticket.proposal.stepId, ticket.proposal.isFinalCommit, verified = true)
            ActionVerificationState.EXPECTED_CHANGE_OBSERVED ->
                ledger.markStepCompleted(ticket.proposal.stepId, ticket.proposal.isFinalCommit, verified = false)
            ActionVerificationState.FAILED ->
                ledger.markStepFailed(ticket.proposal.stepId)
            else -> Unit
        }
        emitEvent(
            ticket.session.taskId,
            "VERIFY_${verification.state.name}",
            "${ticket.proposal.stepId} via ${dispatch.backend.name}: ${verification.summary}",
            "obs=${ticket.preObservation.observationId}->${postObs.observationId} disp=${dispatch.dispatchState.name}"
        )
        return verification
    }

    fun requestPause(taskId: String, humanTakeover: Boolean = false): Boolean {
        val session = sessions[taskId] ?: return false
        if (session.ledger.currentState.isTerminal) return false
        session.isPaused.set(true)
        if (humanTakeover) {
            session.isHumanTakeover = true
            session.generation.incrementAndGet()
            session.ledger.bumpGeneration(session.generation.get())
            session.ledger.recordTransition(ControlPlaneTaskState.PAUSED, "Human takeover activated; stale proposals invalidated.", clockFn())
        } else {
            session.ledger.recordTransition(ControlPlaneTaskState.PAUSED, "Paused by user.", clockFn())
        }
        return true
    }

    suspend fun requestCancel(taskId: String, reason: String = "Cancelled by user."): Boolean {
        val session = sessions[taskId] ?: return false
        if (session.ledger.currentState.isTerminal) return false
        session.isCancelled.set(true)
        session.approvalPolicy = session.approvalPolicy?.withCancelled()
        session.generation.incrementAndGet()
        session.ledger.bumpGeneration(session.generation.get())
        session.ledger.recordTransition(ControlPlaneTaskState.CANCELLING, reason, clockFn())
        runCatching { motor.releaseHeldInputs() }
        return true
    }

    fun recordUserConfirmation(taskId: String, stepId: String, approved: Boolean, fingerprint: String?, reason: String = "User confirmation") {
        val session = sessions[taskId] ?: return
        val now = clockFn()
        session.ledger.recordConfirmation(
            LedgerConfirmationEntry(
                stepId = stepId,
                approved = approved,
                fingerprintPrefix = fingerprint?.take(12),
                reason = reason,
                timestampMs = now
            )
        )
        if (approved) {
            session.lastConfirmedStepId = stepId
            session.lastConfirmedFingerprint = fingerprint
            if (fingerprint != null) {
                session.approvalPolicy = session.approvalPolicy?.withStepFingerprint(stepId, fingerprint)
            }
            session.isPaused.set(false)
            session.isHumanTakeover = false
            session.ledger.recordTransition(ControlPlaneTaskState.OBSERVING, "User confirmed step $stepId; re-observing before resuming.", now)
        } else {
            session.ledger.markStepFailed(stepId)
            session.approvalPolicy = session.approvalPolicy?.withCancelled()
            session.ledger.recordTransition(ControlPlaneTaskState.CANCELLED, "User denied step $stepId.", now)
        }
    }

    /**
     * Authoritative single-step execution entry point used by NOVA's AgentExecutionLoop
     * so every existing tool/agent step passes through observation binding, deterministic
     * admission, motor dispatch, settlement, re-observation, and truthful verification.
     */
    suspend fun executeSingleStep(
        taskId: String,
        objective: String,
        proposal: ControlPlaneProposal,
        executionContext: ToolExecutionContext,
        settleDelayMs: Long = 200L,
        expectedTopologyHash: String? = null,
        maxIterations: Int = 16,
        maxDurationMs: Long = 120_000L
    ): Pair<MotorDispatchResult?, VerificationOutcome> {
        val outcome = executeAuthoritativeStep(
            taskId = taskId,
            objective = objective,
            proposal = proposal,
            executionContext = executionContext,
            settleDelayMs = settleDelayMs,
            expectedTopologyHash = expectedTopologyHash,
            maxIterations = maxIterations,
            maxDurationMs = maxDurationMs
        )
        return outcome.dispatch to outcome.verification
    }

    /**
     * Sole authoritative production execution path for one agent step:
     * Observe -> Admit (with TaskApprovalPolicy) -> Motor Dispatch (exactly once) -> Settle -> Re-observe -> Verify -> Record Lineage.
     */
    suspend fun executeAuthoritativeStep(
        taskId: String,
        objective: String,
        proposal: ControlPlaneProposal,
        executionContext: ToolExecutionContext,
        settleDelayMs: Long = 200L,
        expectedTopologyHash: String? = null,
        maxIterations: Int = 16,
        maxDurationMs: Long = 120_000L,
        elapsedMsOverride: Long? = null
    ): ControllerStepOutcome = executionMutex.withLock {
        val session = sessions.getOrPut(taskId) {
            ActiveTaskSession(
                taskId = taskId,
                ledger = TaskLedger(taskId = taskId, userObjective = objective, createdAtMs = clockFn()),
                maxIterations = maxIterations,
                maxDurationMs = maxDurationMs,
                startedAtMs = clockFn()
            )
        }
        val ledger = session.ledger
        val nowBefore = clockFn()
        ledger.setCurrentStep(proposal.stepId)
        val caps = runCatching { capabilityNegotiator?.assess() }.getOrNull()

        // Capture fresh observation before admission
        ledger.recordTransition(ControlPlaneTaskState.OBSERVING, "Observing before ${proposal.stepId}", nowBefore)
        val preObs = runCatching { observationProvider.captureObservation() }
            .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Observation failed", nowBefore) }
        ledger.setCurrentObservation(preObs.observationId)

        val boundProposal = if (proposal.requiresObservation && proposal.observationId == null && preObs.isAvailable) {
            proposal.copy(observationId = preObs.observationId)
        } else {
            proposal
        }

        val effectiveProposal = if (session.lastConfirmedStepId == proposal.stepId && session.lastConfirmedFingerprint != null) {
            boundProposal.copy(approvedFingerprint = session.lastConfirmedFingerprint)
        } else {
            boundProposal
        }

        val admitCtx = AdmissionContext(
            taskId = taskId,
            taskState = ledger.currentState,
            activeGeneration = session.generation.get(),
            observation = preObs,
            capabilities = caps,
            ledger = ledger,
            iterationsUsed = session.iterationsUsed,
            maxIterations = session.maxIterations,
            elapsedMs = elapsedMsOverride ?: (nowBefore - session.startedAtMs).coerceAtLeast(0L),
            maxDurationMs = session.maxDurationMs,
            nowMs = nowBefore,
            isCancelled = session.isCancelled.get(),
            isHumanTakeoverActive = session.isHumanTakeover,
            expectedTopologyHash = expectedTopologyHash,
            approvalPolicy = session.approvalPolicy
        )
        val decision = admission.evaluate(effectiveProposal, admitCtx)
        emitEvent(taskId, "ADMISSION_${decision.verdict.name}", "${proposal.stepId}: ${decision.reason}", decision.ruleId)

        if (!decision.isAllowed) {
            val targetState = when (decision.verdict) {
                AdmissionVerdict.REQUIRE_CONFIRMATION -> ControlPlaneTaskState.WAITING_FOR_USER
                AdmissionVerdict.BLOCKED_BY_CAPABILITY -> ControlPlaneTaskState.BLOCKED
                AdmissionVerdict.REPLAN -> ControlPlaneTaskState.REPLANNING
                AdmissionVerdict.REOBSERVE -> ControlPlaneTaskState.OBSERVING
                else -> if (session.isCancelled.get() || decision.ruleId == "task_cancelled") {
                    ControlPlaneTaskState.CANCELLED
                } else if (session.isHumanTakeover || session.isPaused.get() || decision.ruleId == "human_takeover_active") {
                    ControlPlaneTaskState.PAUSED
                } else {
                    ControlPlaneTaskState.FAILED
                }
            }
            ledger.recordTransition(targetState, decision.reason, clockFn())
            val verState = if (decision.verdict == AdmissionVerdict.REQUIRE_CONFIRMATION) {
                ActionVerificationState.NOT_CHECKED
            } else {
                ActionVerificationState.FAILED
            }
            ledger.recordAction(
                LedgerActionEntry(
                    taskId = taskId,
                    stepId = effectiveProposal.stepId,
                    proposalId = effectiveProposal.proposalId,
                    generation = effectiveProposal.generation,
                    preObservationId = preObs.observationId,
                    postObservationId = null,
                    actionKind = effectiveProposal.actionKind,
                    actionSignature = effectiveProposal.actionSignature(),
                    targetIdentity = effectiveProposal.targetDescription ?: effectiveProposal.targetPackage,
                    backend = MotorBackend.NONE,
                    admissionVerdict = decision.verdict,
                    admissionReason = decision.reason,
                    dispatchState = ActionDispatchState.NOT_DISPATCHED,
                    verificationState = verState,
                    verificationSummary = decision.reason,
                    mightHaveAlreadySucceeded = false,
                    timestampMs = clockFn()
                )
            )
            return ControllerStepOutcome(
                proposal = effectiveProposal,
                decision = decision,
                preObservation = preObs,
                postObservation = null,
                dispatch = null,
                verification = VerificationOutcome(
                    state = verState,
                    summary = decision.reason,
                    preObservationId = preObs.observationId,
                    actionAccepted = false,
                    actionDispatched = false,
                    requiresUserAction = decision.shouldPauseForUser,
                    remainingUserAction = if (decision.shouldPauseForUser) decision.reason else null
                ),
                effectiveGeneration = session.generation.get()
            )
        }

        val approvedByPolicy = decision.metadata["approval_source"] == "task_policy"
        val approvedByFingerprint = decision.metadata["approval_source"] == "step_fingerprint" ||
            (effectiveProposal.approvedFingerprint != null &&
                effectiveProposal.approvedFingerprint == effectiveProposal.currentFingerprint)
        val authorizedContext = executionContext.copy(
            userConfirmed = executionContext.userConfirmed || approvedByPolicy || approvedByFingerprint,
            approvedActionFingerprint = executionContext.approvedActionFingerprint
                ?: effectiveProposal.approvedFingerprint
                ?: effectiveProposal.currentFingerprint?.takeIf { approvedByFingerprint }
        )

        // Durable claim & reconciliation gate before touching the motor.
        val journal = journalRepository
        val claimEntity = if (journal != null) {
            val blockingClaims = journal.getUncertainOrDispatchedClaims(taskId)
                .filter { it.stepId == effectiveProposal.stepId && it.isFinalCommit }
            if (blockingClaims.isNotEmpty()) {
                val blockedDecision = AdmissionDecision(
                    verdict = AdmissionVerdict.REQUIRE_CONFIRMATION,
                    reason = "Prior final-commit attempt for \"${effectiveProposal.description}\" is ${blockingClaims.first().state}; refusing blind redispatch until reconciled.",
                    ruleId = "uncertain_commit_reconciliation_required",
                    shouldPauseForUser = true
                )
                ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_USER, blockedDecision.reason, clockFn())
                return@withLock ControllerStepOutcome(
                    proposal = effectiveProposal,
                    decision = blockedDecision,
                    preObservation = preObs,
                    postObservation = null,
                    dispatch = null,
                    verification = VerificationOutcome(
                        state = ActionVerificationState.UNCERTAIN,
                        summary = blockedDecision.reason,
                        preObservationId = preObs.observationId,
                        actionAccepted = false,
                        actionDispatched = false,
                        requiresUserAction = true,
                        remainingUserAction = blockedDecision.reason
                    ),
                    effectiveGeneration = session.generation.get()
                )
            }
            val claimed = journal.claimStepAtomically(
                taskId = taskId,
                stepId = effectiveProposal.stepId,
                planVersion = effectiveProposal.generation,
                sourceTag = executionContext.source,
                actionKind = effectiveProposal.actionKind,
                toolId = effectiveProposal.toolId,
                argFingerprint = effectiveProposal.currentFingerprint ?: effectiveProposal.actionSignature(),
                targetIdentity = effectiveProposal.targetDescription ?: effectiveProposal.targetPackage,
                approvalGrantId = null,
                preObservationId = preObs.observationId,
                isFinalCommit = effectiveProposal.isFinalCommit,
                nowMs = clockFn()
            )
            val entity = when (claimed) {
                is ClaimStepResult.Claimed -> claimed.claim
                is ClaimStepResult.AlreadyExists -> {
                    val existingState = DurableExecutionState.entries.find { it.name == claimed.existing.state }
                    if (existingState?.blocksBlindRetry == true) {
                        val blockedDecision = AdmissionDecision(
                            verdict = AdmissionVerdict.REQUIRE_CONFIRMATION,
                            reason = "Step \"${effectiveProposal.description}\" already has durable state ${claimed.existing.state}; refusing duplicate dispatch.",
                            ruleId = "duplicate_claim_blocked",
                            shouldPauseForUser = true
                        )
                        return@withLock ControllerStepOutcome(
                            proposal = effectiveProposal,
                            decision = blockedDecision,
                            preObservation = preObs,
                            postObservation = null,
                            dispatch = null,
                            verification = VerificationOutcome(
                                state = ActionVerificationState.UNCERTAIN,
                                summary = blockedDecision.reason,
                                preObservationId = preObs.observationId,
                                actionAccepted = false,
                                actionDispatched = false,
                                requiresUserAction = true,
                                remainingUserAction = blockedDecision.reason
                            ),
                            effectiveGeneration = session.generation.get()
                        )
                    }
                    claimed.existing
                }
            }
            journal.transitionClaim(
                claimId = entity.claimId,
                expectedState = DurableExecutionState.ADMITTED,
                newState = DurableExecutionState.DISPATCHED,
                dispatchAttemptId = "att_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                nowMs = clockFn()
            )
            entity
        } else null

        session.iterationsUsed++
        ledger.recordTransition(ControlPlaneTaskState.EXECUTING, "Dispatching ${effectiveProposal.stepId}", clockFn())
        val dispatch = try {
            motor.dispatch(effectiveProposal, preObs, authorizedContext)
        } catch (ce: CancellationException) {
            if (claimEntity != null && journal != null) {
                journal.transitionClaim(
                    claimId = claimEntity.claimId,
                    expectedState = DurableExecutionState.DISPATCHED,
                    newState = if (effectiveProposal.isFinalCommit) DurableExecutionState.UNCERTAIN else DurableExecutionState.FAILED,
                    doNotRetry = effectiveProposal.isFinalCommit,
                    reconciliationNote = "Cancelled during dispatch.",
                    nowMs = clockFn()
                )
            }
            session.isCancelled.set(true)
            runCatching { motor.releaseHeldInputs() }
            ledger.recordTransition(ControlPlaneTaskState.CANCELLED, "Cancelled during dispatch of ${effectiveProposal.stepId}.", clockFn())
            throw ce
        }

        ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_SETTLEMENT, "Waiting for settlement after ${effectiveProposal.stepId}", clockFn())
        if (settleDelayMs > 0) settleFn(settleDelayMs)
        val postObs = runCatching { observationProvider.captureObservation() }
            .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Post-action observation failed", clockFn()) }
        ledger.setCurrentObservation(postObs.observationId)

        ledger.recordTransition(ControlPlaneTaskState.VERIFYING, "Verifying ${effectiveProposal.stepId}", clockFn())
        val verification = AgentTaskVerifier.verifyAction(
            proposal = effectiveProposal,
            dispatch = dispatch,
            preObservation = preObs,
            postObservation = postObs,
            appSettled = true,
            nowMs = clockFn()
        )
        ledger.recordEvidence(verification.evidence)
        ledger.recordAction(
            LedgerActionEntry(
                taskId = taskId,
                stepId = effectiveProposal.stepId,
                proposalId = effectiveProposal.proposalId,
                generation = effectiveProposal.generation,
                preObservationId = preObs.observationId,
                postObservationId = postObs.observationId,
                actionKind = effectiveProposal.actionKind,
                actionSignature = effectiveProposal.actionSignature(),
                targetIdentity = effectiveProposal.targetDescription ?: effectiveProposal.targetPackage,
                backend = dispatch.backend,
                admissionVerdict = decision.verdict,
                admissionReason = decision.reason,
                dispatchState = dispatch.dispatchState,
                verificationState = verification.state,
                verificationSummary = verification.summary,
                mightHaveAlreadySucceeded = dispatch.mightHaveAlreadySucceeded,
                timestampMs = clockFn()
            )
        )
        if (claimEntity != null && journal != null) {
            val durableState = when (verification.state) {
                ActionVerificationState.VERIFIED -> DurableExecutionState.VERIFIED
                ActionVerificationState.EXPECTED_CHANGE_OBSERVED -> DurableExecutionState.OBSERVED
                ActionVerificationState.UNCERTAIN -> DurableExecutionState.UNCERTAIN
                ActionVerificationState.UNVERIFIED ->
                    if (verification.requiresUserAction) DurableExecutionState.WAITING_USER else DurableExecutionState.UNVERIFIED
                ActionVerificationState.FAILED -> DurableExecutionState.FAILED
                ActionVerificationState.NOT_CHECKED -> DurableExecutionState.UNVERIFIED
            }
            journal.transitionClaim(
                claimId = claimEntity.claimId,
                expectedState = DurableExecutionState.DISPATCHED,
                newState = durableState,
                postObservationId = postObs.observationId,
                doNotRetry = durableState == DurableExecutionState.UNCERTAIN,
                reconciliationNote = verification.summary,
                nowMs = clockFn()
            )
        }
        if (verification.state == ActionVerificationState.VERIFIED) {
            ledger.markStepCompleted(effectiveProposal.stepId, effectiveProposal.isFinalCommit, verified = true)
        } else if (verification.state == ActionVerificationState.EXPECTED_CHANGE_OBSERVED) {
            ledger.markStepCompleted(effectiveProposal.stepId, effectiveProposal.isFinalCommit, verified = false)
        } else if (verification.state == ActionVerificationState.FAILED) {
            ledger.markStepFailed(effectiveProposal.stepId)
        }
        emitEvent(
            taskId,
            "VERIFY_${verification.state.name}",
            "${effectiveProposal.stepId} via ${dispatch.backend.name}: ${verification.summary}",
            "obs=${preObs.observationId}->${postObs.observationId} disp=${dispatch.dispatchState.name}"
        )
        return ControllerStepOutcome(
            proposal = effectiveProposal,
            decision = decision,
            preObservation = preObs,
            postObservation = postObs,
            dispatch = dispatch,
            verification = verification,
            effectiveGeneration = session.generation.get()
        )
    }

    /**
     * Full autonomous Observe -> Plan -> Admit -> Act -> Settle -> Re-observe -> Verify -> Replan loop.
     * Prevents concurrent conflicting tasks using executionMutex.
     */
    suspend fun runAutonomousTask(
        objective: String,
        proposalSource: ControllerProposalSource,
        taskId: String = "task_${UUID.randomUUID().toString().take(8)}",
        requiresFinalCommit: Boolean = false,
        maxIterations: Int = 12,
        maxDurationMs: Long = 120_000L,
        maxReplans: Int = 2,
        settlementDelayMs: Long = 200L
    ): ControllerTaskResult = executionMutex.withLock {
        val nowStart = clockFn()
        val session = sessions.getOrPut(taskId) {
            ActiveTaskSession(
                taskId = taskId,
                ledger = TaskLedger(taskId = taskId, userObjective = objective, createdAtMs = nowStart),
                maxIterations = maxIterations,
                maxDurationMs = maxDurationMs,
                maxReplans = maxReplans,
                settlementDelayMs = settlementDelayMs,
                startedAtMs = nowStart
            )
        }
        activeTaskId = taskId
        val ledger = session.ledger
        if (requiresFinalCommit) {
            ledger.setPlannedSteps(emptyList(), session.generation.get(), requiresFinalCommit = true)
        }

        try {
            ledger.recordTransition(ControlPlaneTaskState.UNDERSTANDING, "Understanding task objective.", clockFn())
            val queued = ArrayDeque<ControlPlaneProposal>()

            while (true) {
                if (session.isCancelled.get()) {
                    return finalizeSession(session, ControlPlaneTaskState.CANCELLED, ActionVerificationState.FAILED, "Cancelled by user.")
                }
                if (session.isPaused.get() || session.isHumanTakeover) {
                    val pauseReason = if (session.isHumanTakeover) "Paused for human takeover." else "Paused by user."
                    ledger.recordTransition(ControlPlaneTaskState.PAUSED, pauseReason, clockFn())
                    return buildResult(session, ControlPlaneTaskState.PAUSED, ActionVerificationState.UNVERIFIED, pauseReason)
                }

                val elapsed = (clockFn() - session.startedAtMs).coerceAtLeast(0L)
                if (elapsed >= session.maxDurationMs) {
                    return finalizeSession(session, ControlPlaneTaskState.PARTIAL, ActionVerificationState.UNVERIFIED, "Task deadline reached (${elapsed}ms).")
                }
                if (session.iterationsUsed >= session.maxIterations) {
                    return finalizeSession(session, ControlPlaneTaskState.PARTIAL, ActionVerificationState.UNVERIFIED, "Action budget exhausted (${session.iterationsUsed}/${session.maxIterations}).")
                }

                // 1. Observe fresh state
                ledger.recordTransition(ControlPlaneTaskState.OBSERVING, "Capturing fresh observation.", clockFn())
                val obs = runCatching { observationProvider.captureObservation() }
                    .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Observation failed", clockFn()) }
                ledger.setCurrentObservation(obs.observationId)

                // 2. Plan / fetch next proposal
                val proposal = if (queued.isNotEmpty()) {
                    queued.removeFirst()
                } else {
                    ledger.recordTransition(ControlPlaneTaskState.PLANNING, "Requesting next grounded proposal.", clockFn())
                    proposalSource.nextProposal(taskId, session.generation.get(), obs, ledger)
                }

                if (session.isCancelled.get()) {
                    return finalizeSession(session, ControlPlaneTaskState.CANCELLED, ActionVerificationState.FAILED, "Cancelled by user.")
                }
                if (session.isPaused.get() || session.isHumanTakeover) {
                    val pauseReason = if (session.isHumanTakeover) "Paused for human takeover." else "Paused by user."
                    ledger.recordTransition(ControlPlaneTaskState.PAUSED, pauseReason, clockFn())
                    return buildResult(session, ControlPlaneTaskState.PAUSED, ActionVerificationState.UNVERIFIED, pauseReason)
                }

                if (proposal == null) {
                    val (terminalState, verState) = AgentTaskVerifier.verifyTaskCompletion(ledger, ledger.finalCommitRequired)
                    val summary = when (terminalState) {
                        ControlPlaneTaskState.COMPLETED_VERIFIED -> "All planned steps verified with observed evidence."
                        ControlPlaneTaskState.COMPLETED_UNVERIFIED -> "Actions completed, but outcome could not be fully verified."
                        ControlPlaneTaskState.PARTIAL -> "Task partially completed; final commit or remaining step was not verified."
                        else -> "Task did not complete."
                    }
                    return finalizeSession(session, terminalState, verState, summary)
                }

                // 3. Admit via deterministic policy gate
                val effectiveProposal = if (session.lastConfirmedStepId == proposal.stepId && session.lastConfirmedFingerprint != null) {
                    proposal.copy(approvedFingerprint = session.lastConfirmedFingerprint)
                } else {
                    proposal
                }
                val caps = runCatching { capabilityNegotiator?.assess() }.getOrNull()
                val decision = admission.evaluate(
                    effectiveProposal,
                    AdmissionContext(
                        taskId = taskId,
                        taskState = ledger.currentState,
                        activeGeneration = session.generation.get(),
                        observation = obs,
                        capabilities = caps,
                        ledger = ledger,
                        iterationsUsed = session.iterationsUsed,
                        maxIterations = session.maxIterations,
                        elapsedMs = elapsed,
                        maxDurationMs = session.maxDurationMs,
                        nowMs = clockFn(),
                        isCancelled = session.isCancelled.get(),
                        isHumanTakeoverActive = session.isHumanTakeover,
                        approvalPolicy = session.approvalPolicy
                    )
                )
                emitEvent(taskId, "ADMISSION_${decision.verdict.name}", "${proposal.stepId}: ${decision.reason}", decision.ruleId)

                if (!decision.isAllowed) {
                    ledger.recordAction(
                        LedgerActionEntry(
                            taskId = taskId,
                            stepId = proposal.stepId,
                            proposalId = proposal.proposalId,
                            generation = proposal.generation,
                            preObservationId = obs.observationId,
                            postObservationId = null,
                            actionKind = proposal.actionKind,
                            actionSignature = proposal.actionSignature(),
                            targetIdentity = proposal.targetDescription ?: proposal.targetPackage,
                            backend = MotorBackend.NONE,
                            admissionVerdict = decision.verdict,
                            admissionReason = decision.reason,
                            dispatchState = ActionDispatchState.NOT_DISPATCHED,
                            verificationState = if (decision.verdict == AdmissionVerdict.REQUIRE_CONFIRMATION) {
                                ActionVerificationState.NOT_CHECKED
                            } else {
                                ActionVerificationState.FAILED
                            },
                            verificationSummary = decision.reason,
                            mightHaveAlreadySucceeded = false,
                            timestampMs = clockFn()
                        )
                    )
                    when (decision.verdict) {
                        AdmissionVerdict.REQUIRE_CONFIRMATION -> {
                            ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_USER, decision.reason, clockFn())
                            return buildResult(
                                session = session,
                                state = ControlPlaneTaskState.WAITING_FOR_USER,
                                verState = ActionVerificationState.UNVERIFIED,
                                summary = decision.reason,
                                remainingUserAction = decision.reason
                            )
                        }
                        AdmissionVerdict.REOBSERVE -> {
                            // Loop back and re-observe immediately without counting a motor dispatch
                            continue
                        }
                        AdmissionVerdict.REPLAN -> {
                            val recovery = RecoveryDecision(
                                action = RecoveryAction.REPLAN,
                                reason = decision.reason,
                                loopDetected = decision.loopDetected
                            )
                            ledger.recordRecovery(LedgerRecoveryEntry(proposal.stepId, recovery.action, recovery.reason, recovery.loopDetected, clockFn()))
                            if (session.replansUsed < session.maxReplans && !decision.loopDetected) {
                                session.replansUsed++
                                val nextGen = session.generation.incrementAndGet()
                                ledger.bumpGeneration(nextGen)
                                ledger.recordTransition(ControlPlaneTaskState.REPLANNING, decision.reason, clockFn())
                                val revised = proposalSource.replan(taskId, nextGen, obs, decision.reason, ledger)
                                if (revised.isNotEmpty()) {
                                    queued.clear()
                                    queued.addAll(revised)
                                    continue
                                }
                            }
                            val stopState = if (ledger.getCompletedStepIds().isNotEmpty()) ControlPlaneTaskState.PARTIAL else ControlPlaneTaskState.FAILED
                            return finalizeSession(session, stopState, ActionVerificationState.FAILED, decision.reason)
                        }
                        AdmissionVerdict.BLOCKED_BY_CAPABILITY -> {
                            return finalizeSession(session, ControlPlaneTaskState.BLOCKED, ActionVerificationState.FAILED, decision.reason, remainingUserAction = decision.metadata["setup_action"])
                        }
                        AdmissionVerdict.BLOCKED_BY_POLICY -> {
                            val stopState = if (ledger.hasUncertainCommitAttempt()) ControlPlaneTaskState.PARTIAL else ControlPlaneTaskState.BLOCKED
                            val verState = if (ledger.hasUncertainCommitAttempt()) ActionVerificationState.UNCERTAIN else ActionVerificationState.FAILED
                            return finalizeSession(session, stopState, verState, decision.reason)
                        }
                        else -> {
                            if (session.isCancelled.get() || decision.ruleId == "task_cancelled") {
                                return finalizeSession(session, ControlPlaneTaskState.CANCELLED, ActionVerificationState.FAILED, decision.reason)
                            }
                            if (session.isHumanTakeover || session.isPaused.get() || decision.ruleId == "human_takeover_active") {
                                ledger.recordTransition(ControlPlaneTaskState.PAUSED, decision.reason, clockFn())
                                return buildResult(session, ControlPlaneTaskState.PAUSED, ActionVerificationState.UNVERIFIED, decision.reason)
                            }
                            val stopState = if (ledger.getCompletedStepIds().isNotEmpty()) ControlPlaneTaskState.PARTIAL else ControlPlaneTaskState.FAILED
                            return finalizeSession(session, stopState, ActionVerificationState.FAILED, decision.reason)
                        }
                    }
                }

                // 4. Execute exactly the admitted action
                ledger.setCurrentStep(proposal.stepId)
                ledger.recordTransition(ControlPlaneTaskState.READY_TO_EXECUTE, "Admitted ${proposal.stepId}", clockFn())
                session.iterationsUsed++
                ledger.recordTransition(ControlPlaneTaskState.EXECUTING, "Dispatching ${proposal.stepId}", clockFn())

                val ctx = ToolExecutionContext(
                    conversationId = null,
                    taskId = taskId,
                    stepIndex = session.iterationsUsed,
                    source = "CONTROL_PLANE",
                    userConfirmed = effectiveProposal.approvedFingerprint != null &&
                        effectiveProposal.approvedFingerprint == effectiveProposal.currentFingerprint,
                    approvedActionFingerprint = effectiveProposal.approvedFingerprint
                )
                val dispatch = try {
                    motor.dispatch(effectiveProposal, obs, ctx)
                } catch (ce: CancellationException) {
                    session.isCancelled.set(true)
                    runCatching { motor.releaseHeldInputs() }
                    finalizeSession(session, ControlPlaneTaskState.CANCELLED, ActionVerificationState.FAILED, "Cancelled during action execution.")
                    throw ce
                }

                // 5. Wait for settlement & capture fresh post-action observation
                ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_SETTLEMENT, "Waiting for settlement.", clockFn())
                if (session.settlementDelayMs > 0) settleFn(session.settlementDelayMs)
                val postObs = runCatching { observationProvider.captureObservation() }
                    .getOrElse { AndroidAgentObservation.unavailable(it.message ?: "Post-action observation failed", clockFn()) }
                ledger.setCurrentObservation(postObs.observationId)

                // 6. Verify from real evidence
                ledger.recordTransition(ControlPlaneTaskState.VERIFYING, "Verifying ${proposal.stepId}.", clockFn())
                val verification = AgentTaskVerifier.verifyAction(
                    proposal = effectiveProposal,
                    dispatch = dispatch,
                    preObservation = obs,
                    postObservation = postObs,
                    appSettled = true,
                    nowMs = clockFn()
                )
                ledger.recordEvidence(verification.evidence)
                ledger.recordAction(
                    LedgerActionEntry(
                        taskId = taskId,
                        stepId = proposal.stepId,
                        proposalId = proposal.proposalId,
                        generation = proposal.generation,
                        preObservationId = obs.observationId,
                        postObservationId = postObs.observationId,
                        actionKind = proposal.actionKind,
                        actionSignature = proposal.actionSignature(),
                        targetIdentity = proposal.targetDescription ?: proposal.targetPackage,
                        backend = dispatch.backend,
                        admissionVerdict = decision.verdict,
                        admissionReason = decision.reason,
                        dispatchState = dispatch.dispatchState,
                        verificationState = verification.state,
                        verificationSummary = verification.summary,
                        mightHaveAlreadySucceeded = dispatch.mightHaveAlreadySucceeded,
                        timestampMs = clockFn()
                    )
                )

                // 7. Decide continuation / recovery
                when (verification.state) {
                    ActionVerificationState.VERIFIED -> {
                        ledger.markStepCompleted(proposal.stepId, proposal.isFinalCommit, verified = true)
                    }
                    ActionVerificationState.EXPECTED_CHANGE_OBSERVED -> {
                        ledger.markStepCompleted(proposal.stepId, proposal.isFinalCommit, verified = false)
                    }
                    ActionVerificationState.UNCERTAIN -> {
                        ledger.recordRecovery(
                            LedgerRecoveryEntry(
                                stepId = proposal.stepId,
                                action = RecoveryAction.STOP_UNCERTAIN_DO_NOT_RETRY,
                                reason = "Outcome uncertain; stopping to avoid duplicate side effects.",
                                loopDetected = false,
                                timestampMs = clockFn()
                            )
                        )
                        return finalizeSession(
                            session = session,
                            state = ControlPlaneTaskState.PARTIAL,
                            verState = ActionVerificationState.UNCERTAIN,
                            summary = verification.summary,
                            remainingUserAction = verification.remainingUserAction
                        )
                    }
                    ActionVerificationState.UNVERIFIED -> {
                        if (verification.requiresUserAction) {
                            ledger.recordTransition(ControlPlaneTaskState.WAITING_FOR_USER, verification.summary, clockFn())
                            return buildResult(
                                session = session,
                                state = ControlPlaneTaskState.WAITING_FOR_USER,
                                verState = ActionVerificationState.UNVERIFIED,
                                summary = verification.summary,
                                remainingUserAction = verification.remainingUserAction
                            )
                        }
                        ledger.markStepCompleted(proposal.stepId, proposal.isFinalCommit, verified = false)
                    }
                    ActionVerificationState.FAILED, ActionVerificationState.NOT_CHECKED -> {
                        val recovery = chooseRecovery(proposal, dispatch, ledger, session)
                        ledger.recordRecovery(
                            LedgerRecoveryEntry(proposal.stepId, recovery.action, recovery.reason, recovery.loopDetected, clockFn())
                        )
                        when (recovery.action) {
                            RecoveryAction.RETRY_SAFE -> {
                                if (recovery.suggestedBackoffMs > 0) settleFn(recovery.suggestedBackoffMs)
                                queued.addFirst(proposal.copy(observationId = null))
                            }
                            RecoveryAction.REPLAN -> {
                                session.replansUsed++
                                val nextGen = session.generation.incrementAndGet()
                                ledger.bumpGeneration(nextGen)
                                ledger.recordTransition(ControlPlaneTaskState.REPLANNING, recovery.reason, clockFn())
                                val revised = proposalSource.replan(taskId, nextGen, postObs, recovery.reason, ledger)
                                if (revised.isNotEmpty()) {
                                    queued.clear()
                                    queued.addAll(revised)
                                } else {
                                    ledger.markStepFailed(proposal.stepId)
                                }
                            }
                            RecoveryAction.STOP_UNCERTAIN_DO_NOT_RETRY -> {
                                return finalizeSession(session, ControlPlaneTaskState.PARTIAL, ActionVerificationState.UNCERTAIN, recovery.reason)
                            }
                            else -> {
                                ledger.markStepFailed(proposal.stepId)
                                val state = if (ledger.getCompletedStepIds().isNotEmpty()) ControlPlaneTaskState.PARTIAL else ControlPlaneTaskState.FAILED
                                return finalizeSession(session, state, ActionVerificationState.FAILED, verification.summary)
                            }
                        }
                    }
                }
            }
            error("Unreachable exit from autonomous task loop.")
        } finally {
            if (activeTaskId == taskId) {
                activeTaskId = null
            }
        }
    }

    private fun chooseRecovery(
        proposal: ControlPlaneProposal,
        dispatch: MotorDispatchResult,
        ledger: TaskLedger,
        session: ActiveTaskSession
    ): RecoveryDecision {
        if (dispatch.mightHaveAlreadySucceeded && proposal.actionKind.isFinalCommit) {
            return RecoveryDecision(
                action = RecoveryAction.STOP_UNCERTAIN_DO_NOT_RETRY,
                reason = "Final commit action may already have taken effect; refusing blind retry."
            )
        }
        val attempts = ledger.attemptsForSignature(proposal.actionSignature())
        val allowedAttempts = attempts.count { it.admissionVerdict == AdmissionVerdict.ALLOW }
        if (allowedAttempts >= 2) {
            return if (session.replansUsed < session.maxReplans) {
                RecoveryDecision(
                    action = RecoveryAction.REPLAN,
                    reason = "Repeated action failure ($allowedAttempts attempts); replanning.",
                    loopDetected = true
                )
            } else {
                RecoveryDecision(
                    action = RecoveryAction.STOP_TRUTHFUL_FAILURE,
                    reason = "Repeated action failure and replan budget exhausted.",
                    loopDetected = true
                )
            }
        }
        if (dispatch.dispatchState == ActionDispatchState.NOT_DISPATCHED &&
            !proposal.actionKind.isPotentiallyIrreversible
        ) {
            return RecoveryDecision(
                action = RecoveryAction.RETRY_SAFE,
                reason = "Safe non-irreversible action was not dispatched; retrying once after re-observation.",
                suggestedBackoffMs = 150L
            )
        }
        return RecoveryDecision(
            action = RecoveryAction.STOP_TRUTHFUL_FAILURE,
            reason = dispatch.errorDetail ?: "Action failed without safe retry path."
        )
    }

    private suspend fun finalizeSession(
        session: ActiveTaskSession,
        state: ControlPlaneTaskState,
        verState: ActionVerificationState,
        summary: String,
        remainingUserAction: String? = null
    ): ControllerTaskResult {
        session.ledger.finalize(state, verState, summary, clockFn())
        val trace = session.ledger.exportTrace()
        emitEvent(session.taskId, "CONTROL_${state.name}", summary, trace)
        return buildResult(session, state, verState, summary, remainingUserAction)
    }

    private fun buildResult(
        session: ActiveTaskSession,
        state: ControlPlaneTaskState,
        verState: ActionVerificationState,
        summary: String,
        remainingUserAction: String? = null
    ): ControllerTaskResult = ControllerTaskResult(
        taskId = session.taskId,
        finalState = state,
        verificationState = verState,
        summary = summary,
        finalCommitRequired = session.ledger.finalCommitRequired,
        finalCommitVerified = session.ledger.finalCommitVerified,
        completedSteps = session.ledger.getCompletedStepIds().size,
        failedSteps = session.ledger.getFailedStepIds().size,
        totalAttempts = session.ledger.getActionHistory().count { it.admissionVerdict == AdmissionVerdict.ALLOW },
        remainingUserAction = remainingUserAction,
        latestObservationId = session.ledger.currentObservationId,
        evidence = session.ledger.getEvidence(),
        diagnosticsTrace = session.ledger.exportTrace()
    )

    private suspend fun emitEvent(taskId: String, type: String, message: String, detail: String?) {
        runCatching { onLedgerEvent?.invoke(taskId, type, message, detail) }
    }
}
