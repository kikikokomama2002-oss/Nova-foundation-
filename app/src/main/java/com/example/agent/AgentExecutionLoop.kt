package com.example.agent

import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.repository.AgentRepository
import com.example.security.SecretRedactor
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.UUID

/**
 * Controlled bounded execution loop:
 * Validate -> Approval Check -> Execute -> Observe -> Evaluate -> Continue / Retry / Replan -> Verify -> Report
 */
class AgentExecutionLoop(
    private val agentRepository: AgentRepository,
    private val toolExecutionEngine: ToolExecutionEngine,
    private val replanner: AgentReplanner,
    private val onAuditLog: suspend (action: String, description: String, taskId: String, isError: Boolean, errorDetail: String?) -> Unit,
    private val backoffDelayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val onRunVerifiedForMemory: (suspend (AgentRun, List<AgentPlanStep>, com.example.domain.model.AgentVerificationReport) -> Unit)? = null,
    private val decisionEngine: com.example.reasoning.DecisionEngine? = null,
    private val notificationCoordinator: com.example.scheduler.NotificationCoordinator? = null,
    private val controlPlaneController: com.example.agent.control.AgentExecutionController? = null
) {

    private val fallbackController: com.example.agent.control.AgentExecutionController by lazy {
        com.example.agent.control.AgentExecutionController(
            observationProvider = com.example.agent.control.ObservationProvider {
                com.example.agent.control.AndroidAgentObservation.unavailable("No live observation provider attached.")
            },
            motor = com.example.agent.control.NovaToolEngineMotor(toolExecutionEngine),
            settleFn = backoffDelayFn,
            hasLiveObservationProvider = false
        )
    }

    private fun activeController(): com.example.agent.control.AgentExecutionController =
        controlPlaneController ?: fallbackController

    suspend fun runLoop(
        runId: String,
        config: AiProviderConfig,
        apiKey: String?,
        workingContextProvider: suspend (List<AgentPlanStep>) -> String,
        isPauseRequested: () -> Boolean,
        isCancelRequested: () -> Boolean,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        var run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run

        val controller = activeController()
        val originalGoal = run.goal
        val originalCriteria = run.completionCriteria.toList()
        val startTime = clockFn()
        val baseElapsedMs = run.budgetUsage.elapsedMs
        var usage = run.budgetUsage
        val reobserveCounts = mutableMapOf<String, Int>()
        val serviceRecoveryAttempts = mutableMapOf<String, Int>()
        val persistedNoProgress = controller.journalRepository?.getNoProgressState(runId)
        val lastStepErrorSignatures = persistedNoProgress?.lastStepErrorSignatures?.toMutableMap() ?: mutableMapOf()
        var consecutiveFailedSteps = persistedNoProgress?.consecutiveFailures ?: 0
        suspend fun persistNoProgress() {
            controller.journalRepository?.saveNoProgressState(
                com.example.agent.control.PersistedNoProgressState(
                    taskId = runId,
                    consecutiveFailures = consecutiveFailedSteps,
                    lastStepErrorSignatures = lastStepErrorSignatures.toMap(),
                    seenPlanSignatures = persistedNoProgress?.seenPlanSignatures.orEmpty(),
                    signatureCounts = persistedNoProgress?.signatureCounts.orEmpty(),
                    reservedAiRequests = usage.aiRequestsUsed,
                    reconciledAiRequests = usage.aiRequestsUsed,
                    reservedTokens = usage.tokensUsed,
                    reconciledTokens = usage.tokensUsed,
                    updatedAtMs = clockFn()
                )
            )
        }

        val initialSteps = agentRepository.getSteps(runId).sortedBy { it.orderIndex }
        val initialKinds = initialSteps.map {
            com.example.agent.control.ControlPlaneProposal.inferActionKind(it.toolId, it.arguments)
        }.toSet()
        val initialMaxRisk = initialSteps.maxByOrNull { it.riskLevel.ordinal }?.riskLevel
            ?: com.example.domain.model.ToolRiskLevel.LOW
        controller.syncPlanGeneration(
            taskId = runId,
            objective = run.goal,
            planVersion = run.planVersion,
            stepIds = initialSteps.map { it.stepId },
            requiresFinalCommit = initialKinds.any { it.isFinalCommit },
            plannedActionKinds = initialKinds,
            maxRiskLevel = initialMaxRisk,
            maxIterations = run.budgetLimits.maxIterations,
            maxDurationMs = run.budgetLimits.maxDurationMs
        )
        // Seed initial plan signature so replanning cannot silently replay the exact same plan.
        val initialSignature = computePlanSignature(initialSteps)
        if (initialSignature.isNotBlank()) {
            controller.recordPlanSignatureAndCheckDuplicate(runId, initialSignature)
        }
        controller.clearPauseForResume(runId)

        while (true) {
            if (isCancelRequested()) {
                controller.requestCancel(runId)
                return finishAsCancelled(run, agentRepository.getSteps(runId))
            }
            if (isPauseRequested()) {
                controller.requestPause(runId)
                return transitionRun(run, AgentTaskState.PAUSED, stopReason = "Paused by user.")
            }

            usage = usage.copy(elapsedMs = baseElapsedMs + (clockFn() - startTime).coerceAtLeast(0L))
            run = run.copy(budgetUsage = usage)

            val steps = agentRepository.getSteps(runId).sortedBy { it.orderIndex }
            val completedIds = steps.filter { it.status == AgentStepStatus.COMPLETED }.map { it.stepId }.toSet()
            val pendingSteps = steps.filter { !it.status.isTerminal }

            if (pendingSteps.isEmpty()) {
                return finalizeAndVerify(run.copy(budgetUsage = usage), steps)
            }

            val budgetCheck = AgentBudgetManager.checkBeforeIteration(run.budgetLimits, usage, steps.size)
            if (budgetCheck is BudgetCheckResult.Exhausted) {
                return pauseForBudgetExhausted(run.copy(budgetUsage = usage), steps, budgetCheck)
            }

            val uncertainStep = pendingSteps.firstOrNull { it.status == AgentStepStatus.UNCERTAIN_AFTER_RESTART }
            if (uncertainStep != null) {
                val reason = "Step \"${uncertainStep.description}\" was interrupted by restart. Review and approve or cancel."
                recordEvent(runId, "RESTART_REVIEW_REQUIRED", reason)
                return transitionRun(
                    run.copy(budgetUsage = usage),
                    AgentTaskState.WAITING_FOR_APPROVAL,
                    stopReason = reason
                )
            }

            val readyStep = pendingSteps.firstOrNull { step ->
                step.dependsOn.all { it in completedIds }
            }

            if (readyStep == null) {
                return finalizeAndVerify(run.copy(budgetUsage = usage), steps)
            }

            // Move to RUNNING; controller admission owns ALL approval & policy decisions.
            run = transitionRun(
                run.copy(
                    budgetUsage = usage.copy(iterationsUsed = usage.iterationsUsed + 1),
                    currentStepIndex = readyStep.orderIndex
                ),
                AgentTaskState.RUNNING,
                stopReason = null
            ) ?: return agentRepository.getRun(runId)
            usage = run.budgetUsage

            val startedStep = readyStep.copy(
                status = if (readyStep.retryCount > 0) AgentStepStatus.RETRYING else AgentStepStatus.RUNNING,
                startedAt = clockFn(),
                errorDetail = null
            )
            agentRepository.upsertStep(startedStep)

            val completedSteps = steps.filter { it.status == AgentStepStatus.COMPLETED }
            val resolvedArgs = resolveArgumentTemplates(readyStep.arguments, completedSteps)
            val approvedFingerprint = readyStep.resultEvidence[APPROVED_FINGERPRINT_KEY]
            val resolvedFingerprint = toolExecutionEngine.canonicalApprovalFingerprint(readyStep.toolId, resolvedArgs)
            val hasValidFingerprintApproval = readyStep.approvalStatus == AgentApprovalStatus.APPROVED &&
                approvedFingerprint != null &&
                approvedFingerprint == resolvedFingerprint

            val crossAppAction = resolvedArgs["action"]?.trim()?.lowercase().orEmpty()
            val isCrossAppUiStep = readyStep.toolId == com.example.automation.CrossAppWorkflowTool.TOOL_ID &&
                crossAppAction !in setOf("", "automation_status", "list_strategies")
            val a11yReady = controller.assessCapabilities()?.accessibility?.backendExecutable == true
            val actionKind = com.example.agent.control.ControlPlaneProposal.inferActionKind(readyStep.toolId, resolvedArgs)
            val proposal = com.example.agent.control.ControlPlaneProposal(
                proposalId = "${readyStep.stepId}_v${run.planVersion}_a${readyStep.retryCount}",
                taskId = runId,
                stepId = readyStep.stepId,
                generation = run.planVersion,
                observationId = null,
                toolId = readyStep.toolId,
                description = readyStep.description,
                arguments = resolvedArgs,
                actionKind = actionKind,
                targetPackage = resolvedArgs["target_package"],
                targetDescription = resolvedArgs["target_app"] ?: resolvedArgs["contact"] ?: resolvedArgs["target"],
                isFinalCommit = actionKind.isFinalCommit,
                requiresObservation = (readyStep.toolId == "ui_automation" || (isCrossAppUiStep && a11yReady)) &&
                    controller.hasLiveObservationProvider,
                riskLevel = readyStep.riskLevel,
                expectedOutcomeSummary = readyStep.expectedResult,
                expectedPackageAfter = resolvedArgs["expected_package_after"],
                expectedTextAfter = resolvedArgs["expected_text_after"],
                requiresUserConfirmation = readyStep.requiresApproval,
                approvedFingerprint = if (hasValidFingerprintApproval) approvedFingerprint else null,
                currentFingerprint = resolvedFingerprint
            )

            // AUTHORITATIVE SINGLE EXECUTION OWNER: Controller performs Observe -> Admit -> Motor Dispatch -> Settle -> Re-observe -> Verify.
            val cpOutcome = try {
                controller.executeAuthoritativeStep(
                    taskId = runId,
                    objective = run.goal,
                    proposal = proposal,
                    executionContext = ToolExecutionContext(
                        conversationId = run.sourceConversationId,
                        taskId = runId,
                        stepIndex = readyStep.orderIndex,
                        source = "AGENT_CONTROLLER",
                        userConfirmed = hasValidFingerprintApproval,
                        privacyRedactLogs = privacyRedactLogs,
                        approvedActionFingerprint = approvedFingerprint
                    ),
                    settleDelayMs = when {
                        proposal.requiresObservation -> 200L
                        isCrossAppUiStep -> 200L
                        else -> 0L
                    },
                    maxIterations = run.budgetLimits.maxIterations,
                    maxDurationMs = run.budgetLimits.maxDurationMs,
                    elapsedMsOverride = usage.elapsedMs
                )
            } catch (ce: CancellationException) {
                controller.requestCancel(runId)
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.CANCELLED,
                        errorCategory = AgentErrorCategory.USER_CANCELLED,
                        errorDetail = "Cancelled during execution.",
                        finishedAt = clockFn()
                    )
                )
                finishAsCancelled(run, agentRepository.getSteps(runId))
                throw ce
            }

            if (!cpOutcome.decision.isAllowed) {
                when (val rejection = handleAdmissionRejection(
                    controller = controller,
                    run = run,
                    startedStep = startedStep,
                    readyStep = readyStep,
                    decision = cpOutcome.decision,
                    usage = usage,
                    reobserveCounts = reobserveCounts,
                    serviceRecoveryAttempts = serviceRecoveryAttempts,
                    isPauseRequested = isPauseRequested,
                    isCancelRequested = isCancelRequested
                )) {
                    is AdmissionRejectionOutcome.Continue -> continue
                    is AdmissionRejectionOutcome.Stop -> return rejection.run
                }
            }

            val dispatch = cpOutcome.dispatch
            val verification = cpOutcome.verification
            val result: ToolExecutionResult = dispatch?.rawToolResult
                ?: ToolExecutionResult.Failed(
                    error = verification.summary,
                    errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
                )

            val outcomeEval = decisionEngine?.evaluateStepOutcome(
                run = run,
                executedStep = startedStep,
                result = result,
                allSteps = steps,
                limits = run.budgetLimits,
                usage = usage
            )
            if (outcomeEval != null) {
                recordEvent(
                    runId,
                    "STEP_EVALUATION",
                    "${readyStep.toolId}: ${outcomeEval.decision.label}",
                    outcomeEval.rationale
                )
            }

            when (result) {
                is ToolExecutionResult.Succeeded -> {
                    val safeSummary = SecretRedactor.redact(result.summary)
                    val safeEvidence = result.output
                        .filterKeys { !it.startsWith("_") }
                        .mapValues { SecretRedactor.redact(it.value) }
                        .toMutableMap()
                    verification.preObservationId?.let { safeEvidence["cp_observation_pre"] = it }
                    verification.postObservationId?.let { safeEvidence["cp_observation_post"] = it }
                    if (dispatch != null) {
                        safeEvidence["cp_dispatch_state"] = dispatch.dispatchState.name
                        safeEvidence["cp_backend"] = dispatch.backend.name
                    }
                    safeEvidence["cp_verification_state"] = verification.state.name
                    safeEvidence["cp_action_kind"] = cpOutcome.proposal.actionKind.name

                    // Controller verification is authoritative: raw tool success can NEVER override UNVERIFIED/UNCERTAIN/FAILED.
                    if (verification.state == com.example.agent.control.ActionVerificationState.UNCERTAIN) {
                        val uncertainReason = verification.remainingUserAction
                            ?: "Outcome for \"${readyStep.description}\" is uncertain after dispatch. Check the target app before retrying; dependent steps were blocked."
                        agentRepository.upsertStep(
                            startedStep.copy(
                                status = AgentStepStatus.UNCERTAIN_AFTER_RESTART,
                                resultSummary = safeSummary,
                                resultEvidence = safeEvidence,
                                errorCategory = AgentErrorCategory.UNEXPECTED_RESULT,
                                errorDetail = SecretRedactor.redact(uncertainReason),
                                verificationStatus = AgentVerificationStatus.UNVERIFIABLE,
                                finishedAt = clockFn()
                            )
                        )
                        consecutiveFailedSteps++
                        persistNoProgress()
                        recordEvent(runId, "STEP_UNCERTAIN_DO_NOT_RETRY", "${readyStep.toolId}: outcome uncertain", uncertainReason)
                        return transitionRun(
                            run.copy(budgetUsage = usage),
                            AgentTaskState.WAITING_FOR_USER_INTERACTION,
                            stopReason = uncertainReason
                        )
                    }

                    val stepVerification = when (verification.state) {
                        com.example.agent.control.ActionVerificationState.VERIFIED ->
                            classifyStepVerificationStatus(readyStep.toolId, result)
                        com.example.agent.control.ActionVerificationState.EXPECTED_CHANGE_OBSERVED,
                        com.example.agent.control.ActionVerificationState.UNVERIFIED,
                        com.example.agent.control.ActionVerificationState.NOT_CHECKED ->
                            if (verification.requiresUserAction) {
                                AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
                            } else {
                                AgentVerificationStatus.COMPLETED_UNVERIFIED
                            }
                        com.example.agent.control.ActionVerificationState.UNCERTAIN ->
                            AgentVerificationStatus.UNVERIFIABLE
                        com.example.agent.control.ActionVerificationState.FAILED ->
                            AgentVerificationStatus.FAILED
                    }

                    agentRepository.upsertStep(
                        startedStep.copy(
                            status = if (stepVerification == AgentVerificationStatus.FAILED) AgentStepStatus.FAILED else AgentStepStatus.COMPLETED,
                            resultSummary = safeSummary,
                            resultEvidence = safeEvidence,
                            errorCategory = null,
                            errorDetail = if (stepVerification == AgentVerificationStatus.FAILED) verification.summary else null,
                            verificationStatus = stepVerification,
                            finishedAt = clockFn()
                        )
                    )
                    if (stepVerification != AgentVerificationStatus.FAILED) {
                        consecutiveFailedSteps = 0
                        lastStepErrorSignatures.remove(readyStep.stepId)
                    } else {
                        consecutiveFailedSteps++
                    }
                    persistNoProgress()
                    recordEvent(runId, "STEP_COMPLETED", "${readyStep.toolId} (${stepVerification.label})", safeSummary)
                }

                is ToolExecutionResult.NeedsConfirmation -> {
                    agentRepository.upsertStep(
                        startedStep.copy(
                            status = AgentStepStatus.WAITING_FOR_APPROVAL,
                            approvalStatus = AgentApprovalStatus.PENDING,
                            errorDetail = result.reason
                        )
                    )
                    recordEvent(runId, "APPROVAL_REQUIRED", result.reason, readyStep.toolId)
                    runCatching {
                        notificationCoordinator?.notifyApprovalNeeded(
                            taskTitle = run.goal.take(60),
                            reason = result.reason,
                            agentRunId = runId
                        )
                    }
                    return transitionRun(run, AgentTaskState.WAITING_FOR_APPROVAL, stopReason = result.reason)
                }

                else -> {
                    val classified = AgentErrorClassifier.classifyToolResult(
                        result = result,
                        attempt = readyStep.retryCount,
                        isFinalCommit = cpOutcome.proposal.isFinalCommit
                    )
                    val errorSig = "${readyStep.toolId}:${classified.category.name}:${classified.message.trim().lowercase().take(160)}"
                    val repeatedIdenticalFailure = lastStepErrorSignatures[readyStep.stepId] == errorSig
                    lastStepErrorSignatures[readyStep.stepId] = errorSig
                    consecutiveFailedSteps++
                    persistNoProgress()

                    val invalidSchemaOrUnknown = result is ToolExecutionResult.Failed &&
                        result.errorType == com.example.domain.model.ToolErrorType.INVALID_ARGUMENTS ||
                        result is ToolExecutionResult.Denied
                    val uncertainCommit = (dispatch?.dispatchState == com.example.agent.control.ActionDispatchState.UNCERTAIN ||
                        verification.state == com.example.agent.control.ActionVerificationState.UNCERTAIN) &&
                        cpOutcome.proposal.isFinalCommit
                    val loopBlocked = outcomeEval?.loopRiskDetected == true ||
                        outcomeEval?.decision == com.example.domain.model.StepEvaluationDecision.STOP_UNSUPPORTED ||
                        repeatedIdenticalFailure ||
                        consecutiveFailedSteps >= MAX_CONSECUTIVE_FAILURES
                    val canRetry = !invalidSchemaOrUnknown &&
                        !uncertainCommit &&
                        !loopBlocked &&
                        classified.retryable &&
                        AgentBudgetManager.canRetryStep(readyStep.retryCount, readyStep.maxRetries, run.budgetLimits)

                    if (canRetry) {
                        val nextRetry = readyStep.retryCount + 1
                        agentRepository.upsertStep(
                            startedStep.copy(
                                status = AgentStepStatus.RETRYING,
                                retryCount = nextRetry,
                                errorCategory = classified.category,
                                errorDetail = SecretRedactor.redact(classified.message)
                            )
                        )
                        recordEvent(
                            runId,
                            "STEP_RETRY",
                            "Retrying ${readyStep.toolId} ($nextRetry/${readyStep.maxRetries}) after ${classified.category.label}",
                            classified.message
                        )
                        onAuditLog(
                            "Agent Retry",
                            "Retrying ${readyStep.toolId} ($nextRetry/${readyStep.maxRetries})",
                            runId,
                            false,
                            classified.message
                        )
                        run = transitionRun(run, AgentTaskState.RETRYING) ?: return agentRepository.getRun(runId)
                        if (classified.recommendedBackoffMs > 0L) {
                            backoffDelayFn(classified.recommendedBackoffMs)
                        }
                        continue
                    }

                    val isDisconnectedServiceError = result is ToolExecutionResult.Failed &&
                        result.errorType == com.example.domain.model.ToolErrorType.EXECUTION_FAILED &&
                        (result.error.contains("binder", ignoreCase = true) ||
                            result.error.contains("not connected", ignoreCase = true) ||
                            result.error.contains("disconnected", ignoreCase = true))
                    val failVerification = when (result) {
                        is ToolExecutionResult.MissingPermission ->
                            if (repeatedIdenticalFailure) AgentVerificationStatus.FAILED
                            else AgentVerificationStatus.WAITING_FOR_PERMISSION
                        is ToolExecutionResult.NotImplemented -> AgentVerificationStatus.UNSUPPORTED
                        is ToolExecutionResult.Cancelled -> AgentVerificationStatus.CANCELLED
                        is ToolExecutionResult.Failed -> when (result.errorType) {
                            com.example.domain.model.ToolErrorType.PERMISSION_DENIED ->
                                if (repeatedIdenticalFailure || isDisconnectedServiceError) {
                                    AgentVerificationStatus.FAILED
                                } else {
                                    AgentVerificationStatus.WAITING_FOR_PERMISSION
                                }
                            com.example.domain.model.ToolErrorType.UNSUPPORTED_OPERATION ->
                                AgentVerificationStatus.UNSUPPORTED
                            com.example.domain.model.ToolErrorType.CANCELLED ->
                                AgentVerificationStatus.CANCELLED
                            else -> AgentVerificationStatus.FAILED
                        }
                        else -> AgentVerificationStatus.FAILED
                    }

                    val failureMessage = when {
                        repeatedIdenticalFailure -> "Stopped after repeated identical failure on \"${readyStep.description}\": ${classified.message}"
                        consecutiveFailedSteps >= MAX_CONSECUTIVE_FAILURES -> "Stopped after $consecutiveFailedSteps consecutive failed attempts: ${classified.message}"
                        outcomeEval?.loopRiskDetected == true || outcomeEval?.decision == com.example.domain.model.StepEvaluationDecision.STOP_UNSUPPORTED ->
                            outcomeEval.rationale
                        else -> classified.message
                    }
                    val failureEvidence = buildMap {
                        putAll(startedStep.resultEvidence)
                        if (isDisconnectedServiceError) {
                            put("cp_blocker_type", "SERVICE_CONNECTION_DISCONNECTED")
                        } else if (failVerification == AgentVerificationStatus.WAITING_FOR_PERMISSION) {
                            put("cp_blocker_type", "MISSING_PERMISSION")
                        }
                    }
                    val failedStep = startedStep.copy(
                        status = AgentStepStatus.FAILED,
                        resultEvidence = failureEvidence,
                        errorCategory = classified.category,
                        errorDetail = SecretRedactor.redact(failureMessage),
                        verificationStatus = failVerification,
                        finishedAt = clockFn()
                    )
                    agentRepository.upsertStep(failedStep)

                    emitStructuredFailure(
                        controller = controller,
                        run = run,
                        step = failedStep,
                        category = classified.category,
                        retryEligible = false,
                        recoveryResult = if (uncertainCommit) "STOP_UNCERTAIN_DO_NOT_RETRY" else if (loopBlocked) "STOP_LOOP_GUARD" else if (classified.shouldReplan) "REPLAN_CANDIDATE" else "FINAL_FAILURE",
                        userMessage = failureMessage,
                        diagnosticDetail = verification.summary
                    )

                    val canReplan = !uncertainCommit &&
                        !loopBlocked &&
                        classified.shouldReplan &&
                        AgentBudgetManager.canReplan(usage.replansUsed, run.budgetLimits) &&
                        AgentBudgetManager.checkBeforeAiRequest(run.budgetLimits, usage) is BudgetCheckResult.WithinLimits

                    if (canReplan) {
                        when (val replanStep = handleReplanAttempt(
                            controller = controller,
                            run = run,
                            usage = usage,
                            originalGoal = originalGoal,
                            originalCriteria = originalCriteria,
                            failedStep = failedStep,
                            classified = classified,
                            workingContextProvider = workingContextProvider,
                            config = config,
                            apiKey = apiKey
                        )) {
                            is ReplanStepOutcome.Continue -> {
                                run = replanStep.run
                                usage = replanStep.usage
                                continue
                            }
                            is ReplanStepOutcome.Stop -> return replanStep.run
                            is ReplanStepOutcome.FallThrough -> {
                                run = replanStep.run
                                usage = replanStep.usage
                            }
                        }
                    }

                    return finalizeAndVerify(
                        run.copy(budgetUsage = usage, stopReason = run.stopReason ?: failureMessage),
                        agentRepository.getSteps(runId)
                    )
                }
            }
        }
    }

    private sealed interface AdmissionRejectionOutcome {
        data object Continue : AdmissionRejectionOutcome
        data class Stop(val run: AgentRun?) : AdmissionRejectionOutcome
    }

    private sealed interface ReplanStepOutcome {
        data class Continue(val run: AgentRun, val usage: com.example.domain.model.AgentBudgetUsage) : ReplanStepOutcome
        data class FallThrough(val run: AgentRun, val usage: com.example.domain.model.AgentBudgetUsage) : ReplanStepOutcome
        data class Stop(val run: AgentRun?) : ReplanStepOutcome
    }

    private suspend fun handleAdmissionRejection(
        controller: com.example.agent.control.AgentExecutionController,
        run: AgentRun,
        startedStep: AgentPlanStep,
        readyStep: AgentPlanStep,
        decision: com.example.agent.control.AdmissionDecision,
        usage: com.example.domain.model.AgentBudgetUsage,
        reobserveCounts: MutableMap<String, Int>,
        serviceRecoveryAttempts: MutableMap<String, Int>,
        isPauseRequested: () -> Boolean,
        isCancelRequested: () -> Boolean
    ): AdmissionRejectionOutcome {
        val runId = run.id
        recordEvent(runId, "ADMISSION_${decision.verdict.name}", "${readyStep.toolId}: ${decision.reason}", decision.ruleId)
        return when (decision.verdict) {
            com.example.agent.control.AdmissionVerdict.REQUIRE_CONFIRMATION -> {
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.WAITING_FOR_APPROVAL,
                        approvalStatus = AgentApprovalStatus.PENDING,
                        errorDetail = decision.reason
                    )
                )
                onAuditLog("Agent Approval Required", decision.reason, runId, false, null)
                runCatching {
                    notificationCoordinator?.notifyApprovalNeeded(
                        taskTitle = run.goal.take(60),
                        reason = decision.reason,
                        agentRunId = runId
                    )
                }
                AdmissionRejectionOutcome.Stop(transitionRun(run, AgentTaskState.WAITING_FOR_APPROVAL, stopReason = decision.reason))
            }
            com.example.agent.control.AdmissionVerdict.REOBSERVE -> {
                val count = (reobserveCounts[readyStep.stepId] ?: 0) + 1
                reobserveCounts[readyStep.stepId] = count
                if (count <= MAX_REOBSERVE_ATTEMPTS) {
                    recordEvent(
                        runId,
                        "REOBSERVE_RETRY",
                        "Re-observing before ${readyStep.toolId} ($count/$MAX_REOBSERVE_ATTEMPTS): ${decision.reason}"
                    )
                    backoffDelayFn(150L)
                    agentRepository.upsertStep(startedStep.copy(status = AgentStepStatus.PENDING))
                    return AdmissionRejectionOutcome.Continue
                }
                val failure = emitStructuredFailure(
                    controller = controller,
                    run = run,
                    step = startedStep,
                    category = AgentErrorCategory.UNEXPECTED_RESULT,
                    retryEligible = false,
                    recoveryResult = "REOBSERVE_EXHAUSTED",
                    userMessage = "Fresh screen observation remained unavailable after $count attempts: ${decision.reason}",
                    diagnosticDetail = decision.ruleId
                )
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.FAILED,
                        errorCategory = failure.category,
                        errorDetail = failure.userMessage,
                        verificationStatus = AgentVerificationStatus.UNVERIFIED,
                        finishedAt = clockFn()
                    )
                )
                AdmissionRejectionOutcome.Stop(
                    finalizeAndVerify(run.copy(budgetUsage = usage, stopReason = failure.userMessage), agentRepository.getSteps(runId))
                )
            }
            com.example.agent.control.AdmissionVerdict.BLOCKED_BY_CAPABILITY -> {
                val capId = decision.metadata["capability_id"].orEmpty()
                val capState = decision.metadata["capability_state"].orEmpty()
                val isServiceConnection = capState == "NEEDS_SERVICE_CONNECTION" ||
                    decision.metadata["is_service_connection"] == "true"
                val isRepeatedBlocker = decision.metadata["repeated_permission_request"] == "true"

                // When permission/setting is already enabled but the binder isn't connected yet,
                // perform ONE bounded async wait/recovery before terminating honestly.
                if (isServiceConnection && capId.isNotBlank() && (serviceRecoveryAttempts[capId] ?: 0) < 1) {
                    serviceRecoveryAttempts[capId] = (serviceRecoveryAttempts[capId] ?: 0) + 1
                    recordEvent(runId, "SERVICE_RECOVERY_CHECK", "Waiting briefly for $capId service binder connection before failing.")
                    val recovered = controller.tryRecoverCapability(capId)
                    if (recovered) {
                        controller.clearPermissionBlockers(runId)
                        agentRepository.upsertStep(startedStep.copy(status = AgentStepStatus.PENDING))
                        recordEvent(runId, "SERVICE_RECOVERY_SUCCEEDED", "$capId service binder connected; continuing step ${readyStep.stepId}.")
                        return AdmissionRejectionOutcome.Continue
                    }
                    recordEvent(runId, "SERVICE_RECOVERY_FAILED", "$capId remained disconnected after bounded reconnection check.")
                }

                val verStatus = when {
                    capState == "UNSUPPORTED" -> AgentVerificationStatus.UNSUPPORTED
                    isServiceConnection -> AgentVerificationStatus.FAILED
                    isRepeatedBlocker -> AgentVerificationStatus.FAILED
                    else -> AgentVerificationStatus.WAITING_FOR_PERMISSION
                }
                val blockerType = when {
                    capState == "UNSUPPORTED" -> "UNSUPPORTED"
                    isServiceConnection -> "SERVICE_CONNECTION_DISCONNECTED"
                    isRepeatedBlocker -> "REPEATED_PERMISSION_BLOCKER"
                    else -> "MISSING_PERMISSION"
                }
                val recoveryCode = when {
                    isServiceConnection -> "SERVICE_DISCONNECTED_STOP"
                    isRepeatedBlocker -> "REPEATED_PERMISSION_STOP"
                    else -> "BLOCKED_BY_CAPABILITY"
                }
                val setupAction = decision.metadata["setup_action"]
                val baseMsg = when {
                    isServiceConnection ->
                        "Service enabled in Settings, but live binder remained disconnected after bounded check (not a missing permission): ${decision.reason}"
                    isRepeatedBlocker ->
                        "Stopped without re-requesting: ${decision.reason} (already requested once and still unavailable)."
                    else -> decision.reason
                }
                val userMsg = if (!setupAction.isNullOrBlank() && !baseMsg.contains(setupAction, ignoreCase = true)) {
                    "$baseMsg Next step: $setupAction"
                } else {
                    baseMsg
                }
                val failure = emitStructuredFailure(
                    controller = controller,
                    run = run,
                    step = startedStep,
                    category = AgentErrorCategory.MISSING_CAPABILITY_OR_PERMISSION,
                    retryEligible = false,
                    recoveryResult = recoveryCode,
                    userMessage = userMsg,
                    diagnosticDetail = "capability_id=$capId capability_state=$capState blocker_type=$blockerType repeated=$isRepeatedBlocker rule=${decision.ruleId}"
                )
                val evidence = buildMap {
                    putAll(startedStep.resultEvidence)
                    put("cp_blocker_type", blockerType)
                    if (capId.isNotBlank()) put("cp_capability_id", capId)
                    put("cp_capability_state", capState)
                }
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.FAILED,
                        resultEvidence = evidence,
                        errorCategory = failure.category,
                        errorDetail = failure.userMessage,
                        verificationStatus = verStatus,
                        finishedAt = clockFn()
                    )
                )
                AdmissionRejectionOutcome.Stop(
                    finalizeAndVerify(run.copy(budgetUsage = usage, stopReason = failure.userMessage), agentRepository.getSteps(runId))
                )
            }
            else -> {
                if (isCancelRequested() || decision.ruleId == "task_cancelled") {
                    return AdmissionRejectionOutcome.Stop(finishAsCancelled(run, agentRepository.getSteps(runId)))
                }
                if (isPauseRequested() || decision.ruleId == "human_takeover_active") {
                    return AdmissionRejectionOutcome.Stop(transitionRun(run, AgentTaskState.PAUSED, stopReason = decision.reason))
                }
                val failure = emitStructuredFailure(
                    controller = controller,
                    run = run,
                    step = startedStep,
                    category = AgentErrorCategory.UNEXPECTED_RESULT,
                    retryEligible = false,
                    recoveryResult = decision.verdict.name,
                    userMessage = decision.reason,
                    diagnosticDetail = decision.ruleId
                )
                agentRepository.upsertStep(
                    startedStep.copy(
                        status = AgentStepStatus.FAILED,
                        errorCategory = failure.category,
                        errorDetail = failure.userMessage,
                        verificationStatus = AgentVerificationStatus.FAILED,
                        finishedAt = clockFn()
                    )
                )
                AdmissionRejectionOutcome.Stop(
                    finalizeAndVerify(run.copy(budgetUsage = usage, stopReason = failure.userMessage), agentRepository.getSteps(runId))
                )
            }
        }
    }

    private suspend fun handleReplanAttempt(
        controller: com.example.agent.control.AgentExecutionController,
        run: AgentRun,
        usage: com.example.domain.model.AgentBudgetUsage,
        originalGoal: String,
        originalCriteria: List<String>,
        failedStep: AgentPlanStep,
        classified: ClassifiedAgentError,
        workingContextProvider: suspend (List<AgentPlanStep>) -> String,
        config: AiProviderConfig,
        apiKey: String?
    ): ReplanStepOutcome {
        val runId = run.id
        val replanningRun = transitionRun(run, AgentTaskState.REPLANNING)
            ?: return ReplanStepOutcome.Stop(agentRepository.getRun(runId))
        val updatedSteps = agentRepository.getSteps(runId)
        val workingCtx = workingContextProvider(updatedSteps)
        val outcome = replanner.replan(
            runId = runId,
            goal = originalGoal,
            currentPlanVersion = replanningRun.planVersion,
            existingSteps = updatedSteps,
            failedStep = failedStep,
            error = classified,
            workingContext = workingCtx,
            config = config,
            apiKey = apiKey,
            limits = replanningRun.budgetLimits
        )
        val tokensConsumed = when (outcome) {
            is AgentReplanOutcome.Revised -> outcome.usage?.resolvedTotal() ?: 0
            is AgentReplanOutcome.CannotReplan -> outcome.usage?.resolvedTotal() ?: 0
        }
        val newUsage = usage.copy(
            replansUsed = usage.replansUsed + 1,
            aiRequestsUsed = usage.aiRequestsUsed + 1,
            tokensUsed = usage.tokensUsed + tokensConsumed
        )
        val postReplanBudget = AgentBudgetManager.checkBeforeIteration(replanningRun.budgetLimits, newUsage)
        return when (outcome) {
            is AgentReplanOutcome.Revised -> {
                val planSignature = computePlanSignature(outcome.plan.steps)
                if (controller.recordPlanSignatureAndCheckDuplicate(runId, planSignature)) {
                    val dupReason = "Stopped because replanning generated the same plan without new progress."
                    recordEvent(runId, "REPLAN_REJECTED_DUPLICATE", dupReason)
                    ReplanStepOutcome.Stop(
                        finalizeAndVerify(
                            replanningRun.copy(budgetUsage = newUsage, stopReason = dupReason),
                            agentRepository.getSteps(runId)
                        )
                    )
                } else {
                    val mergedCriteria = (originalCriteria + outcome.plan.completionCriteria).distinct()
                    val revisedSteps = outcome.plan.steps.map { s -> s.copy(planVersion = outcome.plan.version) }
                    val revisedKinds = revisedSteps.map {
                        com.example.agent.control.ControlPlaneProposal.inferActionKind(it.toolId, it.arguments)
                    }.toSet()
                    val revisedMaxRisk = revisedSteps.maxByOrNull { it.riskLevel.ordinal }?.riskLevel
                        ?: com.example.domain.model.ToolRiskLevel.LOW
                    val policyValid = controller.syncPlanGeneration(
                        taskId = runId,
                        objective = originalGoal,
                        planVersion = outcome.plan.version,
                        stepIds = revisedSteps.map { it.stepId },
                        requiresFinalCommit = revisedKinds.any { it.isFinalCommit },
                        plannedActionKinds = revisedKinds,
                        maxRiskLevel = revisedMaxRisk,
                        maxIterations = replanningRun.budgetLimits.maxIterations,
                        maxDurationMs = replanningRun.budgetLimits.maxDurationMs
                    )
                    agentRepository.replaceSteps(runId, revisedSteps)
                    val updatedRun = replanningRun.copy(
                        planVersion = outcome.plan.version,
                        planRationale = outcome.plan.rationale,
                        completionCriteria = mergedCriteria,
                        budgetUsage = newUsage,
                        updatedAt = clockFn()
                    )
                    if (postReplanBudget is BudgetCheckResult.Exhausted) {
                        return ReplanStepOutcome.Stop(pauseForBudgetExhausted(updatedRun, revisedSteps, postReplanBudget))
                    }
                    val readyRun = transitionRun(updatedRun, AgentTaskState.PLAN_READY)
                        ?: return ReplanStepOutcome.Stop(agentRepository.getRun(runId))
                    recordEvent(
                        runId,
                        "REPLAN_APPLIED",
                        "${outcome.changeSummary}${if (!policyValid) " (policy invalidated; fresh consent required)" else ""}",
                        outcome.plan.replanReason
                    )
                    onAuditLog("Agent Replanned", outcome.changeSummary, runId, false, null)
                    ReplanStepOutcome.Continue(readyRun, newUsage)
                }
            }
            is AgentReplanOutcome.CannotReplan -> {
                recordEvent(runId, "REPLAN_STOPPED", outcome.reason)
                if (postReplanBudget is BudgetCheckResult.Exhausted) {
                    ReplanStepOutcome.Stop(
                        pauseForBudgetExhausted(
                            replanningRun.copy(budgetUsage = newUsage),
                            agentRepository.getSteps(runId),
                            postReplanBudget
                        )
                    )
                } else {
                    val saved = replanningRun.copy(budgetUsage = newUsage, stopReason = outcome.reason)
                    agentRepository.upsertRun(saved)
                    ReplanStepOutcome.FallThrough(saved, newUsage)
                }
            }
        }
    }

    private suspend fun emitStructuredFailure(
        controller: com.example.agent.control.AgentExecutionController,
        run: AgentRun,
        step: AgentPlanStep,
        category: AgentErrorCategory,
        retryEligible: Boolean,
        recoveryResult: String,
        userMessage: String,
        diagnosticDetail: String
    ): com.example.agent.control.StructuredFailureEvent {
        val event = com.example.agent.control.StructuredFailureEvent(
            taskId = run.id,
            stepId = step.stepId,
            toolCallId = "${step.stepId}_v${run.planVersion}_a${step.retryCount}",
            toolId = step.toolId,
            planVersion = run.planVersion,
            attemptNumber = step.retryCount + 1,
            retryNumber = step.retryCount,
            replanGeneration = run.planVersion,
            category = category,
            retryEligible = retryEligible,
            recoveryResult = recoveryResult,
            severity = com.example.agent.control.FailureSeverity.ERROR,
            userMessage = userMessage,
            diagnosticDetail = diagnosticDetail,
            timestampMs = clockFn()
        ).redacted()
        if (controller.recordAndShouldEmitFailure(event)) {
            recordEvent(
                run.id,
                "STEP_FAILED",
                "${step.toolId} failed (${event.category.label}): ${event.userMessage}",
                event.toLogDetail()
            )
            onAuditLog("Agent Step Failed", "${step.toolId} failed: ${event.userMessage}", run.id, true, event.toLogDetail())
        }
        return event
    }

    private fun computePlanSignature(steps: List<AgentPlanStep>): String =
        steps.filter { !it.status.isTerminal }
            .sortedBy { it.orderIndex }
            .joinToString("||") { s ->
                "${s.toolId}:${s.arguments.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value.trim().lowercase()}" }}"
            }

    private suspend fun pauseForBudgetExhausted(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        budgetCheck: BudgetCheckResult.Exhausted
    ): AgentRun {
        val verification = AgentResultVerifier.verify(run, steps)
        val pausedCandidate = run.copy(
            state = AgentTaskState.PAUSED,
            stopReason = budgetCheck.reason,
            updatedAt = clockFn()
        )
        val synthesized = AgentResponseSynthesizer.synthesize(
            run = pausedCandidate,
            steps = steps,
            verification = verification,
            terminalState = AgentTaskState.PAUSED
        )
        val paused = pausedCandidate.copy(
            verificationStatus = verification.status,
            finalReportSummary = synthesized,
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(paused)
        recordEvent(run.id, "BUDGET_EXHAUSTED", budgetCheck.reason, budgetCheck.limitName)
        onAuditLog("Agent Budget Limit", budgetCheck.reason, run.id, true, budgetCheck.reason)
        return paused
    }

    private suspend fun finalizeAndVerify(run: AgentRun, steps: List<AgentPlanStep>): AgentRun {
        val verifying = transitionRun(run, AgentTaskState.VERIFYING) ?: run
        val verification = AgentResultVerifier.verify(verifying, steps)
        val failedSteps = steps.filter { it.status == AgentStepStatus.FAILED }
        val allFailedWaitingPermission = failedSteps.isNotEmpty() &&
            failedSteps.all { it.verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION }
        val hasNonTerminalSteps = steps.any { !it.status.isTerminal }
        val terminalState = when {
            allFailedWaitingPermission -> AgentTaskState.PAUSED
            else -> when (verification.status) {
                AgentVerificationStatus.VERIFIED_SUCCESS ->
                    if (hasNonTerminalSteps) AgentTaskState.PARTIALLY_COMPLETED else AgentTaskState.COMPLETED
                AgentVerificationStatus.WAITING_FOR_USER_INTERACTION -> AgentTaskState.WAITING_FOR_USER_INTERACTION
                AgentVerificationStatus.COMPLETED_UNVERIFIED -> AgentTaskState.PARTIALLY_COMPLETED
                AgentVerificationStatus.PARTIAL -> AgentTaskState.PARTIALLY_COMPLETED
                AgentVerificationStatus.FAILED,
                AgentVerificationStatus.UNSUPPORTED -> AgentTaskState.FAILED
                AgentVerificationStatus.WAITING_FOR_APPROVAL -> AgentTaskState.WAITING_FOR_APPROVAL
                AgentVerificationStatus.WAITING_FOR_PERMISSION -> AgentTaskState.PAUSED
                AgentVerificationStatus.CANCELLED -> AgentTaskState.CANCELLED
                AgentVerificationStatus.UNVERIFIABLE,
                AgentVerificationStatus.UNVERIFIED -> AgentTaskState.PARTIALLY_COMPLETED
            }
        }
        val effectiveVerificationStatus = if (allFailedWaitingPermission) {
            AgentVerificationStatus.WAITING_FOR_PERMISSION
        } else {
            verification.status
        }
        val effectiveStopReason = if (terminalState == AgentTaskState.COMPLETED) {
            null
        } else {
            verifying.stopReason?.takeIf { it.isNotBlank() } ?: verification.summary
        }
        val verifyingWithReason = verifying.copy(stopReason = effectiveStopReason)
        val report = AgentResultVerifier.buildFinalReport(verifyingWithReason, steps, verification, terminalState)
        val synthesized = AgentResponseSynthesizer.synthesize(verifyingWithReason, steps, verification, terminalState)
        val finished = verifyingWithReason.copy(
            state = terminalState,
            verificationStatus = effectiveVerificationStatus,
            finalReportSummary = synthesized,
            stopReason = effectiveStopReason,
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(finished)
        runCatching { notificationCoordinator?.cancelApprovalNotification(run.id) }
        recordEvent(run.id, "VERIFIED_${terminalState.name}", report.headline, report.toDisplayText())
        onAuditLog(
            "Agent ${terminalState.label}",
            report.headline,
            run.id,
            terminalState == AgentTaskState.FAILED,
            if (terminalState == AgentTaskState.FAILED) effectiveStopReason else null
        )
        runCatching { onRunVerifiedForMemory?.invoke(finished, steps, verification) }
        return finished
    }

    private suspend fun finishAsCancelled(run: AgentRun, steps: List<AgentPlanStep>): AgentRun {
        val verification = AgentResultVerifier.verify(run, steps)
        val report = AgentResultVerifier.buildFinalReport(run, steps, verification, AgentTaskState.CANCELLED)
        val synthesized = AgentResponseSynthesizer.synthesize(run, steps, verification, AgentTaskState.CANCELLED)
        val cancelled = run.copy(
            state = AgentTaskState.CANCELLED,
            verificationStatus = verification.status,
            finalReportSummary = synthesized,
            stopReason = "Cancelled by user.",
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(cancelled)
        runCatching { notificationCoordinator?.cancelApprovalNotification(run.id) }
        recordEvent(run.id, "CANCELLED", "Agent run cancelled by user.", report.toDisplayText())
        onAuditLog("Agent Cancelled", "Cancelled run for goal: ${run.goal.take(60)}", run.id, false, null)
        return cancelled
    }

    private suspend fun transitionRun(
        run: AgentRun,
        target: AgentTaskState,
        stopReason: String? = run.stopReason
    ): AgentRun? {
        val check = AgentStateManager.validateTransition(run.state, target)
        if (check is AgentTransitionResult.Rejected) {
            recordEvent(run.id, "INVALID_TRANSITION", check.reason)
            return null
        }
        val updated = run.copy(
            state = target,
            stopReason = stopReason,
            updatedAt = clockFn()
        )
        agentRepository.upsertRun(updated)
        return updated
    }

    private suspend fun recordEvent(
        runId: String,
        eventType: String,
        message: String,
        detail: String? = null
    ) {
        agentRepository.appendEvent(
            AgentEventRecord(
                id = UUID.randomUUID().toString(),
                runId = runId,
                eventType = eventType,
                message = SecretRedactor.redact(message),
                detail = detail?.let { SecretRedactor.redact(it) },
                timestamp = clockFn()
            )
        )
    }

    companion object {
        const val APPROVED_FINGERPRINT_KEY = "_approved_fingerprint"
        private const val MAX_REOBSERVE_ATTEMPTS = 2
        private const val MAX_CONSECUTIVE_FAILURES = 3

        private val INTENT_HANDOFF_TOOL_IDS = setOf(
            "device_actions",
            "app_control",
            "browser_control",
            "system_settings",
            "media_control",
            "ui_automation"
        )

        internal fun resolveArgumentTemplates(
            rawArgs: Map<String, String>,
            completedSteps: List<AgentPlanStep>
        ): Map<String, String> {
            if (completedSteps.isEmpty() || rawArgs.values.none { it.contains("{{") }) {
                return rawArgs
            }
            val ordered = completedSteps.sortedBy { it.orderIndex }
            val combinedEvidence = linkedMapOf<String, String>()
            ordered.forEach { step ->
                step.resultEvidence.forEach { (k, v) ->
                    if (v.isNotBlank()) combinedEvidence[k.lowercase()] = v
                }
            }
            val prevSummary = ordered.mapNotNull { step ->
                val formatted = buildReadableStepOutput(step)
                formatted.takeIf { it.isNotBlank() }
            }.joinToString("\n")

            val placeholderRegex = Regex("""\{\{\s*([a-zA-Z0-9_]+)\s*\}\}""")
            return rawArgs.mapValues { (_, rawValue) ->
                if (!rawValue.contains("{{")) {
                    rawValue
                } else {
                    placeholderRegex.replace(rawValue) { match ->
                        val token = match.groupValues[1].lowercase()
                        when {
                            token == "prev_results" || token == "previous_results" -> prevSummary
                            token.startsWith("step_") -> {
                                val index = token.removePrefix("step_").toIntOrNull()
                                val target = index?.let { idx -> ordered.getOrNull(idx - 1) }
                                target?.let { buildReadableStepOutput(it) }.orEmpty()
                            }
                            token == "battery" -> combinedEvidence["battery"]
                                ?: combinedEvidence["battery_percent"]?.let { "$it%" }
                                ?: ""
                            token == "storage" -> combinedEvidence["storage"]
                                ?: combinedEvidence["storage_summary"]
                                ?: ""
                            token == "memory" || token == "ram" -> combinedEvidence["memory"]
                                ?: combinedEvidence["memory_summary"]
                                ?: ""
                            token == "network" -> combinedEvidence["network"]
                                ?: combinedEvidence["network_summary"]
                                ?: ""
                            token == "device" -> combinedEvidence["device"] ?: ""
                            else -> combinedEvidence[token] ?: match.value
                        }
                    }.trim()
                }
            }
        }

        private fun buildReadableStepOutput(step: AgentPlanStep): String {
            val ev = step.resultEvidence
            if (step.toolId == "device_info") {
                return buildList {
                    ev["device"]?.let { add("Device: $it${ev["android"]?.let { a -> " ($a)" }.orEmpty()}") }
                    (ev["battery"] ?: ev["battery_percent"]?.let { "$it%" })?.let { add("Battery: $it") }
                    (ev["storage"] ?: ev["storage_summary"])?.let { add("Storage: $it") }
                    (ev["memory"] ?: ev["memory_summary"])?.let { add("RAM: $it") }
                    (ev["network"] ?: ev["network_summary"])?.let { add("Network: $it") }
                }.joinToString("\n").ifBlank { step.resultSummary.orEmpty() }
            }
            return step.resultSummary?.takeIf { it.isNotBlank() }
                ?: ev.filterKeys { !it.startsWith("_") && it != "execution_source" }
                    .entries
                    .take(8)
                    .joinToString("\n") { "${it.key}: ${it.value}" }
        }

        internal fun classifyStepVerificationStatus(
            toolId: String,
            result: ToolExecutionResult.Succeeded
        ): AgentVerificationStatus {
            val requiresInteraction =
                result.output[com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY]?.lowercase()
            val verifiedFlag = result.output["verified"]?.lowercase()

            if (toolId == com.example.automation.CrossAppWorkflowTool.TOOL_ID) {
                val stageCode = result.output["workflow_stage_code"]?.uppercase().orEmpty()
                if (stageCode in setOf("CONTENT_SAVED", "MESSAGE_SENT", "FINAL_VERIFIED") && verifiedFlag == "true") {
                    return AgentVerificationStatus.VERIFIED_SUCCESS
                }
                if (requiresInteraction == "true") {
                    return AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
                }
                return AgentVerificationStatus.COMPLETED_UNVERIFIED
            }

            if (requiresInteraction == "true") {
                return AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
            }
            val messageSentFlag = result.output[com.example.domain.model.ExecutionMethod.MESSAGE_SENT_KEY]?.lowercase()
            if (messageSentFlag == "false") {
                return AgentVerificationStatus.COMPLETED_UNVERIFIED
            }
            if (verifiedFlag == "true") return AgentVerificationStatus.VERIFIED_SUCCESS
            if (verifiedFlag == "false") return AgentVerificationStatus.COMPLETED_UNVERIFIED
            if (toolId in INTENT_HANDOFF_TOOL_IDS) return AgentVerificationStatus.COMPLETED_UNVERIFIED
            if (toolId == "file_management") {
                val action = result.output["action"]?.lowercase().orEmpty()
                if (action in setOf("create_text", "write_text", "export", "copy", "rename", "delete")) {
                    return AgentVerificationStatus.COMPLETED_UNVERIFIED
                }
            }
            return AgentVerificationStatus.VERIFIED_SUCCESS
        }
    }
}
