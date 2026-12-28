package com.example.agent.control

import com.example.security.SecretRedactor

/**
 * Bounded, privacy-aware record of one action attempt inside the TaskLedger.
 * Links proposal generation, pre/post observation lineage, admission, dispatch, and verification.
 */
data class LedgerActionEntry(
    val taskId: String,
    val stepId: String,
    val proposalId: String,
    val generation: Int,
    val preObservationId: String?,
    val postObservationId: String?,
    val actionKind: ActionKind,
    val actionSignature: String,
    val targetIdentity: String?,
    val backend: MotorBackend,
    val admissionVerdict: AdmissionVerdict,
    val admissionReason: String,
    val dispatchState: ActionDispatchState,
    val verificationState: ActionVerificationState,
    val verificationSummary: String,
    val mightHaveAlreadySucceeded: Boolean,
    val timestampMs: Long
)

data class LedgerTransitionEntry(
    val from: ControlPlaneTaskState,
    val to: ControlPlaneTaskState,
    val reason: String,
    val timestampMs: Long
)

data class LedgerRecoveryEntry(
    val stepId: String,
    val action: RecoveryAction,
    val reason: String,
    val loopDetected: Boolean,
    val timestampMs: Long
)

data class LedgerConfirmationEntry(
    val stepId: String,
    val approved: Boolean,
    val fingerprintPrefix: String?,
    val reason: String,
    val timestampMs: Long
)

/**
 * Authoritative Task Ledger & Evidence Lineage inspired by DeskDive's lineage tracking.
 * Bounded in memory, redacts secrets on write, and exports concise diagnostic traces.
 */
