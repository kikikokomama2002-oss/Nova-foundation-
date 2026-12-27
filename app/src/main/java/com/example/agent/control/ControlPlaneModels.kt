package com.example.agent.control

import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.ExecutionMethod
import com.example.domain.model.ToolRiskLevel

/**
 * Authoritative fine-grained task state inspired by DeskDive's Owner state machine.
 * Keeps COMPLETED_VERIFIED strictly separate from COMPLETED_UNVERIFIED and WAITING_FOR_USER.
 */
enum class ControlPlaneTaskState(val label: String, val isTerminal: Boolean = false) {
    CREATED("Created"),
    UNDERSTANDING("Understanding"),
    PLANNING("Planning"),
    OBSERVING("Observing"),
    READY_TO_EXECUTE("Ready to Execute"),
    EXECUTING("Executing"),
    WAITING_FOR_SETTLEMENT("Waiting for Settlement"),
    VERIFYING("Verifying"),
    REPLANNING("Replanning"),
    WAITING_FOR_USER("Waiting for User"),
    PAUSED("Paused"),
    CANCELLING("Cancelling"),
    COMPLETED_VERIFIED("Completed (Verified)", isTerminal = true),
    COMPLETED_UNVERIFIED("Completed (Unverified)", isTerminal = true),
    PARTIAL("Partial", isTerminal = true),
    FAILED("Failed", isTerminal = true),
    BLOCKED("Blocked", isTerminal = true),
    CANCELLED("Cancelled", isTerminal = true);

    val isActiveExecution: Boolean
        get() = this in setOf(
            UNDERSTANDING, PLANNING, OBSERVING, READY_TO_EXECUTE,
            EXECUTING, WAITING_FOR_SETTLEMENT, VERIFYING, REPLANNING
        )

    /**
     * Maps fine-grained control-plane state onto NOVA's persisted Room AgentTaskState
     * without breaking existing migrations or collapsing unverified states into COMPLETED.
     */
    fun toPersistedTaskState(): AgentTaskState = when (this) {
        CREATED -> AgentTaskState.CREATED
        UNDERSTANDING, PLANNING -> AgentTaskState.PLANNING
        OBSERVING, READY_TO_EXECUTE -> AgentTaskState.PLAN_READY
        EXECUTING, WAITING_FOR_SETTLEMENT -> AgentTaskState.RUNNING
        VERIFYING -> AgentTaskState.VERIFYING
        REPLANNING -> AgentTaskState.REPLANNING
        WAITING_FOR_USER -> AgentTaskState.WAITING_FOR_USER_INTERACTION
        PAUSED -> AgentTaskState.PAUSED
        CANCELLING, CANCELLED -> AgentTaskState.CANCELLED
        COMPLETED_VERIFIED -> AgentTaskState.COMPLETED
        COMPLETED_UNVERIFIED, PARTIAL -> AgentTaskState.PARTIALLY_COMPLETED
        FAILED, BLOCKED -> AgentTaskState.FAILED
    }

    fun toVerificationStatus(): AgentVerificationStatus = when (this) {
        COMPLETED_VERIFIED -> AgentVerificationStatus.VERIFIED_SUCCESS
        COMPLETED_UNVERIFIED -> AgentVerificationStatus.COMPLETED_UNVERIFIED
        PARTIAL -> AgentVerificationStatus.PARTIAL
        WAITING_FOR_USER -> AgentVerificationStatus.WAITING_FOR_USER_INTERACTION
        BLOCKED -> AgentVerificationStatus.WAITING_FOR_PERMISSION
        CANCELLED, CANCELLING -> AgentVerificationStatus.CANCELLED
        FAILED -> AgentVerificationStatus.FAILED
        else -> AgentVerificationStatus.UNVERIFIED
    }
}

/**
 * Explicit action dispatch outcome separated from whether the app actually changed state.
 */
enum class ActionDispatchState(val label: String) {
    NOT_DISPATCHED("Not Dispatched"),
    ALREADY_SATISFIED("Already Satisfied"),
    DISPATCHED("Dispatched"),
    PARTIAL("Partial"),
    UNCERTAIN("Uncertain");

