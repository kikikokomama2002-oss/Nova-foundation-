package com.example.domain.model

enum class AgentTaskState(val label: String) {
    CREATED("Created"),
    PLANNING("Planning"),
    PLAN_READY("Plan Ready"),
    VALIDATING("Validating"),
    WAITING_FOR_APPROVAL("Awaiting Approval"),
    WAITING_FOR_USER_INTERACTION("Waiting for User"),
    RUNNING("Running"),
    PAUSED("Paused"),
    RETRYING("Retrying"),
    REPLANNING("Replanning"),
    VERIFYING("Verifying"),
    COMPLETED("Completed"),
    PARTIALLY_COMPLETED("Partial"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == PARTIALLY_COMPLETED || this == FAILED || this == CANCELLED

    val isInFlight: Boolean
        get() = this == PLANNING || this == VALIDATING || this == RUNNING ||
            this == RETRYING || this == REPLANNING || this == VERIFYING

    companion object {
        fun fromStorageName(raw: String?): AgentTaskState =
            entries.find { it.name == raw } ?: CREATED
    }
}

enum class AgentStepStatus(val label: String) {
    PENDING("Pending"),
    WAITING_FOR_APPROVAL("Approval Needed"),
    RUNNING("Running"),
    RETRYING("Retrying"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    SKIPPED("Skipped"),
    CANCELLED("Cancelled"),
    UNCERTAIN_AFTER_RESTART("Needs Check");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == SKIPPED || this == CANCELLED

    companion object {
        fun fromStorageName(raw: String?): AgentStepStatus =
            entries.find { it.name == raw } ?: PENDING
    }
}

enum class AgentApprovalStatus(val label: String) {
    NOT_REQUIRED("Auto"),
    PENDING("Pending"),
    APPROVED("Approved"),
    DENIED("Denied");

    companion object {
        fun fromStorageName(raw: String?): AgentApprovalStatus =
            entries.find { it.name == raw } ?: PENDING
    }
}

enum class AgentVerificationStatus(val label: String) {
    UNVERIFIED("Unverified"),
    VERIFIED_SUCCESS("Verified"),
    COMPLETED_UNVERIFIED("Completed (Unverified)"),
    PARTIAL("Partial"),
    FAILED("Failed"),
    UNVERIFIABLE("Unverifiable"),
    WAITING_FOR_APPROVAL("Awaiting Approval"),
    WAITING_FOR_PERMISSION("Awaiting Permission"),
    WAITING_FOR_USER_INTERACTION("Waiting for User"),
    UNSUPPORTED("Unsupported"),
    CANCELLED("Cancelled");

    companion object {
        fun fromStorageName(raw: String?): AgentVerificationStatus =
            entries.find { it.name == raw } ?: UNVERIFIED
    }
}

enum class AgentErrorCategory(val label: String, val isRetryableByPolicy: Boolean) {
    TEMPORARY_NETWORK("Temporary Network Failure", true),
    RATE_LIMIT("Provider Rate Limit", true),
    INVALID_CREDENTIALS("Invalid API Credentials", false),
    BILLING_QUOTA("Quota / Billing Failure", false),
    INVALID_PLAN_OR_ARGS("Invalid Plan or Arguments", false),
    MISSING_CAPABILITY_OR_PERMISSION("Missing Permission / Capability", false),
    TOOL_FAILURE("Tool Execution Failure", true),
    UNEXPECTED_RESULT("Unexpected Tool Result", false),
    VERIFICATION_FAILURE("Verification Failure", false),
    TIMEOUT("Timeout", true),
    USER_CANCELLED("Cancelled by User", false),
    UNKNOWN("Unknown Failure", false);

