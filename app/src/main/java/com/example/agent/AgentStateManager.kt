package com.example.agent

import com.example.domain.model.AgentTaskState

sealed interface AgentTransitionResult {
    data class Allowed(val from: AgentTaskState, val to: AgentTaskState) : AgentTransitionResult
    data class Rejected(val from: AgentTaskState, val to: AgentTaskState, val reason: String) : AgentTransitionResult
}

/**
 * Enforces legal state transitions for autonomous agent runs.
 * Prevents terminal runs from silently restarting and rejects contradictory jumps.
 */
object AgentStateManager {

    private val allowedTransitions: Map<AgentTaskState, Set<AgentTaskState>> = mapOf(
        AgentTaskState.CREATED to setOf(
            AgentTaskState.PLANNING,
            AgentTaskState.VALIDATING,
            AgentTaskState.PAUSED,
            AgentTaskState.CANCELLED,
            AgentTaskState.FAILED
        ),
        AgentTaskState.PLANNING to setOf(
            AgentTaskState.PLAN_READY,
            AgentTaskState.VALIDATING,
            AgentTaskState.PAUSED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.PLAN_READY to setOf(
            AgentTaskState.VALIDATING,
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.RUNNING,
            AgentTaskState.PAUSED,
            AgentTaskState.CANCELLED,
            AgentTaskState.FAILED
        ),
        AgentTaskState.VALIDATING to setOf(
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.RUNNING,
            AgentTaskState.REPLANNING,
            AgentTaskState.PAUSED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.WAITING_FOR_APPROVAL to setOf(
            AgentTaskState.RUNNING,
            AgentTaskState.PAUSED,
            AgentTaskState.WAITING_FOR_USER_INTERACTION,
            AgentTaskState.REPLANNING,
            AgentTaskState.PARTIALLY_COMPLETED,
            AgentTaskState.VERIFYING,
            AgentTaskState.CANCELLED,
            AgentTaskState.FAILED
        ),
        AgentTaskState.RUNNING to setOf(
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.WAITING_FOR_USER_INTERACTION,
            AgentTaskState.RETRYING,
            AgentTaskState.REPLANNING,
            AgentTaskState.VERIFYING,
            AgentTaskState.PAUSED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.RETRYING to setOf(
            AgentTaskState.RUNNING,
            AgentTaskState.REPLANNING,
            AgentTaskState.VERIFYING,
            AgentTaskState.PAUSED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.REPLANNING to setOf(
            AgentTaskState.VALIDATING,
            AgentTaskState.PLAN_READY,
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.VERIFYING,
            AgentTaskState.PAUSED,
            AgentTaskState.FAILED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.VERIFYING to setOf(
            AgentTaskState.COMPLETED,
            AgentTaskState.PARTIALLY_COMPLETED,
            AgentTaskState.WAITING_FOR_USER_INTERACTION,
            AgentTaskState.FAILED,
            AgentTaskState.PAUSED,
            AgentTaskState.CANCELLED
        ),
        AgentTaskState.WAITING_FOR_USER_INTERACTION to setOf(
            AgentTaskState.RUNNING,
            AgentTaskState.PAUSED,
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.VERIFYING,
            AgentTaskState.CANCELLED,
            AgentTaskState.FAILED
        ),
        AgentTaskState.PAUSED to setOf(
            AgentTaskState.PLANNING,
            AgentTaskState.VALIDATING,
            AgentTaskState.WAITING_FOR_APPROVAL,
            AgentTaskState.RUNNING,
            AgentTaskState.REPLANNING,
            AgentTaskState.VERIFYING,
            AgentTaskState.CANCELLED,
            AgentTaskState.FAILED
        ),
        // Terminal states cannot transition to running states.
        AgentTaskState.COMPLETED to emptySet(),
        AgentTaskState.PARTIALLY_COMPLETED to emptySet(),
        AgentTaskState.FAILED to setOf(AgentTaskState.CANCELLED),
        AgentTaskState.CANCELLED to emptySet()
    )

    fun canTransition(from: AgentTaskState, to: AgentTaskState): Boolean {
        if (from == to) return true
        return allowedTransitions[from]?.contains(to) == true
    }

    fun validateTransition(from: AgentTaskState, to: AgentTaskState): AgentTransitionResult {
        return if (canTransition(from, to)) {
            AgentTransitionResult.Allowed(from, to)
        } else {
            AgentTransitionResult.Rejected(
                from = from,
                to = to,
                reason = "Invalid agent transition from ${from.name} to ${to.name}."
            )
        }
    }
}