    val mayHaveTakenEffect: Boolean
        get() = this == DISPATCHED || this == PARTIAL || this == UNCERTAIN || this == ALREADY_SATISFIED
}

/**
 * Explicit verification outcome separated from dispatch success.
 */
enum class ActionVerificationState(val label: String) {
    NOT_CHECKED("Not Checked"),
    EXPECTED_CHANGE_OBSERVED("Expected Change Observed"),
    VERIFIED("Verified"),
    UNVERIFIED("Unverified"),
    FAILED("Failed"),
    UNCERTAIN("Uncertain");

    fun toAgentVerificationStatus(): AgentVerificationStatus = when (this) {
        VERIFIED -> AgentVerificationStatus.VERIFIED_SUCCESS
        EXPECTED_CHANGE_OBSERVED, UNVERIFIED, NOT_CHECKED -> AgentVerificationStatus.COMPLETED_UNVERIFIED
        UNCERTAIN -> AgentVerificationStatus.UNVERIFIABLE
        FAILED -> AgentVerificationStatus.FAILED
    }
}

/**
 * Explicit action kinds allowing admission, recovery, and verification to distinguish
 * preparation/composition from irreversible final commit actions (SEND, SAVE, SUBMIT, CALL).
 */
enum class ActionKind(val isFinalCommit: Boolean = false, val isPotentiallyIrreversible: Boolean = false) {
    OBSERVE,
    OPEN_APP,
    NAVIGATE,
    SEARCH,
    FOCUS_INPUT,
    INPUT_TEXT,
    COMPOSE_DRAFT,
    SCROLL,
    DISMISS_DIALOG,
    SYSTEM_READ,
    SYSTEM_MUTATION(isPotentiallyIrreversible = true),
    FILE_READ,
    FILE_WRITE(isFinalCommit = true, isPotentiallyIrreversible = true),
    SEND_COMMIT(isFinalCommit = true, isPotentiallyIrreversible = true),
    SAVE_COMMIT(isFinalCommit = true, isPotentiallyIrreversible = false),
    SUBMIT_COMMIT(isFinalCommit = true, isPotentiallyIrreversible = true),
    CALL_COMMIT(isFinalCommit = true, isPotentiallyIrreversible = true),
    WAIT,
    USER_HANDOFF
}

/**
 * Motor execution backend selected for grounding and dispatching an action.
 */
enum class MotorBackend(val label: String) {
    ACCESSIBILITY_NODE("Accessibility Node Action"),
    ACCESSIBILITY_GESTURE("Accessibility Gesture"),
    SHIZUKU_ENHANCED("Shizuku Enhanced"),
    NATIVE_TOOL("NOVA Native Tool"),
    CROSS_APP_ADAPTER("Cross-App Engine Adapter"),
    INTENT_HANDOFF("Android Intent Handoff"),
    SCREENSHOT_COORDINATE("Screenshot-Grounded Coordinate"),
    NONE("None");

    fun toExecutionMethod(): ExecutionMethod = when (this) {
        ACCESSIBILITY_NODE, ACCESSIBILITY_GESTURE, SCREENSHOT_COORDINATE -> ExecutionMethod.ACCESSIBILITY_SERVICE
        SHIZUKU_ENHANCED -> ExecutionMethod.SHIZUKU_ADB
        NATIVE_TOOL -> ExecutionMethod.STANDARD_API
        CROSS_APP_ADAPTER, INTENT_HANDOFF -> ExecutionMethod.INTENT_HANDOFF
        NONE -> ExecutionMethod.UNAVAILABLE
    }
}

/**
 * Structured proposal emitted by the Planner (Brain).
 * Bound to explicit task ID, planner generation epoch, and observation ID so stale proposals are rejected.
 */
