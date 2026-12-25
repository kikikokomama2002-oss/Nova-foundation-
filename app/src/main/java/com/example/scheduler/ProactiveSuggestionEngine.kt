package com.example.scheduler

import com.example.domain.model.AgentRun
import com.example.domain.model.AgentTaskState
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryRecord
import com.example.domain.model.PermissionStatus
import com.example.domain.model.PermissionType
import com.example.domain.model.ProactiveSuggestion
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTriggerType
import com.example.domain.model.SystemPermissionState
import com.example.domain.model.ToolHealthRecord
import java.util.concurrent.ConcurrentHashMap

/**
 * Generates concise, helpful, non-spammy proactive suggestions from current device context,
 * pending approvals/clarifications, repeated user workflows, and tool health.
 */
class ProactiveSuggestionEngine {
    private val dismissedIds = ConcurrentHashMap.newKeySet<String>()

    fun dismiss(suggestionId: String) {
        dismissedIds.add(suggestionId)
    }

    fun generateSuggestions(
        proactiveEnabled: Boolean,
        agentRuns: List<AgentRun>,
        scheduledTasks: List<ScheduledTask>,
        memories: List<MemoryRecord>,
        permissions: List<SystemPermissionState>,
        toolHealth: List<ToolHealthRecord>
    ): List<ProactiveSuggestion> {
        if (!proactiveEnabled) return emptyList()

        val candidates = mutableListOf<ProactiveSuggestion>()
        val existingScheduleKeys = scheduledTasks.map { it.dedupKey }.toSet()

        // 1. Pending agent approval or clarification needing user follow-up
        agentRuns.firstOrNull { it.state == AgentTaskState.WAITING_FOR_APPROVAL || it.state == AgentTaskState.PAUSED }
            ?.let { pendingRun ->
                val id = "followup_run_${pendingRun.id}"
                if (id !in dismissedIds) {
                    candidates.add(
                        ProactiveSuggestion(
                            id = id,
                            title = if (pendingRun.state == AgentTaskState.WAITING_FOR_APPROVAL) {
                                "Agent run waiting for approval"
                            } else {
                                "Paused agent run ready to resume"
                            },
                            rationale = pendingRun.stopReason ?: "Goal: ${pendingRun.goal}",
                            suggestedGoal = pendingRun.goal,
                            suggestedTriggerType = ScheduledTriggerType.ONE_TIME,
                            categoryTag = "followup",
                            priorityScore = 0.95f,
                            relatedAgentRunId = pendingRun.id
                        )
                    )
                }
            }

        // 2. Repeated manual diagnostics or storage goals -> suggest periodic schedule
        val recentDiagnosticsCount = agentRuns.count {
            val g = it.goal.lowercase()
            g.contains("battery") || g.contains("storage") || g.contains("device") || g.contains("diagnostic")
        }
        val diagGoal = "Check battery, storage, and connectivity status"
        val diagDedup = ScheduledTask.buildDedupKey(diagGoal, ScheduledTriggerType.PERIODIC, 720L)
        if (recentDiagnosticsCount >= 2 && diagDedup !in existingScheduleKeys) {
            val id = "suggest_periodic_diagnostics"
            if (id !in dismissedIds) {
                candidates.add(
                    ProactiveSuggestion(
                        id = id,
                        title = "Schedule periodic device health check",
                        rationale = "You ran device diagnostics $recentDiagnosticsCount times. Automate a safe low-risk check every 12h while charging.",
                        suggestedGoal = diagGoal,
                        suggestedTriggerType = ScheduledTriggerType.CONSTRAINT_BASED,
                        suggestedIntervalMinutes = 720L,
                        categoryTag = "diagnostics",
                        priorityScore = 0.78f
                    )
                )
            }
        }

        // 3. Degraded tool health warning
        toolHealth.firstOrNull { it.isTemporarilyDeprioritized || it.consecutiveFailures >= 2 }?.let { unhealthy ->
            val id = "suggest_recover_${unhealthy.toolId}"
            if (id !in dismissedIds) {
                candidates.add(
                    ProactiveSuggestion(
                        id = id,
                        title = "Tool \"${unhealthy.toolId}\" has repeated failures",
                        rationale = unhealthy.lastFailureReason ?: "${unhealthy.consecutiveFailures} recent failures detected.",
                        suggestedGoal = "Check permissions and connectivity diagnostics for ${unhealthy.toolId}",
                        suggestedTriggerType = ScheduledTriggerType.ONE_TIME,
                        categoryTag = "reliability",
                        priorityScore = 0.82f
                    )
                )
            }
        }

        // 4. SAF folder granted + document preference in memory -> offer periodic folder check
        val safGranted = permissions.any {
            it.type == PermissionType.FILE_ACCESS && it.status == PermissionStatus.GRANTED
        }
        val mentionsDocs = memories.any {
            (it.category == MemoryCategory.PROJECT || it.category == MemoryCategory.PREFERENCE) &&
                (it.content.contains("file", ignoreCase = true) ||
                    it.content.contains("download", ignoreCase = true) ||
                    it.content.contains("document", ignoreCase = true))
        }
        val docGoal = "Inspect SAF documents and check for duplicate files"
        val docDedup = ScheduledTask.buildDedupKey(docGoal, ScheduledTriggerType.PERIODIC, 1440L)
        if (safGranted && mentionsDocs && docDedup !in existingScheduleKeys) {
            val id = "suggest_saf_duplicate_audit"
            if (id !in dismissedIds) {
                candidates.add(
                    ProactiveSuggestion(
                        id = id,
                        title = "Schedule scoped SAF file audit",
                        rationale = "Your granted folder and saved preferences focus on document organization.",
                        suggestedGoal = docGoal,
                        suggestedTriggerType = ScheduledTriggerType.PERIODIC,
                        suggestedIntervalMinutes = 1440L,
                        categoryTag = "files",
                        priorityScore = 0.72f
                    )
                )
            }
        }

        return candidates
            .sortedByDescending { it.priorityScore }
            .take(3)
    }
}
