package com.example.automation

import com.example.domain.model.ExecutionMethod

/**
 * Ranked execution strategies evaluated dynamically by CrossAppExecutionEngine.
 */
enum class ExecutionStrategy(val label: String, val priority: Int) {
    NATIVE_API("Native Android API", 1),
    APP_INTEGRATION("App Integration Adapter", 2),
    TARGETED_INTENT("Targeted Intent (No Chooser)", 3),
    SHIZUKU_ENHANCED("Shizuku Enhanced Mode", 4),
    ACCESSIBILITY_AUTOMATION("Accessibility UI Automation", 5),
    USER_HANDOFF("User Handoff (Last Resort)", 6)
}

/**
 * Granular, evidence-backed lifecycle milestone for cross-app tasks.
 * NOVA must never report CONTENT_SAVED or FINAL_VERIFIED merely because an Intent launched.
 */
enum class WorkflowStage(val label: String, val isFullyVerifiedCompletion: Boolean = false) {
    NOT_STARTED("Not Started"),
    APP_OPENED("Application Opened"),
    DESTINATION_OPENED("Destination Opened"),
    CONTENT_COMPOSED("Content Composed"),
    COMMIT_ACTION_READY("Commit Action Ready"),
    COMMIT_ACTION_DISPATCHED("Commit Action Dispatched"),
    COMMIT_ACTION_OBSERVED("Commit Action Observed"),
    CONTENT_SAVED("Content Saved", isFullyVerifiedCompletion = true),
    MESSAGE_SENT("Message Sent", isFullyVerifiedCompletion = true),
    CALL_INITIATED("Call Initiated", isFullyVerifiedCompletion = true),
    FINAL_VERIFIED("Final Operation Verified", isFullyVerifiedCompletion = true),
    BLOCKED("Blocked / Failed")
}

enum class ManualInterventionReason(val label: String) {
    NONE("None"),
    PERMISSION_REQUIRED("Android permission required"),
    ACCESSIBILITY_NOT_ENABLED("AccessibilityService not declared or enabled"),
    ACCESSIBILITY_DISCONNECTED("AccessibilityService enabled but binder disconnected"),
    SHIZUKU_NOT_AUTHORIZED("Shizuku not running or authorized"),
    SENSITIVE_CONFIRMATION("Sensitive action requires explicit user confirmation"),
    AMBIGUOUS_TARGET("Target application or contact is ambiguous"),
    AUTHENTICATION_REQUIRED("Target application requires sign-in or authentication"),
    ANDROID_RESTRICTION("Blocked by Android platform restriction"),
    UI_AUTOMATION_STOPPED("UI automation stopped on unexpected screen or missing element"),
    UNSUPPORTED_APP_FLOW("Target application does not expose a direct completion path")
}

enum class CrossAppCapability(val label: String) {
    CREATE_NOTE("Create Note"),
    SHARE_TEXT("Share Text to App"),
    SEND_MESSAGE("Send / Compose Message"),
    SEND_EMAIL("Send / Compose Email"),
    ADD_CALENDAR_EVENT("Add Calendar Event"),
    CREATE_ALARM("Create Alarm"),
    START_TIMER("Start Timer"),
    OPEN_DESTINATION("Open App / Destination"),
    SYSTEM_OPERATION("System Operation")
}

data class CrossAppRequest(
    val capability: CrossAppCapability,
    val targetAppQuery: String? = null,
    val targetPackage: String? = null,
    val targetContactOrAddress: String? = null,
    val title: String? = null,
    val body: String? = null,
    val extras: Map<String, String> = emptyMap(),
    val automationSteps: List<UiAutomationStepSpec> = emptyList(),
    val allowShareSheetFallback: Boolean = false,
    val preferDirectCompletion: Boolean = true,
    val accessibilityOnly: Boolean = false
)

data class StrategyAttemptRecord(
    val strategy: ExecutionStrategy,
    val attempted: Boolean,
    val succeeded: Boolean,
    val reason: String
)

