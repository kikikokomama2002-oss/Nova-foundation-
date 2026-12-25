package com.example.domain.model

import java.security.MessageDigest

/**
 * High-level logical memory domains so retrieval, retention, and privacy policies
 * can treat preferences, project context, episodic task lessons, and general knowledge distinctly.
 */
enum class MemoryDomain(val label: String) {
    USER_PREFERENCE("User Preferences"),
    PROJECT("Project Memory"),
    EPISODIC("Episodic Memory"),
    KNOWLEDGE("Knowledge Memory")
}

/**
 * Storage categories preserved from Phase 1 while adding dedicated Phase 5 categories.
 */
enum class MemoryCategory(val label: String, val domain: MemoryDomain) {
    PREFERENCE("Preference", MemoryDomain.USER_PREFERENCE),
    PROFILE("Profile", MemoryDomain.USER_PREFERENCE),
    WORKFLOW("Workflow", MemoryDomain.PROJECT),
    CONSTRAINT("Constraint", MemoryDomain.USER_PREFERENCE),
    DEVICE("Device", MemoryDomain.KNOWLEDGE),
    PROJECT("Project", MemoryDomain.PROJECT),
    EPISODIC("Episodic", MemoryDomain.EPISODIC),
    KNOWLEDGE("Knowledge", MemoryDomain.KNOWLEDGE);

    companion object {
        fun fromStorageName(raw: String?): MemoryCategory {
            if (raw.isNullOrBlank()) return PREFERENCE
            return entries.find { it.name.equals(raw.trim(), ignoreCase = true) } ?: PREFERENCE
        }
    }
}

/**
 * Distinguishes confirmed user facts from inferred suggestions and verified execution lessons.
 */
enum class MemoryProvenance(val label: String) {
    EXPLICIT_USER_STATEMENT("User Stated"),
    USER_CONFIRMED_PREFERENCE("User Confirmed"),
    OBSERVED_PATTERN("Observed Pattern"),
    AI_SUGGESTED_UNCONFIRMED("AI Suggested"),
    VERIFIED_TASK_EXPERIENCE("Verified Experience"),
    CONSOLIDATED_SUMMARY("Consolidated Summary"),
    DEMO_SEED("Demo Seed");

    companion object {
        fun fromStorageName(raw: String?): MemoryProvenance =
            entries.find { it.name.equals(raw?.trim(), ignoreCase = true) } ?: EXPLICIT_USER_STATEMENT
    }
}

enum class MemoryConfirmationStatus(val label: String) {
    CONFIRMED("Confirmed"),
    SUGGESTED("Suggested"),
    REJECTED("Rejected");

    companion object {
        fun fromStorageName(raw: String?): MemoryConfirmationStatus =
            entries.find { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CONFIRMED
    }
}

/**
 * Controls whether a memory record may be summarized into AI provider prompts.
 */
enum class MemoryPrivacyLevel(val label: String) {
    STANDARD("Prompt Eligible"),
    PROJECT_SCOPED("Project Scoped"),
    RESTRICTED_LOCAL_ONLY("Local Only (Never Sent to Cloud AI)");

