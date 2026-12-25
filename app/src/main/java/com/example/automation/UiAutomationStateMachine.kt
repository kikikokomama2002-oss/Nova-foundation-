package com.example.automation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Driver contract abstracting real Android AccessibilityService IPC from unit-test fakes.
 */
interface UiAutomationDriver {
    val isConnected: Boolean
    val driverLabel: String
    suspend fun captureScreen(): UiScreenSnapshot?
    suspend fun performClick(nodeId: String): Boolean
    suspend fun performSetText(nodeId: String, text: String): Boolean
    suspend fun performScroll(nodeId: String, forward: Boolean): Boolean
    suspend fun performBack(): Boolean
    suspend fun performTapCoordinates(x: Int, y: Int): Boolean
}

/**
 * Context-aware, state-driven multi-step UI automation engine.
 *
 * State flow per step:
 * WAITING_FOR_EXPECTED_SCREEN -> RESOLVING_ELEMENT -> EXECUTING_ACTION
 *   -> WAITING_FOR_TRANSITION -> VERIFYING_STATE -> next step / COMPLETED
 *
 * Never clicks blindly on unexpected screens: handles permission prompts,
 * dismissible dialogs, missing elements, app switches/crashes, timeouts,
 * bounded retries, recovery, partial results, and cancellation honestly.
 */
class UiAutomationStateMachine(
    private val driver: UiAutomationDriver,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() }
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
            return UiAutomationRunReport(
                completed = false,
                finalState = UiAutomationRunState.PAUSED_FOR_USER,
                reachedStage = WorkflowStage.BLOCKED,
                completedStepIds = emptyList(),
                failedStepId = steps.firstOrNull()?.stepId,
                failureReason = "Accessibility UI automation driver (${driver.driverLabel}) is not connected.",
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED,
                usedCoordinateFallback = false,
                lastSnapshot = null,
                transitions = emptyList()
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
                transitions.add(
                    UiStateTransitionRecord(
                        step.stepId,
                        UiAutomationRunState.CANCELLED,
                        step.action.label,
                        lastSnapshot?.packageName,
                        "Cancelled by user",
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

            var attempt = 0
            var stepSucceeded = false
            var stepFailureReason: String? = null
            var stepIntervention = ManualInterventionReason.NONE

            while (attempt <= step.maxRetries && !stepSucceeded) {
                attempt++
                if (isCancelled()) {
                    throw CancellationException("UI automation cancelled.")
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

                // 2. Execute semantic action (coordinate fallback only when explicitly specified)
                val execOutcome = executeAction(step, lastSnapshot!!, transitions)
                if (execOutcome.usedCoordinates) usedCoordinateFallback = true
                if (!execOutcome.success) {
                    stepFailureReason = execOutcome.reason
                    stepIntervention = execOutcome.interventionReason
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
                            "Action failed (attempt $attempt/${step.maxRetries + 1}): ${execOutcome.reason}",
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

                // 3. Wait for transition and verify expected post-condition
                val postCheck = waitForScreen(
                    expectedPackage = step.expectedPackageAfter,
                    expectedText = step.expectedTextAfter,
                    timeoutMs = step.timeoutMs,
                    pollIntervalMs = step.pollIntervalMs,
                    dismissibleDialogs = step.dismissibleDialogTexts,
                    stepId = step.stepId,
                    actionLabel = step.action.label,
                    transitions = transitions,
                    isCancelled = isCancelled,
                    stateLabel = UiAutomationRunState.WAITING_FOR_TRANSITION
                )
                when (postCheck) {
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

    private sealed interface ScreenWaitResult {
        data class Ready(val snapshot: UiScreenSnapshot) : ScreenWaitResult
        data class PermissionPrompt(val snapshot: UiScreenSnapshot) : ScreenWaitResult
        data class TimedOut(val lastSnapshot: UiScreenSnapshot?, val reason: String) : ScreenWaitResult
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
        stateLabel: UiAutomationRunState = UiAutomationRunState.WAITING_FOR_EXPECTED_SCREEN
    ): ScreenWaitResult {
        val deadline = clockFn() + timeoutMs.coerceAtLeast(100L)
        var last: UiScreenSnapshot? = null
        var dismissedCount = 0

        while (true) {
            if (isCancelled()) throw CancellationException("Cancelled while waiting for screen.")
            val snap = driver.captureScreen()
            last = snap
            if (snap != null) {
                if (snap.isPermissionPrompt()) {
                    return ScreenWaitResult.PermissionPrompt(snap)
                }

                val pkgMatches = expectedPackage.isNullOrBlank() ||
                    snap.packageName.equals(expectedPackage, ignoreCase = true)
                val textMatches = expectedText.isNullOrBlank() || snap.containsText(expectedText)

                if (pkgMatches && textMatches) {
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
                ActionOutcome(ok, if (ok) "Navigated back" else "Back action rejected by driver")
            }

            is UiAutomationAction.Click -> when (val m = UiElementFinder.find(snapshot, action.selector)) {
                is UiNodeMatchResult.Matched -> {
                    val ok = driver.performClick(m.candidate.node.nodeId)
                    transitions.add(
                        UiStateTransitionRecord(
                            step.stepId,
                            UiAutomationRunState.EXECUTING_ACTION,
                            action.label,
                            snapshot.packageName,
                            if (ok) "Clicked node (${m.candidate.matchedBy})" else "Driver failed to click node",
                            timestampMs = clockFn()
                        )
                    )
                    ActionOutcome(ok, if (ok) "Clicked" else "performClick returned false")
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
                    val ok = driver.performSetText(m.candidate.node.nodeId, action.text)
                    transitions.add(
                        UiStateTransitionRecord(
                            step.stepId,
                            UiAutomationRunState.EXECUTING_ACTION,
                            action.label,
                            snapshot.packageName,
                            if (ok) "Entered ${action.text.length} chars (${m.candidate.matchedBy})" else "Driver failed to set text",
                            timestampMs = clockFn()
                        )
                    )
                    ActionOutcome(ok, if (ok) "Text set" else "performSetText returned false")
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
                else ActionOutcome(driver.performScroll(target.nodeId, forward = true), "Scroll forward executed")
            }

            is UiAutomationAction.ScrollBackward -> {
                val target = if (action.selector != null) {
                    (UiElementFinder.find(snapshot, action.selector) as? UiNodeMatchResult.Matched)?.candidate?.node
                } else {
                    UiElementFinder.findFirstScrollable(snapshot)
                }
                if (target == null) ActionOutcome(false, "No scrollable element found.")
                else ActionOutcome(driver.performScroll(target.nodeId, forward = false), "Scroll backward executed")
            }

            is UiAutomationAction.DismissDialog -> when (val m = UiElementFinder.find(snapshot, action.buttonSelector)) {
                is UiNodeMatchResult.Matched -> ActionOutcome(driver.performClick(m.candidate.node.nodeId), "Dialog dismissed")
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
                        if (ok) "Coordinate fallback tap (${action.reason})" else "Coordinate tap failed",
                        usedCoordinateFallback = true,
                        timestampMs = clockFn()
                    )
                )
                ActionOutcome(ok, if (ok) "Coordinate tap sent" else "performTapCoordinates failed", usedCoordinates = true)
            }
        }
    }
}
