package com.example.memory

import com.example.domain.model.MemoryConfirmationStatus
import com.example.domain.model.MemoryPrivacyLevel
import com.example.domain.model.MemoryRecord
import com.example.domain.model.MemoryRetrievalQuery
import com.example.security.SecretRedactor

/**
 * Enforces privacy, secret-exclusion, and local-only memory boundaries.
 * Never allows API keys, tokens, passwords, passcodes, or restricted-local memories
 * to leak into long-term storage or external AI prompts.
 */
object MemoryPrivacyGuard {

    private val credentialPatterns = listOf(
        Regex("""\bsk-ant-[A-Za-z0-9_\-]{8,}\b"""),
        Regex("""\bsk-[A-Za-z0-9_\-]{10,}\b"""),
        Regex("""\bAIza[0-9A-Za-z_\-]{12,}\b"""),
        Regex("""\bghp_[A-Za-z0-9]{12,}\b"""),
        Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{8,}"""),
        Regex("""(?i)(x-api-key|x-goog-api-key|authorization)\s*[:=]\s*\S+"""),
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        Regex("""(?i)\b(my\s+)?(api[\s_\-]?key|password|passphrase|secret[\s_\-]?key|access[\s_\-]?token|refresh[\s_\-]?token|private[\s_\-]?key|pin\s+code|otp|cvv|ssn)\s*(is|=|:)\s*\S+"""),
        Regex("""(?i)\b(password|secret|token|api[\s_\-]?key)\b.{0,12}\b[A-Za-z0-9_\-]{8,}\b""")
    )

    private val creditCardLikePattern = Regex("""\b(?:\d[ -]*?){13,19}\b""")

    fun containsSensitiveSecret(text: String): Boolean {
        if (text.isBlank()) return false
        if (credentialPatterns.any { it.containsMatchIn(text) }) return true
        if (creditCardLikePattern.containsMatchIn(text)) {
            val digitsOnly = text.filter { it.isDigit() }
            if (digitsOnly.length in 13..19 && luhnCheck(digitsOnly)) return true
        }
        return false
    }

    fun redact(text: String): String = SecretRedactor.redact(text.trim())

    fun sanitizeForStorage(title: String, content: String): Pair<String, String>? {
        if (containsSensitiveSecret(title) || containsSensitiveSecret(content)) {
            return null
        }
        val cleanTitle = redact(title).take(120)
        val cleanContent = redact(content).take(600)
        if (cleanTitle.isBlank() || cleanContent.isBlank()) return null
        return cleanTitle to cleanContent
    }

    fun isEligibleForRetrieval(record: MemoryRecord, query: MemoryRetrievalQuery): Boolean {
        if (record.isDemoData) return false
        if (record.confirmationStatus == MemoryConfirmationStatus.REJECTED) return false
        if (record.domain !in query.allowedDomains) return false
        val expiresAt = record.expiresAt
        if (expiresAt != null && expiresAt <= query.nowMillis) return false
        if (containsSensitiveSecret(record.title) || containsSensitiveSecret(record.content)) return false
        if (!query.includeRestrictedLocal && record.privacyLevel == MemoryPrivacyLevel.RESTRICTED_LOCAL_ONLY) {
            return false
        }
        if (!query.includeSuggested && record.confirmationStatus == MemoryConfirmationStatus.SUGGESTED) {
            return false
        }
        if (record.privacyLevel == MemoryPrivacyLevel.PROJECT_SCOPED &&
            !query.projectId.isNullOrBlank() &&
            !record.projectId.isNullOrBlank() &&
            !record.projectId.equals(query.projectId, ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    private fun luhnCheck(digits: String): Boolean {
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}