data class CrossAppExecutionResult(
    val success: Boolean,
    val stage: WorkflowStage,
    val selectedStrategy: ExecutionStrategy,
    val executionMethod: ExecutionMethod,
    val executionMethodDetail: String,
    val targetAppName: String?,
    val targetPackage: String?,
    val targetComponent: String?,
    val chooserBypassed: Boolean,
    val manualInterventionRequired: Boolean,
    val manualInterventionReason: ManualInterventionReason,
    val remainingUserAction: String?,
    val verified: Boolean,
    val summary: String,
    val contentPreview: String? = null,
    val errorDetail: String? = null,
    val strategyAttempts: List<StrategyAttemptRecord> = emptyList(),
    val uiTransitions: List<UiStateTransitionRecord> = emptyList(),
    val metadata: Map<String, String> = emptyMap()
) {
    fun toEvidenceMap(): Map<String, String> = linkedMapOf<String, String>().apply {
        put("workflow_stage", stage.label)
        put("workflow_stage_code", stage.name)
        put("strategy_selected", selectedStrategy.label)
        put("chooser_bypassed", chooserBypassed.toString())
        put("manual_intervention_required", manualInterventionRequired.toString())
        put("manual_intervention_reason", manualInterventionReason.label)
        put(ExecutionMethod.EVIDENCE_KEY, executionMethodDetail)
        put(ExecutionMethod.VERIFIED_KEY, verified.toString())
        put(ExecutionMethod.REQUIRES_USER_INTERACTION_KEY, manualInterventionRequired.toString())
        targetAppName?.let { put("target_app", it) }
        targetPackage?.let {
            put("target_package", it)
            put(ExecutionMethod.TARGET_KEY, it)
        }
        targetComponent?.let { put("target_component", it) }
        remainingUserAction?.let { put(ExecutionMethod.REMAINING_ACTION_KEY, it) }
        contentPreview?.let { put("content_preview", it.take(400)) }
        errorDetail?.let { put("error_detail", it) }
        if (strategyAttempts.isNotEmpty()) {
            put(
                "strategy_attempts",
                strategyAttempts.joinToString(" | ") { "${it.strategy.label}:${if (it.succeeded) "ok" else if (it.attempted) "fail" else "skip"}(${it.reason})" }
            )
        }
        if (uiTransitions.isNotEmpty()) {
            put("ui_transitions_count", uiTransitions.size.toString())
            put(
                "ui_transitions",
                uiTransitions.takeLast(8).joinToString(" -> ") { "${it.state.name}:${it.actionLabel}(${it.outcome})" }
            )
            val methods = uiTransitions.mapNotNull { it.executionMethod?.takeIf(String::isNotBlank) }.distinct()
            if (methods.isNotEmpty()) {
                put("ui_execution_methods", methods.joinToString(", "))
            }
        }
        putAll(metadata)
    }
}

// ---------- Generic UI Automation Models ----------

data class NodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isValid: Boolean get() = right > left && bottom > top
}

/**
 * Pure, testable snapshot of an accessible UI node tree.
 * Avoids leaking raw AccessibilityNodeInfo objects across threads or unit tests.
 */
data class AccessibleNode(
    val nodeId: String,
    val packageName: String,
    val className: String = "",
    val viewIdResourceName: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val bounds: NodeBounds = NodeBounds(0, 0, 0, 0),
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isEnabled: Boolean = true,
    val isVisible: Boolean = true,
    val isFocused: Boolean = false,
    val isChecked: Boolean = false,
    val hintText: String? = null,
    val hasClickableAncestor: Boolean = false,
    val supportsClick: Boolean = false,
    val supportsSetText: Boolean = false,
    val supportsScrollForward: Boolean = false,
    val supportsScrollBackward: Boolean = false,
    val supportsImeEnter: Boolean = false,
    val children: List<AccessibleNode> = emptyList(),
    val isSelected: Boolean = false,
    val isCheckable: Boolean = false,
    val isPassword: Boolean = false,
    val isHeading: Boolean = false,
    val stateDescription: String? = null,
    val depth: Int = 0,
    val parentNodeId: String? = null
) {
    val isEffectivelyClickable: Boolean
        get() = isClickable || hasClickableAncestor || supportsClick

    val isEffectivelyEditable: Boolean
        get() = isEditable ||
            supportsSetText ||
            className.contains("EditText", ignoreCase = true) ||
            className.contains("AutoCompleteTextView", ignoreCase = true)

    fun flatten(): List<AccessibleNode> = buildList {
        add(this@AccessibleNode)
        children.forEach { addAll(it.flatten()) }
    }
}

