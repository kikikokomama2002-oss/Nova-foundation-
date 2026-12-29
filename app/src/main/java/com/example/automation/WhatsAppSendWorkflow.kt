package com.example.automation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.example.domain.model.ExecutionMethod
import kotlinx.coroutines.delay

/**
 * Explicit lifecycle states for an approval-gated WhatsApp Send workflow.
 * Ensures recipient + exact message text are freshly verified after approval,
 * Send is tapped at most once (no blind retry), and ambiguous post-tap outcomes
 * stop in SEND_OUTCOME_UNCERTAIN.
 */
enum class WhatsAppSendState(val label: String) {
    CONVERSATION_OPENED("Conversation Opened"),
    MESSAGE_COMPOSED("Message Composed"),
    WAITING_FOR_APPROVAL("Waiting for Approval"),
    APPROVED("Approved"),
    SEND_ACTION_ATTEMPTED("Send Action Attempted"),
    SEND_VERIFIED("Send Verified"),
    SEND_OUTCOME_UNCERTAIN("Send Outcome Uncertain"),
    FAILED_BEFORE_SENDING("Failed Before Sending")
}

class WhatsAppSendWorkflow(
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val pollAttempts: Int = 10,
    private val pollIntervalMs: Long = 400L
) {
    suspend fun execute(
        context: Context,
        targetAppName: String?,
        targetPackage: String?,
        recipientDisplayName: String?,
        recipientAddress: String,
        messageBody: String,
        targetResolved: Boolean,
        userApprovedForSend: Boolean,
        uiDriver: UiAutomationDriver?,
        intent: Intent,
        explicitComponent: ComponentName?,
        resolutionNote: String? = null,
        alternateRecipientName: String? = null
    ): CrossAppExecutionResult {
        val transitions = mutableListOf<UiStateTransitionRecord>()
        val cleanBody = messageBody.trim()
        val effectivePkg = explicitComponent?.packageName ?: targetPackage ?: intent.`package`
        val effectiveAppName = targetAppName ?: "WhatsApp"
        val chooserBypassed = explicitComponent != null

        // Step 1: Launch (or re-launch after approval) the target WhatsApp conversation.
        val launch = intentLauncher(context, intent)
        if (launch.isFailure) {
            val err = launch.exceptionOrNull()?.message ?: "Failed to open WhatsApp conversation."
            return buildResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                detail = "WhatsApp Conversation Launch Failed",
                appName = effectiveAppName,
                pkg = effectivePkg,
                comp = explicitComponent?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remaining = "Verify WhatsApp is installed and try again.",
                verified = false,
                summary = err,
                messageSent = "false",
                errorDetail = err,
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Step 2: Without explicit user approval bound to this send, stop at drafted state.
        if (!userApprovedForSend) {
            val composed = cleanBody.isNotEmpty()
            val stage = if (composed && targetResolved) WorkflowStage.CONTENT_COMPOSED else WorkflowStage.DESTINATION_OPENED
            return buildResult(
                success = true,
                stage = stage,
                state = WhatsAppSendState.WAITING_FOR_APPROVAL,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                detail = if (chooserBypassed) {
                    "Targeted WhatsApp Composer (${explicitComponent!!.flattenToShortString()}) — Awaiting Send Approval"
                } else {
                    "WhatsApp Conversation Opened — Awaiting Send Approval"
                },
                appName = effectiveAppName,
                pkg = effectivePkg,
                comp = explicitComponent?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.SENSITIVE_CONFIRMATION,
                remaining = "Approve sending in NOVA (or tap Send manually in WhatsApp). No message has been sent.",
                verified = false,
                summary = buildString {
                    append("Opened WhatsApp conversation with prepared draft. Explicit confirmation is required before tapping Send.")
                    if (!resolutionNote.isNullOrBlank()) append(" $resolutionNote")
                },
                messageSent = "false",
                errorDetail = null,
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Step 3: Refuse to send empty messages.
        if (cleanBody.isEmpty()) {
            return buildResult(
                success = false,
                stage = WorkflowStage.DESTINATION_OPENED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Blocked (Empty Message)",
                appName = effectiveAppName,
                pkg = effectivePkg,
                comp = explicitComponent?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Provide a non-empty message body before sending.",
                verified = false,
                summary = "Refused to tap Send because message text is empty.",
                messageSent = "false",
                errorDetail = "Empty message body.",
                doNotRetry = false,
                bodyPreview = "",
                transitions = transitions
            )
        }

        // Step 4: Require live connected AccessibilityService to verify and tap Send.
        if (uiDriver == null || !uiDriver.isConnected) {
            val enabledInSettings = runCatching { NovaAccessibilityService.isServiceEnabledInSettings(context) }.getOrDefault(false)
            val reason = if (enabledInSettings) ManualInterventionReason.ACCESSIBILITY_DISCONNECTED else ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
            val detailMsg = if (enabledInSettings) {
                "WhatsApp draft opened, but automatic Send was not attempted because \"NOVA UI Automation\" is enabled in Settings while its binder is disconnected."
            } else {
                "WhatsApp draft opened, but automatic Send was not attempted because AccessibilityService is not live-connected."
            }
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                detail = if (enabledInSettings) "WhatsApp Send Not Attempted (Accessibility Binder Disconnected)" else "WhatsApp Send Not Attempted (Accessibility Disconnected)",
                appName = effectiveAppName,
                pkg = effectivePkg,
                comp = explicitComponent?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = reason,
                remaining = if (enabledInSettings) {
                    "Toggle \"NOVA UI Automation\" off and back on in Android Accessibility Settings, or tap Send manually in WhatsApp."
                } else {
                    "Enable and connect \"NOVA UI Automation\" in Accessibility Settings, or tap Send manually in WhatsApp."
                },
                verified = false,
                summary = detailMsg,
                messageSent = "false",
                errorDetail = if (enabledInSettings) "AccessibilityService enabled but binder disconnected." else "AccessibilityService is not connected.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Step 5: Capture a FRESH snapshot after returning to WhatsApp.
        var initialSnapshot: UiScreenSnapshot? = null
        for (attempt in 1..pollAttempts.coerceAtLeast(1)) {
            if (!uiDriver.isConnected) break
            val candidate = uiDriver.captureScreen()
            if (candidate != null && isWhatsAppPackage(candidate.packageName)) {
                initialSnapshot = candidate
                break
            }
            if (attempt < pollAttempts) delayFn(pollIntervalMs)
        }
        if (initialSnapshot == null) {
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Foreground Verification Failed)",
                appName = effectiveAppName,
                pkg = effectivePkg,
                comp = explicitComponent?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Open the target WhatsApp chat and verify before sending manually.",
                verified = false,
                summary = "Aborted before tapping Send: WhatsApp was not confirmed in the foreground with a readable UI tree.",
                messageSent = "false",
                errorDetail = "Fresh WhatsApp foreground snapshot unavailable.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }
        var snapshot: UiScreenSnapshot = initialSnapshot

        transitions.add(
            UiStateTransitionRecord(
                stepId = "wa_verify_foreground",
                state = UiAutomationRunState.VERIFYING_STATE,
                actionLabel = "VerifyWhatsAppForeground",
                screenPackage = snapshot.packageName,
                outcome = "ok"
            )
        )

        // Step 6: Verify conversation header matches intended recipient (name, alias, or phone digits).
        if (!matchesRecipientHeader(snapshot, recipientDisplayName, recipientAddress, alternateRecipientName)) {
            val expectedLabel = recipientDisplayName?.takeIf { it.isNotBlank() } ?: recipientAddress.ifBlank { "unknown" }
            transitions.add(
                UiStateTransitionRecord(
                    stepId = "wa_verify_recipient",
                    state = UiAutomationRunState.FAILED,
                    actionLabel = "VerifyRecipientHeader($expectedLabel)",
                    screenPackage = snapshot.packageName,
                    outcome = "mismatch"
                )
            )
            return buildResult(
                success = false,
                stage = WorkflowStage.DESTINATION_OPENED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Recipient Mismatch)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Verify the open WhatsApp chat matches \"$expectedLabel\" and send manually.",
                verified = false,
                summary = "Aborted before tapping Send: active WhatsApp conversation header did not match \"$expectedLabel\".",
                messageSent = "false",
                errorDetail = "Recipient header verification failed.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Step 7: Verify exact message text inside editable composer (compose once if needed, then re-verify).
        var composer = findMessageComposer(snapshot)
        if (composer == null) {
            return buildResult(
                success = false,
                stage = WorkflowStage.DESTINATION_OPENED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Composer Missing)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Confirm the message field is visible in WhatsApp and send manually.",
                verified = false,
                summary = "Aborted before tapping Send: editable WhatsApp message composer was not found.",
                messageSent = "false",
                errorDetail = "Message composer node not found.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        val normalizedExpectedBody = normalizeMessageText(cleanBody)
        if (normalizeMessageText(composer.text.orEmpty()) != normalizedExpectedBody) {
            val wrote = uiDriver.performSetText(composer.nodeId, cleanBody)
            if (!wrote) {
                return buildResult(
                    success = false,
                    stage = WorkflowStage.DESTINATION_OPENED,
                    state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                    executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                    detail = "WhatsApp Send Aborted (Text Entry Failed)",
                    appName = effectiveAppName,
                    pkg = snapshot.packageName,
                    comp = snapshot.activityName,
                    chooserBypassed = chooserBypassed,
                    manualRequired = true,
                    reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                    remaining = "Review the message composer in WhatsApp and send manually.",
                    verified = false,
                    summary = "Aborted before tapping Send: could not set exact message text in WhatsApp composer.",
                    messageSent = "false",
                    errorDetail = uiDriver.lastActionError ?: "performSetText returned false.",
                    doNotRetry = false,
                    bodyPreview = cleanBody,
                    transitions = transitions
                )
            }
            var verifiedComposer = false
            for (textPoll in 1..minOf(pollAttempts.coerceAtLeast(1), 3)) {
                delayFn(pollIntervalMs)
                val refreshed = uiDriver.captureScreen() ?: continue
                snapshot = refreshed
                composer = findMessageComposer(refreshed)
                if (composer != null && normalizeMessageText(composer.text.orEmpty()) == normalizedExpectedBody) {
                    verifiedComposer = true
                    break
                }
            }
            if (composer == null || !verifiedComposer) {
                return buildResult(
                    success = false,
                    stage = WorkflowStage.CONTENT_COMPOSED,
                    state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                    executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                    detail = "WhatsApp Send Aborted (Draft Text Mismatch)",
                    appName = effectiveAppName,
                    pkg = snapshot.packageName,
                    comp = snapshot.activityName,
                    chooserBypassed = chooserBypassed,
                    manualRequired = true,
                    reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                    remaining = "Check the message text in WhatsApp and tap Send manually.",
                    verified = false,
                    summary = "Aborted before tapping Send: WhatsApp composer text did not match the approved message.",
                    messageSent = "false",
                    errorDetail = "Exact message text verification failed.",
                    doNotRetry = false,
                    bodyPreview = cleanBody,
                    transitions = transitions
                )
            }
        }

        // Step 8: Locate the real Send button semantically (never hardcoded coordinates).
        val sendCandidates = findSendButtons(snapshot)
        if (sendCandidates.isEmpty()) {
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Send Button Missing)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Review the drafted message in WhatsApp and tap Send manually.",
                verified = false,
                summary = "Aborted before tapping Send: no clickable Send button was found semantically.",
                messageSent = "false",
                errorDetail = "Send button not found.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }
        if (sendCandidates.size > 1) {
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Ambiguous Send Controls)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.AMBIGUOUS_TARGET,
                remaining = "Tap the intended Send button manually in WhatsApp.",
                verified = false,
                summary = "Aborted before tapping Send: multiple ambiguous Send controls (${sendCandidates.size}) found.",
                messageSent = "false",
                errorDetail = "Ambiguous Send button candidates.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }
        val sendNode = sendCandidates.single()

        // Step 9: Check connection right before tapping, then tap Send EXACTLY ONCE (no blind retry).
        if (!uiDriver.isConnected) {
            val enabledInSettings = runCatching { NovaAccessibilityService.isServiceEnabledInSettings(context) }.getOrDefault(false)
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.FAILED_BEFORE_SENDING,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Aborted (Service Disconnected Before Tap)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = if (enabledInSettings) ManualInterventionReason.ACCESSIBILITY_DISCONNECTED else ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED,
                remaining = "Reconnect AccessibilityService or tap Send manually in WhatsApp.",
                verified = false,
                summary = "Aborted before tapping Send: AccessibilityService disconnected immediately before dispatch.",
                messageSent = "false",
                errorDetail = "Service disconnected before Send tap.",
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Capture pre-send baseline so pre-existing identical messages can never satisfy novelty verification.
        val preSendMatchingNodes = snapshot.allNodes.filter { node ->
            node.isVisible &&
                !node.isEffectivelyEditable &&
                node.text?.trim()?.let { txt -> txt == cleanBody || txt.contains(cleanBody) } == true
        }
        val preSendMatchingCount = preSendMatchingNodes.size
        val preSendSignatures = preSendMatchingNodes.map { node ->
            "${node.nodeId}|${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}|${node.text?.trim().orEmpty()}"
        }.toSet()

        val tapped = uiDriver.performClick(sendNode.nodeId)
        transitions.add(
            UiStateTransitionRecord(
                stepId = "wa_tap_send",
                state = UiAutomationRunState.EXECUTING_ACTION,
                actionLabel = "Click(Send)",
                screenPackage = snapshot.packageName,
                outcome = if (tapped) "dispatched_once" else "dispatch_uncertain"
            )
        )
        if (!tapped) {
            return buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.SEND_OUTCOME_UNCERTAIN,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Outcome Uncertain (No Automatic Retry)",
                appName = effectiveAppName,
                pkg = snapshot.packageName,
                comp = snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Check WhatsApp directly to confirm whether the message was sent before trying again.",
                verified = false,
                summary = "Send tap returned failure/uncertain status. NOVA did NOT retry automatically to avoid duplicate messages.",
                messageSent = "uncertain",
                errorDetail = uiDriver.lastActionError ?: "performClick(Send) returned false.",
                doNotRetry = true,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }

        // Step 10: Capture fresh post-send evidence (NEW sent bubble beyond baseline AND composer cleared AND same recipient).
        var postSnap: UiScreenSnapshot? = null
        var newBubbleObserved = false
        var bubbleVisible = false
        var composerCleared = false
        var recipientStillMatches = true
        for (attempt in 1..pollAttempts.coerceAtLeast(1)) {
            delayFn(pollIntervalMs)
            if (!uiDriver.isConnected) break
            val snap = uiDriver.captureScreen() ?: continue
            postSnap = snap
            recipientStillMatches = matchesRecipientHeader(snap, recipientDisplayName, recipientAddress, alternateRecipientName)
            val postComposer = findMessageComposer(snap)
            composerCleared = postComposer == null ||
                postComposer.text.isNullOrBlank() ||
                (!postComposer.hintText.isNullOrBlank() && postComposer.text == postComposer.hintText)
            val postMatchingNodes = snap.allNodes.filter { node ->
                node.isVisible &&
                    !node.isEffectivelyEditable &&
                    node.text?.trim()?.let { txt -> txt == cleanBody || txt.contains(cleanBody) } == true
            }
            bubbleVisible = postMatchingNodes.isNotEmpty()
            val postSignatures = postMatchingNodes.map { node ->
                "${node.nodeId}|${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}|${node.text?.trim().orEmpty()}"
            }.toSet()
            // Must strictly exceed pre-send baseline count (guards against identical pre-existing bubble).
            // If list scrolled and count stayed equal, a single brand-new node signature is ambiguous -> stay UNCERTAIN.
            newBubbleObserved = postMatchingNodes.size > preSendMatchingCount ||
                (preSendMatchingCount == 0 && postSignatures.isNotEmpty())
            if (newBubbleObserved && composerCleared && recipientStillMatches) break
        }

        return if (newBubbleObserved && composerCleared && recipientStillMatches) {
            transitions.add(
                UiStateTransitionRecord(
                    stepId = "wa_verify_sent",
                    state = UiAutomationRunState.COMPLETED,
                    actionLabel = "VerifyNewSentBubbleAndClearedComposer",
                    screenPackage = postSnap?.packageName,
                    outcome = "verified_local_bubble_added(pre=$preSendMatchingCount)"
                )
            )
            buildResult(
                success = true,
                stage = WorkflowStage.MESSAGE_SENT,
                state = WhatsAppSendState.SEND_VERIFIED,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Dispatched & Local Bubble Observed (${uiDriver.driverLabel})",
                appName = effectiveAppName,
                pkg = postSnap?.packageName ?: snapshot.packageName,
                comp = postSnap?.activityName ?: snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = false,
                reason = ManualInterventionReason.NONE,
                remaining = null,
                verified = true,
                summary = "Sent WhatsApp message: a new matching message bubble appeared beyond the pre-send baseline and the composer cleared (recipient delivery ticks are not verified).",
                messageSent = "true",
                errorDetail = null,
                doNotRetry = false,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        } else {
            transitions.add(
                UiStateTransitionRecord(
                    stepId = "wa_verify_sent",
                    state = UiAutomationRunState.PAUSED_FOR_USER,
                    actionLabel = "VerifyNewSentBubbleAndClearedComposer",
                    screenPackage = postSnap?.packageName,
                    outcome = "uncertain(newBubble=$newBubbleObserved,bubble=$bubbleVisible,pre=$preSendMatchingCount,cleared=$composerCleared,headerOk=$recipientStillMatches)"
                )
            )
            buildResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                state = WhatsAppSendState.SEND_OUTCOME_UNCERTAIN,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                detail = "WhatsApp Send Outcome Uncertain (No Automatic Retry)",
                appName = effectiveAppName,
                pkg = postSnap?.packageName ?: snapshot.packageName,
                comp = postSnap?.activityName ?: snapshot.activityName,
                chooserBypassed = chooserBypassed,
                manualRequired = true,
                reason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remaining = "Open WhatsApp and verify whether a new message appeared before retrying.",
                verified = false,
                summary = "Send was tapped once, but a new sent message could not be confirmed beyond the pre-send baseline (newBubble=$newBubbleObserved, preExisting=$preSendMatchingCount, composerCleared=$composerCleared, headerMatches=$recipientStillMatches). No automatic retry was performed.",
                messageSent = "uncertain",
                errorDetail = "Post-send verification did not confirm a new sent bubble relative to pre-send baseline, cleared composer, and matching recipient header.",
                doNotRetry = true,
                bodyPreview = cleanBody,
                transitions = transitions
            )
        }
    }

    private fun isWhatsAppPackage(pkg: String): Boolean =
        pkg.equals("com.whatsapp", ignoreCase = true) ||
            pkg.equals("com.whatsapp.w4b", ignoreCase = true) ||
            pkg.contains("whatsapp", ignoreCase = true)

    private fun normalizeMessageText(raw: String): String =
        raw.replace("\r\n", "\n")
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .trim()

    private fun matchesRecipientHeader(
        snapshot: UiScreenSnapshot,
        recipientDisplayName: String?,
        recipientAddress: String,
        alternateRecipientName: String? = null
    ): Boolean {
        val screenHeight = snapshot.root?.bounds?.bottom?.takeIf { it > 0 } ?: 0
        val headerMaxTop = if (screenHeight > 0) (screenHeight * 0.24f).toInt().coerceAtLeast(420) else 600
        val visibleHeaders = snapshot.allNodes.filter { node ->
            node.isVisible && !node.isEffectivelyEditable && (
                node.viewIdResourceName?.endsWith("conversation_contact_name", true) == true ||
                    node.viewIdResourceName?.endsWith("contact_name", true) == true ||
                    node.viewIdResourceName?.endsWith("action_bar_title", true) == true ||
                    node.viewIdResourceName?.endsWith("toolbar_title", true) == true ||
                    node.bounds.top in 0..headerMaxTop
                )
        }
        val headerTexts = visibleHeaders.mapNotNull { n ->
            n.text?.trim()?.takeIf { it.isNotEmpty() } ?: n.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (headerTexts.isEmpty()) return false

        val candidateNames = listOfNotNull(recipientDisplayName, alternateRecipientName)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        for (name in candidateNames) {
            if (headerTexts.any { it.contains(name, ignoreCase = true) }) return true
        }
        val digits = recipientAddress.filter { it.isDigit() }
        if (digits.length >= 6) {
            val tail = digits.takeLast(minOf(digits.length, 7))
            if (headerTexts.any { h -> h.filter { it.isDigit() }.endsWith(tail) || h.contains(tail) }) {
                return true
            }
        }
        return false
    }

    private fun findMessageComposer(snapshot: UiScreenSnapshot): AccessibleNode? {
        val editables = snapshot.allNodes.filter { it.isVisible && it.isEnabled && it.isEffectivelyEditable }
        return editables.firstOrNull {
            it.viewIdResourceName?.endsWith("entry", ignoreCase = true) == true ||
                it.viewIdResourceName?.contains("message", ignoreCase = true) == true
        } ?: editables.firstOrNull {
            it.hintText?.contains("message", ignoreCase = true) == true
        } ?: editables.firstOrNull()
    }

    private fun findSendButtons(snapshot: UiScreenSnapshot): List<AccessibleNode> {
        val candidates = snapshot.allNodes.filter { node ->
            if (!node.isVisible || !node.isEnabled || !node.isEffectivelyClickable) return@filter false
            val idSuffix = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val desc = node.contentDescription?.trim()?.lowercase().orEmpty()
            val text = node.text?.trim()?.lowercase().orEmpty()
            idSuffix in SEND_RESOURCE_IDS ||
                desc in SEND_LABELS ||
                text in SEND_LABELS
        }
        // Deduplicate parent/child pairs representing the same clickable Send button.
        return candidates.distinctBy { n ->
            if (n.bounds.isValid) "${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}" else n.nodeId
        }
    }

    companion object {
        private val SEND_RESOURCE_IDS = setOf("send", "send_button", "send_btn")
        private val SEND_LABELS = setOf(
            "send", "send message", "enviar", "envoyer", "senden", "invia", "إرسال", "भेजें", "kirim"
        )
    }

    private fun buildResult(
        success: Boolean,
        stage: WorkflowStage,
        state: WhatsAppSendState,
        executionMethod: ExecutionMethod,
        detail: String,
        appName: String,
        pkg: String?,
        comp: String?,
        chooserBypassed: Boolean,
        manualRequired: Boolean,
        reason: ManualInterventionReason,
        remaining: String?,
        verified: Boolean,
        summary: String,
        messageSent: String,
        errorDetail: String?,
        doNotRetry: Boolean,
        bodyPreview: String,
        transitions: List<UiStateTransitionRecord>
    ) = CrossAppExecutionResult(
        success = success,
        stage = stage,
        selectedStrategy = if (executionMethod == ExecutionMethod.ACCESSIBILITY_SERVICE) {
            ExecutionStrategy.ACCESSIBILITY_AUTOMATION
        } else {
            ExecutionStrategy.APP_INTEGRATION
        },
        executionMethod = executionMethod,
        executionMethodDetail = detail,
        targetAppName = appName,
        targetPackage = pkg,
        targetComponent = comp,
        chooserBypassed = chooserBypassed,
        manualInterventionRequired = manualRequired,
        manualInterventionReason = reason,
        remainingUserAction = remaining,
        verified = verified,
        summary = summary,
        contentPreview = bodyPreview.take(240).ifBlank { null },
        errorDetail = errorDetail,
        uiTransitions = transitions,
        metadata = linkedMapOf(
            "whatsapp_send_state" to state.name,
            "whatsapp_send_state_label" to state.label,
            ExecutionMethod.MESSAGE_SENT_KEY to messageSent,
            ExecutionMethod.MESSAGE_COMPOSED_KEY to (bodyPreview.isNotEmpty()).toString(),
            "do_not_retry" to doNotRetry.toString()
        )
    )
}