    companion object {
        fun fromStorageName(raw: String?): MemoryPrivacyLevel =
            entries.find { it.name.equals(raw?.trim(), ignoreCase = true) } ?: STANDARD
    }
}

enum class MemoryFeedbackType {
    CONFIRM,
    REJECT,
    CORRECT,
    HELPFUL,
    NOT_HELPFUL
}

data class MemoryRecord(
    val id: String,
    val title: String,
    val content: String,
    val category: MemoryCategory,
    val createdAt: Long,
    val updatedAt: Long,
    val isPinned: Boolean = false,
    val isDemoData: Boolean = false,
    val provenance: MemoryProvenance = if (isDemoData) MemoryProvenance.DEMO_SEED else MemoryProvenance.EXPLICIT_USER_STATEMENT,
    val confirmationStatus: MemoryConfirmationStatus = MemoryConfirmationStatus.CONFIRMED,
    val privacyLevel: MemoryPrivacyLevel = MemoryPrivacyLevel.STANDARD,
    val confidence: Float = 0.95f,
    val relevanceWeight: Float = 1.0f,
    val tags: List<String> = emptyList(),
    val projectId: String? = null,
    val sourceConversationId: String? = null,
    val sourceTaskId: String? = null,
    val sourceSummary: String? = null,
    val accessCount: Int = 0,
    val lastAccessedAt: Long? = null,
    val positiveFeedbackCount: Int = 0,
    val negativeFeedbackCount: Int = 0,
    val expiresAt: Long? = null,
    val conflictGroupId: String? = null,
    val conflictingMemoryIds: List<String> = emptyList(),
    val mergedFromIds: List<String> = emptyList(),
    val isConsolidated: Boolean = false,
    val contentHash: String = computeSignatureHash(category, title, content)
) {
    val domain: MemoryDomain get() = category.domain

    val isActiveForRetrieval: Boolean
        get() = !isDemoData && confirmationStatus != MemoryConfirmationStatus.REJECTED

    val isConfirmedByUserOrEvidence: Boolean
        get() = confirmationStatus == MemoryConfirmationStatus.CONFIRMED &&
            provenance in setOf(
                MemoryProvenance.EXPLICIT_USER_STATEMENT,
                MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                MemoryProvenance.VERIFIED_TASK_EXPERIENCE,
                MemoryProvenance.CONSOLIDATED_SUMMARY
            )

    companion object {
        fun computeSignatureHash(category: MemoryCategory, title: String, content: String): String {
            val normalized = "${category.domain.name}|${normalizeText(title)}|${normalizeText(content)}"
            val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(32)
        }

        fun computeContentSignature(title: String, content: String): String {
            val normalized = "${normalizeText(title)}|${normalizeText(content)}"
            val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(32)
        }

        fun normalizeText(raw: String): String =
            raw.lowercase()
                .replace(Regex("""[^a-z0-9\s]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
    }
}

enum class MemoryRetrievalMode {
    CHAT,
    PLANNING,
    REPLANNING,
    GENERAL
}

data class MemoryRetrievalQuery(
    val queryText: String,
    val projectId: String? = null,
    val conversationId: String? = null,
    val mode: MemoryRetrievalMode = MemoryRetrievalMode.GENERAL,
    val allowedDomains: Set<MemoryDomain> = MemoryDomain.entries.toSet(),
    val includeSuggested: Boolean = false,
    val includeRestrictedLocal: Boolean = false,
    val maxResults: Int = 6,
    val maxChars: Int = 1_400,
    val nowMillis: Long = System.currentTimeMillis()
)

data class RankedMemory(
    val record: MemoryRecord,
    val score: Double,
    val matchedTerms: Set<String>,
    val reason: String
)

data class MemoryConflictGroup(
    val conflictGroupId: String,
    val records: List<MemoryRecord>,
    val reason: String
)

data class MemoryContextPackage(
    val selectedMemories: List<RankedMemory> = emptyList(),
    val unresolvedConflicts: List<MemoryConflictGroup> = emptyList(),
    val formattedPromptContext: String = "",
    val totalCandidatesEvaluated: Int = 0,
    val excludedPrivacyCount: Int = 0,
    val excludedUnconfirmedCount: Int = 0,
    val truncatedByBudget: Boolean = false
)

data class RejectedMemorySignature(
    val signatureHash: String,
    val normalizedText: String,
    val category: MemoryCategory,
    val reason: String? = null,
    val rejectedAt: Long
)

data class MemoryConsolidationReport(
    val duplicatesMerged: Int = 0,
    val outdatedUpdated: Int = 0,
    val conflictsMarked: Int = 0,
    val episodicSummarized: Int = 0,
    val expiredPruned: Int = 0,
    val skippedConfirmed: Int = 0,
    val summary: String = "No consolidation changes needed."
)

data class MemoryExtractionResult(
    val savedRecords: List<MemoryRecord> = emptyList(),
    val suggestedRecords: List<MemoryRecord> = emptyList(),
    val updatedRecords: List<MemoryRecord> = emptyList(),
    val conflictsDetected: Int = 0,
    val skippedSecrets: Int = 0,
    val skippedDuplicates: Int = 0,
    val skippedRejected: Int = 0,
    val summary: String = "No new memories extracted."
)