data class ControlPlaneProposal(
    val proposalId: String,
    val taskId: String,
    val stepId: String,
    val generation: Int,
    val observationId: String?,
    val toolId: String,
    val description: String,
    val arguments: Map<String, String> = emptyMap(),
    val actionKind: ActionKind = inferActionKind(toolId, arguments),
    val targetPackage: String? = null,
    val targetDescription: String? = null,
    val targetIsAmbiguous: Boolean = false,
    val isFinalCommit: Boolean = actionKind.isFinalCommit,
    val requiresObservation: Boolean = toolId in UI_OBSERVATION_TOOLS,
    val riskLevel: ToolRiskLevel = ToolRiskLevel.LOW,
    val expectedOutcomeSummary: String = "",
    val expectedPackageAfter: String? = null,
    val expectedTextAfter: String? = null,
    val expectedDialogDismissed: Boolean = false,
    val requiresUserConfirmation: Boolean = false,
    val approvedFingerprint: String? = null,
    val currentFingerprint: String? = null,
    val coordinateTarget: Pair<Int, Int>? = null
) {
    /**
     * Canonical action signature used for repeated-action loop prevention.
     */
    fun actionSignature(): String {
        val sortedArgs = arguments
            .filterKeys { !it.startsWith("_") }
            .entries
            .sortedBy { it.key }
            .joinToString("&") { "${it.key}=${it.value.trim().lowercase()}" }
        return "$toolId|$actionKind|${targetPackage.orEmpty().lowercase()}|${targetDescription.orEmpty().lowercase()}|$sortedArgs"
    }

    companion object {
        val UI_OBSERVATION_TOOLS = setOf("ui_automation")

        fun inferActionKind(toolId: String, args: Map<String, String>): ActionKind {
            val action = args["action"]?.trim()?.lowercase().orEmpty()
            return when (toolId) {
                "device_diagnostics", "device_info", "list_installed_apps", "shizuku_status", "shizuku_package_inspect" ->
                    ActionKind.SYSTEM_READ
                "shizuku_environment" ->
                    if (action in setOf("status", "capabilities", "diagnostics", "list")) ActionKind.SYSTEM_READ else ActionKind.SYSTEM_MUTATION
                "file_management" ->
                    if (action in setOf("list", "read_text", "search", "info", "exists")) ActionKind.FILE_READ else ActionKind.FILE_WRITE
                "ui_automation" -> when (action) {
                    "status", "inspect" -> ActionKind.OBSERVE
                    "focus" -> ActionKind.FOCUS_INPUT
                    "set_text" -> ActionKind.INPUT_TEXT
                    "scroll_forward", "scroll_backward" -> ActionKind.SCROLL
                    "click", "tap_coordinates", "ime_enter" -> {
                        val text = (args["exact_text"] ?: args["contains_text"] ?: args["content_description"] ?: "").lowercase()
                        when {
                            text.contains("send") -> ActionKind.SEND_COMMIT
                            text.contains("save") -> ActionKind.SAVE_COMMIT
                            text.contains("submit") || text.contains("confirm") -> ActionKind.SUBMIT_COMMIT
                            text.contains("search") -> ActionKind.SEARCH
                            else -> ActionKind.NAVIGATE
                        }
                    }
                    else -> ActionKind.NAVIGATE
                }
                "cross_app_workflow" -> when (action) {
                    "send_message" -> ActionKind.SEND_COMMIT
                    "create_note_direct" -> ActionKind.SAVE_COMMIT
                    "share_to_app" -> ActionKind.USER_HANDOFF
                    "automation_status", "list_strategies" -> ActionKind.SYSTEM_READ
                    else -> ActionKind.OPEN_APP
                }
                "device_actions" -> when {
                    action.startsWith("compose_") -> ActionKind.COMPOSE_DRAFT
                    action == "dial_number" || action == "dial" -> ActionKind.CALL_COMMIT
                    action == "create_alarm" || action == "create_timer" || action == "add_calendar_event" -> ActionKind.SAVE_COMMIT
                    action == "open_notes" || action == "open_camera" || action == "open_maps" -> ActionKind.OPEN_APP
                    else -> ActionKind.USER_HANDOFF
                }
                "app_control" -> ActionKind.OPEN_APP
                "browser_control" -> if (action.contains("search")) ActionKind.SEARCH else ActionKind.OPEN_APP
                "system_settings" -> ActionKind.SYSTEM_MUTATION
                "media_control" -> ActionKind.SYSTEM_MUTATION
                "notifications" -> if (action == "post_local") ActionKind.SUBMIT_COMMIT else ActionKind.SYSTEM_READ
                "clipboard" -> if (action.contains("read")) ActionKind.SYSTEM_READ else ActionKind.SYSTEM_MUTATION
                else -> ActionKind.NAVIGATE
            }
        }
    }
}

