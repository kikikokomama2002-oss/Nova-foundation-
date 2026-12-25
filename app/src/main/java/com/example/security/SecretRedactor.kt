package com.example.security

/**
 * Redacts OpenAI, Anthropic, Google Gemini API keys, and auth headers before
 * any text is displayed or persisted in logs/activity history.
 */
object SecretRedactor {
    private val anthropicKeyPattern = Regex("""\bsk-ant-[A-Za-z0-9_\-]{8,}\b""")
    private val openAiKeyPattern = Regex("""\bsk-[A-Za-z0-9_\-]{10,}\b""")
    private val geminiKeyPattern = Regex("""\bAIza[0-9A-Za-z_\-]{16,}\b""")
    private val bearerPattern = Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{8,}""")
    private val headerKeyPattern = Regex("""(?i)(authorization|x-api-key|x-goog-api-key|api-key|x-auth-token)\s*[:=]\s*[^\s,;]+""")
    private val queryKeyPattern = Regex("""(?i)([?&](?:key|api_key|token)=)[^&\s]+""")

    fun redact(input: String, explicitSecret: String? = null): String {
        return redactAll(input, if (explicitSecret.isNullOrBlank()) emptyList() else listOf(explicitSecret))
    }

    fun redactAll(
        input: String,
        explicitSecrets: Collection<String>,
        customHeaderNames: Collection<String> = emptyList()
    ): String {
        var sanitized = input
        explicitSecrets
            .map { it.trim() }
            .filter { it.length >= 4 }
            .sortedByDescending { it.length }
            .forEach { secret ->
                sanitized = sanitized.replace(secret, "[REDACTED_KEY]")
            }
        customHeaderNames
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .forEach { headerName ->
                val pattern = Regex("""(?i)\b${Regex.escape(headerName)}\s*[:=]\s*[^\r\n,;]+""")
                sanitized = pattern.replace(sanitized, "$headerName: [REDACTED]")
            }
        sanitized = anthropicKeyPattern.replace(sanitized, "sk-ant-••••[REDACTED]")
        sanitized = openAiKeyPattern.replace(sanitized, "sk-••••[REDACTED]")
        sanitized = geminiKeyPattern.replace(sanitized, "AIza••••[REDACTED]")
        sanitized = bearerPattern.replace(sanitized, "Bearer [REDACTED]")
        sanitized = headerKeyPattern.replace(sanitized, "$1: [REDACTED]")
        sanitized = queryKeyPattern.replace(sanitized, "$1[REDACTED]")
        return sanitized
    }

    fun maskForDisplay(apiKey: String): String {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= 8) return "••••"
        val prefix = when {
            trimmed.startsWith("sk-ant-") -> "sk-ant-"
            trimmed.startsWith("sk-") -> "sk-"
            trimmed.startsWith("AIza") -> "AIza"
            else -> trimmed.take(3)
        }
        val suffix = trimmed.takeLast(4)
        return "$prefix••••$suffix"
    }
}
