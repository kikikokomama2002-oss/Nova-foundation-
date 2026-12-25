package com.example.ai

import com.example.domain.model.CustomAuthType
import com.example.domain.model.CustomProviderConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

sealed class EndpointValidationResult {
    data class Valid(val normalizedBaseUrl: HttpUrl, val warning: String? = null) : EndpointValidationResult()
    data class Invalid(val reason: String, val isSecurityBlock: Boolean = false) : EndpointValidationResult()
}

/**
 * Validates custom provider base URLs, endpoint overrides, and headers.
 * Enforces HTTPS by default, allows local-network HTTP only with explicit user opt-in,
 * blocks cloud metadata addresses, prevents cross-origin credential forwarding, and
 * builds redirect-safe OkHttp clients without logging interceptors.
 */
object CustomEndpointSecurityValidator {

    private val RESERVED_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection")
    private val HEADER_NAME_REGEX = Regex("""^[A-Za-z0-9\-_]+$""")

    fun validateBaseUrl(
        rawUrl: String,
        allowInsecureLocalHttp: Boolean
    ): EndpointValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return EndpointValidationResult.Invalid("API base URL is required.")
        }
        val lower = trimmed.lowercase()
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            return EndpointValidationResult.Invalid(
                "Base URL must start with https:// (or http:// for an explicitly allowed local server).",
                isSecurityBlock = true
            )
        }
        val parsed = trimmed.substringBefore("?").substringBefore("#").toHttpUrlOrNull()
            ?: return EndpointValidationResult.Invalid("Base URL is not a valid web address.")

        if (!parsed.username.isEmpty() || !parsed.password.isEmpty()) {
            return EndpointValidationResult.Invalid(
                "Do not embed credentials inside the URL. Store your API key in the encrypted API Key field instead.",
                isSecurityBlock = true
            )
        }

        val host = parsed.host.lowercase()
        if (isAlwaysBlockedMetadataHost(host)) {
            return EndpointValidationResult.Invalid(
                "Access to cloud metadata or link-local address \"$host\" is blocked for security.",
                isSecurityBlock = true
            )
        }

        val isLocalOrPrivate = isLocalOrPrivateHost(host)
        if (!parsed.isHttps) {
            if (!allowInsecureLocalHttp) {
                return EndpointValidationResult.Invalid(
                    "HTTPS is required by default. Enable \"Allow local HTTP\" only for a trusted local dev server (such as Ollama or LM Studio).",
                    isSecurityBlock = true
                )
            }
            if (!isLocalOrPrivate) {
                return EndpointValidationResult.Invalid(
                    "Unencrypted HTTP is only allowed for local or private-network addresses (localhost, 127.0.0.1, 10.0.2.2, or LAN). Use HTTPS for \"$host\".",
                    isSecurityBlock = true
                )
            }
            val cleaned = parsed.newBuilder()
                .encodedPath(parsed.encodedPath.trimEnd('/') + "/")
                .query(null)
                .fragment(null)
                .build()
            return EndpointValidationResult.Valid(
                normalizedBaseUrl = cleaned,
                warning = "Using unencrypted HTTP for local network server \"$host\"."
            )
        }

        if (isLocalOrPrivate && !allowInsecureLocalHttp && isPrivateNumericIp(host)) {
            return EndpointValidationResult.Invalid(
                "Connections to private or loopback IP \"$host\" are disabled by default. Enable local-network access if this is your own server.",
                isSecurityBlock = true
            )
        }

        val cleaned = parsed.newBuilder()
            .encodedPath(parsed.encodedPath.trimEnd('/') + "/")
            .query(null)
            .fragment(null)
            .build()
        return EndpointValidationResult.Valid(cleaned)
    }

    /**
     * Resolves a relative path or full URL override against the validated base URL.
     * Full URL overrides MUST match the exact same scheme, host, and port so API keys
     * and custom headers are never forwarded to an unrelated server.
     */
    fun resolveEndpointUrl(
        baseUrl: HttpUrl,
        pathOrOverride: String,
        stripDuplicateSegments: List<String> = emptyList()
    ): Result<HttpUrl> {
        val raw = pathOrOverride.trim()
        if (raw.isEmpty()) return Result.failure(IllegalArgumentException("Endpoint path is empty."))
        if (raw.contains("..")) {
            return Result.failure(IllegalArgumentException("Endpoint path cannot contain '..' segments."))
        }

        if (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) {
            val overrideUrl = raw.toHttpUrlOrNull()
                ?: return Result.failure(IllegalArgumentException("Endpoint override is not a valid URL."))
            if (isAlwaysBlockedMetadataHost(overrideUrl.host.lowercase())) {
                return Result.failure(IllegalArgumentException("Endpoint override targets a blocked address."))
            }
            if (!isSameOrigin(baseUrl, overrideUrl)) {
                return Result.failure(
                    IllegalArgumentException(
                        "Endpoint override must stay on the same origin (${baseUrl.scheme}://${baseUrl.host}:${baseUrl.port}) to prevent leaking credentials."
                    )
                )
            }
            return Result.success(overrideUrl)
        }

        val basePath = baseUrl.encodedPath.trimEnd('/')
        var relative = raw.trimStart('/')
        for (segment in stripDuplicateSegments) {
            val normalizedSeg = segment.trim('/')
            if (normalizedSeg.isNotEmpty() &&
                basePath.endsWith("/$normalizedSeg", ignoreCase = true) &&
                relative.startsWith("$normalizedSeg/", ignoreCase = true)
            ) {
                relative = relative.substring(normalizedSeg.length + 1)
                break
            } else if (normalizedSeg.isNotEmpty() &&
                basePath.equals("/$normalizedSeg", ignoreCase = true) &&
                relative.equals(normalizedSeg, ignoreCase = true)
            ) {
                relative = ""
                break
            }
        }

        val combinedPath = buildString {
            append(basePath)
            if (relative.isNotEmpty()) {
                append('/')
                append(relative.substringBefore('?'))
            }
        }.ifEmpty { "/" }

        val queryPart = relative.substringAfter('?', "").takeIf { it.isNotBlank() }
        val resolved = baseUrl.newBuilder()
            .encodedPath(combinedPath)
            .encodedQuery(queryPart)
            .fragment(null)
            .build()
        return Result.success(resolved)
    }

    fun isSameOrigin(a: HttpUrl, b: HttpUrl): Boolean {
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port
    }

    fun validateCustomHeaders(headers: Map<String, String>): String? {
        for ((rawName, rawValue) in headers) {
            val name = rawName.trim()
            if (name.isEmpty()) return "Custom header name cannot be blank."
            if (!HEADER_NAME_REGEX.matches(name)) {
                return "Invalid header name \"$name\". Use letters, numbers, hyphens, or underscores only."
            }
            if (name.lowercase() in RESERVED_HEADERS) {
                return "Header \"$name\" is managed automatically and cannot be overridden."
            }
            if (name.contains('\r') || name.contains('\n') || rawValue.contains('\r') || rawValue.contains('\n')) {
                return "Header \"$name\" contains invalid line-break characters."
            }
        }
        return null
    }

    fun applyAuthAndHeaders(
        builder: Request.Builder,
        provider: CustomProviderConfig,
        apiKey: String?
    ): String? {
        val cleanKey = com.example.security.SecureCredentialStore.sanitizeKey(apiKey).orEmpty()
        var managedAuthHeader: String? = null
        when (provider.authType) {
            CustomAuthType.BEARER_TOKEN -> if (cleanKey.isNotEmpty()) {
                builder.header("Authorization", "Bearer $cleanKey")
                managedAuthHeader = "authorization"
            }
            CustomAuthType.X_API_KEY -> if (cleanKey.isNotEmpty()) {
                builder.header("x-api-key", cleanKey)
                managedAuthHeader = "x-api-key"
            }
            CustomAuthType.X_GOOG_API_KEY -> if (cleanKey.isNotEmpty()) {
                builder.header("x-goog-api-key", cleanKey)
                managedAuthHeader = "x-goog-api-key"
            }
            CustomAuthType.CUSTOM_HEADER -> {
                val headerName = provider.customAuthHeaderName.trim()
                if (headerName.isEmpty()) return "Custom auth header name is required for Custom Header authentication."
                if (!HEADER_NAME_REGEX.matches(headerName)) return "Invalid custom auth header name."
                if (headerName.lowercase() in RESERVED_HEADERS) return "Header \"$headerName\" cannot be used for auth."
                if (cleanKey.isNotEmpty()) {
                    builder.header(headerName, cleanKey)
                    managedAuthHeader = headerName.lowercase()
                }
            }
            CustomAuthType.NONE -> Unit
        }

        val headerError = validateCustomHeaders(provider.customHeaders)
        if (headerError != null) return headerError
        provider.customHeaders.forEach { (k, v) ->
            val name = k.trim()
            if (managedAuthHeader != null && name.equals(managedAuthHeader, ignoreCase = true)) {
                return@forEach
            }
            builder.header(name, v.trim())
        }
        return null
    }

    fun collectSecretsForRedaction(provider: CustomProviderConfig, apiKey: String?): List<String> {
        val list = mutableListOf<String>()
        if (!apiKey.isNullOrBlank()) list.add(apiKey.trim())
        provider.customHeaders.forEach { (name, value) ->
            val lower = name.lowercase()
            if (lower.contains("key") || lower.contains("token") || lower.contains("auth") || lower.contains("secret")) {
                if (value.isNotBlank()) list.add(value.trim())
            }
        }
        return list
    }

    fun collectSensitiveHeaderNames(provider: CustomProviderConfig): List<String> {
        val names = mutableListOf<String>()
        if (provider.customAuthHeaderName.isNotBlank()) {
            names.add(provider.customAuthHeaderName.trim())
        }
        provider.customHeaders.keys.forEach { key ->
            val lower = key.lowercase()
            if (lower.contains("key") || lower.contains("token") || lower.contains("auth") || lower.contains("secret")) {
                names.add(key.trim())
            }
        }
        return names
    }

    /**
     * Redirect-safe OkHttpClient with explicit timeouts and NO body/header logging interceptors.
     */
    fun createSafeClient(baseClient: OkHttpClient, timeoutSeconds: Int): OkHttpClient {
        val safeSeconds = timeoutSeconds.coerceIn(
            CustomProviderConfig.MIN_TIMEOUT_SECONDS,
            CustomProviderConfig.MAX_TIMEOUT_SECONDS
        ).toLong()
        return baseClient.newBuilder()
            .connectTimeout(safeSeconds.coerceAtMost(30L), TimeUnit.SECONDS)
            .writeTimeout(safeSeconds.coerceAtMost(45L), TimeUnit.SECONDS)
            .readTimeout(safeSeconds, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun parseHeadersText(raw: String): Pair<Map<String, String>, String?> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyMap<String, String>() to null
        val map = linkedMapOf<String, String>()
        trimmed.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val sep = line.indexOfFirst { it == ':' || it == '=' }
            if (sep <= 0) {
                return emptyMap<String, String>() to "Line ${index + 1} must be in \"Header-Name: value\" format."
            }
            val key = line.substring(0, sep).trim()
            val value = line.substring(sep + 1).trim()
            map[key] = value
        }
        val err = validateCustomHeaders(map)
        return if (err != null) emptyMap<String, String>() to err else map to null
    }

    fun formatHeadersText(headers: Map<String, String>): String {
        if (headers.isEmpty()) return ""
        return headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
    }

    internal fun isAlwaysBlockedMetadataHost(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (clean == "metadata.google.internal" || clean == "metadata.goog" || clean == "0.0.0.0") {
            return true
        }
        if (clean == "169.254.169.254" || clean.startsWith("169.254.")) {
            return true
        }
        if (clean.startsWith("fe80:")) {
            return true
        }
        return false
    }

    internal fun isLocalOrPrivateHost(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (clean == "localhost" || clean.endsWith(".localhost") || clean.endsWith(".local")) {
            return true
        }
        return isPrivateNumericIp(clean)
    }

    private fun isPrivateNumericIp(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (!isLiteralIpAddress(clean)) return false
        return runCatching {
            val addr = InetAddress.getByName(clean)
            when (addr) {
                is Inet4Address -> addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
                is Inet6Address -> addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun isLiteralIpAddress(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }
}
