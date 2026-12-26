package com.example.automation

import kotlinx.coroutines.delay

/**
 * Driver contract abstracting real Android AccessibilityService IPC from unit-test fakes.
 */
interface UiAutomationDriver {
    val isConnected: Boolean
    val driverLabel: String
    val lastActionError: String?
        get() = null
    suspend fun captureScreen(): UiScreenSnapshot?
    suspend fun performClick(nodeId: String): Boolean
    suspend fun performSetText(nodeId: String, text: String): Boolean
    suspend fun performScroll(nodeId: String, forward: Boolean): Boolean
    suspend fun performBack(): Boolean
    suspend fun performTapCoordinates(x: Int, y: Int): Boolean
    suspend fun performFocus(nodeId: String): Boolean = false
    suspend fun performImeEnter(nodeId: String): Boolean = false
    suspend fun performHome(): Boolean = false
    suspend fun performRecents(): Boolean = false
}

/**
 * Context-aware, state-driven multi-step UI automation engine.
 *
 * State flow per step:
 * WAITING_FOR_EXPECTED_SCREEN -> RESOLVING_ELEMENT -> EXECUTING_ACTION
 *   -> WAITING_FOR_TRANSITION -> VERIFYING_STATE -> next step / COMPLETED
 *
 * Never clicks blindly on unexpected screens: handles permission prompts,
 * dismissible dialogs, missing/stale elements, mid-run disconnection, timeouts,
 * bounded retries, controlled node-bounds coordinate fallback, and cancellation honestly.
 */