/**
 * Outcome of the deterministic Admission / PolicyGate check before any action runs.
 */
enum class AdmissionVerdict(val label: String) {
    ALLOW("Allow"),
    REJECT("Reject"),
    REQUIRE_CONFIRMATION("Require Confirmation"),
    REOBSERVE("Reobserve"),
    REPLAN("Replan"),
    BLOCKED_BY_CAPABILITY("Blocked by Capability"),
    BLOCKED_BY_POLICY("Blocked by Policy")
}

data class AdmissionDecision(
    val verdict: AdmissionVerdict,
    val reason: String,
    val ruleId: String,
    val shouldPauseForUser: Boolean = false,
    val requireFreshObservation: Boolean = false,
    val loopDetected: Boolean = false,
    val metadata: Map<String, String> = emptyMap()
) {
    val isAllowed: Boolean get() = verdict == AdmissionVerdict.ALLOW
}

/**
 * Authoritative result emitted by the AndroidAgentMotor after grounding & dispatching one action.
 */
data class MotorDispatchResult(
    val dispatchState: ActionDispatchState,
    val backend: MotorBackend,
    val executedActionSummary: String,
    val mightHaveAlreadySucceeded: Boolean = dispatchState.mayHaveTakenEffect,
    val errorDetail: String? = null,
    val errorCode: String? = null,
    val evidence: Map<String, String> = emptyMap(),
    val dispatchedAtMs: Long = System.currentTimeMillis(),
    val usedFallbackBackend: Boolean = false,
    val rawToolResult: com.example.domain.model.ToolExecutionResult? = null
)

/**
 * Structured evidence item backing a verification conclusion (never an LLM claim).
 */
data class VerificationEvidence(
    val source: String,
    val key: String,
    val observedValue: String,
    val satisfiesExpectation: Boolean,
    val observationId: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class VerificationOutcome(
    val state: ActionVerificationState,
    val summary: String,
    val evidence: List<VerificationEvidence> = emptyList(),
    val preObservationId: String? = null,
    val postObservationId: String? = null,
    val appSettled: Boolean = false,
    val actionAccepted: Boolean = false,
    val actionDispatched: Boolean = false,
    val uiInteractionCompleted: Boolean = false,
    val expectedStateObserved: Boolean = false,
    val finalCommitVerified: Boolean = false,
    val requiresUserAction: Boolean = false,
    val remainingUserAction: String? = null
)

/**
 * Recovery action chosen deterministically after an action fails or verification is inconclusive.
 */
enum class RecoveryAction(val label: String) {
    CONTINUE("Continue"),
    REOBSERVE_AND_CHECK_SUCCESS("Reobserve & Check If Already Succeeded"),
    RETRY_SAFE("Safe Retry"),
    TRY_ALTERNATE_BACKEND("Try Alternate Backend"),
    REPLAN("Replan"),
    ASK_USER("Ask User"),
    STOP_TRUTHFUL_FAILURE("Stop (Truthful Failure)"),
    STOP_UNCERTAIN_DO_NOT_RETRY("Stop (Uncertain — Do Not Retry)")
}

data class RecoveryDecision(
    val action: RecoveryAction,
    val reason: String,
    val loopDetected: Boolean = false,
    val suggestedBackoffMs: Long = 0L
)

/**
 * Immutable authoritative summary produced by AgentExecutionController when a task pauses or terminates.
 */
data class ControllerTaskResult(
    val taskId: String,
    val finalState: ControlPlaneTaskState,
    val verificationState: ActionVerificationState,
    val summary: String,
    val finalCommitRequired: Boolean,
    val finalCommitVerified: Boolean,
    val completedSteps: Int,
    val failedSteps: Int,
    val totalAttempts: Int,
    val remainingUserAction: String? = null,
    val latestObservationId: String? = null,
    val evidence: List<VerificationEvidence> = emptyList(),
    val diagnosticsTrace: String = ""
)