data class UiScreenSnapshot(
    val packageName: String,
    val activityName: String? = null,
    val root: AccessibleNode?,
    val timestampMs: Long = System.currentTimeMillis(),
    val windowTitle: String? = null,
    val windowType: String? = null,
    val isTruncated: Boolean = false,
    val changeSequence: Long = 0L,
    val captureError: String? = null
) {
    val allNodes: List<AccessibleNode>
        get() = root?.flatten().orEmpty()

    fun containsText(query: String): Boolean =
        allNodes.any {
            it.isVisible && (
                it.text?.contains(query, ignoreCase = true) == true ||
                    it.contentDescription?.contains(query, ignoreCase = true) == true
                )
        }

    fun isPermissionPrompt(ownPackageName: String? = null): Boolean {
        val pkgLower = packageName.lowercase()
        // Never misclassify NOVA's own UI or Android Settings / Accessibility Settings as a runtime permission prompt.
        if (!ownPackageName.isNullOrBlank() && pkgLower == ownPackageName.lowercase()) return false
        if (pkgLower == "com.android.settings" || pkgLower.endsWith(".settings") || pkgLower.contains("settings.intelligence")) {
            return false
        }
        val isPermissionPkg = pkgLower in KNOWN_PERMISSION_CONTROLLER_PACKAGES ||
            pkgLower.contains("permissioncontroller")
        if (!isPermissionPkg) return false

        val activityLower = activityName.orEmpty().lowercase()
        if (activityLower.contains("grantpermissions")) return true

        val clickableLabels = allNodes
            .filter { it.isVisible && it.isEnabled && it.isEffectivelyClickable }
            .flatMap { listOfNotNull(it.text?.trim()?.lowercase(), it.contentDescription?.trim()?.lowercase()) }
        val hasAllowButton = clickableLabels.any {
            it in PERMISSION_ALLOW_LABELS
        }
        val hasDenyButton = clickableLabels.any {
            it in PERMISSION_DENY_LABELS
        }
        return hasAllowButton && hasDenyButton
    }

    fun isDialogOverlay(): Boolean {
        val pkgLower = packageName.lowercase()
        val hasAlertClass = allNodes.any {
            it.className.contains("AlertDialog", ignoreCase = true) ||
                it.className.contains("Dialog", ignoreCase = true)
        }
        return hasAlertClass || pkgLower == "android" && (containsText("OK") || containsText("Cancel") || containsText("Allow"))
    }

    companion object {
        private val KNOWN_PERMISSION_CONTROLLER_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )
        private val PERMISSION_ALLOW_LABELS = setOf(
            "allow", "while using the app", "only this time", "allow all the time",
            "سماح", "أثناء استخدام التطبيق", "هذه المرة فقط",
            "permitir", "mientras la app está en uso", "solo esta vez",
            "autoriser", "lorsque l'application est active", "uniquement cette fois",
            "zulassen", "bei nutzung der app", "nur dieses mal"
        )
        private val PERMISSION_DENY_LABELS = setOf(
            "deny", "don't allow", "do not allow", "ask every time",
            "رفض", "عدم السماح", "السؤال كل مرة",
            "denegar", "no permitir", "preguntar siempre",
            "refuser", "ne pas autoriser", "toujours demander",
            "ablehnen", "nicht zulassen", "jedes mal fragen"
        )
    }
}

/**
 * Semantic selector for finding UI elements across arbitrary apps without hardcoded coordinates.
 */
data class UiNodeSelector(
    val exactText: String? = null,
    val containsText: String? = null,
    val contentDescription: String? = null,
    val resourceIdSuffix: String? = null,
    val classNameContains: String? = null,
    val requireClickable: Boolean = false,
    val requireEditable: Boolean = false,
    val requireScrollable: Boolean = false,
    val nearLabel: String? = null,
    val packageName: String? = null,
    val hintText: String? = null,
    val allowClickableAncestor: Boolean = true
) {
    fun describe(): String = buildList {
        exactText?.let { add("text=\"$it\"") }
        containsText?.let { add("text~\"$it\"") }
        contentDescription?.let { add("desc~\"$it\"") }
        hintText?.let { add("hint~\"$it\"") }
        resourceIdSuffix?.let { add("id=\"$it\"") }
        classNameContains?.let { add("class~\"$it\"") }
        if (requireEditable) add("editable")
        if (requireClickable) add("clickable")
        if (requireScrollable) add("scrollable")
        nearLabel?.let { add("near=\"$it\"") }
    }.joinToString(", ").ifBlank { "any node" }
}

