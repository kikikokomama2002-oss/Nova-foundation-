package com.example.agent

import com.example.domain.model.AgentApprovalStatus
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.ToolRiskLevel
import com.example.domain.tool.ToolValidationResult
import com.example.tools.DefaultToolValidator
import com.example.tools.ToolExecutionEngine

sealed interface PlanValidationResult {
    data class Valid(val normalizedPlan: AgentPlan) : PlanValidationResult
    data class Invalid(val errors: List<String>) : PlanValidationResult
}

/**
 * Validates every AI-generated or fallback plan locally before any execution begins.
 * Rejects unknown/forbidden tools, malformed arguments, duplicate IDs, dependency cycles,
 * missing prerequisites, and budget violations.
 * Recalculates authoritative risk levels & approval requirements locally (never trusts AI claims).
 */
class AgentPlanValidator(
    private val toolExecutionEngine: ToolExecutionEngine,
    private val toolValidator: DefaultToolValidator = DefaultToolValidator()
) {

    fun validate(
        plan: AgentPlan,
        limits: AgentBudgetLimits = AgentBudgetLimits()
    ): PlanValidationResult {
        val errors = mutableListOf<String>()
        if (plan.goal.isBlank()) {
            errors.add("Plan goal cannot be empty.")
        }
        val allowsEmptySteps = plan.planType == com.example.domain.model.AgentPlanType.DIRECT_RESPONSE ||
            plan.planType == com.example.domain.model.AgentPlanType.CLARIFICATION_REQUIRED
        if (plan.steps.isEmpty() && !allowsEmptySteps) {
            errors.add("Plan must contain at least one executable step.")
        }
        if (plan.steps.size > limits.maxPlanSteps) {
            errors.add("Plan has ${plan.steps.size} steps, exceeding budget limit of ${limits.maxPlanSteps}.")
        }

        val seenIds = mutableSetOf<String>()
        val normalizedSteps = mutableListOf<AgentPlanStep>()

        plan.steps.forEachIndexed { idx, step ->
            val cleanId = step.stepId.trim()
            if (cleanId.isEmpty()) {
                errors.add("Step #${idx + 1} is missing a stepId.")
            } else if (!seenIds.add(cleanId)) {
                errors.add("Duplicate stepId \"$cleanId\".")
            }

            if (step.description.isBlank()) {
                errors.add("Step \"$cleanId\" is missing a description.")
            }

            val cleanToolId = step.toolId.trim()
            if (cleanToolId in FORBIDDEN_TOOL_IDS) {
                errors.add("Step \"$cleanId\" references forbidden execution tool \"$cleanToolId\".")
                return@forEachIndexed
            }

            val def = toolExecutionEngine.findTool(cleanToolId)
            if (def == null) {
                errors.add("Step \"$cleanId\" references unregistered tool \"$cleanToolId\".")
                return@forEachIndexed
            }

            val sanitizedArgs = when (val argCheck = toolValidator.validate(def, step.arguments)) {
                is ToolValidationResult.Valid -> argCheck.sanitizedParameters
                is ToolValidationResult.Invalid -> {
                    val schemaHint = def.parameters.joinToString(", ") { p ->
                        val enums = if (p.enumValues.isNotEmpty()) " enum=${p.enumValues}" else ""
                        "${p.name}:${p.type.jsonType}${if (p.required) "*" else ""}$enums"
                    }
                    errors.add(
                        "Step \"$cleanId\" (${def.id}) invalid arguments: ${argCheck.reason} | expected=[$schemaHint]"
                    )
                    step.arguments
                }
            }

            if (def.id == com.example.automation.CrossAppWorkflowTool.TOOL_ID) {
                val rawStepsJson = sanitizedArgs["automation_steps_json"]
                if (!rawStepsJson.isNullOrBlank()) {
                    val nestedCheck = com.example.automation.CrossAppWorkflowTool.validateAutomationStepsJson(rawStepsJson)
                    nestedCheck.onFailure { ex ->
                        errors.add(
                            "Step \"$cleanId\" (${def.id}) invalid automation_steps_json: ${ex.message}"
                        )
                    }
                }
                if (sanitizedArgs["accessibility_only"]?.equals("true", ignoreCase = true) == true &&
                    rawStepsJson.isNullOrBlank()
                ) {
                    errors.add(
                        "Step \"$cleanId\" (${def.id}) invalid arguments: accessibility_only=true requires non-empty automation_steps_json."
                    )
                }
            }

            // Recompute risk & approval locally; never trust AI-supplied flags to skip approval.
            val authoritativeApprovalRequired = toolExecutionEngine.requiresApproval(def.id, sanitizedArgs) ||
                def.riskLevel.requiresApprovalByDefault ||
                def.riskLevel == ToolRiskLevel.HIGH ||
                def.riskLevel == ToolRiskLevel.CRITICAL

            val expectedFingerprint = toolExecutionEngine.canonicalApprovalFingerprint(def.id, sanitizedArgs)
            val hasValidApprovalFingerprint =
                step.resultEvidence[AgentExecutionLoop.APPROVED_FINGERPRINT_KEY] == expectedFingerprint

            val normalizedApproval = when {
                step.status == AgentStepStatus.COMPLETED -> step.approvalStatus
                step.approvalStatus == AgentApprovalStatus.APPROVED && hasValidApprovalFingerprint -> AgentApprovalStatus.APPROVED
                authoritativeApprovalRequired -> AgentApprovalStatus.PENDING
                else -> AgentApprovalStatus.NOT_REQUIRED
            }

            val normalizedStatus = when {
                step.status == AgentStepStatus.COMPLETED -> AgentStepStatus.COMPLETED
                step.status == AgentStepStatus.SKIPPED -> AgentStepStatus.SKIPPED
                normalizedApproval == AgentApprovalStatus.PENDING -> AgentStepStatus.WAITING_FOR_APPROVAL
                else -> step.status
            }

            normalizedSteps.add(
                step.copy(
                    stepId = cleanId.ifEmpty { "step_${idx + 1}" },
                    orderIndex = idx,
                    toolId = def.id,
                    arguments = sanitizedArgs,
                    riskLevel = def.riskLevel,
                    approvalStatus = normalizedApproval,
                    status = normalizedStatus,
                    maxRetries = step.maxRetries.coerceIn(0, limits.maxRetriesPerStep)
                )
            )
        }

        // Validate dependency existence & self-dependencies.
        val validIds = normalizedSteps.map { it.stepId }.toSet()
        normalizedSteps.forEach { step ->
            step.dependsOn.forEach { dep ->
                when {
                    dep == step.stepId -> errors.add("Step \"${step.stepId}\" cannot depend on itself.")
                    dep !in validIds -> errors.add("Step \"${step.stepId}\" depends on unknown step \"$dep\".")
                }
            }
        }

        // Detect dependency cycles using Kahn's topological sort.
        if (errors.isEmpty() && hasDependencyCycle(normalizedSteps)) {
            errors.add("Plan contains a circular dependency cycle.")
        }

        return if (errors.isNotEmpty()) {
            PlanValidationResult.Invalid(errors)
        } else {
            val ordered = topologicalSort(normalizedSteps).mapIndexed { index, step ->
                step.copy(orderIndex = index)
            }
            PlanValidationResult.Valid(plan.copy(steps = ordered))
        }
    }

    fun hasDependencyCycle(steps: List<AgentPlanStep>): Boolean {
        val ids = steps.map { it.stepId }.toSet()
        val inDegree = mutableMapOf<String, Int>().apply { ids.forEach { put(it, 0) } }
        val adj = mutableMapOf<String, MutableList<String>>().apply { ids.forEach { put(it, mutableListOf()) } }

        steps.forEach { step ->
            step.dependsOn.filter { it in ids }.distinct().forEach { dep ->
                adj[dep]?.add(step.stepId)
                inDegree[step.stepId] = (inDegree[step.stepId] ?: 0) + 1
            }
        }

        val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys)
        var visited = 0
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            visited++
            adj[cur].orEmpty().forEach { next ->
                val updated = (inDegree[next] ?: 1) - 1
                inDegree[next] = updated
                if (updated == 0) queue.addLast(next)
            }
        }
        return visited != ids.size
    }

    private fun topologicalSort(steps: List<AgentPlanStep>): List<AgentPlanStep> {
        val map = steps.associateBy { it.stepId }
        val inDegree = mutableMapOf<String, Int>().apply { steps.forEach { put(it.stepId, 0) } }
        val adj = mutableMapOf<String, MutableList<String>>().apply { steps.forEach { put(it.stepId, mutableListOf()) } }

        steps.forEach { step ->
            step.dependsOn.filter { it in map }.distinct().forEach { dep ->
                adj[dep]?.add(step.stepId)
                inDegree[step.stepId] = (inDegree[step.stepId] ?: 0) + 1
            }
        }

        val queue = ArrayDeque(steps.filter { (inDegree[it.stepId] ?: 0) == 0 }.map { it.stepId })
        val result = mutableListOf<AgentPlanStep>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            map[cur]?.let { result.add(it) }
            adj[cur].orEmpty().forEach { next ->
                val updated = (inDegree[next] ?: 1) - 1
                inDegree[next] = updated
                if (updated == 0) queue.addLast(next)
            }
        }
        return if (result.size == steps.size) result else steps
    }

    companion object {
        private val FORBIDDEN_TOOL_IDS = setOf(
            "shell", "exec", "exec_shell", "exec_shell_cmd", "sh", "bash", "adb", "eval", "kotlin_eval", "js_eval"
        )
    }
}
