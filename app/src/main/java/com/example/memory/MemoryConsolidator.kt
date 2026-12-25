package com.example.memory

import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryConsolidationReport
import com.example.domain.model.MemoryDomain
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.repository.MemoryRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Concurrency-safe, bounded maintenance engine that:
 * 1. Prunes expired/rejected memories safely.
 * 2. Deduplicates and merges compatible memories while preserving provenance.
 * 3. Updates outdated unconfirmed inferences and marks irreconcilable conflicts cleanly
 *    without ever silently overwriting user-confirmed facts.
 * 4. Summarizes aging episodic task records into compact consolidated summaries.
 */
class MemoryConsolidator(
    private val memoryRepository: MemoryRepository,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()

    suspend fun consolidate(
        maxRecordsToScan: Int = DEFAULT_MAX_SCAN,
        episodicKeepRecentCount: Int = 8,
        episodicSummaryAgeMs: Long = 14L * 24 * 60 * 60 * 1000L
    ): MemoryConsolidationReport = mutex.withLock {
        val now = clockFn()
        val all = memoryRepository.getAllMemoriesSnapshot()
        if (all.isEmpty()) return@withLock MemoryConsolidationReport()

        val active = all.filter { !it.isDemoData }.take(maxRecordsToScan)
        var duplicatesMerged = 0
        var outdatedUpdated = 0
        var conflictsMarked = 0
        var episodicSummarized = 0
        var expiredPruned = 0
        var skippedConfirmed = 0

        val toDelete = mutableSetOf<String>()
        val working = active.associateBy { it.id }.toMutableMap()

        // 1. Prune expired or rejected records (never prune pinned records automatically).
        active.forEach { rec ->
            val expired = rec.expiresAt != null && rec.expiresAt <= now
            val rejected = rec.confirmationStatus == MemoryConfirmationStatus.REJECTED
            val lowValueInferred = !rec.isPinned &&
                !rec.isConfirmedByUserOrEvidence &&
                rec.negativeFeedbackCount >= 2 &&
                rec.confidence < 0.55f
            if ((!rec.isPinned && expired) || rejected || lowValueInferred) {
                toDelete.add(rec.id)
                working.remove(rec.id)
                expiredPruned++
            }
        }

        // 2. Deduplicate compatible records in the same domain (non-conflicting).
        val ordered = working.values.sortedWith(
            compareByDescending<MemoryRecord> { it.isConfirmedByUserOrEvidence }
                .thenByDescending { it.isPinned }
                .thenByDescending { it.updatedAt }
        )
        val processedIds = mutableSetOf<String>()

        for (i in ordered.indices) {
            val primary = ordered[i]
            if (primary.id in toDelete || primary.id in processedIds) continue

            val dupes = mutableListOf<MemoryRecord>()
            for (j in (i + 1) until ordered.size) {
                val candidate = ordered[j]
                if (candidate.id in toDelete || candidate.id in processedIds) continue
                if (candidate.domain != primary.domain) continue
                if (!candidate.projectId.isNullOrBlank() && !primary.projectId.isNullOrBlank() &&
                    !candidate.projectId.equals(primary.projectId, ignoreCase = true)
                ) {
                    continue
                }
                if (areContradictory(primary, candidate)) continue

                val exactHash = primary.contentHash.isNotBlank() && primary.contentHash == candidate.contentHash
                val primaryNums = digitsRegex.findAll("${primary.title} ${primary.content}").map { it.value }.toList()
                val candidateNums = digitsRegex.findAll("${candidate.title} ${candidate.content}").map { it.value }.toList()
                val numbersCompatible = primaryNums == candidateNums
                val highSimilarity = numbersCompatible && MemoryRanker.jaccardSimilarity(
                    "${primary.title} ${primary.content}",
                    "${candidate.title} ${candidate.content}"
                ) >= 0.80
                if (exactHash || highSimilarity) {
                    dupes.add(candidate)
                }
            }

            if (dupes.isNotEmpty()) {
                val mergedIds = (primary.mergedFromIds + dupes.map { it.id } + dupes.flatMap { it.mergedFromIds }).distinct()
                val mergedTags = (primary.tags + dupes.flatMap { it.tags }).distinct()
                val bestPrivacy = if (dupes.any { it.privacyLevel == MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY }) {
                    MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY
                } else primary.privacyLevel

                val merged = primary.copy(
                    isPinned = primary.isPinned || dupes.any { it.isPinned },
                    privacyLevel = bestPrivacy,
                    tags = mergedTags,
                    confidence = maxOf(primary.confidence, dupes.maxOf { it.confidence }),
                    accessCount = primary.accessCount + dupes.sumOf { it.accessCount },
                    positiveFeedbackCount = primary.positiveFeedbackCount + dupes.sumOf { it.positiveFeedbackCount },
                    negativeFeedbackCount = primary.negativeFeedbackCount + dupes.sumOf { it.negativeFeedbackCount },
                    mergedFromIds = mergedIds,
                    updatedAt = maxOf(primary.updatedAt, dupes.maxOf { it.updatedAt })
                )
                working[merged.id] = merged
                dupes.forEach {
                    toDelete.add(it.id)
                    working.remove(it.id)
                    processedIds.add(it.id)
                }
                duplicatesMerged += dupes.size
            }
            processedIds.add(primary.id)
        }

        // 3. Detect contradictions: supersede outdated inferred records when a newer confirmed fact disagrees,
        //    or mark irreconcilable confirmed conflicts cleanly without overwriting confirmed user data.
        val remainingList = working.values.toList()
        for (i in remainingList.indices) {
            val a = working[remainingList[i].id] ?: continue
            for (j in (i + 1) until remainingList.size) {
                val b = working[remainingList[j].id] ?: continue
                if (!areContradictory(a, b)) continue

                val aConfirmed = a.isConfirmedByUserOrEvidence
                val bConfirmed = b.isConfirmedByUserOrEvidence

                when {
                    aConfirmed && !bConfirmed -> {
                        toDelete.add(b.id)
                        working.remove(b.id)
                        outdatedUpdated++
                    }
                    bConfirmed && !aConfirmed -> {
                        toDelete.add(a.id)
                        working.remove(a.id)
                        outdatedUpdated++
                        break
                    }
                    aConfirmed && bConfirmed -> {
                        // Never silently overwrite user-confirmed facts; mark conflict explicitly.
                        val groupId = a.conflictGroupId ?: b.conflictGroupId
                            ?: "conflict_${minOf(a.id, b.id).take(8)}"
                        val aMergedConflicts = (a.conflictingMemoryIds + b.id).distinct()
                        val bMergedConflicts = (b.conflictingMemoryIds + a.id).distinct()
                        val needsUpdate = a.conflictGroupId != groupId || b.conflictGroupId != groupId ||
                            b.id !in a.conflictingMemoryIds || a.id !in b.conflictingMemoryIds
                        if (needsUpdate) {
                            working[a.id] = a.copy(conflictGroupId = groupId, conflictingMemoryIds = aMergedConflicts)
                            working[b.id] = b.copy(conflictGroupId = groupId, conflictingMemoryIds = bMergedConflicts)
                            conflictsMarked++
                        }
                        skippedConfirmed++
                    }
                    else -> {
                        // Both are unconfirmed: keep the fresher one.
                        if (a.updatedAt >= b.updatedAt) {
                            toDelete.add(b.id)
                            working.remove(b.id)
                        } else {
                            toDelete.add(a.id)
                            working.remove(a.id)
                            break
                        }
                        outdatedUpdated++
                    }
                }
            }
        }

        // 4. Summarize aging episodic records when exceeding retention threshold.
        val episodicCandidates = working.values
            .filter {
                it.domain == MemoryDomain.EPISODIC &&
                    !it.isPinned &&
                    !it.isConsolidated &&
                    it.id !in toDelete
            }
            .sortedByDescending { it.updatedAt }

        if (episodicCandidates.size > episodicKeepRecentCount) {
            val overflow = episodicCandidates.drop(episodicKeepRecentCount)
            val aging = overflow.filter { (now - it.updatedAt) >= episodicSummaryAgeMs || episodicCandidates.size > episodicKeepRecentCount + 2 }
            if (aging.size >= 3) {
                val consolidatedBullets = aging.take(8).joinToString("; ") {
                    "${it.title}: ${it.content.take(90)}"
                }
                val summaryTitle = "Consolidated Task Lessons (${aging.size} runs)"
                val summaryContent = "Historical execution lessons: $consolidatedBullets".take(580)
                val summaryRecord = MemoryRecord(
                    id = UUID.randomUUID().toString(),
                    title = summaryTitle,
                    content = summaryContent,
                    category = MemoryCategory.EPISODIC,
                    createdAt = aging.minOf { it.createdAt },
                    updatedAt = now,
                    isPinned = false,
                    isDemoData = false,
                    provenance = MemoryProvenance.CONSOLIDATED_SUMMARY,
                    confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                    privacyLevel = MemoryPrivacyLevel.STANDARD,
                    confidence = 0.86f,
                    tags = aging.flatMap { it.tags }.distinct().take(8),
                    sourceSummary = "Consolidated from ${aging.size} episodic memories",
                    mergedFromIds = aging.map { it.id },
                    isConsolidated = true
                )
                working[summaryRecord.id] = summaryRecord
                aging.forEach {
                    toDelete.add(it.id)
                    working.remove(it.id)
                }
                episodicSummarized = aging.size
            }
        }

        // Persist mutations atomically/sequentially via repository.
        toDelete.forEach { memoryRepository.deleteMemory(it) }
        val changedRecords = working.values.toList()
        if (changedRecords.isNotEmpty()) {
            memoryRepository.upsertMemories(changedRecords)
        }

        val summary = buildString {
            val parts = buildList {
                if (duplicatesMerged > 0) add("$duplicatesMerged duplicate(s) merged")
                if (outdatedUpdated > 0) add("$outdatedUpdated outdated inference(s) cleaned")
                if (conflictsMarked > 0) add("$conflictsMarked conflict(s) flagged for review")
                if (episodicSummarized > 0) add("$episodicSummarized episodic record(s) summarized")
                if (expiredPruned > 0) add("$expiredPruned expired/low-value record(s) pruned")
            }
            append(if (parts.isEmpty()) "Memory store is already clean." else parts.joinToString(" • "))
        }

        MemoryConsolidationReport(
            duplicatesMerged = duplicatesMerged,
            outdatedUpdated = outdatedUpdated,
            conflictsMarked = conflictsMarked,
            episodicSummarized = episodicSummarized,
            expiredPruned = expiredPruned,
            skippedConfirmed = skippedConfirmed,
            summary = summary
        )
    }

    companion object {
        private const val DEFAULT_MAX_SCAN = 200

        private val oppositePairs = listOf(
            setOf("concise", "brief", "short") to setOf("detailed", "verbose", "long", "thorough"),
            setOf("bullets", "bullet", "list") to setOf("paragraph", "paragraphs", "prose"),
            setOf("kotlin") to setOf("java"),
            setOf("compose") to setOf("xml"),
            setOf("dark") to setOf("light"),
            setOf("metric", "celsius") to setOf("imperial", "fahrenheit"),
            setOf("24h", "24-hour") to setOf("12h", "12-hour"),
            setOf("confirm", "approval", "ask") to setOf("auto", "automatically", "silent")
        )

        private val digitsRegex = Regex("""\d+""")
        private val negativeMarkers = Regex("""(?i)\b(never|don't|do not|avoid|stop|no longer)\b""")
        private val positiveMarkers = Regex("""(?i)\b(always|prefer|use|enable|keep|want)\b""")

        fun areContradictory(a: MemoryRecord, b: MemoryRecord): Boolean {
            if (a.id == b.id) return false
            if (a.domain != b.domain &&
                !(a.domain == MemoryDomain.USER_PREFERENCE && b.domain == MemoryDomain.USER_PREFERENCE)
            ) {
                return false
            }
            if (!a.projectId.isNullOrBlank() && !b.projectId.isNullOrBlank() &&
                !a.projectId.equals(b.projectId, ignoreCase = true)
            ) {
                return false
            }

            val aText = "${a.title} ${a.content}".lowercase()
            val bText = "${b.title} ${b.content}".lowercase()
            val aTokens = MemoryRanker.extractKeywords(aText)
            val bTokens = MemoryRanker.extractKeywords(bText)

            // Pairwise mutually exclusive concepts on the same facet
            val facetConflict = oppositePairs.any { (left, right) ->
                val aLeft = aTokens.intersect(left).isNotEmpty()
                val aRight = aTokens.intersect(right).isNotEmpty()
                val bLeft = bTokens.intersect(left).isNotEmpty()
                val bRight = bTokens.intersect(right).isNotEmpty()
                (aLeft && bRight) || (aRight && bLeft)
            }
            if (facetConflict) return true

            // Same topic keywords with opposite polarity ("always X" vs "never X")
            val shared = aTokens.intersect(bTokens)
                .filterNot { it in setOf("always", "never", "prefer", "use", "response", "responses", "style", "mode") }
            if (shared.isNotEmpty()) {
                val aNeg = negativeMarkers.containsMatchIn(aText)
                val bNeg = negativeMarkers.containsMatchIn(bText)
                val aPos = positiveMarkers.containsMatchIn(aText)
                val bPos = positiveMarkers.containsMatchIn(bText)
                if ((aNeg && bPos && !bNeg) || (bNeg && aPos && !aNeg)) {
                    return true
                }
            }
            return false
        }
    }
}
