package com.example.agent.control

import com.example.domain.model.ExecutionMethod

/**
 * Dedicated post-action and final-outcome Verification Engine inspired by DeskDive's Verify role.
 * Strictly separates: accepted -> dispatched -> settled -> expected UI change -> final commit verified.
 * Never accepts LLM prose claims as verification evidence.
 */
object AgentTaskVerifier {

    private val INTENT_HANDOFF_TOOLS = setOf(
        "device_actions", "app_control", "browser_control", "system_settings", "media_control", "ui_automation"
    )

    fun verifyAction(
        proposal: ControlPlaneProposal,
        dispatch: MotorDispatchResult,
        preObservation: AndroidAgentObservation?,
        postObservation: AndroidAgentObservation?,
        appSettled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): VerificationOutcome {
        val evidence = mutableListOf<VerificationEvidence>()
        val preId = preObservation?.observationId
        val postId = postObservation?.observationId

        // 1. Dispatch failure or not dispatched
        if (dispatch.dispatchState == ActionDispatchState.NOT_DISPATCHED) {
            evidence.add(
                VerificationEvidence(
                    source = dispatch.backend.label,
                    key = "dispatch_state",
                    observedValue = dispatch.dispatchState.name,
                    satisfiesExpectation = false,
                    observationId = postId ?: preId,
                    timestampMs = nowMs
                )
            )
            return VerificationOutcome(
                state = ActionVerificationState.FAILED,
                summary = dispatch.errorDetail ?: "Action was not dispatched.",
                evidence = evidence,
                preObservationId = preId,
                postObservationId = postId,
                appSettled = appSettled,
                actionAccepted = true,
                actionDispatched = false
            )
        }

        // 2. Uncertain dispatch (especially final commit actions like SEND)
        if (dispatch.dispatchState == ActionDispatchState.UNCERTAIN) {
            evidence.add(
                VerificationEvidence(
                    source = dispatch.backend.label,
                    key = "dispatch_state",
                    observedValue = "UNCERTAIN",
                    satisfiesExpectation = false,
                    observationId = postId ?: preId,
                    timestampMs = nowMs
                )
            )
            return VerificationOutcome(
                state = ActionVerificationState.UNCERTAIN,
                summary = dispatch.errorDetail
                    ?: "Action outcome is uncertain; refusing to claim completion or retry blindly.",
                evidence = evidence,
                preObservationId = preId,
                postObservationId = postId,
                appSettled = appSettled,
                actionAccepted = true,
                actionDispatched = true,
                requiresUserAction = true,
                remainingUserAction = "Verify directly in the target app before retrying."
            )
        }

        val out = dispatch.evidence
        val verifiedFlag = out[ExecutionMethod.VERIFIED_KEY]?.lowercase()
        val requiresUser = out[ExecutionMethod.REQUIRES_USER_INTERACTION_KEY]?.lowercase() == "true"
        val messageSent = out[ExecutionMethod.MESSAGE_SENT_KEY]?.lowercase()
        val stageCode = out["workflow_stage_code"]?.uppercase().orEmpty()
        val remainingAction = out[ExecutionMethod.REMAINING_ACTION_KEY]

        if (preId != null) {
            evidence.add(
                VerificationEvidence(
                    source = "Observation",
                    key = "pre_observation_id",
                    observedValue = preId,
                    satisfiesExpectation = true,
                    observationId = preId,
                    timestampMs = nowMs
                )
            )
        }
        if (postId != null) {
            evidence.add(
                VerificationEvidence(
                    source = "Observation",
                    key = "post_observation_id",
                    observedValue = postId,
                    satisfiesExpectation = postObservation.isAvailable,
                    observationId = postId,
                    timestampMs = nowMs
                )
            )
        }

        // 3. Explicit screen-transition evidence from pre vs post observation
        val expectedPkg = proposal.expectedPackageAfter
        val expectedText = proposal.expectedTextAfter
        var uiTransitionObserved = false

        if (preObservation != null && postObservation != null && postObservation.isAvailable) {
            val topologyChanged = preObservation.topologyHash != postObservation.topologyHash
            val packageChanged = !preObservation.foregroundPackage.equals(postObservation.foregroundPackage, ignoreCase = true)
            if (topologyChanged || packageChanged) {
                uiTransitionObserved = true
                evidence.add(
                    VerificationEvidence(
                        source = "ObservationDiff",
                        key = "screen_transition",
                        observedValue = "${preObservation.foregroundPackage}->${postObservation.foregroundPackage} (topoChanged=$topologyChanged)",
                        satisfiesExpectation = true,
                        observationId = postId,
                        timestampMs = nowMs
                    )
                )
            }
            if (!expectedPkg.isNullOrBlank()) {
                val pkgOk = postObservation.foregroundPackage.equals(expectedPkg, ignoreCase = true)
                evidence.add(
                    VerificationEvidence(
                        source = "ForegroundPackage",
                        key = "expected_package_after",
                        observedValue = postObservation.foregroundPackage,
                        satisfiesExpectation = pkgOk,
                        observationId = postId,
                        timestampMs = nowMs
                    )
                )
                if (!pkgOk) {
                    return VerificationOutcome(
                        state = ActionVerificationState.FAILED,
                        summary = "Expected foreground package \"$expectedPkg\" after action, observed \"${postObservation.foregroundPackage}\".",
                        evidence = evidence,
                        preObservationId = preId,
                        postObservationId = postId,
                        appSettled = appSettled,
                        actionAccepted = true,
                        actionDispatched = true,
                        uiInteractionCompleted = true,
                        expectedStateObserved = false
                    )
                }
            }
            if (!expectedText.isNullOrBlank()) {
                val textOk = postObservation.containsVisibleText(expectedText)
                evidence.add(
                    VerificationEvidence(
                        source = "SemanticTree",
                        key = "expected_text_after",
                        observedValue = if (textOk) "present:$expectedText" else "missing:$expectedText",
                        satisfiesExpectation = textOk,
                        observationId = postId,
                        timestampMs = nowMs
                    )
                )
                if (!textOk) {
                    return VerificationOutcome(
                        state = ActionVerificationState.UNVERIFIED,
                        summary = "Dispatched action, but expected text \"$expectedText\" was not observed on the settled screen.",
                        evidence = evidence,
                        preObservationId = preId,
                        postObservationId = postId,
                        appSettled = appSettled,
                        actionAccepted = true,
                        actionDispatched = true,
                        uiInteractionCompleted = uiTransitionObserved,
                        expectedStateObserved = false
                    )
                }
                uiTransitionObserved = true
            }
            if (proposal.expectedDialogDismissed) {
                val stillDialog = postObservation.hasDialogOverlay()
                evidence.add(
                    VerificationEvidence(
                        source = "DialogCheck",
                        key = "dialog_dismissed",
                        observedValue = (!stillDialog).toString(),
                        satisfiesExpectation = !stillDialog,
                        observationId = postId,
                        timestampMs = nowMs
                    )
                )
                if (stillDialog) {
                    return VerificationOutcome(
                        state = ActionVerificationState.UNVERIFIED,
                        summary = "Expected dialog to dismiss, but a dialog overlay is still visible.",
                        evidence = evidence,
                        preObservationId = preId,
                        postObservationId = postId,
                        appSettled = appSettled,
                        actionAccepted = true,
                        actionDispatched = true
                    )
                }
                uiTransitionObserved = true
            }
        }

        // 4. Final-commit truthfulness checks (composition != sent, open != saved, intent != completed)
        if (proposal.actionKind == ActionKind.COMPOSE_DRAFT) {
            evidence.add(
                VerificationEvidence(
                    source = dispatch.backend.label,
                    key = "compose_only",
                    observedValue = "draft_prepared_not_sent",
                    satisfiesExpectation = false,
                    observationId = postId,
                    timestampMs = nowMs
                )
            )
            return VerificationOutcome(
                state = ActionVerificationState.UNVERIFIED,
                summary = "Draft prepared, but message has NOT been sent.",
                evidence = evidence,
                preObservationId = preId,
                postObservationId = postId,
                appSettled = appSettled,
                actionAccepted = true,
                actionDispatched = true,
                uiInteractionCompleted = uiTransitionObserved,
                expectedStateObserved = uiTransitionObserved,
                finalCommitVerified = false,
                requiresUserAction = true,
                remainingUserAction = remainingAction ?: "Review and send the message manually."
            )
        }

        if (messageSent == "false") {
            return VerificationOutcome(
                state = ActionVerificationState.UNVERIFIED,
                summary = "Message was composed, but NOT sent.",
                evidence = evidence + VerificationEvidence(dispatch.backend.label, "message_sent", "false", false, postId, nowMs),
                preObservationId = preId,
                postObservationId = postId,
                appSettled = appSettled,
                actionAccepted = true,
                actionDispatched = true,
                finalCommitVerified = false,
                requiresUserAction = true,
                remainingUserAction = remainingAction ?: "Tap Send in the target app."
            )
        }

        if (messageSent == "uncertain") {
            return VerificationOutcome(
                state = ActionVerificationState.UNCERTAIN,
                summary = "Send button was dispatched, but delivery could not be confirmed on screen.",
                evidence = evidence + VerificationEvidence(dispatch.backend.label, "message_sent", "uncertain", false, postId, nowMs),
                preObservationId = preId,
                postObservationId = postId,
                appSettled = appSettled,
                actionAccepted = true,
                actionDispatched = true,
                uiInteractionCompleted = uiTransitionObserved,
                finalCommitVerified = false,
                requiresUserAction = true,
                remainingUserAction = remainingAction ?: "Check the chat in WhatsApp before retrying."
            )
        }

        // 5. Verified final commit evidence
        if (proposal.toolId == "cross_app_workflow") {
            val hasTransitionEvidence = uiTransitionObserved ||
                (out["ui_transitions_count"]?.toIntOrNull() ?: 0) > 0 ||
                !out["persistence_evidence"].isNullOrBlank() ||
                messageSent == "true"
            val stageVerified = stageCode in setOf("CONTENT_SAVED", "MESSAGE_SENT", "CALL_INITIATED", "FINAL_VERIFIED") &&
                verifiedFlag == "true" &&
                (!proposal.isFinalCommit || hasTransitionEvidence)
            evidence.add(
                VerificationEvidence(
                    source = "CrossAppEngine",
                    key = "workflow_stage_code",
                    observedValue = "$stageCode (verified=$verifiedFlag, transitionEvidence=$hasTransitionEvidence)",
                    satisfiesExpectation = stageVerified,
                    observationId = postId,
                    timestampMs = nowMs
                )
            )
            return when {
                stageVerified -> VerificationOutcome(
                    state = ActionVerificationState.VERIFIED,
                    summary = dispatch.executedActionSummary,
                    evidence = evidence,
                    preObservationId = preId,
                    postObservationId = postId,
                    appSettled = appSettled,
                    actionAccepted = true,
                    actionDispatched = true,
                    uiInteractionCompleted = true,
                    expectedStateObserved = true,
                    finalCommitVerified = proposal.isFinalCommit
                )
                requiresUser -> VerificationOutcome(
                    state = ActionVerificationState.UNVERIFIED,
                    summary = dispatch.executedActionSummary,
                    evidence = evidence,
                    preObservationId = preId,
                    postObservationId = postId,
                    appSettled = appSettled,
                    actionAccepted = true,
                    actionDispatched = true,
                    requiresUserAction = true,
                    remainingUserAction = remainingAction
                )
                else -> VerificationOutcome(
                    state = ActionVerificationState.UNVERIFIED,
                    summary = dispatch.executedActionSummary,
                    evidence = evidence,
                    preObservationId = preId,
                    postObservationId = postId,
                    appSettled = appSettled,
                    actionAccepted = true,
                    actionDispatched = true,
                    uiInteractionCompleted = uiTransitionObserved
                )
            }
        }

        // 6. Standard verification rules for native tools, UI actions, and handoffs
        val explicitVerified = verifiedFlag == "true"
        val explicitUnverified = verifiedFlag == "false" || requiresUser
        val handoffTool = proposal.toolId in INTENT_HANDOFF_TOOLS
        val isReadOnlyAction = proposal.actionKind in setOf(
            ActionKind.SYSTEM_READ,
            ActionKind.FILE_READ,
            ActionKind.OBSERVE
        )
        val hasObservedPostcondition = postObservation != null && uiTransitionObserved &&
            (!proposal.expectedTextAfter.isNullOrBlank() ||
                !proposal.expectedPackageAfter.isNullOrBlank() ||
                proposal.expectedDialogDismissed)

        val finalState = when {
            explicitUnverified -> ActionVerificationState.UNVERIFIED
            proposal.isFinalCommit -> when {
                hasObservedPostcondition -> ActionVerificationState.VERIFIED
                explicitVerified && (uiTransitionObserved || (out["ui_transitions_count"]?.toIntOrNull() ?: 0) > 0 || !out["persistence_evidence"].isNullOrBlank()) ->
                    ActionVerificationState.VERIFIED
                else -> ActionVerificationState.UNVERIFIED
            }
            explicitVerified && (!handoffTool || isReadOnlyAction || uiTransitionObserved || out["ui_transitions_count"] != null) ->
                ActionVerificationState.VERIFIED
            dispatch.dispatchState == ActionDispatchState.PARTIAL -> ActionVerificationState.UNVERIFIED
            uiTransitionObserved && (!proposal.expectedTextAfter.isNullOrBlank() || !proposal.expectedPackageAfter.isNullOrBlank()) ->
                ActionVerificationState.VERIFIED
            uiTransitionObserved -> ActionVerificationState.EXPECTED_CHANGE_OBSERVED
            handoffTool -> ActionVerificationState.UNVERIFIED
            verifiedFlag == null && isReadOnlyAction && out.isNotEmpty() -> ActionVerificationState.VERIFIED
            else -> ActionVerificationState.UNVERIFIED
        }

        evidence.add(
            VerificationEvidence(
                source = dispatch.backend.label,
                key = "verified_outcome",
                observedValue = finalState.name,
                satisfiesExpectation = finalState == ActionVerificationState.VERIFIED,
                observationId = postId,
                timestampMs = nowMs
            )
        )

        return VerificationOutcome(
            state = finalState,
            summary = dispatch.executedActionSummary,
            evidence = evidence,
            preObservationId = preId,
            postObservationId = postId,
            appSettled = appSettled,
            actionAccepted = true,
            actionDispatched = true,
            uiInteractionCompleted = uiTransitionObserved || finalState == ActionVerificationState.VERIFIED,
            expectedStateObserved = finalState == ActionVerificationState.VERIFIED || finalState == ActionVerificationState.EXPECTED_CHANGE_OBSERVED,
            finalCommitVerified = proposal.isFinalCommit && finalState == ActionVerificationState.VERIFIED,
            requiresUserAction = requiresUser,
            remainingUserAction = remainingAction
        )
    }

