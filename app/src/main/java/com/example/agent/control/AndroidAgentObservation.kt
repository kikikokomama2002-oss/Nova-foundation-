package com.example.agent.control

import com.example.automation.AccessibleNode
import com.example.automation.NodeBounds
import com.example.automation.UiScreenSnapshot
import java.security.MessageDigest
import java.util.UUID

enum class ObservationCompleteness(val label: String) {
    COMPLETE("Complete"),
    PARTIAL("Partial"),
    UNAVAILABLE("Unavailable")
}

/**
 * Stable, privacy-bounded semantic node reference derived from AccessibleNode.
 * Captures parent/child topology without holding raw Android AccessibilityNodeInfo instances.
 */
data class SemanticNodeRef(
    val nodeId: String,
    val parentId: String?,
    val childIds: List<String>,
    val packageName: String,
    val role: String,
    val viewId: String?,
    val text: String?,
    val contentDescription: String?,
    val hintText: String?,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isEnabled: Boolean,
    val isVisible: Boolean,
    val isFocused: Boolean,
    val bounds: NodeBounds
) {
    fun semanticLabel(): String? =
        text?.takeIf { it.isNotBlank() }
            ?: contentDescription?.takeIf { it.isNotBlank() }
            ?: hintText?.takeIf { it.isNotBlank() }
}

sealed interface ObservationFreshnessResult {
    data object Fresh : ObservationFreshnessResult
    data class Stale(val reason: String, val ageMs: Long) : ObservationFreshnessResult
    data class WrongForegroundPackage(val expected: String, val actual: String) : ObservationFreshnessResult
    data class TopologyChanged(val expectedHash: String, val actualHash: String) : ObservationFreshnessResult
    data class Unavailable(val reason: String) : ObservationFreshnessResult
}

/**
 * Immutable Android observation snapshot inspired by DeskDive's semantic + lineage model.
 * Binds every action proposal and verification check to an explicit observation ID and topology hash.
 */
