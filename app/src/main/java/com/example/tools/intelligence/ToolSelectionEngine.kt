package com.example.tools.intelligence

import com.example.domain.model.ToolCompatibilityStatus
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolSelectionRecommendation

/**
 * Ranks available tools for a natural-language task or capability query using:
 * 1. Capability tag & description relevance
 * 2. Live compatibility & permission readiness
 * 3. Persistent ToolHealthRecord reliability score
 * 4. Risk / side-effect minimality (read-only/low-risk tools preferred when tied)
 */
class ToolSelectionEngine(
    private val compatibilityResolver: ToolCompatibilityResolver
) {

    fun rankToolsForGoal(
        goal: String,
        tools: List<ToolDefinition>,
        healthRecords: Map<String, ToolHealthRecord> = emptyMap(),
        limit: Int = 5
    ): List<ToolSelectionRecommendation> {
        val tokens = goal.lowercase()
            .split(Regex("""[^a-z0-9_]+"""))
            .filter { it.length >= 2 }
            .toSet()

        return tools.map { def ->
            val metadata = ToolCapabilityIndex.metadataFor(def)
            val compat = compatibilityResolver.check(def)
            val health = healthRecords[def.id]
            val reliability = health?.reliabilityScore ?: 85

            val tagHits = metadata.capabilityTags.count { tag ->
                tag in tokens || tokens.any { tok -> tag.contains(tok) || tok.contains(tag) }
            }
            val descHits = tokens.count { tok ->
                def.name.contains(tok, true) || def.description.contains(tok, true)
            }

            val relevanceScore = (tagHits * 25 + descHits * 10).coerceAtMost(55)
            val readinessBonus = when (compat.status) {
                ToolCompatibilityStatus.READY -> 25
                ToolCompatibilityStatus.REQUIRES_CONFIRMATION -> 18
                ToolCompatibilityStatus.REQUIRES_PERMISSION,
                ToolCompatibilityStatus.REQUIRES_SYSTEM_SUPPORT -> 4
                ToolCompatibilityStatus.RESTRICTED_BY_POLICY,
                ToolCompatibilityStatus.UNAVAILABLE -> -25
            }
            val reliabilityContribution = ((reliability - 50) * 0.35).toInt()
            val deprioritizedPenalty = if (health?.isTemporarilyDeprioritized == true) -15 else 0
            val sideEffectBonus = if (!def.requiresUserConfirmation && def.riskLevel.ordinal == 0) 6 else 0

            val total = (relevanceScore + readinessBonus + reliabilityContribution + deprioritizedPenalty + sideEffectBonus)
                .coerceIn(0, 100)

            val reason = buildString {
                if (tagHits > 0) append("Matches $tagHits capability tag(s). ")
                append("${compat.status.label}. ")
                append("Reliability $reliability/100.")
                if (health?.isTemporarilyDeprioritized == true) {
                    append(" Temporarily deprioritized due to ${health.consecutiveFailures} recent failures.")
                }
            }.trim()

            ToolSelectionRecommendation(
                toolId = def.id,
                toolName = def.name,
                rankScore = total,
                compatibility = compat,
                reliabilityScore = reliability,
                reason = reason
            )
        }
            .sortedByDescending { it.rankScore }
            .take(limit.coerceAtLeast(1))
    }
}