    /**
     * Produces the authoritative terminal ControlPlaneTaskState from the TaskLedger.
     * Enforces:
     * - COMPLETED_UNVERIFIED never promotes to COMPLETED_VERIFIED.
     * - WAITING_FOR_USER never becomes completed.
     * - Missing or unverified final commit keeps task PARTIAL or COMPLETED_UNVERIFIED.
     */
    fun verifyTaskCompletion(
        ledger: TaskLedger,
        finalCommitRequired: Boolean
    ): Pair<ControlPlaneTaskState, ActionVerificationState> {
        val actions = ledger.getActionHistory()
        val failedSteps = ledger.getFailedStepIds()
        val pendingSteps = ledger.getPendingStepIds()
        val completedSteps = ledger.getCompletedStepIds()

        if (actions.isEmpty()) {
            return ControlPlaneTaskState.FAILED to ActionVerificationState.UNVERIFIED
        }
        if (ledger.hasUncertainCommitAttempt()) {
            return ControlPlaneTaskState.PARTIAL to ActionVerificationState.UNCERTAIN
        }
        if (completedSteps.isEmpty() && failedSteps.isNotEmpty()) {
            return ControlPlaneTaskState.FAILED to ActionVerificationState.FAILED
        }
        if (failedSteps.isNotEmpty() || pendingSteps.isNotEmpty()) {
            return ControlPlaneTaskState.PARTIAL to ActionVerificationState.UNVERIFIED
        }
        if (finalCommitRequired && !ledger.finalCommitVerified) {
            return ControlPlaneTaskState.PARTIAL to ActionVerificationState.UNVERIFIED
        }
        val anyUnverified = actions.any {
            it.admissionVerdict == AdmissionVerdict.ALLOW &&
                it.verificationState != ActionVerificationState.VERIFIED
        }
        val latestForEachCompleted = completedSteps.mapNotNull { sid ->
            actions.lastOrNull { it.stepId == sid && it.admissionVerdict == AdmissionVerdict.ALLOW }
        }
        val allCompletedVerified = latestForEachCompleted.isNotEmpty() &&
            latestForEachCompleted.all { it.verificationState == ActionVerificationState.VERIFIED }

        return if (allCompletedVerified && !anyUnverified && (!finalCommitRequired || ledger.finalCommitVerified)) {
            ControlPlaneTaskState.COMPLETED_VERIFIED to ActionVerificationState.VERIFIED
        } else {
            ControlPlaneTaskState.COMPLETED_UNVERIFIED to ActionVerificationState.UNVERIFIED
        }
    }
}