data class AndroidAgentObservation(
    val observationId: String = "obs_${UUID.randomUUID().toString().take(8)}",
    val capturedAtMs: Long = System.currentTimeMillis(),
    val foregroundPackage: String,
    val foregroundActivity: String? = null,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val displayRotation: Int = 0,
    val snapshot: UiScreenSnapshot? = null,
    val nodes: List<SemanticNodeRef> = emptyList(),
    val focusedNodeId: String? = null,
    val screenshotRef: String? = null,
    val topologyHash: String = computeTopologyHash(foregroundPackage, foregroundActivity, nodes),
    val completeness: ObservationCompleteness = if (nodes.isNotEmpty()) ObservationCompleteness.COMPLETE else ObservationCompleteness.UNAVAILABLE,
    val capabilitySummary: String = "Unknown",
    val isStaleFlag: Boolean = false,
    val maxAgeMs: Long = DEFAULT_MAX_AGE_MS
) {
    val isAvailable: Boolean
        get() = completeness != ObservationCompleteness.UNAVAILABLE && foregroundPackage.isNotBlank()

    val isPartial: Boolean
        get() = completeness == ObservationCompleteness.PARTIAL

    fun isStaleAt(nowMs: Long, overrideMaxAgeMs: Long? = null): Boolean {
        if (isStaleFlag) return true
        val effectiveLimit = overrideMaxAgeMs ?: maxAgeMs
        return (nowMs - capturedAtMs) > effectiveLimit
    }

    fun containsVisibleText(query: String): Boolean {
        if (query.isBlank()) return false
        return nodes.any {
            it.isVisible && (
                it.text?.contains(query, ignoreCase = true) == true ||
                    it.contentDescription?.contains(query, ignoreCase = true) == true
                )
        } || (snapshot?.containsText(query) == true)
    }

    fun findVisibleEditableNodes(): List<SemanticNodeRef> =
        nodes.filter { it.isVisible && it.isEnabled && it.isEditable }

    fun hasDialogOverlay(): Boolean = snapshot?.isDialogOverlay() == true ||
        nodes.any { it.role.contains("AlertDialog", ignoreCase = true) || it.role.contains("Dialog", ignoreCase = true) }

    fun validateFreshness(
        nowMs: Long,
        expectedPackage: String? = null,
        expectedTopologyHash: String? = null,
        overrideMaxAgeMs: Long? = null
    ): ObservationFreshnessResult {
        if (completeness == ObservationCompleteness.UNAVAILABLE || foregroundPackage.isBlank()) {
            return ObservationFreshnessResult.Unavailable("No valid screen observation is available.")
        }
        val age = (nowMs - capturedAtMs).coerceAtLeast(0L)
        if (isStaleAt(nowMs, overrideMaxAgeMs)) {
            return ObservationFreshnessResult.Stale(
                reason = "Observation $observationId is stale (age=${age}ms, limit=${overrideMaxAgeMs ?: maxAgeMs}ms).",
                ageMs = age
            )
        }
        if (!expectedPackage.isNullOrBlank() &&
            !foregroundPackage.equals(expectedPackage, ignoreCase = true)
        ) {
            return ObservationFreshnessResult.WrongForegroundPackage(
                expected = expectedPackage,
                actual = foregroundPackage
            )
        }
        if (!expectedTopologyHash.isNullOrBlank() && expectedTopologyHash != topologyHash) {
            return ObservationFreshnessResult.TopologyChanged(
                expectedHash = expectedTopologyHash,
                actualHash = topologyHash
            )
        }
        return ObservationFreshnessResult.Fresh
    }

    /**
     * Compact, privacy-safe summary suitable for planner prompts and diagnostics without dumping raw trees.
     */
    fun toCompactSummary(maxNodes: Int = 12): String = buildString {
        append("obs=$observationId pkg=$foregroundPackage")
        foregroundActivity?.takeIf { it.isNotBlank() }?.let { append(" act=${it.substringAfterLast('.')}") }
        append(" comp=${completeness.name} rot=$displayRotation hash=${topologyHash.take(8)}")
        if (nodes.isNotEmpty()) {
            val labels = nodes.filter { it.isVisible }
                .mapNotNull { n ->
                    val lbl = n.semanticLabel()?.take(36) ?: return@mapNotNull null
                    val flags = buildString {
                        if (n.isClickable) append('C')
                        if (n.isEditable) append('E')
                        if (n.isFocused) append('F')
                        if (!n.isEnabled) append('D')
                    }
                    if (flags.isNotEmpty()) "$lbl[$flags]" else lbl
                }
                .distinct()
                .take(maxNodes)
            if (labels.isNotEmpty()) {
                append(" ui=[${labels.joinToString("; ")}]")
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 5_000L

        fun fromUiSnapshot(
            snapshot: UiScreenSnapshot?,
            observationId: String = "obs_${UUID.randomUUID().toString().take(8)}",
            screenWidth: Int = 0,
            screenHeight: Int = 0,
            displayRotation: Int = 0,
            capabilitySummary: String = "Accessibility",
            screenshotRef: String? = null,
            maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
            nowMs: Long? = null
        ): AndroidAgentObservation {
            if (snapshot == null) {
                return AndroidAgentObservation(
                    observationId = observationId,
                    capturedAtMs = nowMs ?: System.currentTimeMillis(),
                    foregroundPackage = "",
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    displayRotation = displayRotation,
                    completeness = ObservationCompleteness.UNAVAILABLE,
                    capabilitySummary = capabilitySummary,
                    screenshotRef = screenshotRef,
                    maxAgeMs = maxAgeMs
                )
            }
            val refs = mutableListOf<SemanticNodeRef>()
            snapshot.root?.let { root -> flattenNode(root, parentId = null, out = refs) }
            val focusedId = refs.firstOrNull { it.isFocused }?.nodeId
            val completeness = when {
                refs.isNotEmpty() -> ObservationCompleteness.COMPLETE
                snapshot.packageName.isNotBlank() -> ObservationCompleteness.PARTIAL
                else -> ObservationCompleteness.UNAVAILABLE
            }
            return AndroidAgentObservation(
                observationId = observationId,
                capturedAtMs = nowMs ?: snapshot.timestampMs,
                foregroundPackage = snapshot.packageName,
                foregroundActivity = snapshot.activityName,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                displayRotation = displayRotation,
                snapshot = snapshot,
                nodes = refs,
                focusedNodeId = focusedId,
                screenshotRef = screenshotRef,
                topologyHash = computeTopologyHash(snapshot.packageName, snapshot.activityName, refs),
                completeness = completeness,
                capabilitySummary = capabilitySummary,
                maxAgeMs = maxAgeMs
            )
        }

        private fun flattenNode(
            node: AccessibleNode,
            parentId: String?,
            out: MutableList<SemanticNodeRef>
        ) {
            out.add(
                SemanticNodeRef(
                    nodeId = node.nodeId,
                    parentId = parentId,
                    childIds = node.children.map { it.nodeId },
                    packageName = node.packageName,
                    role = node.className.substringAfterLast('.').ifBlank { "Node" },
                    viewId = node.viewIdResourceName?.substringAfterLast('/'),
                    text = node.text?.take(120),
                    contentDescription = node.contentDescription?.take(120),
                    hintText = node.hintText?.take(80),
                    isClickable = node.isEffectivelyClickable,
                    isEditable = node.isEffectivelyEditable,
                    isScrollable = node.isScrollable,
                    isEnabled = node.isEnabled,
                    isVisible = node.isVisible,
                    isFocused = node.isFocused,
                    bounds = node.bounds
                )
            )
            node.children.forEach { flattenNode(it, parentId = node.nodeId, out = out) }
        }

        fun computeTopologyHash(
            foregroundPackage: String,
            foregroundActivity: String?,
            nodes: List<SemanticNodeRef>
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(foregroundPackage.toByteArray())
            digest.update("|".toByteArray())
            digest.update(foregroundActivity.orEmpty().toByteArray())
            nodes.take(120).forEach { n ->
                digest.update("|${n.nodeId}:${n.role}:${n.viewId.orEmpty()}:${n.isEnabled}:${n.isClickable}:${n.isEditable}:${n.text?.take(24).orEmpty()}".toByteArray())
            }
            return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        }

        fun unavailable(reason: String, nowMs: Long = System.currentTimeMillis()): AndroidAgentObservation =
            AndroidAgentObservation(
                capturedAtMs = nowMs,
                foregroundPackage = "",
                completeness = ObservationCompleteness.UNAVAILABLE,
                capabilitySummary = reason
            )
    }
}

/**
 * Provider interface producing fresh observations for the controller and verifier.
 */
fun interface ObservationProvider {
    suspend fun captureObservation(): AndroidAgentObservation
}
