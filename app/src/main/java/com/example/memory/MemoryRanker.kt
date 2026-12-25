package com.example.memory

import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryDomain
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MemoryRetrievalMode
import com.example.domain.model.MemoryRetrievalQuery
import com.example.domain.model.RankedMemory

/**
 * Deterministic multi-signal relevance ranker using explicit keyword/phrase overlap,
 * tag & project matching, domain fit, confirmation/provenance weight, feedback history,
 * and bounded recency decay. Relevance takes precedence over raw recency.
 */
object MemoryRanker {

    private val stopWords = setOf(
        "the", "and", "for", "with", "that", "this", "from", "your", "have", "what",
        "make", "can", "you", "please", "into", "about", "all", "are", "was", "were",
        "will", "then", "than", "my", "me", "to", "of", "in", "on", "at", "a", "an",
        "is", "it", "be", "or", "as", "by", "we", "our", "use", "using", "do", "how",
        "should", "would", "could", "there", "their", "check", "help", "need", "want"
    )

    fun extractKeywords(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        return text.lowercase()
            .split(Regex("""[^a-z0-9]+"""))
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 && it !in stopWords }
            .toSet()
    }

    fun jaccardSimilarity(a: String, b: String): Double {
        val ta = extractKeywords(a)
        val tb = extractKeywords(b)
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val union = ta.union(tb).size
        if (union == 0) return 0.0
        return ta.intersect(tb).size.toDouble() / union.toDouble()
    }

    fun score(
        record: MemoryRecord,
        query: MemoryRetrievalQuery,
        allowPinnedGlobalPreferences: Boolean = false
    ): RankedMemory? {
        val queryTokens = extractKeywords(query.queryText)
        val titleTokens = extractKeywords(record.title)
        val contentTokens = extractKeywords(record.content)
        val tagTokens = record.tags.flatMap { extractKeywords(it) }.toSet()
        val projectTokens = record.projectId?.let { extractKeywords(it) }.orEmpty()

        val titleMatches = queryTokens.intersect(titleTokens)
        val tagMatches = queryTokens.intersect(tagTokens + projectTokens)
        val contentMatches = queryTokens.intersect(contentTokens)
        val allMatches = titleMatches + tagMatches + contentMatches

        val projectMatch = !query.projectId.isNullOrBlank() &&
            record.projectId.equals(query.projectId, ignoreCase = true)

        val keywordScore = (titleMatches.size * 3.2) +
            (tagMatches.size * 2.6) +
            (contentMatches.size * 1.8) +
            (if (projectMatch) 4.5 else 0.0)

        val isGlobalConfirmedPreference = allowPinnedGlobalPreferences &&
            record.confirmationStatus == MemoryConfirmationStatus.CONFIRMED &&
            record.domain == MemoryDomain.USER_PREFERENCE &&
            (record.isPinned || record.category == MemoryCategory.PREFERENCE || record.category == MemoryCategory.CONSTRAINT) &&
            record.confidence >= 0.85f

        if (keywordScore <= 0.0 && !isGlobalConfirmedPreference) {
            return null
        }

        val domainWeight = when (query.mode) {
            MemoryRetrievalMode.CHAT -> when (record.domain) {
                MemoryDomain.USER_PREFERENCE -> 1.8
                MemoryDomain.PROJECT -> 1.5
                MemoryDomain.KNOWLEDGE -> 1.1
                MemoryDomain.EPISODIC -> 0.8
            }
            MemoryRetrievalMode.PLANNING -> when (record.domain) {
                MemoryDomain.EPISODIC -> 2.1
                MemoryDomain.PROJECT -> 1.7
                MemoryDomain.USER_PREFERENCE -> 1.5
                MemoryDomain.KNOWLEDGE -> 1.2
            }
            MemoryRetrievalMode.REPLANNING -> when (record.domain) {
                MemoryDomain.EPISODIC -> 2.8
                MemoryDomain.PROJECT -> 1.6
                MemoryDomain.USER_PREFERENCE -> 1.2
                MemoryDomain.KNOWLEDGE -> 1.0
            }
            MemoryRetrievalMode.GENERAL -> 1.0
        }

        val provenanceWeight = when (record.provenance) {
            MemoryProvenance.EXPLICIT_USER_STATEMENT -> 2.4
            MemoryProvenance.USER_CONFIRMED_PREFERENCE -> 2.2
            MemoryProvenance.VERIFIED_TASK_EXPERIENCE -> 1.8
            MemoryProvenance.CONSOLIDATED_SUMMARY -> 1.5
            MemoryProvenance.OBSERVED_PATTERN -> 0.4
            MemoryProvenance.AI_SUGGESTED_UNCONFIRMED -> -0.6
            MemoryProvenance.DEMO_SEED -> -5.0
        }

        val confirmationWeight = when (record.confirmationStatus) {
            MemoryConfirmationStatus.CONFIRMED -> 2.0
            MemoryConfirmationStatus.SUGGESTED -> -1.4
            MemoryConfirmationStatus.REJECTED -> -100.0
        }

        val pinnedBoost = if (record.isPinned) 1.5 else 0.0
        val confidenceBoost = record.confidence.toDouble() * 1.4 * record.relevanceWeight.toDouble()
        val feedbackBoost = (record.positiveFeedbackCount * 0.7) - (record.negativeFeedbackCount * 1.1)

        val ageMs = (query.nowMillis - record.updatedAt).coerceAtLeast(0L)
        val ageDays = ageMs.toDouble() / (1000.0 * 60.0 * 60.0 * 24.0)
        // Bounded to 0..0.9 so recent noise never outranks a strongly relevant older fact.
        val recencyTieBreaker = 0.9 / (1.0 + (ageDays / 14.0))

        val totalScore = keywordScore +
            (if (keywordScore > 0.0) domainWeight else 0.5) +
            provenanceWeight +
            confirmationWeight +
            pinnedBoost +
            confidenceBoost +
            feedbackBoost +
            recencyTieBreaker

        val reason = buildList {
            if (allMatches.isNotEmpty()) add("matched: ${allMatches.take(4).joinToString(", ")}")
            if (projectMatch) add("project match")
            if (isGlobalConfirmedPreference && allMatches.isEmpty()) add("confirmed user preference")
            if (record.isPinned) add("pinned")
        }.joinToString(" • ").ifBlank { record.category.label }

        return RankedMemory(
            record = record,
            score = totalScore,
            matchedTerms = allMatches,
            reason = reason
        )
    }
}
