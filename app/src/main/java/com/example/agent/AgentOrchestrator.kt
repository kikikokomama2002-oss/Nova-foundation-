package com.example.agent

import com.example.domain.model.ActivityLog
import com.example.domain.model.ActivityStatus
import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentErrorCategory
import com.example.domain.model.AgentEventRecord
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentPlanType
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.CustomAuthType
import com.example.domain.repository.ActivityRepository
import com.example.domain.repository.AgentRepository
import com.example.domain.repository.ConversationRepository
import com.example.domain.repository.MemoryRepository
import com.example.security.SecretRedactor
import com.example.tools.ToolExecutionEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Top-level autonomous agent facade coordinating lifecycle, planning, validation,
 * approvals, pause/resume/cancel, budget extensions, restart recovery, and audit logs.
 */
class AgentOrchestrator(
    private val agentRepository: AgentRepository,
    private val planner: AgentPlanner,
    private val validator: AgentPlanValidator,
    private val executionLoop: AgentExecutionLoop,
    private val memoryRepository: MemoryRepository,
    private val conversationRepository: ConversationRepository,
    private val activityRepository: ActivityRepository,
    private val longTermMemoryManager: com.example.memory.LongTermMemoryManager? = null,
    private val decisionEngine: com.example.reasoning.DecisionEngine? = null,
    private val permissionRepository: com.example.domain.repository.PermissionRepository? = null,
    private val toolExecutionEngineRef: ToolExecutionEngine? = null,
    private val healthMonitor: com.example.tools.intelligence.ToolCapabilityHealthMonitor? = null,
    private val providerFactoryRef: com.example.ai.AiProviderFactory? = null,
    private val notificationCoordinator: com.example.scheduler.NotificationCoordinator? = null,
    val controlPlaneController: com.example.agent.control.AgentExecutionController? = null
) {
    private val pauseFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelFlags = ConcurrentHashMap<String, Boolean>()

    fun exportDiagnosticsTrace(runId: String): String? =
        controlPlaneController?.exportDiagnosticsTrace(runId)

    fun observeRuns(): Flow<List<AgentRun>> = agentRepository.observeRuns()
    fun observeSteps(runId: String): Flow<List<AgentPlanStep>> = agentRepository.observeSteps(runId)
    fun observeEvents(runId: String): Flow<List<AgentEventRecord>> = agentRepository.observeEvents(runId)

    suspend fun startGoal(
        goal: String,
        config: AiProviderConfig,
        apiKey: String?,
        sourceConversationId: String? = null,
        limits: AgentBudgetLimits = AgentBudgetLimits(),
        privacyRedactLogs: Boolean = true,
        autoExecute: Boolean = true
    ): AgentRun {
        val cleanGoal = SecretRedactor.redact(goal.trim())
        val now = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        pauseFlags[runId] = false
        cancelFlags[runId] = false

        var run = AgentRun(
            id = runId,
            goal = cleanGoal,
            state = AgentTaskState.PLANNING,
            budgetLimits = limits,
            providerType = config.providerType,
            modelId = config.modelId,
            sourceConversationId = sourceConversationId,
            createdAt = now,
            updatedAt = now
        )
        agentRepository.upsertRun(run)
        logEvent(runId, "PLANNING", "Planning goal: $cleanGoal")
        logActivity("Agent Planning", "Planning: ${cleanGoal.take(80)}", runId, false, null)

        val assessment = runReasoningAssessment(cleanGoal, sourceConversationId, config, !apiKey.isNullOrBlank())
        if (assessment != null) {
            run = run.copy(
                confidenceLevel = assessment.confidenceLevel,
                reasoningSummary = assessment.reasoningSummary,
                clarificationQuestion = assessment.structuredGoal.clarificationQuestion,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(run)
            logEvent(
                runId,
                "REASONING_ASSESSED",
                "${assessment.confidenceLevel.label}: ${assessment.reasoningSummary}",
                assessment.evaluatedStrategies.joinToString(" | ") {
                    "${it.candidate.title}=${it.totalScore}${if (!it.eligible) "(rejected)" else ""}"
                }
            )
            if (assessment.shouldPauseForClarification) {
                val question = assessment.structuredGoal.clarificationQuestion
                    ?: "Clarification required before executing \"$cleanGoal\"."
                val paused = run.copy(
                    state = AgentTaskState.PAUSED,
                    stopReason = question,
                    finalReportSummary = "Paused for clarification: $question",
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(paused)
                logEvent(runId, "CLARIFICATION_REQUIRED", question)
                logActivity("Agent Clarification Needed", question, runId, false, null)
                return paused
            }
        }

        val workingContext = buildWorkingContext(cleanGoal, sourceConversationId, emptyList())
        val outcome = planner.createPlan(
            runId = runId,
            goal = cleanGoal,
            workingContext = workingContext,
            config = config,
            apiKey = apiKey,
            limits = limits,
            planVersion = 1
        )

        val usage = if (outcome is AgentPlanOutcome.Success && outcome.usedAiProvider) {
            run.budgetUsage.copy(
                aiRequestsUsed = run.budgetUsage.aiRequestsUsed + 1,
                tokensUsed = run.budgetUsage.tokensUsed + (outcome.usage?.resolvedTotal() ?: 0)
            )
        } else run.budgetUsage

        when (outcome) {
            is AgentPlanOutcome.Failure -> {
                val failed = run.copy(
                    state = AgentTaskState.FAILED,
                    budgetUsage = usage,
                    stopReason = outcome.error.message,
                    finalReportSummary = "Planning failed (${outcome.error.category.label}): ${outcome.error.message}",
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(failed)
                logEvent(runId, "PLAN_FAILED", outcome.error.message, outcome.rawDetail)
                logActivity("Agent Plan Failed", outcome.error.message, runId, true, outcome.error.message)
                return failed
            }

            is AgentPlanOutcome.Success -> {
                run = run.copy(state = AgentTaskState.VALIDATING, budgetUsage = usage, updatedAt = System.currentTimeMillis())
                agentRepository.upsertRun(run)

                when (val check = validator.validate(outcome.plan, limits)) {
                    is PlanValidationResult.Invalid -> {
                        val reason = "Plan rejected by safety validator: ${check.errors.joinToString("; ")}"
                        val failed = run.copy(
                            state = AgentTaskState.FAILED,
                            stopReason = reason,
                            finalReportSummary = reason,
                            updatedAt = System.currentTimeMillis()
                        )
                        agentRepository.upsertRun(failed)
                        logEvent(runId, "PLAN_INVALID", reason)
                        logActivity("Agent Plan Rejected", reason, runId, true, reason)
                        return failed
                    }

                    is PlanValidationResult.Valid -> {
                        val plan = check.normalizedPlan

                        // Direct-response plans answer through the active AI provider without invoking Android tools.
                        if (plan.planType == AgentPlanType.DIRECT_RESPONSE && plan.steps.isEmpty()) {
                            return handleDirectResponse(
                                run = run,
                                plan = plan,
                                config = config,
                                apiKey = apiKey
                            )
                        }

                        agentRepository.replaceSteps(runId, plan.steps)
                        val planKinds = plan.steps.map {
                            com.example.agent.control.ControlPlaneProposal.inferActionKind(it.toolId, it.arguments)
                        }.toSet()
                        val planMaxRisk = plan.steps.maxByOrNull { it.riskLevel.ordinal }?.riskLevel
                            ?: com.example.domain.model.ToolRiskLevel.LOW
                        controlPlaneController?.let { ctrl ->
                            ctrl.registerApprovalPolicy(
                                com.example.agent.control.TaskApprovalPolicy.defaultForTask(
                                    taskId = runId,
                                    objective = cleanGoal,
                                    planVersion = plan.version
                                )
                            )
                            ctrl.syncPlanGeneration(
                                taskId = runId,
                                objective = cleanGoal,
                                planVersion = plan.version,
                                stepIds = plan.steps.map { it.stepId },
                                requiresFinalCommit = planKinds.any { it.isFinalCommit },
                                plannedActionKinds = planKinds,
                                maxRiskLevel = planMaxRisk,
                                maxIterations = limits.maxIterations,
                                maxDurationMs = limits.maxDurationMs
                            )
                        }
                        val hasReadyApprovalStep = plan.steps.any { step ->
                            step.requiresApproval && step.dependsOn.isEmpty()
                        }
                        val hasUnreadyTemplatedApproval = plan.steps.any { step ->
                            step.requiresApproval && step.dependsOn.isNotEmpty() &&
                                step.arguments.values.any { it.contains("{{") }
                        }
                        val needsApproval = hasReadyApprovalStep ||
                            (plan.steps.any { it.requiresApproval } && !hasUnreadyTemplatedApproval)
                        val readyState = if (needsApproval) AgentTaskState.WAITING_FOR_APPROVAL else AgentTaskState.PLAN_READY
                        val stopReason = if (needsApproval) "Review and approve sensitive step(s) before running." else null
                        run = run.copy(
                            state = readyState,
                            planVersion = plan.version,
                            planRationale = plan.rationale,
                            completionCriteria = plan.completionCriteria,
                            stopReason = stopReason,
                            updatedAt = System.currentTimeMillis()
                        )
                        agentRepository.upsertRun(run)
                        if (needsApproval) {
                            runCatching {
                                notificationCoordinator?.notifyApprovalNeeded(
                                    taskTitle = run.goal.take(60),
                                    reason = stopReason ?: "Approval required.",
                                    agentRunId = runId
                                )
                            }
                        }
                        logEvent(
                            runId,
                            "PLAN_READY",
                            "Validated ${plan.steps.size} step(s)" + if (plan.usedFallbackPlanner) " (offline fallback)" else "",
                            plan.rationale
                        )

                        return if (autoExecute && !needsApproval) {
                            executionLoop.runLoop(
                                runId = runId,
                                config = config,
                                apiKey = apiKey,
                                workingContextProvider = { steps -> buildWorkingContext(cleanGoal, sourceConversationId, steps) },
                                isPauseRequested = { pauseFlags[runId] == true },
                                isCancelRequested = { cancelFlags[runId] == true },
                                privacyRedactLogs = privacyRedactLogs
                            ) ?: run
                        } else {
                            run
                        }
                    }
                }
            }
        }
    }

    suspend fun approveStep(
        runId: String,
        stepId: String,
        config: AiProviderConfig,
        apiKey: String?,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        val run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run
        val steps = agentRepository.getSteps(runId)
        val step = steps.find { it.stepId == stepId } ?: return run

        // Uncertain final commits must be reconciled, never blindly redispatched.
        val uncertainClaims = controlPlaneController?.reconcileTaskOnResume(runId).orEmpty()
            .filter { it.stepId == stepId && it.isFinalCommit }
        if (step.status == AgentStepStatus.UNCERTAIN_AFTER_RESTART || uncertainClaims.isNotEmpty()) {
            val reason = "Prior attempt for \"${step.description}\" has an uncertain outcome. Check the target app before trying again; NOVA refused blind redispatch."
            logEvent(runId, "UNCERTAIN_RECONCILIATION_REQUIRED", reason, step.toolId)
            val paused = run.copy(
                state = AgentTaskState.WAITING_FOR_USER_INTERACTION,
                stopReason = reason,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(paused)
            return paused
        }

        // Strict atomic guard: double-approve or approving non-waiting steps is a safe idempotent no-op.
        if (step.status != AgentStepStatus.WAITING_FOR_APPROVAL) {
            return run
        }

        val completedSteps = steps.filter { it.status == AgentStepStatus.COMPLETED }
        val resolvedArgs = AgentExecutionLoop.resolveArgumentTemplates(step.arguments, completedSteps)
        val unresolvedTemplates = resolvedArgs.values.filter { Regex("""\{\{\s*[a-zA-Z0-9_]+\s*\}\}""").containsMatchIn(it) }
        if (unresolvedTemplates.isNotEmpty() && step.dependsOn.any { depId -> completedSteps.none { it.stepId == depId } }) {
            val reason = "Step \"${step.description}\" still depends on earlier step output before its final parameters can be reviewed. Run prerequisites first."
            logEvent(runId, "APPROVAL_DEFERRED_TEMPLATES", reason, step.toolId)
            val updated = run.copy(
                state = AgentTaskState.PLAN_READY,
                stopReason = reason,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(updated)
            return resumeRun(runId, config, apiKey, privacyRedactLogs)
        }

        val fingerprint = toolExecutionEngineRef?.canonicalApprovalFingerprint(step.toolId, resolvedArgs)
            ?: ToolExecutionEngine.approvalFingerprint(step.toolId, resolvedArgs)
        val actionKind = com.example.agent.control.ControlPlaneProposal.inferActionKind(step.toolId, resolvedArgs)
        val targetIdentity = resolvedArgs["target_app"]
            ?: resolvedArgs["target_package"]
            ?: resolvedArgs["contact"]
            ?: resolvedArgs["target"]
            ?: step.toolId
        val grant = controlPlaneController?.journalRepository?.recordApprovalGrant(
            taskId = runId,
            stepId = stepId,
            scope = "STEP_EXPLICIT_APPROVAL",
            canonicalFingerprint = fingerprint,
            resolvedArgsSummary = resolvedArgs.entries.sortedBy { it.key }
                .joinToString(", ") { "${it.key}=${SecretRedactor.redact(it.value).take(60)}" },
            targetIdentity = targetIdentity,
            actionKind = actionKind,
            planVersion = step.planVersion,
            userVisibleSummary = step.description,
            explicitUserConsent = true
        )
        val extraEvidence = buildMap {
            put(AgentExecutionLoop.APPROVED_FINGERPRINT_KEY, fingerprint)
            grant?.let { put("_approval_grant_id", it.grantId) }
        }
        agentRepository.upsertStep(
            step.copy(
                arguments = resolvedArgs,
                approvalStatus = AgentApprovalStatus.APPROVED,
                status = AgentStepStatus.PENDING,
                resultEvidence = step.resultEvidence + extraEvidence,
                errorDetail = null
            )
        )
        controlPlaneController?.recordUserConfirmation(runId, stepId, approved = true, fingerprint = fingerprint, reason = "User approved step ${step.description}")
        logEvent(runId, "STEP_APPROVED", "User approved step: ${step.description}", step.toolId)
        logActivity("Agent Step Approved", "Approved ${step.toolId}", runId, false, null)
        runCatching { notificationCoordinator?.cancelApprovalNotification(runId) }
        return resumeRun(runId, config, apiKey, privacyRedactLogs)
    }

    suspend fun denyStep(runId: String, stepId: String): AgentRun? {
        val run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run
        val step = agentRepository.getSteps(runId).find { it.stepId == stepId } ?: return run
        agentRepository.upsertStep(
            step.copy(
                approvalStatus = AgentApprovalStatus.DENIED,
                status = AgentStepStatus.CANCELLED,
                errorCategory = AgentErrorCategory.USER_CANCELLED,
                errorDetail = "Denied by user.",
                finishedAt = System.currentTimeMillis()
            )
        )
        controlPlaneController?.recordUserConfirmation(runId, stepId, approved = false, fingerprint = null, reason = "User denied step ${step.description}")
        logEvent(runId, "STEP_DENIED", "User denied step: ${step.description}", step.toolId)
        logActivity("Agent Step Denied", "Denied ${step.toolId}", runId, false, null)
        runCatching { notificationCoordinator?.cancelApprovalNotification(runId) }
        val steps = agentRepository.getSteps(runId)
        val verification = AgentResultVerifier.verify(run, steps)
        val finalState = if (steps.any { it.status == AgentStepStatus.COMPLETED }) {
            AgentTaskState.PARTIALLY_COMPLETED
        } else {
            AgentTaskState.CANCELLED
        }
        val synthesized = AgentResponseSynthesizer.synthesize(run, steps, verification, finalState)
        val updated = run.copy(
            state = finalState,
            verificationStatus = verification.status,
            finalReportSummary = synthesized,
            stopReason = "Stopped after user denied step \"${step.description}\".",
            updatedAt = System.currentTimeMillis()
        )
        agentRepository.upsertRun(updated)
        return updated
    }

    suspend fun resumeRun(
        runId: String,
        config: AiProviderConfig,
        apiKey: String?,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        val run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run
        pauseFlags[runId] = false
        cancelFlags[runId] = false

        // Reconcile any interrupted/uncertain durable claims before dispatching any new step.
        val uncertainClaims = controlPlaneController?.reconcileTaskOnResume(runId).orEmpty()
            .filter { it.isFinalCommit }
        if (uncertainClaims.isNotEmpty()) {
            val reason = "Cannot resume automatically: ${uncertainClaims.size} prior final-commit step(s) have an uncertain outcome. Verify in the target app first."
            logEvent(runId, "RESUME_BLOCKED_UNCERTAIN", reason)
            val paused = run.copy(
                state = AgentTaskState.WAITING_FOR_USER_INTERACTION,
                stopReason = reason,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(paused)
            return paused
        }

        // Re-check live capability/permission state before resetting any permission-blocked step
        // so resuming while still missing or disconnected never loops indefinitely.
        val currentSteps = agentRepository.getSteps(runId)
        val blockedSteps = currentSteps.filter {
            it.status == AgentStepStatus.FAILED &&
                it.verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION
        }
        if (blockedSteps.isNotEmpty()) {
            val stillBlocked = mutableListOf<Pair<AgentPlanStep, com.example.agent.control.CapabilityAssessment?>>()
            var disconnectedBlockerDetected = false
            val capsSnapshot = controlPlaneController?.assessCapabilities()
            val permSnapshot = runCatching { permissionRepository?.checkAllPermissions().orEmpty() }
                .getOrDefault(emptyList())
                .associateBy { it.type.id }

            for (step in blockedSteps) {
                val capAssessment = capsSnapshot?.assessmentForTool(step.toolId, step.arguments)
                val isExecutable = when {
                    capAssessment != null -> {
                        if (capAssessment.backendExecutable) {
                            true
                        } else if (capAssessment.state == com.example.agent.control.RuntimeCapabilityState.NEEDS_SERVICE_CONNECTION) {
                            val recovered = controlPlaneController?.tryRecoverCapability(capAssessment.capabilityId) == true
                            if (!recovered) {
                                disconnectedBlockerDetected = true
                            }
                            recovered
                        } else {
                            false
                        }
                    }
                    else -> {
                        val requiredIds = toolExecutionEngineRef?.findTool(step.toolId)?.requiredPermissionIds.orEmpty()
                            .filter { it != "package_visibility" }
                        if (requiredIds.isEmpty()) true
                        else requiredIds.all { id ->
                            permSnapshot[id]?.status == com.example.domain.model.PermissionStatus.GRANTED
                        }
                    }
                }
                if (isExecutable) {
                    agentRepository.upsertStep(
                        step.copy(
                            status = AgentStepStatus.PENDING,
                            errorCategory = null,
                            errorDetail = null,
                            verificationStatus = AgentVerificationStatus.UNVERIFIED,
                            finishedAt = null
                        )
                    )
                } else {
                    stillBlocked += step to capAssessment
                }
            }

            if (stillBlocked.isNotEmpty()) {
                val (firstStep, firstCap) = stillBlocked.first()
                val stopReason = if (disconnectedBlockerDetected) {
                    val detail = firstCap?.summary ?: firstStep.errorDetail
                        ?: "Required service is enabled in Settings, but its binder is still disconnected."
                    "Stopped without retrying: $detail"
                } else {
                    val detail = firstCap?.summary ?: firstStep.errorDetail
                        ?: "Required permission is still missing."
                    "Cannot resume yet — blocker is still unresolved: $detail"
                }
                val newTaskState = if (disconnectedBlockerDetected) {
                    AgentTaskState.FAILED
                } else {
                    AgentTaskState.PAUSED
                }
                if (disconnectedBlockerDetected) {
                    stillBlocked.forEach { (step, _) ->
                        agentRepository.upsertStep(
                            step.copy(
                                verificationStatus = AgentVerificationStatus.FAILED,
                                resultEvidence = step.resultEvidence + mapOf("cp_blocker_type" to "SERVICE_CONNECTION_DISCONNECTED"),
                                errorDetail = stopReason
                            )
                        )
                    }
                }
                val refreshedSteps = agentRepository.getSteps(runId)
                val verification = AgentResultVerifier.verify(run, refreshedSteps)
                val candidate = run.copy(
                    state = newTaskState,
                    stopReason = stopReason,
                    updatedAt = System.currentTimeMillis()
                )
                val synthesized = AgentResponseSynthesizer.synthesize(candidate, refreshedSteps, verification, newTaskState)
                val updated = candidate.copy(
                    verificationStatus = if (disconnectedBlockerDetected) AgentVerificationStatus.FAILED else verification.status,
                    finalReportSummary = synthesized
                )
                agentRepository.upsertRun(updated)
                logEvent(
                    runId,
                    if (disconnectedBlockerDetected) "RESUME_STOPPED_DISCONNECTED" else "RESUME_STILL_BLOCKED_PERMISSION",
                    stopReason
                )
                return updated
            }

            controlPlaneController?.clearPermissionBlockers(runId)
            logEvent(runId, "PERMISSION_RESUME_CHECK", "Capability verified available; resuming ${blockedSteps.size} step(s) while preserving completed work.")
        }
        return executionLoop.runLoop(
            runId = runId,
            config = config,
            apiKey = apiKey,
            workingContextProvider = { steps -> buildWorkingContext(run.goal, run.sourceConversationId, steps) },
            isPauseRequested = { pauseFlags[runId] == true },
            isCancelRequested = { cancelFlags[runId] == true },
            privacyRedactLogs = privacyRedactLogs
        )
    }

    suspend fun clarifyAndResume(
        runId: String,
        clarificationReply: String,
        config: AiProviderConfig,
        apiKey: String?,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        val run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run
        val cleanReply = SecretRedactor.redact(clarificationReply.trim())
        if (cleanReply.isBlank()) return run

        val combinedGoal = "${run.goal} — Clarification: $cleanReply"
        logEvent(runId, "CLARIFICATION_PROVIDED", cleanReply)
        logActivity("Agent Clarified", "Received clarification for run $runId", runId, false, null)

        // Clarification changes task scope; revoke prior approval grants & policy before replanning.
        controlPlaneController?.revokeTaskApprovals(runId)
        val clarifiedRun = run.copy(
            goal = combinedGoal,
            state = AgentTaskState.PLANNING,
            clarificationQuestion = null,
            stopReason = null,
            budgetUsage = run.budgetUsage.copy(aiRequestsUsed = run.budgetUsage.aiRequestsUsed + 1),
            updatedAt = System.currentTimeMillis()
        )
        agentRepository.upsertRun(clarifiedRun)

        val assessment = runReasoningAssessment(combinedGoal, run.sourceConversationId, config, !apiKey.isNullOrBlank())
        val assessedRun = if (assessment != null) {
            val updated = clarifiedRun.copy(
                confidenceLevel = assessment.confidenceLevel,
                reasoningSummary = assessment.reasoningSummary,
                clarificationQuestion = assessment.structuredGoal.clarificationQuestion,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(updated)
            updated
        } else clarifiedRun

        val workingContext = buildWorkingContext(combinedGoal, run.sourceConversationId, emptyList())
        return when (val outcome = planner.createPlan(
            runId = runId,
            goal = combinedGoal,
            workingContext = workingContext,
            config = config,
            apiKey = apiKey,
            limits = run.budgetLimits,
            planVersion = run.planVersion + 1
        )) {
            is AgentPlanOutcome.Failure -> {
                val failed = assessedRun.copy(
                    state = AgentTaskState.FAILED,
                    stopReason = outcome.error.message,
                    finalReportSummary = "Planning failed after clarification: ${outcome.error.message}",
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(failed)
                failed
            }
            is AgentPlanOutcome.Success -> {
                when (val check = validator.validate(outcome.plan, run.budgetLimits)) {
                    is PlanValidationResult.Invalid -> {
                        val reason = "Plan rejected by safety validator: ${check.errors.joinToString("; ")}"
                        val failed = assessedRun.copy(
                            state = AgentTaskState.FAILED,
                            stopReason = reason,
                            finalReportSummary = reason,
                            updatedAt = System.currentTimeMillis()
                        )
                        agentRepository.upsertRun(failed)
                        failed
                    }
                    is PlanValidationResult.Valid -> {
                        val plan = check.normalizedPlan
                        agentRepository.replaceSteps(runId, plan.steps)
                        val planKinds = plan.steps.map {
                            com.example.agent.control.ControlPlaneProposal.inferActionKind(it.toolId, it.arguments)
                        }.toSet()
                        val planMaxRisk = plan.steps.maxByOrNull { it.riskLevel.ordinal }?.riskLevel
                            ?: com.example.domain.model.ToolRiskLevel.LOW
                        controlPlaneController?.let { ctrl ->
                            ctrl.registerApprovalPolicy(
                                com.example.agent.control.TaskApprovalPolicy.defaultForTask(
                                    taskId = runId,
                                    objective = combinedGoal,
                                    planVersion = plan.version
                                )
                            )
                            ctrl.syncPlanGeneration(
                                taskId = runId,
                                objective = combinedGoal,
                                planVersion = plan.version,
                                stepIds = plan.steps.map { it.stepId },
                                requiresFinalCommit = planKinds.any { it.isFinalCommit },
                                plannedActionKinds = planKinds,
                                maxRiskLevel = planMaxRisk,
                                maxIterations = run.budgetLimits.maxIterations,
                                maxDurationMs = run.budgetLimits.maxDurationMs
                            )
                        }
                        val hasReadyApprovalStep = plan.steps.any { step ->
                            step.requiresApproval && step.dependsOn.isEmpty()
                        }
                        val hasUnreadyTemplatedApproval = plan.steps.any { step ->
                            step.requiresApproval && step.dependsOn.isNotEmpty() &&
                                step.arguments.values.any { it.contains("{{") }
                        }
                        val needsApproval = hasReadyApprovalStep ||
                            (plan.steps.any { it.requiresApproval } && !hasUnreadyTemplatedApproval)
                        val ready = assessedRun.copy(
                            state = if (needsApproval) AgentTaskState.WAITING_FOR_APPROVAL else AgentTaskState.PLAN_READY,
                            planVersion = plan.version,
                            planRationale = plan.rationale,
                            completionCriteria = plan.completionCriteria,
                            stopReason = if (needsApproval) "Review and approve sensitive step(s) before running." else null,
                            updatedAt = System.currentTimeMillis()
                        )
                        agentRepository.upsertRun(ready)
                        if (!needsApproval) resumeRun(runId, config, apiKey, privacyRedactLogs) else ready
                    }
                }
            }
        }
    }

    private suspend fun runReasoningAssessment(
        goal: String,
        conversationId: String?,
        config: AiProviderConfig,
        hasKey: Boolean
    ): com.example.domain.model.DecisionAssessment? {
        val engine = decisionEngine ?: return null
        val tools = toolExecutionEngineRef?.listRegisteredTools().orEmpty()
        val permissions = runCatching { permissionRepository?.checkAllPermissions().orEmpty() }.getOrDefault(emptyList())
        val memories = runCatching { memoryRepository.observeMemories().first() }.getOrDefault(emptyList())
        val recentMsgs = if (conversationId != null) {
            runCatching { conversationRepository.getMessagesSnapshot(conversationId) }.getOrDefault(emptyList())
        } else emptyList()
        val reliabilityScores = runCatching { healthMonitor?.getReliabilityScoresMap().orEmpty() }
            .getOrDefault(emptyMap())
        return engine.assessGoal(
            goal = goal,
            tools = tools,
            permissions = permissions,
            memories = memories,
            hasAiProviderKey = hasKey,
            providerSignature = "${config.providerType.name}:${config.modelId}",
            recentMessages = recentMsgs,
            toolReliabilityScores = reliabilityScores
        )
    }

    suspend fun extendBudgetAndResume(
        runId: String,
        config: AiProviderConfig,
        apiKey: String?,
        privacyRedactLogs: Boolean = true
    ): AgentRun? {
        val run = agentRepository.getRun(runId) ?: return null
        if (run.state.isTerminal) return run
        val extended = run.copy(
            budgetLimits = run.budgetLimits.extended(),
            stopReason = null,
            updatedAt = System.currentTimeMillis()
        )
        agentRepository.upsertRun(extended)
        logEvent(runId, "BUDGET_EXTENDED", "User approved bounded budget extension.")
        logActivity("Agent Budget Extended", "Approved bounded extension for run.", runId, false, null)
        return resumeRun(runId, config, apiKey, privacyRedactLogs)
    }

    suspend fun pauseRun(runId: String, humanTakeover: Boolean = false) {
        pauseFlags[runId] = true
        controlPlaneController?.requestPause(runId, humanTakeover = humanTakeover)
        val run = agentRepository.getRun(runId) ?: return
        if (!run.state.isTerminal && AgentStateManager.canTransition(run.state, AgentTaskState.PAUSED)) {
            val reason = if (humanTakeover) "Paused for human takeover; re-observe before resuming." else "Paused by user."
            agentRepository.upsertRun(
                run.copy(state = AgentTaskState.PAUSED, stopReason = reason, updatedAt = System.currentTimeMillis())
            )
            logEvent(runId, if (humanTakeover) "HUMAN_TAKEOVER" else "PAUSED", reason)
            logActivity(if (humanTakeover) "Human Takeover" else "Agent Paused", "Paused run: ${run.goal.take(60)}", runId, false, null)
        }
    }

    suspend fun requestHumanTakeover(runId: String) = pauseRun(runId, humanTakeover = true)

    suspend fun cancelRun(runId: String) {
        cancelFlags[runId] = true
        controlPlaneController?.requestCancel(runId)
        val run = agentRepository.getRun(runId) ?: return
        if (!run.state.isTerminal) {
            val steps = agentRepository.getSteps(runId)
            val verification = AgentResultVerifier.verify(run, steps)
            val report = AgentResultVerifier.buildFinalReport(run, steps, verification, AgentTaskState.CANCELLED)
            val synthesized = AgentResponseSynthesizer.synthesize(run, steps, verification, AgentTaskState.CANCELLED)
            agentRepository.upsertRun(
                run.copy(
                    state = AgentTaskState.CANCELLED,
                    verificationStatus = verification.status,
                    finalReportSummary = synthesized,
                    stopReason = "Cancelled by user.",
                    updatedAt = System.currentTimeMillis()
                )
            )
            runCatching { notificationCoordinator?.cancelApprovalNotification(runId) }
            logEvent(runId, "CANCELLED", "Run cancelled by user.", report.toDisplayText())
            logActivity("Agent Cancelled", "Cancelled run: ${run.goal.take(60)}", runId, false, null)
        }
    }

    suspend fun deleteRun(runId: String) {
        cancelFlags[runId] = true
        agentRepository.deleteRun(runId)
    }

    suspend fun recoverInterruptedRuns(): Int {
        val count = agentRepository.recoverInterruptedRuns()
        if (count > 0) {
            logActivity(
                "Agent Recovery",
                "Safely paused $count interrupted agent run(s) after restart. Review uncertain steps before resuming.",
                taskId = "system",
                isError = false,
                errorDetail = null
            )
        }
        return count
    }

    private suspend fun buildWorkingContext(
        goal: String,
        conversationId: String?,
        steps: List<AgentPlanStep>
    ): String {
        val recentMsgs = if (conversationId != null) {
            runCatching { conversationRepository.getMessagesSnapshot(conversationId) }.getOrDefault(emptyList())
        } else emptyList()

        val manager = longTermMemoryManager
        if (manager != null) {
            val failedStep = steps.lastOrNull { it.status == AgentStepStatus.FAILED }
            val memPkg = runCatching {
                if (failedStep != null) {
                    manager.retrieveForAgentReplanning(
                        goal = goal,
                        failedToolId = failedStep.toolId,
                        errorDetail = failedStep.errorDetail.orEmpty(),
                        conversationId = conversationId
                    )
                } else {
                    manager.retrieveForAgentPlanning(
                        goal = goal,
                        conversationId = conversationId
                    )
                }
            }.getOrNull()

            if (memPkg != null) {
                return AgentContextManager.buildCompactWorkingContext(
                    goal = goal,
                    recentMessages = recentMsgs,
                    relevantMemories = memPkg.selectedMemories.map { it.record },
                    completedSteps = steps,
                    formattedMemoryBlock = memPkg.formattedPromptContext
                )
            }
        }

        val memories = runCatching { memoryRepository.observeMemories().first() }.getOrDefault(emptyList())
        val relevant = AgentContextManager.selectRelevantMemories(goal, memories)
        return AgentContextManager.buildCompactWorkingContext(goal, recentMsgs, relevant, steps)
    }

    private suspend fun logEvent(runId: String, type: String, message: String, detail: String? = null) {
        agentRepository.appendEvent(
            AgentEventRecord(
                id = UUID.randomUUID().toString(),
                runId = runId,
                eventType = type,
                message = SecretRedactor.redact(message),
                detail = detail?.let { SecretRedactor.redact(it) },
                timestamp = System.currentTimeMillis()
            )
        )
    }

    private suspend fun logActivity(
        action: String,
        description: String,
        taskId: String,
        isError: Boolean,
        errorDetail: String?
    ) {
        activityRepository.log(
            ActivityLog(
                id = UUID.randomUUID().toString(),
                action = action,
                description = SecretRedactor.redact(description),
                status = if (isError) ActivityStatus.FAILED else ActivityStatus.INFO,
                timestamp = System.currentTimeMillis(),
                taskId = taskId,
                errorDetail = errorDetail?.let { SecretRedactor.redact(it) }
            )
        )
    }

    private suspend fun handleDirectResponse(
        run: AgentRun,
        plan: com.example.domain.model.AgentPlan,
        config: AiProviderConfig,
        apiKey: String?
    ): AgentRun {
        // Reuse direct response from planner if already provided.
        val plannedDirect = plan.directResponseText?.takeIf { it.isNotBlank() }
        if (plannedDirect != null) {
            val done = run.copy(
                state = AgentTaskState.COMPLETED,
                planVersion = plan.version,
                planRationale = plan.rationale,
                completionCriteria = plan.completionCriteria,
                verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS,
                finalReportSummary = plannedDirect,
                stopReason = null,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(done)
            logEvent(run.id, "DIRECT_RESPONSE", "Answered directly without executing tools.")
            logActivity("Agent Direct Response", "Answered without tools", run.id, false, null)
            return done
        }

        val factory = providerFactoryRef
        val customProviderId = config.agentCustomProviderId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomProviderId?.takeIf { it.isNotBlank() }
        val customModelId = config.agentCustomModelId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomModelId?.takeIf { it.isNotBlank() }
        val customCfg = factory?.resolveCustomProviderConfig(customProviderId)
        val useCustom = customCfg != null && customCfg.isEnabled && !customModelId.isNullOrBlank()
        val needsKey = if (useCustom) customCfg.authType != CustomAuthType.NONE else config.providerType.supportsDirectApiKey

        if (factory == null || (!useCustom && !config.providerType.supportsDirectApiKey) || (needsKey && apiKey.isNullOrBlank())) {
            val msg = "No tools were executed for this request, and no active AI provider API key is configured to generate a direct answer."
            val failed = run.copy(
                state = AgentTaskState.FAILED,
                planVersion = plan.version,
                planRationale = plan.rationale,
                verificationStatus = AgentVerificationStatus.FAILED,
                finalReportSummary = msg,
                stopReason = msg,
                updatedAt = System.currentTimeMillis()
            )
            agentRepository.upsertRun(failed)
            logEvent(run.id, "DIRECT_RESPONSE_SKIPPED", msg)
            return failed
        }

        val provider = if (useCustom) factory.getProviderForCustom(customCfg) else factory.getProvider(config.providerType)
        val resolvedModel = if (useCustom) customModelId else config.modelId
        val responseEvent = provider.completeChat(
            config = config.copy(modelId = resolvedModel, streamingEnabled = false),
            apiKey = apiKey,
            messages = listOf(
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    conversationId = run.sourceConversationId ?: run.id,
                    role = ChatRole.USER,
                    content = run.goal,
                    timestamp = System.currentTimeMillis()
                )
            )
        )

        return when (responseEvent) {
            is AiStreamEvent.Completed -> {
                if (useCustom && customProviderId != null) {
                    runCatching { factory.recordCustomProviderOutcome(customProviderId, resolvedModel, true, null) }
                }
                val text = responseEvent.fullText.trim()
                val done = run.copy(
                    state = AgentTaskState.COMPLETED,
                    planVersion = plan.version,
                    planRationale = plan.rationale,
                    completionCriteria = plan.completionCriteria,
                    budgetUsage = run.budgetUsage.copy(
                        aiRequestsUsed = run.budgetUsage.aiRequestsUsed + 1,
                        tokensUsed = run.budgetUsage.tokensUsed + (responseEvent.usage?.resolvedTotal() ?: 0)
                    ),
                    verificationStatus = AgentVerificationStatus.VERIFIED_SUCCESS,
                    finalReportSummary = text,
                    stopReason = null,
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(done)
                logEvent(run.id, "DIRECT_RESPONSE", "Answered directly via ${config.providerType.shortName} without tools.")
                logActivity("Agent Direct Response", "Completed without tools", run.id, false, null)
                done
            }
            is AiStreamEvent.Failed -> {
                if (useCustom && customProviderId != null) {
                    runCatching {
                        factory.recordCustomProviderOutcome(customProviderId, resolvedModel, false, responseEvent.error.userMessage)
                    }
                }
                val failed = run.copy(
                    state = AgentTaskState.FAILED,
                    planVersion = plan.version,
                    planRationale = plan.rationale,
                    verificationStatus = AgentVerificationStatus.FAILED,
                    finalReportSummary = responseEvent.error.userMessage,
                    stopReason = responseEvent.error.userMessage,
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(failed)
                logEvent(run.id, "DIRECT_RESPONSE_FAILED", responseEvent.error.userMessage)
                failed
            }
            is AiStreamEvent.Cancelled -> {
                val cancelled = run.copy(
                    state = AgentTaskState.CANCELLED,
                    finalReportSummary = "Cancelled by user.",
                    stopReason = "Cancelled by user.",
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(cancelled)
                cancelled
            }
            else -> {
                val failed = run.copy(
                    state = AgentTaskState.FAILED,
                    finalReportSummary = "Provider did not return a direct answer.",
                    stopReason = "Unexpected stream event.",
                    updatedAt = System.currentTimeMillis()
                )
                agentRepository.upsertRun(failed)
                failed
            }
        }
    }

    companion object {
        fun createDefault(
            agentRepository: AgentRepository,
            providerFactory: com.example.ai.AiProviderFactory,
            toolExecutionEngine: ToolExecutionEngine,
            commandPlanner: com.example.tools.CommandPlanner,
            memoryRepository: MemoryRepository,
            conversationRepository: ConversationRepository,
            activityRepository: ActivityRepository,
            longTermMemoryManager: com.example.memory.LongTermMemoryManager? = null,
            decisionEngine: com.example.reasoning.DecisionEngine? = com.example.reasoning.DecisionEngine.createDefault(commandPlanner),
            permissionRepository: com.example.domain.repository.PermissionRepository? = null,
            healthMonitor: com.example.tools.intelligence.ToolCapabilityHealthMonitor? = null,
            notificationCoordinator: com.example.scheduler.NotificationCoordinator? = null,
            observationProvider: com.example.agent.control.ObservationProvider? = null,
            capabilityNegotiator: com.example.agent.control.CapabilityNegotiator? = null,
            dispatchMutex: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex(),
            journalRepository: com.example.agent.control.ExecutionJournalRepository? = null
        ): AgentOrchestrator {
            val planner = AgentPlanner(providerFactory, toolExecutionEngine, commandPlanner)
            val validator = AgentPlanValidator(toolExecutionEngine)
            val replanner = AgentReplanner(providerFactory, toolExecutionEngine, planner, validator)
            val effectiveObservationProvider = observationProvider ?: com.example.agent.control.ObservationProvider {
                com.example.agent.control.AndroidAgentObservation.unavailable("No live observation provider attached.")
            }
            val controller = com.example.agent.control.AgentExecutionController(
                observationProvider = effectiveObservationProvider,
                motor = com.example.agent.control.NovaToolEngineMotor(toolExecutionEngine),
                capabilityNegotiator = capabilityNegotiator,
                onLedgerEvent = { taskId, eventType, message, detail ->
                    agentRepository.appendEvent(
                        AgentEventRecord(
                            id = UUID.randomUUID().toString(),
                            runId = taskId,
                            eventType = eventType,
                            message = SecretRedactor.redact(message),
                            detail = detail?.let { SecretRedactor.redact(it) },
                            timestamp = System.currentTimeMillis()
                        )
                    )
                },
                hasLiveObservationProvider = (observationProvider != null),
                executionMutex = dispatchMutex,
                journalRepository = journalRepository
            )
            val loop = AgentExecutionLoop(
                agentRepository = agentRepository,
                toolExecutionEngine = toolExecutionEngine,
                replanner = replanner,
                onAuditLog = { action, desc, taskId, isError, errDetail ->
                    activityRepository.log(
                        ActivityLog(
                            id = UUID.randomUUID().toString(),
                            action = action,
                            description = SecretRedactor.redact(desc),
                            status = if (isError) ActivityStatus.FAILED else ActivityStatus.INFO,
                            timestamp = System.currentTimeMillis(),
                            taskId = taskId,
                            errorDetail = errDetail?.let { SecretRedactor.redact(it) }
                        )
                    )
                },
                onRunVerifiedForMemory = { run, steps, verification ->
                    longTermMemoryManager?.let { manager ->
                        val events = agentRepository.getEvents(run.id)
                        manager.learnFromAgentRun(run, steps, verification, events)
                    }
                },
                decisionEngine = decisionEngine,
                notificationCoordinator = notificationCoordinator,
                controlPlaneController = controller
            )
            return AgentOrchestrator(
                agentRepository = agentRepository,
                planner = planner,
                validator = validator,
                executionLoop = loop,
                memoryRepository = memoryRepository,
                conversationRepository = conversationRepository,
                activityRepository = activityRepository,
                longTermMemoryManager = longTermMemoryManager,
                decisionEngine = decisionEngine,
                permissionRepository = permissionRepository,
                toolExecutionEngineRef = toolExecutionEngine,
                healthMonitor = healthMonitor,
                providerFactoryRef = providerFactory,
                notificationCoordinator = notificationCoordinator,
                controlPlaneController = controller
            )
        }
    }
}
