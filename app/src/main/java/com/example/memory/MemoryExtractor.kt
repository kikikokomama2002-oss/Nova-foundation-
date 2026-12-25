package com.example.memory

import com.example.ai.AiProviderFactory
import com.example.domain.model.AgentPlanStep
import com.example.domain.model.AgentRun
import com.example.domain.model.AgentStepStatus
import com.example.domain.model.AgentTaskState
import com.example.domain.model.AgentVerificationReport
import com.example.domain.model.AgentVerificationStatus
import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiStreamEvent
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.MemoryCategory
import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryExtractionResult
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryProvenance
import com.example.domain.model.MemoryRecord
import com.example.domain.model.RejectedMemorySignature
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Extracts high-signal long-term memories from conversation turns and verified agent runs.
 * Rejects secrets, avoids storing ephemeral chit-chat, respects rejected-suggestion hashes,
 * and tolerates offline / AI provider errors safely.
 */
class MemoryExtractor(
    private val providerFactory: AiProviderFactory? = null,
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {

    data class ExtractionCandidate(
        val title: String,
        val content: String,
        val category: MemoryCategory,
        val provenance: MemoryProvenance,
        val confirmationStatus: MemoryConfirmationStatus,
        val confidence: Float,
        val tags: List<String> = emptyList(),
        val projectId: String? = null,
        val isCorrection: Boolean = false
    )

    suspend fun extractFromConversationTurn(
        userMessage: String,
        assistantMessage: String?,
        conversationId: String?,
        projectId: String? = null,
        aiConfig: AiProviderConfig? = null,
        apiKey: String? = null,
        existingMemories: List<MemoryRecord>,
        rejectedSignatures: List<RejectedMemorySignature>,
        useAiExtraction: Boolean = false
    ): ExtractionOutcome {
        val trimmedUser = userMessage.trim()
        if (trimmedUser.length < 10) {
            return ExtractionOutcome(result = MemoryExtractionResult(summary = "Turn too brief to extract memory."))
        }

        if (MemoryPrivacyGuard.containsSensitiveSecret(trimmedUser)) {
            return ExtractionOutcome(
                result = MemoryExtractionResult(
                    skippedSecrets = 1,
                    summary = "Skipped extraction because message contained credential or sensitive secret patterns."
                )
            )
        }

        val candidates = mutableListOf<ExtractionCandidate>()
        candidates.addAll(extractDeterministicCandidates(trimmedUser, projectId))

        // Optional AI-assisted extraction for subtle implicit preferences; any failure is strictly non-fatal.
        if (useAiExtraction &&
            candidates.isEmpty() &&
            providerFactory != null &&
            aiConfig != null &&
            aiConfig.providerType.supportsDirectApiKey &&
            !apiKey.isNullOrBlank()
        ) {
            candidates.addAll(
                extractWithAiProviderSafe(
                    userMessage = trimmedUser,
                    assistantMessage = assistantMessage,
                    conversationId = conversationId ?: "mem_extract",
                    aiConfig = aiConfig,
                    apiKey = apiKey,
                    projectId = projectId
                )
            )
        }

        if (candidates.isEmpty()) {
            return ExtractionOutcome(result = MemoryExtractionResult(summary = "No durable memory candidate found."))
        }

        return materializeCandidates(
            candidates = candidates,
            existingMemories = existingMemories,
            rejectedSignatures = rejectedSignatures,
            sourceConversationId = conversationId,
            sourceTaskId = null
        )
    }

    fun extractFromVerifiedAgentRun(
        run: AgentRun,
        steps: List<AgentPlanStep>,
        verification: AgentVerificationReport,
        existingMemories: List<MemoryRecord>,
        rejectedSignatures: List<RejectedMemorySignature>,
        events: List<com.example.domain.model.AgentEventRecord> = emptyList()
    ): ExtractionOutcome {
        if (!run.state.isTerminal) {
            return ExtractionOutcome(result = MemoryExtractionResult(summary = "Agent run not terminal yet."))
        }

        val completedSteps = steps.filter {
            it.status == AgentStepStatus.COMPLETED &&
                (!it.resultSummary.isNullOrBlank() || it.resultEvidence.isNotEmpty())
        }
        val failedSteps = steps.filter { it.status == AgentStepStatus.FAILED }
        val failedEvents = events.filter { it.eventType == "STEP_FAILED" }

        if (completedSteps.isEmpty() && failedSteps.isEmpty() && failedEvents.isEmpty()) {
            return ExtractionOutcome(result = MemoryExtractionResult(summary = "No verified step evidence to store."))
        }

        val candidates = mutableListOf<ExtractionCandidate>()
        val goalTags = MemoryRanker.extractKeywords(run.goal).take(4)

        // Capture verified recovery / failure lessons so NOVA avoids repeating broken steps,
        // including failures recorded before a replan replaced the broken step.
        if (failedSteps.isNotEmpty() || failedEvents.isNotEmpty()) {
            val stepFailureTexts = failedSteps.take(2).map { step ->
                val cat = step.errorCategory?.label ?: "Error"
                val reason = MemoryPrivacyGuard.redact(step.errorDetail ?: "failed").take(90)
                "${step.toolId} failed ($cat: $reason)"
            }
            val eventFailureTexts = if (stepFailureTexts.isNotEmpty()) emptyList() else {
                failedEvents.take(2).map { evt ->
                    val detail = evt.detail?.let { ": ${MemoryPrivacyGuard.redact(it).take(70)}" }.orEmpty()
                    "${MemoryPrivacyGuard.redact(evt.message)}$detail"
                }
            }
            val failedDetail = (stepFailureTexts + eventFailureTexts).joinToString("; ")
            val recoveryNote = if (run.state == AgentTaskState.COMPLETED && completedSteps.isNotEmpty()) {
                val recoveredTools = completedSteps.map { it.toolId }.distinct().joinToString(", ")
                " Recovered via [$recoveredTools]."
            } else ""
            val failedToolTags = failedSteps.map { it.toolId } + failedEvents.mapNotNull { evt ->
                evt.message.substringBefore(" failed", "").trim().takeIf { it.isNotBlank() }
            }

            candidates.add(
                ExtractionCandidate(
                    title = "Task Lesson: ${run.goal.take(48)}",
                    content = "Verified outcome (${run.state.label}): $failedDetail.$recoveryNote",
                    category = MemoryCategory.EPISODIC,
                    provenance = MemoryProvenance.VERIFIED_TASK_EXPERIENCE,
                    confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                    confidence = if (verification.status == AgentVerificationStatus.VERIFIED_SUCCESS) 0.90f else 0.84f,
                    tags = (goalTags + failedToolTags).distinct()
                )
            )
        } else if (verification.status == AgentVerificationStatus.VERIFIED_SUCCESS && completedSteps.isNotEmpty()) {
            val toolsUsed = completedSteps.map { it.toolId }.distinct().joinToString(", ")
            val stepSummary = completedSteps.take(3).joinToString("; ") {
                "${it.toolId}: ${MemoryPrivacyGuard.redact(it.resultSummary.orEmpty()).take(70)}"
            }
            candidates.add(
                ExtractionCandidate(
                    title = "Verified Workflow: ${run.goal.take(48)}",
                    content = "Succeeded using [$toolsUsed]. Evidence: $stepSummary",
                    category = MemoryCategory.EPISODIC,
                    provenance = MemoryProvenance.VERIFIED_TASK_EXPERIENCE,
                    confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                    confidence = 0.88f,
                    tags = (goalTags + completedSteps.map { it.toolId }).distinct()
                )
            )
        }

        val now = clockFn()
        val outcome = materializeCandidates(
            candidates = candidates,
            existingMemories = existingMemories,
            rejectedSignatures = rejectedSignatures,
            sourceConversationId = run.sourceConversationId,
            sourceTaskId = run.id
        )
        // Attach 60-day TTL on non-pinned episodic experiences so they age naturally.
        val ttlMs = 60L * 24 * 60 * 60 * 1000L
        val withTtl = outcome.toUpsert.map {
            if (it.category == MemoryCategory.EPISODIC && !it.isPinned && it.expiresAt == null) {
                it.copy(expiresAt = now + ttlMs)
            } else it
        }
        return outcome.copy(
            toUpsert = withTtl,
            result = outcome.result.copy(savedRecords = withTtl)
        )
    }

    internal fun extractDeterministicCandidates(
        userMessage: String,
        projectId: String?
    ): List<ExtractionCandidate> {
        val text = userMessage.trim()
        val lower = text.lowercase()
        val results = mutableListOf<ExtractionCandidate>()

        val isCorrection = CORRECTION_PREFIX.containsMatchIn(lower)
        val explicitRemember = EXPLICIT_REMEMBER_PREFIX.containsMatchIn(lower)

        val inferredProject = projectId ?: extractProjectName(text)
        val tags = MemoryRanker.extractKeywords(text).take(5)

        when {
            isCorrection -> {
                val cleaned = CORRECTION_PREFIX.replace(text, "").trim().ifBlank { text }
                if (cleaned.length >= 6) {
                    val cat = inferCategory(cleaned, inferredProject)
                    results.add(
                        ExtractionCandidate(
                            title = buildTitle("Updated", cleaned),
                            content = cleaned,
                            category = cat,
                            provenance = MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                            confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                            confidence = 0.94f,
                            tags = tags,
                            projectId = inferredProject,
                            isCorrection = true
                        )
                    )
                }
            }

            explicitRemember -> {
                val cleaned = EXPLICIT_REMEMBER_PREFIX.replace(text, "").trim().ifBlank { text }
                if (cleaned.length >= 6) {
                    val cat = inferCategory(cleaned, inferredProject)
                    results.add(
                        ExtractionCandidate(
                            title = buildTitle(cat.label, cleaned),
                            content = cleaned,
                            category = cat,
                            provenance = MemoryProvenance.EXPLICIT_USER_STATEMENT,
                            confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                            confidence = 0.96f,
                            tags = tags,
                            projectId = inferredProject
                        )
                    )
                }
            }

            DIRECTIVE_PATTERN.containsMatchIn(lower) -> {
                val cat = inferCategory(text, inferredProject)
                results.add(
                    ExtractionCandidate(
                        title = buildTitle(cat.label, text),
                        content = text,
                        category = cat,
                        provenance = MemoryProvenance.EXPLICIT_USER_STATEMENT,
                        confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                        confidence = 0.90f,
                        tags = tags,
                        projectId = inferredProject
                    )
                )
            }

            PROJECT_FACT_PATTERN.containsMatchIn(lower) -> {
                results.add(
                    ExtractionCandidate(
                        title = buildTitle(inferredProject ?: "Project", text),
                        content = text,
                        category = MemoryCategory.PROJECT,
                        provenance = MemoryProvenance.EXPLICIT_USER_STATEMENT,
                        confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                        confidence = 0.88f,
                        tags = tags,
                        projectId = inferredProject
                    )
                )
            }
        }
        return results
    }

    private suspend fun extractWithAiProviderSafe(
        userMessage: String,
        assistantMessage: String?,
        conversationId: String,
        aiConfig: AiProviderConfig,
        apiKey: String,
        projectId: String?
    ): List<ExtractionCandidate> {
        val factory = providerFactory ?: return emptyList()
        return runCatching {
            withTimeoutOrNull(8_000L) {
                val provider = factory.getProvider(aiConfig.providerType)
                val prompt = buildString {
                    appendLine("Extract durable user preferences, project decisions, or constraints from this turn.")
                    appendLine("Skip trivial greetings, one-off questions, and ANY passwords/keys/secrets.")
                    appendLine("Return ONLY a JSON array of objects: [{\"title\":\"...\",\"content\":\"...\",\"category\":\"PREFERENCE|PROJECT|CONSTRAINT|KNOWLEDGE\",\"confidence\":0.7}]. Return [] if none.")
                    appendLine("User: ${MemoryPrivacyGuard.redact(userMessage).take(400)}")
                    if (!assistantMessage.isNullOrBlank()) {
                        appendLine("Assistant: ${MemoryPrivacyGuard.redact(assistantMessage).take(250)}")
                    }
                }
                val event = provider.completeChat(
                    config = aiConfig.copy(
                        streamingEnabled = false,
                        maxOutputTokens = 300,
                        systemPrompt = "Extract concise long-term memory JSON only."
                    ),
                    apiKey = apiKey,
                    messages = listOf(
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            conversationId = conversationId,
                            role = ChatRole.USER,
                            content = prompt,
                            timestamp = clockFn()
                        )
                    )
                )
                if (event is AiStreamEvent.Completed) {
                    parseAiExtractionJson(event.fullText, projectId)
                } else {
                    emptyList()
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    internal fun parseAiExtractionJson(raw: String, projectId: String?): List<ExtractionCandidate> {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('[')
        val end = trimmed.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()

        return runCatching {
            val arr = JSONArray(trimmed.substring(start, end + 1))
            buildList {
                for (i in 0 until minOf(arr.length(), 3)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title", "").trim()
                    val content = obj.optString("content", "").trim()
                    if (title.isBlank() || content.isBlank()) continue
                    if (MemoryPrivacyGuard.containsSensitiveSecret(title) ||
                        MemoryPrivacyGuard.containsSensitiveSecret(content)
                    ) continue
                    val cat = MemoryCategory.fromStorageName(obj.optString("category", "PREFERENCE"))
                    val conf = obj.optDouble("confidence", 0.68).toFloat().coerceIn(0.4f, 0.78f)
                    add(
                        ExtractionCandidate(
                            title = title.take(80),
                            content = content.take(300),
                            category = cat,
                            // AI-inferred items start unconfirmed until user confirms them.
                            provenance = MemoryProvenance.AI_SUGGESTED_UNCONFIRMED,
                            confirmationStatus = MemoryConfirmationStatus.SUGGESTED,
                            confidence = conf,
                            tags = MemoryRanker.extractKeywords("$title $content").take(4),
                            projectId = projectId
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun materializeCandidates(
        candidates: List<ExtractionCandidate>,
        existingMemories: List<MemoryRecord>,
        rejectedSignatures: List<RejectedMemorySignature>,
        sourceConversationId: String?,
        sourceTaskId: String?
    ): ExtractionOutcome {
        val now = clockFn()
        val activeExisting = existingMemories.filter { !it.isDemoData }.toMutableList()
        val toUpsert = mutableListOf<MemoryRecord>()
        val toDeleteIds = mutableListOf<String>()
        val saved = mutableListOf<MemoryRecord>()
        val suggested = mutableListOf<MemoryRecord>()
        val updated = mutableListOf<MemoryRecord>()
        var skippedSecrets = 0
        var skippedDuplicates = 0
        var skippedRejected = 0
        var conflictsDetected = 0

        val rejectedHashes = rejectedSignatures.map { it.signatureHash }.toSet()

        for (candidate in candidates) {
            val sanitized = MemoryPrivacyGuard.sanitizeForStorage(candidate.title, candidate.content)
            if (sanitized == null) {
                skippedSecrets++
                continue
            }
            val (safeTitle, safeContent) = sanitized
            val contentSig = MemoryRecord.computeContentSignature(safeTitle, safeContent)
            val categoryHash = MemoryRecord.computeSignatureHash(candidate.category, safeTitle, safeContent)

            // Do not silently reintroduce a previously rejected suggestion.
            val matchesRejected = contentSig in rejectedHashes || rejectedSignatures.any {
                MemoryRanker.jaccardSimilarity(it.normalizedText, MemoryRecord.normalizeText("$safeTitle $safeContent")) >= 0.85
            }
            if (matchesRejected && candidate.provenance != MemoryProvenance.EXPLICIT_USER_STATEMENT && !candidate.isCorrection) {
                skippedRejected++
                continue
            }

            // Check duplicate against active records.
            val duplicate = activeExisting.find { existing ->
                existing.domain == candidate.category.domain &&
                    (existing.contentHash == categoryHash ||
                        MemoryRanker.jaccardSimilarity("${existing.title} ${existing.content}", "$safeTitle $safeContent") >= 0.80)
            }
            if (duplicate != null && !candidate.isCorrection) {
                // Refresh timestamp & confidence if confirmed; otherwise skip duplicate.
                if (candidate.confirmationStatus == MemoryConfirmationStatus.CONFIRMED &&
                    duplicate.confirmationStatus == MemoryConfirmationStatus.SUGGESTED
                ) {
                    val promoted = duplicate.copy(
                        confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                        provenance = MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                        confidence = maxOf(duplicate.confidence, candidate.confidence),
                        updatedAt = now
                    )
                    toUpsert.add(promoted)
                    updated.add(promoted)
                } else {
                    skippedDuplicates++
                }
                continue
            }

            val newRecord = MemoryRecord(
                id = UUID.randomUUID().toString(),
                title = safeTitle,
                content = safeContent,
                category = candidate.category,
                createdAt = now,
                updatedAt = now,
                isPinned = false,
                isDemoData = false,
                provenance = candidate.provenance,
                confirmationStatus = candidate.confirmationStatus,
                privacyLevel = MemoryPrivacyLevel.STANDARD,
                confidence = candidate.confidence,
                tags = candidate.tags,
                projectId = candidate.projectId,
                sourceConversationId = sourceConversationId,
                sourceTaskId = sourceTaskId,
                sourceSummary = sourceConversationId?.let { "Conversation turn" } ?: sourceTaskId?.let { "Agent run $it" },
                contentHash = categoryHash
            )

            // Handle contradictions against existing active memories.
            val contradicting = activeExisting.filter { MemoryConsolidator.areContradictory(it, newRecord) }
            if (contradicting.isNotEmpty()) {
                val inferredToReplace = contradicting.filter { !it.isConfirmedByUserOrEvidence }
                inferredToReplace.forEach { stale ->
                    toDeleteIds.add(stale.id)
                    activeExisting.removeAll { it.id == stale.id }
                }

                val confirmedConflicts = contradicting.filter { it.isConfirmedByUserOrEvidence }
                if (confirmedConflicts.isNotEmpty()) {
                    if (candidate.isCorrection) {
                        // Explicit user correction supersedes stale confirmed record cleanly on the same facet.
                        val target = confirmedConflicts.first()
                        val replaced = target.copy(
                            title = safeTitle,
                            content = safeContent,
                            provenance = MemoryProvenance.USER_CONFIRMED_PREFERENCE,
                            confirmationStatus = MemoryConfirmationStatus.CONFIRMED,
                            confidence = 0.95f,
                            tags = (target.tags + candidate.tags).distinct(),
                            contentHash = categoryHash,
                            conflictGroupId = null,
                            conflictingMemoryIds = emptyList(),
                            updatedAt = now
                        )
                        toUpsert.add(replaced)
                        updated.add(replaced)
                        activeExisting.replaceAll { if (it.id == replaced.id) replaced else it }
                        continue
                    } else {
                        // Preserve existing confirmed memory and flag conflict for user review.
                        val groupId = confirmedConflicts.firstNotNullOfOrNull { it.conflictGroupId }
                            ?: "conflict_${newRecord.id.take(8)}"
                        val flaggedNew = newRecord.copy(
                            conflictGroupId = groupId,
                            conflictingMemoryIds = confirmedConflicts.map { it.id }
                        )
                        confirmedConflicts.forEach { existingConf ->
                            val updatedConf = existingConf.copy(
                                conflictGroupId = groupId,
                                conflictingMemoryIds = (existingConf.conflictingMemoryIds + flaggedNew.id).distinct()
                            )
                            toUpsert.add(updatedConf)
                        }
                        toUpsert.add(flaggedNew)
                        saved.add(flaggedNew)
                        activeExisting.add(flaggedNew)
                        conflictsDetected++
                        continue
                    }
                }
            }

            toUpsert.add(newRecord)
            activeExisting.add(newRecord)
            if (newRecord.confirmationStatus == MemoryConfirmationStatus.SUGGESTED) {
                suggested.add(newRecord)
            } else {
                saved.add(newRecord)
            }
        }

        val summary = buildString {
            val parts = buildList {
                if (saved.isNotEmpty()) add("${saved.size} saved")
                if (suggested.isNotEmpty()) add("${suggested.size} suggested")
                if (updated.isNotEmpty()) add("${updated.size} updated")
                if (conflictsDetected > 0) add("$conflictsDetected conflict(s)")
                if (skippedSecrets > 0) add("$skippedSecrets secret(s) blocked")
                if (skippedDuplicates > 0) add("$skippedDuplicates duplicate(s) skipped")
                if (skippedRejected > 0) add("$skippedRejected previously rejected")
            }
            append(if (parts.isEmpty()) "No changes." else parts.joinToString(", "))
        }

        return ExtractionOutcome(
            toUpsert = toUpsert,
            toDeleteIds = toDeleteIds,
            result = MemoryExtractionResult(
                savedRecords = saved,
                suggestedRecords = suggested,
                updatedRecords = updated,
                conflictsDetected = conflictsDetected,
                skippedSecrets = skippedSecrets,
                skippedDuplicates = skippedDuplicates,
                skippedRejected = skippedRejected,
                summary = summary
            )
        )
    }

    private fun inferCategory(text: String, projectId: String?): MemoryCategory {
        val lower = text.lowercase()
        return when {
            !projectId.isNullOrBlank() || PROJECT_HINT.containsMatchIn(lower) -> MemoryCategory.PROJECT
            CONSTRAINT_HINT.containsMatchIn(lower) -> MemoryCategory.CONSTRAINT
            DEVICE_HINT.containsMatchIn(lower) -> MemoryCategory.DEVICE
            else -> MemoryCategory.PREFERENCE
        }
    }

    private fun extractProjectName(text: String): String? {
        val m = PROJECT_NAME_REGEX.find(text) ?: return null
        return m.groupValues.getOrNull(1)?.trim()?.take(40)?.ifBlank { null }
    }

    private fun buildTitle(prefix: String, content: String): String {
        val words = content.trim()
            .replace(Regex("""\s+"""), " ")
            .split(" ")
            .take(6)
            .joinToString(" ")
        return "$prefix: $words".take(64)
    }

    data class ExtractionOutcome(
        val toUpsert: List<MemoryRecord> = emptyList(),
        val toDeleteIds: List<String> = emptyList(),
        val result: MemoryExtractionResult = MemoryExtractionResult()
    )

    companion object {
        private val EXPLICIT_REMEMBER_PREFIX = Regex(
            """(?i)^(please\s+)?(remember\s+that|remember:|save\s+(this\s+)?(preference|memory|note)\s*:?|note\s+that)\s+"""
        )
        private val CORRECTION_PREFIX = Regex(
            """(?i)^(actually[,]?|correction:|no[,]?\s+i\s+prefer|from\s+now\s+on[,]?\s+switch\s+to|instead\s+of\s+[^,]+,)\s*"""
        )
        private val DIRECTIVE_PATTERN = Regex(
            """(?i)\b(i\s+prefer|always\s+respond|always\s+use|never\s+use|from\s+now\s+on|don't\s+ever|do\s+not\s+ever|keep\s+answers?\s+(concise|brief|short|detailed))\b"""
        )
        private val PROJECT_FACT_PATTERN = Regex(
            """(?i)\b(for\s+project\s+[a-z0-9_\-]+|our\s+project\s+uses|tech\s+stack\s+is|project\s+constraint|deadline\s+is|we\s+are\s+building)\b"""
        )
        private val PROJECT_HINT = Regex("""(?i)\b(project|repo|codebase|sprint|milestone|kotlin|compose|architecture|stack|workflow)\b""")
        private val CONSTRAINT_HINT = Regex("""(?i)\b(never|must\s+not|constraint|forbid|approval|restricted|require)\b""")
        private val DEVICE_HINT = Regex("""(?i)\b(galaxy|samsung|pixel|android|one\s*ui|battery|device|phone)\b""")
        private val PROJECT_NAME_REGEX = Regex("""(?i)\bproject\s+([a-z0-9][a-z0-9_\-]{1,30})""")
    }
}
