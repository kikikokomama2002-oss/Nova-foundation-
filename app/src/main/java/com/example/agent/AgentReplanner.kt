package com.example.agent

import com.example.ai.AiProviderFactory
import com.example.domain.model.AgentBudgetLimits
import com.example.domain.model.AgentPlan
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.UsageMetadata
import com.example.tools.ToolExecutionEngine
import java.util.UUID

sealed interface AgentReplanOutcome {
    data class Revised(
        val plan: AgentPlan,
        val changeSummary: String,
        val usage: UsageMetadata? = null
    ) : AgentReplanOutcome

    data class CannotReplan(
        val reason: String,
        val error: ClassifiedAgentError? = null,
        val usage: UsageMetadata? = null
    ) : AgentReplanOutcome
}

/**
 * Adapts an in-flight plan after recoverable failures or unexpected tool outputs.
 * Strictly preserves all COMPLETED steps & evidence, enforces maxReplans, and
 * revalidates every revised plan via AgentPlanValidator before resuming.
 */
class AgentReplanner(
    private val providerFactory: AiProviderFactory,
    private val toolExecutionEngine: ToolExecutionEngine,
    private val planPlanner: AgentPlanner,
    private val planValidator: AgentPlanValidator
) {

    suspend fun replan(
        runId: String,
        goal: String,
        currentPlanVersion: Int,
        existingSteps: List<AgentPlanStep>,
        failedStep: AgentPlanStep,
        error: ClassifiedAgentError,
        workingContext: String,
        config: AiProviderConfig,
        apiKey: String?,
        limits: AgentBudgetLimits
    ): AgentReplanOutcome {
        val nextVersion = currentPlanVersion + 1
        val completedSteps = existingSteps.filter { it.status == AgentStepStatus.COMPLETED }
        val remainingSlots = (limits.maxPlanSteps - completedSteps.size).coerceAtLeast(0)

        val customProviderId = config.agentCustomProviderId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomProviderId?.takeIf { it.isNotBlank() }
        val customModelId = config.agentCustomModelId?.takeIf { it.isNotBlank() }
            ?: config.activeCustomModelId?.takeIf { it.isNotBlank() }
        val customCfg = providerFactory.resolveCustomProviderConfig(customProviderId)
        val useCustom = customCfg != null && customCfg.isEnabled && !customModelId.isNullOrBlank()
        val needsKey = if (useCustom) {
            customCfg.authType != com.example.domain.model.CustomAuthType.NONE
        } else {
            config.providerType.supportsDirectApiKey
        }

        if ((!useCustom && !config.providerType.supportsDirectApiKey) || (needsKey && apiKey.isNullOrBlank())) {
            return AgentReplanOutcome.CannotReplan(
                reason = "Cannot replan step \"${failedStep.description}\" without an active AI provider key (${error.message})."
            )
        }
        if (remainingSlots <= 0) {
            return AgentReplanOutcome.CannotReplan(
                reason = "No remaining step budget left to revise the plan after ${completedSteps.size} completed step(s)."
            )
        }

        val availableTools = toolExecutionEngine.listRegisteredTools()
            .filter { it.status == ToolImplementationStatus.OPERATIONAL || it.status == ToolImplementationStatus.REQUIRES_SETUP }

        val prompt = buildString {
            appendLine("Replan ONLY the remaining work after a step failure. Do NOT repeat completed steps.")
            appendLine("Original Goal: $goal")
            appendLine("Failed Step [${failedStep.stepId}] (${failedStep.toolId}): ${error.category.label} — ${error.message}")
            appendLine("Completed steps to preserve (do NOT recreate):")
            if (completedSteps.isEmpty()) {
                appendLine("- none")
            } else {
                completedSteps.forEach { s ->
                    appendLine("- [${s.stepId}] ${s.toolId}: ${s.resultSummary.orEmpty().take(120)}")
                }
            }
            val compactContext = if (workingContext.length > 1_600) {
                workingContext.take(1_600) + "\n…[trimmed]"
            } else workingContext
            appendLine("Context:\n$compactContext")
            appendLine("Max NEW steps allowed: $remainingSlots")
            appendLine("Available tools (exact canonical schemas — use only declared parameter names and enums):")
            availableTools.forEach { t ->
                appendLine(AgentPlanner.formatToolSchemaForPrompt(t))
            }
            appendLine("Return ONLY JSON with rationale, completion_criteria, and NEW steps (or empty steps array if no safe alternative exists).")
        }

        val provider = if (useCustom) {
            providerFactory.getProviderForCustom(customCfg)
        } else {
            providerFactory.getProvider(config.providerType)
        }
        val event = provider.completeChat(
            config = config.copy(
                modelId = if (useCustom) customModelId else config.modelId,
                streamingEnabled = false,
                systemPrompt = AgentPlanner.PLANNING_SYSTEM_PROMPT
            ),
            apiKey = apiKey,
            messages = listOf(
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    conversationId = runId,
                    role = ChatRole.USER,
                    content = prompt,
                    timestamp = System.currentTimeMillis()
                )
            )
        )

        return when (event) {
            is AiStreamEvent.Completed -> {
                val parsed = planPlanner.parsePlanJson(
                    runId = runId,
                    goal = goal,
                    rawText = event.fullText,
                    planVersion = nextVersion,
                    limits = limits
                )
                val revised = parsed.getOrElse { ex ->
                    return AgentReplanOutcome.CannotReplan(
                        reason = "Malformed replan response: ${ex.message}",
                        error = AgentErrorClassifier.classifyAiError(
                            AiChatError.MalformedResponse(ex.message ?: "Invalid replan JSON.")
                        ),
                        usage = event.usage
                    )
                }

                // Ensure completed steps stay preserved verbatim and never collide with new step IDs.
                val completedIds = completedSteps.map { it.stepId }.toSet()
                val sanitizedNewSteps = revised.steps
                    .filter { it.stepId !in completedIds }
                    .mapIndexed { idx, s ->
                        s.copy(
                            stepId = if (s.stepId.isBlank() || s.stepId in completedIds) {
                                "step_${nextVersion}_${idx + 1}"
                            } else s.stepId,
                            dependsOn = s.dependsOn.filter { dep ->
                                dep in completedIds || revised.steps.any { it.stepId == dep }
                            },
                            planVersion = nextVersion
                        )
                    }

                if (sanitizedNewSteps.isEmpty()) {
                    return AgentReplanOutcome.CannotReplan(
                        reason = "No safe alternative step could be generated for \"${failedStep.description}\".",
                        usage = event.usage
                    )
                }

                val merged = AgentPlan(
                    version = nextVersion,
                    goal = goal,
                    rationale = revised.rationale,
                    completionCriteria = revised.completionCriteria,
                    steps = completedSteps + sanitizedNewSteps,
                    replanReason = "Adapted after ${error.category.label} on ${failedStep.toolId}: ${error.message}"
                )

                when (val check = planValidator.validate(merged, limits)) {
                    is PlanValidationResult.Valid -> AgentReplanOutcome.Revised(
                        plan = check.normalizedPlan,
                        changeSummary = "Replaced failed step ${failedStep.toolId} with ${sanitizedNewSteps.size} revised step(s) while preserving ${completedSteps.size} completed step(s).",
                        usage = event.usage
                    )
                    is PlanValidationResult.Invalid -> AgentReplanOutcome.CannotReplan(
                        reason = "Revised plan rejected by validator: ${check.errors.joinToString("; ")}",
                        usage = event.usage
                    )
                }
            }

            is AiStreamEvent.Failed -> AgentReplanOutcome.CannotReplan(
                reason = event.error.userMessage,
                error = AgentErrorClassifier.classifyAiError(event.error),
                usage = event.usage
            )

            else -> AgentReplanOutcome.CannotReplan(reason = "Replanning did not complete.")
        }
    }
}