sealed interface UiAutomationAction {
    val label: String

    data class Click(val selector: UiNodeSelector) : UiAutomationAction {
        override val label: String = "Click(${selector.describe()})"
    }

    data class SetText(val selector: UiNodeSelector, val text: String) : UiAutomationAction {
        override val label: String = "SetText(${selector.describe()}, ${text.length} chars)"
    }

    data class ScrollForward(val selector: UiNodeSelector? = null) : UiAutomationAction {
        override val label: String = "ScrollForward(${selector?.describe() ?: "first scrollable"})"
    }

    data class ScrollBackward(val selector: UiNodeSelector? = null) : UiAutomationAction {
        override val label: String = "ScrollBackward(${selector?.describe() ?: "first scrollable"})"
    }

    data class Focus(val selector: UiNodeSelector) : UiAutomationAction {
        override val label: String = "Focus(${selector.describe()})"
    }

    data class ImeEnter(val selector: UiNodeSelector? = null) : UiAutomationAction {
        override val label: String = "ImeEnter(${selector?.describe() ?: "focused"})"
    }

    data object NavigateBack : UiAutomationAction {
        override val label: String = "NavigateBack"
    }

    data object NavigateHome : UiAutomationAction {
        override val label: String = "NavigateHome"
    }

    data object NavigateRecents : UiAutomationAction {
        override val label: String = "NavigateRecents"
    }

    data class WaitForScreen(val expectedPackage: String?, val expectedText: String? = null) : UiAutomationAction {
        override val label: String = "WaitForScreen(${expectedPackage ?: "*"}/${expectedText ?: "*"})"
    }

    data class DismissDialog(val buttonSelector: UiNodeSelector) : UiAutomationAction {
        override val label: String = "DismissDialog(${buttonSelector.describe()})"
    }

    data class TapCoordinatesFallback(val x: Int, val y: Int, val reason: String) : UiAutomationAction {
        override val label: String = "TapCoordinatesFallback($x,$y)"
    }
}

data class UiAutomationStepSpec(
    val stepId: String,
    val description: String,
    val action: UiAutomationAction,
    val expectedPackageBefore: String? = null,
    val expectedTextBefore: String? = null,
    val expectedPackageAfter: String? = null,
    val expectedTextAfter: String? = null,
    val dismissibleDialogTexts: List<String> = listOf("Not now", "Later", "Skip", "Got it", "OK"),
    val timeoutMs: Long = 5_000L,
    val pollIntervalMs: Long = 200L,
    val maxRetries: Int = 2,
    val allowCoordinateFallback: Boolean = false,
    val verifyTextEntered: Boolean = true,
    val milestoneOnSuccess: WorkflowStage = WorkflowStage.DESTINATION_OPENED
)

enum class UiAutomationRunState(val label: String) {
    IDLE("Idle"),
    WAITING_FOR_EXPECTED_SCREEN("Waiting for Screen"),
    RESOLVING_ELEMENT("Resolving Element"),
    EXECUTING_ACTION("Executing Action"),
    WAITING_FOR_TRANSITION("Waiting for Transition"),
    VERIFYING_STATE("Verifying State"),
    RECOVERING("Recovering"),
    PAUSED_FOR_USER("Paused for User"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

data class UiStateTransitionRecord(
    val stepId: String,
    val state: UiAutomationRunState,
    val actionLabel: String,
    val screenPackage: String?,
    val outcome: String,
    val usedCoordinateFallback: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis(),
    val executionMethod: String? = null
)

data class UiAutomationRunReport(
    val completed: Boolean,
    val finalState: UiAutomationRunState,
    val reachedStage: WorkflowStage,
    val completedStepIds: List<String>,
    val failedStepId: String?,
    val failureReason: String?,
    val manualInterventionRequired: Boolean,
    val manualInterventionReason: ManualInterventionReason,
    val usedCoordinateFallback: Boolean,
    val lastSnapshot: UiScreenSnapshot?,
    val transitions: List<UiStateTransitionRecord>
)
