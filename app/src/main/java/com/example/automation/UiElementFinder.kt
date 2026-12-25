package com.example.automation

import kotlin.math.abs

data class ScoredUiNode(
    val node: AccessibleNode,
    val score: Double,
    val matchedBy: String
)

sealed interface UiNodeMatchResult {
    data class Matched(val candidate: ScoredUiNode) : UiNodeMatchResult
    data class Ambiguous(val candidates: List<ScoredUiNode>) : UiNodeMatchResult
    data class NotFound(val selector: UiNodeSelector, val reason: String) : UiNodeMatchResult
}

/**
 * Pure, semantic element finder over AccessibleNode trees.
 * Prefers resource IDs, exact text/labels, content descriptions, edit/click roles,
 * and contextual neighbor labels over coordinates.
 */
object UiElementFinder {

    fun find(snapshot: UiScreenSnapshot, selector: UiNodeSelector): UiNodeMatchResult {
        val visibleNodes = snapshot.allNodes.filter { it.isVisible && it.isEnabled }
        if (visibleNodes.isEmpty()) {
            return UiNodeMatchResult.NotFound(selector, "No visible enabled nodes in current screen snapshot.")
        }

        val anchorNode = selector.nearLabel?.let { label ->
            visibleNodes.firstOrNull {
                it.text?.contains(label, ignoreCase = true) == true ||
                    it.contentDescription?.contains(label, ignoreCase = true) == true
            }
        }

        val candidates = visibleNodes.mapNotNull { node ->
            if (!selector.packageName.isNullOrBlank() && !node.packageName.equals(selector.packageName, ignoreCase = true)) {
                return@mapNotNull null
            }
            if (selector.requireEditable && !node.isEditable) return@mapNotNull null
            if (selector.requireClickable && !node.isClickable) return@mapNotNull null
            if (selector.requireScrollable && !node.isScrollable) return@mapNotNull null
            if (!selector.classNameContains.isNullOrBlank() &&
                !node.className.contains(selector.classNameContains, ignoreCase = true)
            ) {
                return@mapNotNull null
            }

            var score = 0.0
            val reasons = mutableListOf<String>()

            if (!selector.resourceIdSuffix.isNullOrBlank()) {
                val id = node.viewIdResourceName.orEmpty()
                if (id.endsWith(selector.resourceIdSuffix, ignoreCase = true) ||
                    id.equals(selector.resourceIdSuffix, ignoreCase = true)
                ) {
                    score += 0.55
                    reasons.add("resource_id")
                } else {
                    return@mapNotNull null
                }
            }

            if (!selector.exactText.isNullOrBlank()) {
                val t = node.text?.trim().orEmpty()
                val d = node.contentDescription?.trim().orEmpty()
                when {
                    t.equals(selector.exactText, ignoreCase = true) -> {
                        score += 0.50
                        reasons.add("exact_text")
                    }
                    d.equals(selector.exactText, ignoreCase = true) -> {
                        score += 0.48
                        reasons.add("exact_desc")
                    }
                    else -> return@mapNotNull null
                }
            }

            if (!selector.containsText.isNullOrBlank()) {
                val t = node.text.orEmpty()
                val d = node.contentDescription.orEmpty()
                when {
                    t.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.38
                        reasons.add("contains_text")
                    }
                    d.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.35
                        reasons.add("contains_desc")
                    }
                    else -> return@mapNotNull null
                }
            }

            if (!selector.contentDescription.isNullOrBlank()) {
                val d = node.contentDescription.orEmpty()
                when {
                    d.equals(selector.contentDescription, ignoreCase = true) -> {
                        score += 0.45
                        reasons.add("exact_desc")
                    }
                    d.contains(selector.contentDescription, ignoreCase = true) -> {
                        score += 0.35
                        reasons.add("contains_desc")
                    }
                    else -> return@mapNotNull null
                }
            }

            if (selector.requireEditable && node.isEditable) {
                score += 0.25
                reasons.add("editable")
            }
            if (selector.requireClickable && node.isClickable) {
                score += 0.15
                reasons.add("clickable")
            }
            if (selector.requireScrollable && node.isScrollable) {
                score += 0.15
                reasons.add("scrollable")
            }
            if (!selector.classNameContains.isNullOrBlank()) {
                score += 0.10
                reasons.add("class")
            }

            // Contextual neighbor boost when nearLabel is specified (continuous decay avoids bucket ties)
            if (anchorNode != null && anchorNode.nodeId != node.nodeId &&
                anchorNode.bounds.isValid && node.bounds.isValid
            ) {
                val dist = manhattanDistance(anchorNode.bounds, node.bounds)
                val boost = (0.45 / (1.0 + (dist / 150.0))).coerceIn(0.0, 0.45)
                if (boost > 0.0) {
                    score += boost
                    reasons.add("near_label")
                }
            }

            if (reasons.isEmpty()) return@mapNotNull null
            ScoredUiNode(node = node, score = score.coerceAtMost(1.0), matchedBy = reasons.joinToString("+"))
        }.sortedByDescending { it.score }

        if (candidates.isEmpty()) {
            return UiNodeMatchResult.NotFound(
                selector = selector,
                reason = "No visible node matched [${selector.describe()}] on package \"${snapshot.packageName}\"."
            )
        }

        val top = candidates.first()
        val closeTie = candidates.drop(1).filter { (top.score - it.score) < 0.05 && top.score < 0.90 }
        return if (closeTie.isNotEmpty() && !selector.requireScrollable) {
            UiNodeMatchResult.Ambiguous(listOf(top) + closeTie.take(4))
        } else {
            UiNodeMatchResult.Matched(top)
        }
    }

    fun findFirstScrollable(snapshot: UiScreenSnapshot): AccessibleNode? =
        snapshot.allNodes.firstOrNull { it.isVisible && it.isEnabled && it.isScrollable }

    private fun manhattanDistance(a: NodeBounds, b: NodeBounds): Int =
        abs(a.centerX - b.centerX) + abs(a.centerY - b.centerY)
}