class UiAutomationStateMachine(
    private val driver: UiAutomationDriver,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val ownPackageName: String? = null
) {

    suspend fun executeWorkflow(
        steps: List<UiAutomationStepSpec>,
        isCancelled: () -> Boolean = { false }
    ): UiAutomationRunReport {
        val transitions = mutableListOf<UiStateTransitionRecord>()
        val completedStepIds = mutableListOf<String>()
        var reachedStage = WorkflowStage.NOT_STARTED
        var usedCoordinateFallback = false
        var lastSnapshot: UiScreenSnapshot? = null

        if (!driver.isConnected) {
            return disconnectedReport(
                failedStepId = steps.firstOrNull()?.stepId,
                reachedStage = WorkflowStage.BLOCKED,
                completedStepIds = emptyList(),
                usedCoordinateFallback = false,
                lastSnapshot = null,
                transitions = emptyList(),
                detail = "Accessibility UI automation driver (${driver.driverLabel}) is not connected."
            )
        }

        if (steps.isEmpty()) {
            return UiAutomationRunReport(
                completed = true,
                finalState = UiAutomationRunState.COMPLETED,
                reachedStage = WorkflowStage.NOT_STARTED,
                completedStepIds = emptyList(),
                failedStepId = null,
                failureReason = null,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                usedCoordinateFallback = false,
                lastSnapshot = driver.captureScreen(),
                transitions = emptyList()
            )
        }

        for (step in steps) {
            if (isCancelled()) {
                return cancelledReport(step, reachedStage, completedStepIds, usedCoordinateFallback, lastSnapshot, transitions)
            }
            if (!driver.isConnected) {
                return disconnectedReport(
                    failedStepId = step.stepId,
                    reachedStage = reachedStage,
                    completedStepIds = completedStepIds,
                    usedCoordinateFallback = usedCoordinateFallback,
                    lastSnapshot = lastSnapshot,
                    transitions = transitions,
                    detail = "AccessibilityService disconnected before step \"${step.description}\"."
                )
            }

            var attempt = 0
            var stepSucceeded = false
            var stepFailureReason: String? = null
            var stepIntervention = ManualInterventionReason.NONE

            while (attempt <= step.maxRetries && !stepSucceeded) {
                attempt++
                if (isCancelled()) {
                    return cancelledReport(step, reachedStage, completedStepIds, usedCoordinateFallback, lastSnapshot, transitions)
                }
                if (!driver.isConnected) {
                    return disconnectedReport(
                        failedStepId = step.stepId,
                        reachedStage = reachedStage,
                        completedStepIds = completedStepIds,
                        usedCoordinateFallback = usedCoordinateFallback,
                        lastSnapshot = lastSnapshot,
                        transitions = transitions,
                        detail = "AccessibilityService disconnected during step \"${step.description}\"."
                    )
                }

                // 1. Wait for expected pre-condition screen (recovering from permission prompts / dismissible dialogs)
                val readySnapshot = waitForScreen(
                    expectedPackage = step.expectedPackageBefore,
                    expectedText = step.expectedTextBefore,
                    timeoutMs = step.timeoutMs,
                    pollIntervalMs = step.pollIntervalMs,
                    dismissibleDialogs = step.dismissibleDialogTexts,
                    stepId = step.stepId,
                    actionLabel = step.action.label,
                    transitions = transitions,
                    isCancelled = isCancelled
                )

                when (readySnapshot) {
                    is ScreenWaitResult.Cancelled -> {
                        return cancelledReport(step, reachedStage, completedStepIds, usedCoordinateFallback, lastSnapshot, transitions)
                    }

                    is ScreenWaitResult.Disconnected -> {
                        lastSnapshot = readySnapshot.lastSnapshot
                        return disconnectedReport(
                            failedStepId = step.stepId,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions,
                            detail = "AccessibilityService disconnected while waiting for pre-condition of \"${step.description}\"."
                        )
                    }

                    is ScreenWaitResult.PermissionPrompt -> {
                        lastSnapshot = readySnapshot.snapshot
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.PAUSED_FOR_USER,
                                step.action.label,
                                readySnapshot.snapshot.packageName,
                                "System permission prompt detected; pausing for user decision",
                                timestampMs = clockFn()
                            )
                        )
                        return UiAutomationRunReport(
                            completed = false,
                            finalState = UiAutomationRunState.PAUSED_FOR_USER,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            failedStepId = step.stepId,
                            failureReason = "Android permission prompt appeared. Grant or deny it, then resume.",
                            manualInterventionRequired = true,
                            manualInterventionReason = ManualInterventionReason.PERMISSION_REQUIRED,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions
                        )
                    }

                    is ScreenWaitResult.TimedOut -> {
                        lastSnapshot = readySnapshot.lastSnapshot
                        stepFailureReason = readySnapshot.reason
                        stepIntervention = ManualInterventionReason.UI_AUTOMATION_STOPPED
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.RECOVERING,
                                step.action.label,
                                lastSnapshot?.packageName,
                                "Expected screen not reached (attempt $attempt/${step.maxRetries + 1}): ${readySnapshot.reason}",
                                timestampMs = clockFn()
                            )
                        )
                        if (attempt <= step.maxRetries) delayFn(step.pollIntervalMs)
                        continue
                    }

                    is ScreenWaitResult.Ready -> {
                        lastSnapshot = readySnapshot.snapshot
                    }
                }

                // 2. Execute semantic action (with controlled node-bounds gesture fallback if enabled)
                val execOutcome = executeAction(step, lastSnapshot!!, transitions)
                if (execOutcome.usedCoordinates) usedCoordinateFallback = true
                if (!execOutcome.success) {
                    if (!driver.isConnected) {
                        return disconnectedReport(
                            failedStepId = step.stepId,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions,
                            detail = "AccessibilityService disconnected while executing \"${step.description}\"."
                        )
                    }
                    stepFailureReason = execOutcome.reason
                    stepIntervention = execOutcome.interventionReason
                    val isStale = execOutcome.reason.contains("stale", ignoreCase = true) ||
                        execOutcome.reason.contains("detached", ignoreCase = true)
                    transitions.add(
                        UiStateTransitionRecord(
                            step.stepId,
                            if (attempt <= step.maxRetries && !execOutcome.stopImmediately) {
                                UiAutomationRunState.RECOVERING
                            } else {
                                UiAutomationRunState.FAILED
                            },
                            step.action.label,
                            lastSnapshot?.packageName,
                            buildString {
                                if (isStale) append("Stale node detected; recapturing tree. ")
                                append("Action failed (attempt $attempt/${step.maxRetries + 1}): ${execOutcome.reason}")
                            },
                            usedCoordinateFallback = execOutcome.usedCoordinates,
                            timestampMs = clockFn()
                        )
                    )
                    if (execOutcome.stopImmediately) {
                        return UiAutomationRunReport(
                            completed = false,
                            finalState = UiAutomationRunState.PAUSED_FOR_USER,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            failedStepId = step.stepId,
                            failureReason = execOutcome.reason,
                            manualInterventionRequired = true,
                            manualInterventionReason = execOutcome.interventionReason,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions
                        )
                    }
                    if (attempt <= step.maxRetries) delayFn(step.pollIntervalMs)
                    continue
                }

                // 3. For SetText, explicitly verify the updated tree shows the entered text when requested
                val setTextExpected = (step.action as? UiAutomationAction.SetText)?.text
                val requiredTextAfter = step.expectedTextAfter ?: if (step.verifyTextEntered) setTextExpected else null

                // 4. Wait for transition and verify expected post-condition
                val postCheck = waitForScreen(
                    expectedPackage = step.expectedPackageAfter,
                    expectedText = requiredTextAfter,
                    timeoutMs = step.timeoutMs,
                    pollIntervalMs = step.pollIntervalMs,
                    dismissibleDialogs = step.dismissibleDialogTexts,
                    stepId = step.stepId,
                    actionLabel = step.action.label,
                    transitions = transitions,
                    isCancelled = isCancelled,
                    stateLabel = UiAutomationRunState.WAITING_FOR_TRANSITION,
                    verifyEditableContains = if (step.verifyTextEntered && setTextExpected != null) setTextExpected else null
                )
                when (postCheck) {
                    is ScreenWaitResult.Cancelled -> {
                        return cancelledReport(step, reachedStage, completedStepIds, usedCoordinateFallback, lastSnapshot, transitions)
                    }

                    is ScreenWaitResult.Disconnected -> {
                        lastSnapshot = postCheck.lastSnapshot
                        return disconnectedReport(
                            failedStepId = step.stepId,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions,
                            detail = "AccessibilityService disconnected while verifying \"${step.description}\"."
                        )
                    }

                    is ScreenWaitResult.Ready -> {
                        lastSnapshot = postCheck.snapshot
                        stepSucceeded = true
                        completedStepIds.add(step.stepId)
                        if (step.milestoneOnSuccess.ordinal > reachedStage.ordinal &&
                            step.milestoneOnSuccess != WorkflowStage.BLOCKED
                        ) {
                            reachedStage = step.milestoneOnSuccess
                        }
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.VERIFYING_STATE,
                                step.action.label,
                                postCheck.snapshot.packageName,
                                "Verified transition -> ${step.milestoneOnSuccess.label}",
                                usedCoordinateFallback = execOutcome.usedCoordinates,
                                timestampMs = clockFn()
                            )
                        )
                    }

                    is ScreenWaitResult.PermissionPrompt -> {
                        lastSnapshot = postCheck.snapshot
                        return UiAutomationRunReport(
                            completed = false,
                            finalState = UiAutomationRunState.PAUSED_FOR_USER,
                            reachedStage = reachedStage,
                            completedStepIds = completedStepIds,
                            failedStepId = step.stepId,
                            failureReason = "Permission prompt appeared after executing \"${step.description}\".",
                            manualInterventionRequired = true,
                            manualInterventionReason = ManualInterventionReason.PERMISSION_REQUIRED,
                            usedCoordinateFallback = usedCoordinateFallback,
                            lastSnapshot = lastSnapshot,
                            transitions = transitions
                        )
                    }

                    is ScreenWaitResult.TimedOut -> {
                        lastSnapshot = postCheck.lastSnapshot
                        stepFailureReason = "Post-action state not confirmed: ${postCheck.reason}"
                        stepIntervention = ManualInterventionReason.UI_AUTOMATION_STOPPED
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.RECOVERING,
                                step.action.label,
                                lastSnapshot?.packageName,
                                stepFailureReason,
                                usedCoordinateFallback = execOutcome.usedCoordinates,
                                timestampMs = clockFn()
                            )
                        )
                        if (attempt <= step.maxRetries) delayFn(step.pollIntervalMs)
                    }
                }
            }

            if (!stepSucceeded) {
                return UiAutomationRunReport(
                    completed = false,
                    finalState = UiAutomationRunState.FAILED,
                    reachedStage = reachedStage,
                    completedStepIds = completedStepIds,
                    failedStepId = step.stepId,
                    failureReason = stepFailureReason ?: "Step \"${step.description}\" did not complete.",
                    manualInterventionRequired = true,
                    manualInterventionReason = if (stepIntervention != ManualInterventionReason.NONE) {
                        stepIntervention
                    } else {
                        ManualInterventionReason.UI_AUTOMATION_STOPPED
                    },
                    usedCoordinateFallback = usedCoordinateFallback,
                    lastSnapshot = lastSnapshot,
                    transitions = transitions
                )
            }
        }

        return UiAutomationRunReport(
            completed = true,
            finalState = UiAutomationRunState.COMPLETED,
            reachedStage = reachedStage,
            completedStepIds = completedStepIds,
            failedStepId = null,
            failureReason = null,
            manualInterventionRequired = false,
            manualInterventionReason = ManualInterventionReason.NONE,
            usedCoordinateFallback = usedCoordinateFallback,
            lastSnapshot = lastSnapshot,
            transitions = transitions
        )
    }

    private fun cancelledReport(
        step: UiAutomationStepSpec,
        reachedStage: WorkflowStage,
        completedStepIds: List<String>,
        usedCoordinateFallback: Boolean,
        lastSnapshot: UiScreenSnapshot?,
        transitions: MutableList<UiStateTransitionRecord>
    ): UiAutomationRunReport {
        transitions.add(
            UiStateTransitionRecord(
                step.stepId,
                UiAutomationRunState.CANCELLED,
                step.action.label,
                lastSnapshot?.packageName,
                "Cancelled by user",
                usedCoordinateFallback = usedCoordinateFallback,
                timestampMs = clockFn()
            )
        )
        return UiAutomationRunReport(
            completed = false,
            finalState = UiAutomationRunState.CANCELLED,
            reachedStage = reachedStage,
            completedStepIds = completedStepIds,
            failedStepId = step.stepId,
            failureReason = "Workflow cancelled by user.",
            manualInterventionRequired = false,
            manualInterventionReason = ManualInterventionReason.NONE,
            usedCoordinateFallback = usedCoordinateFallback,
            lastSnapshot = lastSnapshot,
            transitions = transitions
        )
    }

    private fun disconnectedReport(
        failedStepId: String?,
        reachedStage: WorkflowStage,
        completedStepIds: List<String>,
        usedCoordinateFallback: Boolean,
        lastSnapshot: UiScreenSnapshot?,
        transitions: List<UiStateTransitionRecord>,
        detail: String
    ): UiAutomationRunReport {
        val updatedTransitions = if (failedStepId != null) {
            transitions + UiStateTransitionRecord(
                stepId = failedStepId,
                state = UiAutomationRunState.PAUSED_FOR_USER,
                actionLabel = "connection_check",
                screenPackage = lastSnapshot?.packageName,
                outcome = detail,
                usedCoordinateFallback = usedCoordinateFallback,
                timestampMs = clockFn()
            )
        } else {
            transitions
        }
        return UiAutomationRunReport(
            completed = false,
            finalState = UiAutomationRunState.PAUSED_FOR_USER,
            reachedStage = reachedStage,
            completedStepIds = completedStepIds,
            failedStepId = failedStepId,
            failureReason = detail,
            manualInterventionRequired = true,
            manualInterventionReason = ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED,
            usedCoordinateFallback = usedCoordinateFallback,
            lastSnapshot = lastSnapshot,
            transitions = updatedTransitions
        )
    }

    private sealed interface ScreenWaitResult {
        data class Ready(val snapshot: UiScreenSnapshot) : ScreenWaitResult
        data class PermissionPrompt(val snapshot: UiScreenSnapshot) : ScreenWaitResult
        data class TimedOut(val lastSnapshot: UiScreenSnapshot?, val reason: String) : ScreenWaitResult
        data class Disconnected(val lastSnapshot: UiScreenSnapshot?) : ScreenWaitResult
        data object Cancelled : ScreenWaitResult
    }

    private suspend fun waitForScreen(
        expectedPackage: String?,
        expectedText: String?,
        timeoutMs: Long,
        pollIntervalMs: Long,
        dismissibleDialogs: List<String>,
        stepId: String,
        actionLabel: String,
        transitions: MutableList<UiStateTransitionRecord>,
        isCancelled: () -> Boolean,
        stateLabel: UiAutomationRunState = UiAutomationRunState.WAITING_FOR_EXPECTED_SCREEN,
        verifyEditableContains: String? = null
    ): ScreenWaitResult {
        val deadline = clockFn() + timeoutMs.coerceAtLeast(100L)
        var last: UiScreenSnapshot? = null
        var dismissedCount = 0

        while (true) {
            if (isCancelled()) return ScreenWaitResult.Cancelled
            if (!driver.isConnected) return ScreenWaitResult.Disconnected(last)
            val snap = driver.captureScreen()
            last = snap
            if (snap != null) {
                if (snap.isPermissionPrompt(ownPackageName = ownPackageName)) {
                    return ScreenWaitResult.PermissionPrompt(snap)
                }

                val pkgMatches = expectedPackage.isNullOrBlank() ||
                    snap.packageName.equals(expectedPackage, ignoreCase = true)
                val textMatches = expectedText.isNullOrBlank() || snap.containsText(expectedText)
                val editableOk = verifyEditableContains.isNullOrBlank() || snap.allNodes.any {
                    it.isVisible && it.isEffectivelyEditable &&
                        it.text?.contains(verifyEditableContains, ignoreCase = true) == true
                }

                if (pkgMatches && textMatches && (editableOk || !expectedText.isNullOrBlank() && verifyEditableContains == null)) {
                    return ScreenWaitResult.Ready(snap)
                }
                // Fallback: if no editable node exposes updated text in a custom canvas/WebView but the text appears cleanly on screen,
                // only treat editableOk strictly when an editable node is present on the screen.
                if (pkgMatches && textMatches && !verifyEditableContains.isNullOrBlank() &&
                    snap.allNodes.none { it.isVisible && it.isEffectivelyEditable }
                ) {
                    return ScreenWaitResult.Ready(snap)
                }

                // Safely attempt to dismiss known non-destructive overlay dialogs once or twice
                if (dismissedCount < 2 && snap.isDialogOverlay()) {
                    val dismissButton = dismissibleDialogs.firstNotNullOfOrNull { label ->
                        when (val m = UiElementFinder.find(snap, UiNodeSelector(exactText = label, requireClickable = true))) {
                            is UiNodeMatchResult.Matched -> m.candidate.node
                            else -> null
                        }
                    }
                    if (dismissButton != null && driver.performClick(dismissButton.nodeId)) {
                        dismissedCount++
                        transitions.add(
                            UiStateTransitionRecord(
                                stepId,
                                UiAutomationRunState.RECOVERING,
                                "DismissDialog(${dismissButton.text})",
                                snap.packageName,
                                "Dismissed unexpected overlay dialog",
                                timestampMs = clockFn()
                            )
                        )
                        delayFn(pollIntervalMs)
                        continue
                    }
                }
            }

            if (clockFn() >= deadline) {
                val reason = buildString {
                    append("Timed out waiting for ")
                    append(expectedPackage ?: "any package")
                    if (!expectedText.isNullOrBlank()) append(" containing \"$expectedText\"")
                    if (!verifyEditableContains.isNullOrBlank()) append(" (editable input verifying \"$verifyEditableContains\")")
                    append(" (saw ")
                    append(last?.packageName ?: "no screen")
                    append(").")
                }
                transitions.add(
                    UiStateTransitionRecord(
                        stepId,
                        stateLabel,
                        actionLabel,
                        last?.packageName,
                        reason,
                        timestampMs = clockFn()
                    )
                )
                return ScreenWaitResult.TimedOut(last, reason)
            }
            delayFn(pollIntervalMs)
        }
    }

    private data class ActionOutcome(
        val success: Boolean,
        val reason: String,
        val usedCoordinates: Boolean = false,
        val stopImmediately: Boolean = false,
        val interventionReason: ManualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED
    )

    private suspend fun executeAction(
        step: UiAutomationStepSpec,
        snapshot: UiScreenSnapshot,
        transitions: MutableList<UiStateTransitionRecord>
    ): ActionOutcome {
        return when (val action = step.action) {
            is UiAutomationAction.WaitForScreen -> {
                val pkgOk = action.expectedPackage.isNullOrBlank() ||
                    snapshot.packageName.equals(action.expectedPackage, ignoreCase = true)
                val textOk = action.expectedText.isNullOrBlank() || snapshot.containsText(action.expectedText)
                ActionOutcome(pkgOk && textOk, if (pkgOk && textOk) "Screen matched" else "Expected screen not visible")
            }

            is UiAutomationAction.NavigateBack -> {
                val ok = driver.performBack()
                ActionOutcome(ok, if (ok) "Navigated back" else (driver.lastActionError ?: "Back action rejected by driver"))
            }

            is UiAutomationAction.NavigateHome -> {
                val ok = driver.performHome()
                ActionOutcome(ok, if (ok) "Navigated home" else (driver.lastActionError ?: "Home action rejected by driver"))
            }

            is UiAutomationAction.NavigateRecents -> {
                val ok = driver.performRecents()
                ActionOutcome(ok, if (ok) "Opened recents" else (driver.lastActionError ?: "Recents action rejected by driver"))
            }

            is UiAutomationAction.Focus -> when (val m = UiElementFinder.find(snapshot, action.selector)) {
                is UiNodeMatchResult.Matched -> {
                    val ok = driver.performFocus(m.candidate.node.nodeId)
                    transitions.add(
                        UiStateTransitionRecord(
                            stepId = step.stepId,
                            state = UiAutomationRunState.EXECUTING_ACTION,
                            actionLabel = action.label,
                            screenPackage = snapshot.packageName,
                            outcome = if (ok) "Focused node ${m.candidate.node.nodeId}" else (driver.lastActionError ?: "performFocus returned false"),
                            timestampMs = clockFn(),
                            executionMethod = METHOD_A11Y_FOCUS
                        )
                    )
                    ActionOutcome(ok, if (ok) "Focused node" else (driver.lastActionError ?: "performFocus returned false"))
                }
                is UiNodeMatchResult.Ambiguous -> ActionOutcome(
                    success = false,
                    reason = "Ambiguous focus target (${m.candidates.size} nodes matched ${action.selector.describe()}).",
                    stopImmediately = true,
                    interventionReason = ManualInterventionReason.AMBIGUOUS_TARGET
                )
                is UiNodeMatchResult.NotFound -> ActionOutcome(false, m.reason)
            }

            is UiAutomationAction.ImeEnter -> {
                val node = if (action.selector != null) {
                    (UiElementFinder.find(snapshot, action.selector) as? UiNodeMatchResult.Matched)?.candidate?.node
                } else {
                    snapshot.allNodes.firstOrNull { it.isVisible && (it.isFocused || it.isEffectivelyEditable) }
                }
                if (node == null) {
                    ActionOutcome(false, "No focused or editable node found for IME Enter.")
                } else {
                    val ok = driver.performImeEnter(node.nodeId)
                    transitions.add(
                        UiStateTransitionRecord(
                            stepId = step.stepId,
                            state = UiAutomationRunState.EXECUTING_ACTION,
                            actionLabel = action.label,
                            screenPackage = snapshot.packageName,
                            outcome = if (ok) "IME Enter sent on ${node.nodeId}" else (driver.lastActionError ?: "performImeEnter returned false"),
                            timestampMs = clockFn(),
                            executionMethod = METHOD_A11Y_IME_ENTER
                        )
                    )
                    ActionOutcome(ok, if (ok) "IME Enter sent" else (driver.lastActionError ?: "performImeEnter returned false"))
                }
            }

            is UiAutomationAction.Click -> when (val m = UiElementFinder.find(snapshot, action.selector)) {
                is UiNodeMatchResult.Matched -> {
                    val node = m.candidate.node
                    val ok = driver.performClick(node.nodeId)
                    if (ok) {
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.EXECUTING_ACTION,
                                action.label,
                                snapshot.packageName,
                                "Clicked node ${node.nodeId} (${m.candidate.matchedBy})",
                                timestampMs = clockFn(),
                                executionMethod = METHOD_A11Y_SEMANTIC_CLICK
                            )
                        )
                        ActionOutcome(true, "Clicked (${m.candidate.matchedBy})")
                    } else if (step.allowCoordinateFallback && node.bounds.isValid) {
                        val tapOk = driver.performTapCoordinates(node.bounds.centerX, node.bounds.centerY)
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.EXECUTING_ACTION,
                                action.label,
                                snapshot.packageName,
                                if (tapOk) {
                                    "Node click failed; controlled bounds-tap succeeded at (${node.bounds.centerX},${node.bounds.centerY})"
                                } else {
                                    "Node click and bounds-tap fallback both failed: ${driver.lastActionError ?: "unknown"}"
                                },
                                usedCoordinateFallback = true,
                                timestampMs = clockFn(),
                                executionMethod = METHOD_A11Y_GESTURE
                            )
                        )
                        ActionOutcome(
                            success = tapOk,
                            reason = if (tapOk) "Clicked via bounds gesture fallback" else (driver.lastActionError ?: "performClick and gesture fallback failed"),
                            usedCoordinates = true
                        )
                    } else {
                        val err = driver.lastActionError ?: "performClick returned false"
                        transitions.add(
                            UiStateTransitionRecord(
                                step.stepId,
                                UiAutomationRunState.EXECUTING_ACTION,
                                action.label,
                                snapshot.packageName,
                                "Driver failed to click node ${node.nodeId}: $err",
                                timestampMs = clockFn()
                            )
                        )
                        ActionOutcome(false, err)
                    }
                }
                is UiNodeMatchResult.Ambiguous -> ActionOutcome(
                    success = false,
                    reason = "Ambiguous UI target (${m.candidates.size} nodes matched ${action.selector.describe()}).",
                    stopImmediately = true,
                    interventionReason = ManualInterventionReason.AMBIGUOUS_TARGET
                )
                is UiNodeMatchResult.NotFound -> ActionOutcome(false, m.reason)
            }

            is UiAutomationAction.SetText -> when (val m = UiElementFinder.find(snapshot, action.selector)) {
                is UiNodeMatchResult.Matched -> {
                    val node = m.candidate.node
                    var ok = driver.performSetText(node.nodeId, action.text)
                    var usedCoords = false
                    if (!ok && step.allowCoordinateFallback && node.bounds.isValid) {
                        // Tap to focus custom search bars / editors, then retry ACTION_SET_TEXT once.
                        if (driver.performTapCoordinates(node.bounds.centerX, node.bounds.centerY)) {
                            usedCoords = true
                            delayFn(step.pollIntervalMs.coerceAtMost(250L))
                            val refreshed = driver.captureScreen()
                            val refreshedNode = refreshed?.let {
                                (UiElementFinder.find(it, action.selector) as? UiNodeMatchResult.Matched)?.candidate?.node
                            }
                            if (refreshedNode != null) {
                                ok = driver.performSetText(refreshedNode.nodeId, action.text)
                            }
                        }
                    }
                    val err = driver.lastActionError ?: "performSetText returned false"
                    transitions.add(
                        UiStateTransitionRecord(
                            step.stepId,
                            UiAutomationRunState.EXECUTING_ACTION,
                            action.label,
                            snapshot.packageName,
                            if (ok) {
                                "Entered ${action.text.length} chars (${m.candidate.matchedBy}${if (usedCoords) ", focus-tap fallback" else ""})"
                            } else {
                                "Driver failed to set text: $err"
                            },
                            usedCoordinateFallback = usedCoords,
                            timestampMs = clockFn(),
                            executionMethod = if (usedCoords) "$METHOD_A11Y_GESTURE + $METHOD_A11Y_SET_TEXT" else METHOD_A11Y_SET_TEXT
                        )
                    )
                    ActionOutcome(ok, if (ok) "Text set" else err, usedCoordinates = usedCoords)
                }
                is UiNodeMatchResult.Ambiguous -> ActionOutcome(
                    success = false,
                    reason = "Ambiguous text field (${m.candidates.size} fields matched ${action.selector.describe()}).",
                    stopImmediately = true,
                    interventionReason = ManualInterventionReason.AMBIGUOUS_TARGET
                )
                is UiNodeMatchResult.NotFound -> ActionOutcome(false, m.reason)
            }

            is UiAutomationAction.ScrollForward -> {
                val target = if (action.selector != null) {
                    (UiElementFinder.find(snapshot, action.selector) as? UiNodeMatchResult.Matched)?.candidate?.node
                } else {
                    UiElementFinder.findFirstScrollable(snapshot)
                }
                if (target == null) ActionOutcome(false, "No scrollable element found.")
                else {
                    val ok = driver.performScroll(target.nodeId, forward = true)
                    ActionOutcome(ok, if (ok) "Scroll forward executed" else (driver.lastActionError ?: "performScroll(forward) returned false"))
                }
            }

            is UiAutomationAction.ScrollBackward -> {
                val target = if (action.selector != null) {
                    (UiElementFinder.find(snapshot, action.selector) as? UiNodeMatchResult.Matched)?.candidate?.node
                } else {
                    UiElementFinder.findFirstScrollable(snapshot)
                }
                if (target == null) ActionOutcome(false, "No scrollable element found.")
                else {
                    val ok = driver.performScroll(target.nodeId, forward = false)
                    ActionOutcome(ok, if (ok) "Scroll backward executed" else (driver.lastActionError ?: "performScroll(backward) returned false"))
                }
            }

            is UiAutomationAction.DismissDialog -> when (val m = UiElementFinder.find(snapshot, action.buttonSelector)) {
                is UiNodeMatchResult.Matched -> {
                    val ok = driver.performClick(m.candidate.node.nodeId)
                    ActionOutcome(ok, if (ok) "Dialog dismissed" else (driver.lastActionError ?: "Failed to dismiss dialog"))
                }
                else -> ActionOutcome(false, "Dialog button [${action.buttonSelector.describe()}] not found.")
            }

            is UiAutomationAction.TapCoordinatesFallback -> {
                val ok = driver.performTapCoordinates(action.x, action.y)
                transitions.add(
                    UiStateTransitionRecord(
                        step.stepId,
                        UiAutomationRunState.EXECUTING_ACTION,
                        action.label,
                        snapshot.packageName,
                        if (ok) "Coordinate fallback tap (${action.reason})" else "Coordinate tap failed: ${driver.lastActionError ?: "unknown"}",
                        usedCoordinateFallback = true,
                        timestampMs = clockFn(),
                        executionMethod = METHOD_A11Y_GESTURE
                    )
                )
                ActionOutcome(
                    ok,
                    if (ok) "Coordinate tap sent" else (driver.lastActionError ?: "performTapCoordinates failed"),
                    usedCoordinates = true
                )
            }
        }
    }

    companion object {
        const val METHOD_A11Y_SEMANTIC_CLICK = "Accessibility semantic click"
        const val METHOD_A11Y_SET_TEXT = "Accessibility setText"
        const val METHOD_A11Y_FOCUS = "Accessibility focus"
        const val METHOD_A11Y_IME_ENTER = "Accessibility IME Enter"
        const val METHOD_A11Y_GESTURE = "Accessibility gesture"
    }
}