    companion object {
        fun fromStorageName(raw: String?): AgentErrorCategory? =
            raw?.let { name -> entries.find { it.name == name } }
    }
}

data class AgentBudgetLimits(
    val maxPlanSteps: Int = DEFAULT_MAX_PLAN_STEPS,
    val maxIterations: Int = DEFAULT_MAX_ITERATIONS,
    val maxRetriesPerStep: Int = DEFAULT_MAX_RETRIES_PER_STEP,
    val maxReplans: Int = DEFAULT_MAX_REPLANS,
    val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    val maxAiRequests: Int = DEFAULT_MAX_AI_REQUESTS,
    val maxTotalTokens: Int = DEFAULT_MAX_TOTAL_TOKENS,
    val maxEstimatedCostUsd: Double = DEFAULT_MAX_ESTIMATED_COST_USD
) {
    fun extended(): AgentBudgetLimits = copy(
        maxPlanSteps = (maxPlanSteps + 4).coerceAtMost(HARD_MAX_PLAN_STEPS),
        maxIterations = (maxIterations + 8).coerceAtMost(HARD_MAX_ITERATIONS),
        maxReplans = (maxReplans + 1).coerceAtMost(HARD_MAX_REPLANS),
        maxDurationMs = (maxDurationMs + 60_000L).coerceAtMost(HARD_MAX_DURATION_MS),
        maxAiRequests = (maxAiRequests + 4).coerceAtMost(HARD_MAX_AI_REQUESTS),
        maxTotalTokens = (maxTotalTokens + 12_000).coerceAtMost(HARD_MAX_TOTAL_TOKENS),
        maxEstimatedCostUsd = (maxEstimatedCostUsd + 0.25).coerceAtMost(HARD_MAX_COST_USD)
    )

    companion object {
        const val DEFAULT_MAX_PLAN_STEPS = 8
        const val DEFAULT_MAX_ITERATIONS = 16
        const val DEFAULT_MAX_RETRIES_PER_STEP = 2
        const val DEFAULT_MAX_REPLANS = 2
        const val DEFAULT_MAX_DURATION_MS = 120_000L
        const val DEFAULT_MAX_AI_REQUESTS = 6
        const val DEFAULT_MAX_TOTAL_TOKENS = 24_000
        const val DEFAULT_MAX_ESTIMATED_COST_USD = 0.25

        const val HARD_MAX_PLAN_STEPS = 20
        const val HARD_MAX_ITERATIONS = 40
        const val HARD_MAX_REPLANS = 5
        const val HARD_MAX_DURATION_MS = 600_000L
        const val HARD_MAX_AI_REQUESTS = 20
        const val HARD_MAX_TOTAL_TOKENS = 100_000
        const val HARD_MAX_COST_USD = 2.0
    }
}

data class AgentBudgetUsage(
    val iterationsUsed: Int = 0,
    val replansUsed: Int = 0,
    val aiRequestsUsed: Int = 0,
    val tokensUsed: Int = 0,
    val estimatedCostUsd: Double = 0.0,
    val elapsedMs: Long = 0L
)

data class AgentPlanStep(
    val stepId: String,
    val runId: String,
    val orderIndex: Int,
    val description: String,
    val objective: String,
    val toolId: String,
    val arguments: Map<String, String> = emptyMap(),
    val dependsOn: List<String> = emptyList(),
    val expectedResult: String = "",
    val riskLevel: ToolRiskLevel = ToolRiskLevel.LOW,
    val approvalStatus: AgentApprovalStatus = AgentApprovalStatus.NOT_REQUIRED,
    val status: AgentStepStatus = AgentStepStatus.PENDING,
    val retryCount: Int = 0,
    val maxRetries: Int = AgentBudgetLimits.DEFAULT_MAX_RETRIES_PER_STEP,
    val resultSummary: String? = null,
    val resultEvidence: Map<String, String> = emptyMap(),
    val errorCategory: AgentErrorCategory? = null,
    val errorDetail: String? = null,
    val verificationStatus: AgentVerificationStatus = AgentVerificationStatus.UNVERIFIED,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val planVersion: Int = 1
) {
    val requiresApproval: Boolean
        get() = approvalStatus == AgentApprovalStatus.PENDING ||
            (riskLevel.requiresApprovalByDefault && approvalStatus != AgentApprovalStatus.APPROVED)

    val actualExecutionMethod: String?
        get() = resultEvidence[ExecutionMethod.EVIDENCE_KEY]?.takeIf { it.isNotBlank() }

    val resolvedTargetResource: String?
        get() = resultEvidence[ExecutionMethod.TARGET_KEY]
            ?: resultEvidence["package_name"]
            ?: resultEvidence["package"]
            ?: resultEvidence["name"]
            ?: resultEvidence["destination"]
            ?: resultEvidence["page"]
            ?: arguments["target"]
            ?: arguments["package_name"]
            ?: arguments["name"]
            ?: arguments["page"]

    fun toStructuredResult(): StructuredExecutionResult {
        val methodLabel = actualExecutionMethod ?: when {
            toolId in setOf("device_actions", "app_control", "browser_control", "system_settings") ->
                ExecutionMethod.INTENT_HANDOFF.label
            toolId == "file_management" -> ExecutionMethod.SAF_PROVIDER.label
            toolId == "device_info" || toolId == "media_control" -> ExecutionMethod.SYSTEM_SERVICE.label
            else -> ExecutionMethod.STANDARD_API.label
        }
        val permissionNote = when {
            verificationStatus == AgentVerificationStatus.WAITING_FOR_PERMISSION ->
                errorDetail ?: "Required Android or Shizuku authorization is not granted."
            approvalStatus == AgentApprovalStatus.PENDING ->
                "Waiting for user approval (${riskLevel.label})."
            resultEvidence[ExecutionMethod.REQUIRES_USER_INTERACTION_KEY] == "true" ->
                resultEvidence[ExecutionMethod.REMAINING_ACTION_KEY]
                    ?: "Requires your confirmation or action inside the opened app."
            else -> null
        }
        val limits = buildList {
            resultEvidence[ExecutionMethod.LIMITATION_KEY]?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (resultEvidence[ExecutionMethod.MESSAGE_SENT_KEY] == "false") {
                add("Message was NOT sent automatically.")
            }
        }
        return StructuredExecutionResult(
            stepId = stepId,
            taskId = runId,
            operation = description,
            toolId = toolId,
            targetResource = resolvedTargetResource,
            executionMethodLabel = methodLabel,
            executionMethod = ExecutionMethod.fromEvidence(methodLabel),
            returnedData = resultEvidence.filterKeys { !it.startsWith("_") },
            executionStatus = status,
            verificationStatus = verificationStatus,
            errorDetail = errorDetail,
            permissionOrApprovalNote = permissionNote,
            limitations = limits
        )
    }
}

enum class AgentPlanType(val label: String) {
    DIRECT_RESPONSE("Direct Response"),
    TOOL_EXECUTION("Tool Execution"),
    MULTI_STEP_WORKFLOW("Multi-Step Workflow"),
    CLARIFICATION_REQUIRED("Clarification Required")
}

data class AgentPlan(
    val version: Int,
    val goal: String,
    val rationale: String,
    val completionCriteria: List<String>,
    val steps: List<AgentPlanStep>,
    val replanReason: String? = null,
    val usedFallbackPlanner: Boolean = false,
    val planType: AgentPlanType = AgentPlanType.TOOL_EXECUTION,
    val directResponseText: String? = null
)

data class AgentEventRecord(
    val id: String,
    val runId: String,
    val eventType: String,
    val message: String,
    val detail: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class AgentVerificationReport(
    val status: AgentVerificationStatus,
    val summary: String,
    val criteriaResults: Map<String, Boolean>,
    val completedStepIds: List<String>,
    val failedStepIds: List<String>,
    val remainingStepIds: List<String>,
    val unverifiedStepIds: List<String>
)

data class AgentFinalReport(
    val runId: String,
    val goal: String,
    val finalState: AgentTaskState,
    val verificationStatus: AgentVerificationStatus,
    val headline: String,
    val accomplishments: List<String>,
    val failures: List<String>,
    val remaining: List<String>,
    val limitations: List<String>,
    val retryCountTotal: Int,
    val replanCount: Int
) {
    fun toDisplayText(): String = buildString {
        appendLine(headline)
        if (accomplishments.isNotEmpty()) {
            appendLine("\nCompleted:")
            accomplishments.forEach { appendLine("• $it") }
        }
        if (failures.isNotEmpty()) {
            appendLine("\nFailed / Blocked:")
            failures.forEach { appendLine("• $it") }
        }
        if (remaining.isNotEmpty()) {
            appendLine("\nRemaining:")
            remaining.forEach { appendLine("• $it") }
        }
        if (limitations.isNotEmpty()) {
            appendLine("\nLimitations:")
            limitations.forEach { appendLine("• $it") }
        }
    }.trim()
}

data class AgentRun(
    val id: String,
    val goal: String,
    val state: AgentTaskState,
    val planVersion: Int = 1,
    val planRationale: String = "",
    val completionCriteria: List<String> = emptyList(),
    val currentStepIndex: Int = 0,
    val budgetLimits: AgentBudgetLimits = AgentBudgetLimits(),
    val budgetUsage: AgentBudgetUsage = AgentBudgetUsage(),
    val providerType: AiProviderType? = null,
    val modelId: String? = null,
    val verificationStatus: AgentVerificationStatus = AgentVerificationStatus.UNVERIFIED,
    val finalReportSummary: String? = null,
    val stopReason: String? = null,
    val sourceConversationId: String? = null,
    val recoveredAfterRestart: Boolean = false,
    val confidenceLevel: DecisionConfidenceLevel? = null,
    val reasoningSummary: String? = null,
    val clarificationQuestion: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
