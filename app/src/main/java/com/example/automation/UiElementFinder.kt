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
                    it.contentDescription?.contains(label, ignoreCase = true) == true ||
                    it.hintText?.contains(label, ignoreCase = true) == true
            }
        }

        val candidates = visibleNodes.mapNotNull { node ->
            if (!selector.packageName.isNullOrBlank() && !node.packageName.equals(selector.packageName, ignoreCase = true)) {
                return@mapNotNull null
            }
            if (selector.requireEditable && !node.isEffectivelyEditable) return@mapNotNull null
            if (selector.requireClickable) {
                val clickableOk = if (selector.allowClickableAncestor) node.isEffectivelyClickable else node.isClickable
                if (!clickableOk) return@mapNotNull null
            }
            if (selector.requireScrollable && !(node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward)) {
                return@mapNotNull null
            }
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
                val h = node.hintText?.trim().orEmpty()
                when {
                    t.equals(selector.exactText, ignoreCase = true) -> {
                        score += 0.50
                        reasons.add("exact_text")
                    }
                    d.equals(selector.exactText, ignoreCase = true) -> {
                        score += 0.48
                        reasons.add("exact_desc")
                    }
                    h.equals(selector.exactText, ignoreCase = true) -> {
                        score += 0.44
                        reasons.add("exact_hint")
                    }
                    else -> return@mapNotNull null
                }
            }

            if (!selector.containsText.isNullOrBlank()) {
                val t = node.text.orEmpty()
                val d = node.contentDescription.orEmpty()
                val h = node.hintText.orEmpty()
                val s = node.stateDescription.orEmpty()
                when {
                    t.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.38
                        reasons.add("contains_text")
                    }
                    d.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.35
                        reasons.add("contains_desc")
                    }
                    h.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.33
                        reasons.add("contains_hint")
                    }
                    s.contains(selector.containsText, ignoreCase = true) -> {
                        score += 0.28
                        reasons.add("contains_state")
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

            if (!selector.hintText.isNullOrBlank()) {
                val h = node.hintText.orEmpty()
                when {
                    h.equals(selector.hintText, ignoreCase = true) -> {
                        score += 0.42
                        reasons.add("exact_hint")
                    }
                    h.contains(selector.hintText, ignoreCase = true) -> {
                        score += 0.34
                        reasons.add("contains_hint")
                    }
                    else -> return@mapNotNull null
                }
            }

            if (selector.requireEditable && node.isEffectivelyEditable) {
                score += if (node.isEditable) 0.25 else 0.20
                reasons.add("editable")
            }
            if (selector.requireClickable) {
                if (node.isClickable || node.supportsClick) {
                    score += 0.16
                    reasons.add("clickable")
                } else if (selector.allowClickableAncestor && node.hasClickableAncestor) {
                    score += 0.12
                    reasons.add("clickable_ancestor")
                }
            }
            if (selector.requireScrollable && (node.isScrollable || node.supportsScrollForward || node.supportsScrollBackward)) {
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

        // Deduplicate parent/child matches that share the exact same label and overlapping bounds
        val deduped = deduplicateNestedMatches(candidates)
        val top = deduped.first()
        val closeTie = deduped.drop(1).filter { (top.score - it.score) < 0.05 && top.score < 0.90 }
        return if (closeTie.isNotEmpty() && !selector.requireScrollable) {
            UiNodeMatchResult.Ambiguous(listOf(top) + closeTie.take(4))
        } else {
            UiNodeMatchResult.Matched(top)
        }
    }

    fun findNodeById(snapshot: UiScreenSnapshot, nodeId: String): AccessibleNode? =
        snapshot.allNodes.firstOrNull { it.nodeId == nodeId }

    fun findFirstScrollable(snapshot: UiScreenSnapshot): AccessibleNode? =
        snapshot.allNodes.firstOrNull {
            it.isVisible && it.isEnabled && (it.isScrollable || it.supportsScrollForward || it.supportsScrollBackward)
        }

    private fun deduplicateNestedMatches(sorted: List<ScoredUiNode>): List<ScoredUiNode> {
        if (sorted.size <= 1) return sorted
        val kept = mutableListOf<ScoredUiNode>()
        for (candidate in sorted) {
            val isDuplicateNested = kept.any { existing ->
                val sameLabel = existing.node.text.orEmpty().equals(candidate.node.text.orEmpty(), ignoreCase = true) &&
                    existing.node.contentDescription.orEmpty().equals(candidate.node.contentDescription.orEmpty(), ignoreCase = true)
                val bothValidBounds = existing.node.bounds.isValid && candidate.node.bounds.isValid
                val contains = bothValidBounds && (
                    encloses(existing.node.bounds, candidate.node.bounds) ||
                        encloses(candidate.node.bounds, existing.node.bounds)
                    )
                val ancestorLink = existing.node.flatten().any { it.nodeId == candidate.node.nodeId } ||
                    candidate.node.flatten().any { it.nodeId == existing.node.nodeId }
                (sameLabel && contains) || (sameLabel && ancestorLink)
            }
            if (!isDuplicateNested) {
                kept.add(candidate)
            }
        }
        return kept
    }

    private fun encloses(outer: NodeBounds, inner: NodeBounds): Boolean =
        outer.left <= inner.left && outer.top <= inner.top &&
            outer.right >= inner.right && outer.bottom >= inner.bottom

    private fun manhattanDistance(a: NodeBounds, b: NodeBounds): Int =
        abs(a.centerX - b.centerX) + abs(a.centerY - b.centerY)
}
