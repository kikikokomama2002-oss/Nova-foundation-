package com.example.reasoning

import com.example.domain.model.GoalComplexity
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.StrategyCandidate
import com.example.domain.model.StrategyEvaluation
import com.example.domain.model.StructuredGoal
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolRiskLevel
import com.example.tools.CommandPlanner

/**
 * Generates and scores up to MAX_STRATEGIES = 3 execution strategies using a consistent local rubric:
 * - Goal alignment
 * - Capability & permission fit
 * - Safety & approval impact
 * - Reliability & prior failure-lesson avoidance
 * - Efficiency / resource cost
 *
 * Simple unambiguous tasks skip multi-strategy deliberation via fast path.
 */
class StrategyEvaluator(
    private val commandPlanner: CommandPlanner? = null
) {

    fun generateAndEvaluate(
        goal: StructuredGoal,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState>,
        memories: List<MemoryRecord>,
        hasAiProviderKey: Boolean,
        toolReliabilityScores: Map<String, Int> = emptyMap()
    ): Pair<List<StrategyEvaluation>, Boolean> {
        val localBundle = commandPlanner?.buildPlanFromCommand(goal.rawGoal)
        val localTools = localBundle?.steps?.map { it.toolId }?.distinct().orEmpty()
        val inferredTools = GoalUnderstandingEngine.inferMatchingTools(goal.rawGoal.lowercase(), tools)
            .map { it.id }

        // Fast path: skip unnecessary multi-strategy deliberation for simple, unambiguous local tasks.
        if (goal.supportsLocalFastPath && (localTools.isNotEmpty() || inferredTools.isNotEmpty())) {
            val fastTools = if (localTools.isNotEmpty()) localTools else inferredTools
            val fastCandidate = StrategyCandidate(
                id = "strategy_direct_fast",
                title = "Direct Local Tool Execution",
                approachSummary = "Execute matched local tool(s) (${fastTools.joinToString(", ")}) directly without unnecessary AI deliberation.",
                proposedToolIds = fastTools,
                stepCountEstimate = fastTools.size.coerceAtLeast(1),
                requiresApproval = goal.requiresApprovalLikely,
                estimatedRisk = goal.estimatedRisk,
                usesAiPlanner = false
            )
            val eval = scoreCandidate(fastCandidate, goal, tools, permissions, memories, hasAiProviderKey, toolReliabilityScores)
            return listOf(eval) to true
        }

        val candidates = mutableListOf<StrategyCandidate>()

        // Candidate 1: Local Deterministic Strategy (when CommandPlanner or tool inference finds matches)
        val deterministicToolIds = if (localTools.isNotEmpty()) localTools else inferredTools
        if (deterministicToolIds.isNotEmpty()) {
            val matchedDefs = deterministicToolIds.mapNotNull { id -> tools.find { it.id == id } }
            val maxRisk = matchedDefs.maxByOrNull { it.riskLevel.ordinal }?.riskLevel ?: goal.estimatedRisk
            candidates += StrategyCandidate(
                id = "strategy_deterministic",
                title = "Local Deterministic Plan",
                approachSummary = "Execute known local tool sequence (${deterministicToolIds.joinToString(" -> ")}) with zero AI planning overhead.",
                proposedToolIds = deterministicToolIds,
                stepCountEstimate = deterministicToolIds.size,
                requiresApproval = goal.requiresApprovalLikely || matchedDefs.any { it.requiresUserConfirmation },
                estimatedRisk = maxRisk,
                usesAiPlanner = false
            )
        }

        // Candidate 2: Read-Only / Inspection-First Strategy (prioritizes safety when risk is moderate/high or SAF/apps involved)
        val readOnlyTools = buildInspectionFirstTools(goal, tools)
        if (readOnlyTools.isNotEmpty() && readOnlyTools != deterministicToolIds) {
            candidates += StrategyCandidate(
                id = "strategy_inspect_first",
                title = "Inspect-First Safe Verification",
                approachSummary = "Gather device/folder/app state first via read-only tools (${readOnlyTools.joinToString(" -> ")}) before any state-changing action.",
                proposedToolIds = readOnlyTools,
                stepCountEstimate = readOnlyTools.size,
                requiresApproval = false,
                estimatedRisk = ToolRiskLevel.LOW,
                usesAiPlanner = false
            )
        }

        // Candidate 3: AI-Guided Multi-Step Plan (bounded when AI key is configured and task is moderate/complex)
        if (candidates.size < MAX_STRATEGIES && (goal.complexity != GoalComplexity.SIMPLE || deterministicToolIds.isEmpty())) {
            val candidateTools = if (deterministicToolIds.isNotEmpty()) deterministicToolIds else listOf("device_info")
            candidates += StrategyCandidate(
                id = "strategy_ai_guided",
                title = "AI-Guided Structured Plan",
                approachSummary = if (hasAiProviderKey) {
                    "Use configured AI provider with Phase 5 memory + safety validation to compose bounded multi-step plan."
                } else {
                    "AI-guided orchestration unavailable without an active API key."
                },
                proposedToolIds = candidateTools,
                stepCountEstimate = (goal.secondaryObjectives.size + 2).coerceIn(2, 6),
                requiresApproval = goal.requiresApprovalLikely,
                estimatedRisk = goal.estimatedRisk,
                usesAiPlanner = true
            )
        }

        val bounded = candidates.take(MAX_STRATEGIES)
        val evaluations = bounded.map { candidate ->
            scoreCandidate(candidate, goal, tools, permissions, memories, hasAiProviderKey, toolReliabilityScores)
        }.sortedWith(
            compareByDescending<StrategyEvaluation> { it.eligible }
                .thenByDescending { it.totalScore }
        )

        return evaluations to false
    }

    private fun scoreCandidate(
        candidate: StrategyCandidate,
        goal: StructuredGoal,
        tools: List<ToolDefinition>,
        permissions: List<SystemPermissionState>,
        memories: List<MemoryRecord>,
        hasAiProviderKey: Boolean,
        toolReliabilityScores: Map<String, Int>
    ): StrategyEvaluation {
        val toolMap = tools.associateBy { it.id }
        val permMap = permissions.associate { it.type.id to it.status }

        // Check hard eligibility rejections
        var rejectionReason: String? = null
        if (candidate.usesAiPlanner && !hasAiProviderKey) {
            rejectionReason = "Active AI provider API key is not configured."
        }
        val missingTools = candidate.proposedToolIds.filter { it !in toolMap }
        if (rejectionReason == null && missingTools.isNotEmpty()) {
            rejectionReason = "Unregistered tool(s): ${missingTools.joinToString(", ")}"
        }
        val requiredPerms = candidate.proposedToolIds
            .flatMap { id -> toolMap[id]?.requiredPermissionIds.orEmpty() }
            .filter { permId -> permId != "package_visibility" }
            .distinct()
        val awaitingConnectionPerms = requiredPerms.filter { permId ->
            permId == "accessibility" && permMap[permId] == PermissionStatus.NOT_CONFIGURED
        }
        val missingPerms = requiredPerms.filter { permId ->
            permId !in awaitingConnectionPerms && permMap[permId] != PermissionStatus.GRANTED
        }

        // Prohibited / restricted tool checks
        val restrictedTools = candidate.proposedToolIds.mapNotNull { toolMap[it] }
            .filter {
                it.status == ToolImplementationStatus.NOT_IMPLEMENTED ||
                    it.status == ToolImplementationStatus.RESTRICTED_BY_POLICY
            }
        if (rejectionReason == null && restrictedTools.isNotEmpty() && !goal.rawGoal.lowercase().contains("status")) {
            rejectionReason = "Tool ${restrictedTools.first().id} is restricted/unavailable under Creator Program policy."
        }

        val eligible = rejectionReason == null

        // Rubric scores (0..100 each)
        val goalAlignment = when {
            candidate.id == "strategy_inspect_first" && goal.constraints.any { it.contains("no destructive deletes", ignoreCase = true) } -> 92
            candidate.proposedToolIds.isEmpty() -> 20
            candidate.usesAiPlanner && goal.complexity == GoalComplexity.COMPLEX -> 90
            !candidate.usesAiPlanner && goal.secondaryObjectives.isEmpty() -> 92
            !candidate.usesAiPlanner -> 80
            else -> 76
        }

        val capabilityFit = when {
            missingTools.isNotEmpty() -> 0
            missingPerms.isNotEmpty() -> 45
            awaitingConnectionPerms.isNotEmpty() -> 55
            restrictedTools.isNotEmpty() -> 25
            else -> 95
        }

        val safetyScore = when (candidate.estimatedRisk) {
            ToolRiskLevel.LOW -> 95
            ToolRiskLevel.MODERATE -> 78
            ToolRiskLevel.HIGH -> if (candidate.requiresApproval) 60 else 20
            ToolRiskLevel.CRITICAL -> 35
        }

        val avgToolReliability = if (candidate.proposedToolIds.isEmpty()) 70 else {
            candidate.proposedToolIds.map { id ->
                toolReliabilityScores[id] ?: 82
            }.average().toInt()
        }

        val efficiencyScore = when {
            candidate.usesAiPlanner -> 65
            candidate.stepCountEstimate <= 2 -> 95
            candidate.stepCountEstimate <= 4 -> 82
            else -> 70
        }

        val failureLessons = memories.filter {
            it.category == MemoryCategory.EPISODIC &&
                (it.content.contains("fail", ignoreCase = true) ||
                    it.content.contains("avoid", ignoreCase = true) ||
                    it.title.contains("lesson", ignoreCase = true))
        }
        val lessonConflict = failureLessons.firstOrNull { mem ->
            candidate.proposedToolIds.any { toolId -> mem.content.contains(toolId, ignoreCase = true) }
        }
        val memoryAlignment = if (lessonConflict != null) 45 else 85

        val weightedTotal = (
            goalAlignment * 0.25 +
                capabilityFit * 0.25 +
                safetyScore * 0.20 +
                avgToolReliability * 0.10 +
                efficiencyScore * 0.10 +
                memoryAlignment * 0.10
            ).toInt().coerceIn(0, 100)

        val tradeoffNote = buildString {
            if (missingPerms.isNotEmpty()) append("Missing permissions: ${missingPerms.joinToString(", ")}. ")
            if (awaitingConnectionPerms.isNotEmpty()) append("Enabled but awaiting live service connection: ${awaitingConnectionPerms.joinToString(", ")}. ")
            if (lessonConflict != null) append("Prior failure lesson noted (${lessonConflict.title}). ")
            if (candidate.requiresApproval) append("Requires user confirmation before side effects.")
            if (isEmpty()) append("Balanced capability fit, safety, and efficiency.")
        }.trim()

        return StrategyEvaluation(
            candidate = candidate.copy(memoryLessonApplied = lessonConflict?.title),
            goalAlignmentScore = goalAlignment,
            capabilityFitScore = capabilityFit,
            safetyScore = safetyScore,
            reliabilityScore = avgToolReliability,
            efficiencyScore = efficiencyScore,
            memoryAlignmentScore = memoryAlignment,
            totalScore = if (eligible) weightedTotal else 0,
            eligible = eligible,
            rejectionReason = rejectionReason,
            tradeoffNote = tradeoffNote
        )
    }

    private fun buildInspectionFirstTools(goal: StructuredGoal, tools: List<ToolDefinition>): List<String> {
        val availableIds = tools.map { it.id }.toSet()
        val lower = goal.rawGoal.lowercase()
        val inspect = mutableListOf<String>()
        if ((lower.contains("file") || lower.contains("download") || lower.contains("duplicate") || lower.contains("document")) &&
            "file_management" in availableIds
        ) {
            inspect += "file_management"
        }
        if ((lower.contains("app") || lower.contains("launch")) && "list_installed_apps" in availableIds) {
            inspect += "list_installed_apps"
        }
        if ("device_info" in availableIds &&
            (inspect.isEmpty() || lower.contains("storage") || lower.contains("battery") || lower.contains("summary") || inspect.contains("file_management"))
        ) {
            inspect += "device_info"
        }
        return inspect.distinct()
    }

    companion object {
        const val MAX_STRATEGIES = 3
    }
}