class TaskLedger(
    val taskId: String,
    val userObjective: String,
    val normalizedObjective: String = userObjective.trim().lowercase(),
    val createdAtMs: Long = System.currentTimeMillis(),
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    var currentState: ControlPlaneTaskState = ControlPlaneTaskState.CREATED
        private set
    var plannerGeneration: Int = 1
        private set
    var currentObservationId: String? = null
        private set
    var currentStepId: String? = null
        private set
    var finalCommitRequired: Boolean = false
        private set
    var finalCommitVerified: Boolean = false
        private set
    var finalVerificationState: ActionVerificationState = ActionVerificationState.NOT_CHECKED
        private set
    var finalSummary: String? = null
        private set

    private val plannedStepIds = linkedSetOf<String>()
    private val completedStepIds = linkedSetOf<String>()
    private val failedStepIds = linkedSetOf<String>()

    private val transitions = ArrayDeque<LedgerTransitionEntry>()
    private val actionHistory = ArrayDeque<LedgerActionEntry>()
    private val verificationEvidence = ArrayDeque<VerificationEvidence>()
    private val recoveryHistory = ArrayDeque<LedgerRecoveryEntry>()
    private val confirmationHistory = ArrayDeque<LedgerConfirmationEntry>()
    private val requestedPermissionBlockers = linkedSetOf<String>()
    private val requestedApprovalFingerprints = linkedSetOf<String>()

    fun recordTransition(to: ControlPlaneTaskState, reason: String, nowMs: Long) {
        val from = currentState
        currentState = to
        appendBounded(
            transitions,
            LedgerTransitionEntry(
                from = from,
                to = to,
                reason = SecretRedactor.redact(reason).take(240),
                timestampMs = nowMs
            )
        )
    }

    fun setPlannedSteps(stepIds: List<String>, generation: Int, requiresFinalCommit: Boolean) {
        plannerGeneration = generation
        finalCommitRequired = finalCommitRequired || requiresFinalCommit
        plannedStepIds.clear()
        plannedStepIds.addAll(stepIds)
    }

    fun bumpGeneration(newGeneration: Int) {
        if (newGeneration > plannerGeneration) plannerGeneration = newGeneration
    }

    fun setCurrentObservation(observationId: String?) {
        currentObservationId = observationId
    }

    fun setCurrentStep(stepId: String?) {
        currentStepId = stepId
    }

    fun markStepCompleted(stepId: String, isFinalCommitStep: Boolean, verified: Boolean) {
        failedStepIds.remove(stepId)
        completedStepIds.add(stepId)
        if (isFinalCommitStep && verified) {
            finalCommitVerified = true
        }
    }

    fun markStepFailed(stepId: String) {
        completedStepIds.remove(stepId)
        failedStepIds.add(stepId)
    }

    fun recordAction(entry: LedgerActionEntry) {
        val safeEntry = entry.copy(
            actionSignature = SecretRedactor.redact(entry.actionSignature).take(220),
            admissionReason = SecretRedactor.redact(entry.admissionReason).take(220),
            verificationSummary = SecretRedactor.redact(entry.verificationSummary).take(240),
            targetIdentity = entry.targetIdentity?.let { SecretRedactor.redact(it).take(120) }
        )
        appendBounded(actionHistory, safeEntry)
    }

    fun recordEvidence(items: List<VerificationEvidence>) {
        items.forEach { item ->
            appendBounded(
                verificationEvidence,
                item.copy(observedValue = SecretRedactor.redact(item.observedValue).take(180))
            )
        }
    }

    fun recordRecovery(entry: LedgerRecoveryEntry) {
        appendBounded(
            recoveryHistory,
            entry.copy(reason = SecretRedactor.redact(entry.reason).take(220))
        )
    }

    fun recordConfirmation(entry: LedgerConfirmationEntry) {
        appendBounded(
            confirmationHistory,
            entry.copy(reason = SecretRedactor.redact(entry.reason).take(200))
        )
    }

    fun finalize(state: ControlPlaneTaskState, verificationState: ActionVerificationState, summary: String, nowMs: Long) {
        finalVerificationState = verificationState
        finalSummary = SecretRedactor.redact(summary).take(320)
        recordTransition(state, summary, nowMs)
    }

    fun getActionHistory(): List<LedgerActionEntry> = actionHistory.toList()
    fun getTransitions(): List<LedgerTransitionEntry> = transitions.toList()
    fun getEvidence(): List<VerificationEvidence> = verificationEvidence.toList()
    fun getRecoveries(): List<LedgerRecoveryEntry> = recoveryHistory.toList()
    fun getConfirmations(): List<LedgerConfirmationEntry> = confirmationHistory.toList()
    fun getCompletedStepIds(): List<String> = completedStepIds.toList()
    fun getFailedStepIds(): List<String> = failedStepIds.toList()
    fun getPendingStepIds(): List<String> = plannedStepIds.filter { it !in completedStepIds && it !in failedStepIds }

    fun attemptsForSignature(signature: String): List<LedgerActionEntry> =
        actionHistory.filter { it.actionSignature == signature }

    fun attemptsForStep(stepId: String): List<LedgerActionEntry> =
        actionHistory.filter { it.stepId == stepId }

    fun recordPermissionBlocker(blockerKey: String): Boolean =
        requestedPermissionBlockers.add(blockerKey.trim().lowercase())

    fun hasPermissionBlocker(blockerKey: String): Boolean =
        blockerKey.trim().lowercase() in requestedPermissionBlockers

    fun clearPermissionBlocker(blockerKey: String) {
        requestedPermissionBlockers.remove(blockerKey.trim().lowercase())
    }

    fun clearAllPermissionBlockers() {
        requestedPermissionBlockers.clear()
    }

    fun recordApprovalRequest(fingerprint: String): Boolean =
        requestedApprovalFingerprints.add(fingerprint.trim())

    fun hasApprovalRequest(fingerprint: String): Boolean =
        fingerprint.trim() in requestedApprovalFingerprints

    fun clearApprovalRequest(fingerprint: String) {
        requestedApprovalFingerprints.remove(fingerprint.trim())
    }

    fun consecutiveFailedAttempts(): Int {
        var count = 0
        for (idx in actionHistory.lastIndex downTo 0) {
            val entry = actionHistory[idx]
            if (entry.admissionVerdict != AdmissionVerdict.ALLOW) continue
            if (entry.verificationState == ActionVerificationState.FAILED) {
                count++
            } else {
                break
            }
        }
        return count
    }

    fun consecutiveIdenticalSignatures(signature: String): Int {
        var count = 0
        for (idx in actionHistory.lastIndex downTo 0) {
            val entry = actionHistory[idx]
            if (entry.admissionVerdict != AdmissionVerdict.ALLOW) continue
            if (entry.actionSignature == signature &&
                entry.verificationState != ActionVerificationState.VERIFIED
            ) {
                count++
            } else {
                break
            }
        }
        return count
    }

    fun hasUncertainCommitAttempt(): Boolean =
        actionHistory.any {
            it.actionKind.isFinalCommit &&
                (it.dispatchState == ActionDispatchState.UNCERTAIN ||
                    it.verificationState == ActionVerificationState.UNCERTAIN ||
                    (it.mightHaveAlreadySucceeded &&
                        it.verificationState != ActionVerificationState.FAILED &&
                        it.verificationState != ActionVerificationState.VERIFIED))
        }

    fun exportTrace(): String = buildString {
        appendLine("TaskLedger[$taskId] state=${currentState.name} gen=$plannerGeneration verify=${finalVerificationState.name}")
        appendLine("Objective: ${SecretRedactor.redact(userObjective).take(160)}")
        appendLine("Commit: required=$finalCommitRequired verified=$finalCommitVerified")
        appendLine("Steps: completed=${completedStepIds.size} failed=${failedStepIds.size} pending=${getPendingStepIds().size}")
        if (currentObservationId != null) appendLine("LastObs: $currentObservationId")
        if (actionHistory.isNotEmpty()) {
            appendLine("Actions (${actionHistory.size}):")
            actionHistory.takeLast(12).forEach { a ->
                appendLine(
                    "  [${a.stepId} g${a.generation}] ${a.actionKind.name} via ${a.backend.name} " +
                        "admit=${a.admissionVerdict.name} disp=${a.dispatchState.name} " +
                        "ver=${a.verificationState.name} obs=${a.preObservationId ?: "-"}->${a.postObservationId ?: "-"} " +
                        "(${a.verificationSummary.take(100)})"
                )
            }
        }
        if (recoveryHistory.isNotEmpty()) {
            appendLine("Recoveries (${recoveryHistory.size}):")
            recoveryHistory.takeLast(8).forEach { r ->
                appendLine("  [${r.stepId}] ${r.action.name} loop=${r.loopDetected}: ${r.reason.take(100)}")
            }
        }
        if (confirmationHistory.isNotEmpty()) {
            appendLine("Confirmations (${confirmationHistory.size}):")
            confirmationHistory.takeLast(6).forEach { c ->
                appendLine("  [${c.stepId}] approved=${c.approved}: ${c.reason.take(100)}")
            }
        }
        finalSummary?.let { appendLine("Final: $it") }
    }.trim()

    private fun <T> appendBounded(deque: ArrayDeque<T>, item: T) {
        if (deque.size >= maxEntries) deque.removeFirst()
        deque.addLast(item)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 120
    }
}
