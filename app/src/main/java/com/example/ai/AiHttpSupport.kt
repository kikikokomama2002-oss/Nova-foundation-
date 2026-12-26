package com.example.ai

import com.example.domain.model.AiChatError
import com.example.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object AiHttpSupport {
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    /**
     * Produces a safe, privacy-preserving OkHttpClient with NO body/header logging interceptors.
     */
    fun defaultClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Strictly validates HTTPS base URLs and strips duplicate version/endpoint path suffixes
     * so callers never accidentally produce `/v1/v1/...` or `/v1beta/v1beta/...`.
     */
    fun normalizeHttpsBaseUrl(
        raw: String,
        defaultBaseUrl: String,
        stripTrailingPaths: List<String> = emptyList()
    ): String? {
        var trimmed = raw.trim().ifEmpty { defaultBaseUrl }
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps) return null

        trimmed = trimmed.substringBefore("?").substringBefore("#").trimEnd('/')
        for (suffix in stripTrailingPaths) {
            val cleanSuffix = suffix.trimEnd('/')
            if (trimmed.endsWith(cleanSuffix, ignoreCase = true)) {
                trimmed = trimmed.dropLast(cleanSuffix.length).trimEnd('/')
            }
        }
        return "$trimmed/"
    }

    fun isRetryableHttpCode(code: Int): Boolean = code in setOf(408, 429, 500, 502, 503, 504)

    fun isOpenAiReasoningModel(modelId: String): Boolean {
        val m = modelId.trim().lowercase()
        return m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.startsWith("gpt-5")
    }

    fun isOpenAiNonChatModel(modelId: String): Boolean {
        val m = modelId.trim().lowercase()
        return listOf(
            "embedding", "whisper", "tts-", "dall-e", "moderation",
            "realtime", "babbage", "davinci", "sora", "transcribe", "audio"
        ).any { m.contains(it) }
    }

    fun validateModelId(raw: String): String? {
        val clean = raw.trim().substringBefore("?").substringBefore("#")
        if (clean.isEmpty()) return null
        if (clean.contains("..") || clean.any { it.isWhitespace() || it.code < 0x20 }) return null
        return clean
    }

    fun isBillingOrQuotaMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val lower = message.lowercase()
        return lower.contains("insufficient_quota") ||
            lower.contains("billing") ||
            lower.contains("credit balance") ||
            lower.contains("quota exceeded") ||
            lower.contains("exceeded your current quota") ||
            lower.contains("free_tier") && lower.contains("limit: 0")
    }

    /**
     * Extracts a safe diagnostic message from non-standard JSON or plain-text HTTP error bodies
     * when provider-specific DTO parsing returns null. Never returns huge HTML dumps.
     */
    fun extractFallbackErrorMessage(body: String?): String? {
        val raw = body?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (raw.startsWith("{")) {
            val jsonExtracted = runCatching {
                val obj = org.json.JSONObject(raw)
                obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("message").takeIf { it.isNotBlank() }
                    ?: obj.optString("detail").takeIf { it.isNotBlank() }
                    ?: obj.optString("error_description").takeIf { it.isNotBlank() }
                    ?: obj.optString("error").takeIf { it.isNotBlank() && !it.startsWith("{") }
            }.getOrNull()
            if (!jsonExtracted.isNullOrBlank()) return jsonExtracted.take(320)
        }
        if (raw.startsWith("<html", ignoreCase = true) || raw.startsWith("<!doctype", ignoreCase = true)) {
            return "Upstream server returned an HTML error page."
        }
        return raw.replace(Regex("""\s+"""), " ").take(240)
    }

    internal fun parseRetryAfterMs(response: Response, maxDelayMs: Long = 5_000L): Long? {
        val header = response.header("Retry-After")?.trim() ?: return null
        val seconds = header.toLongOrNull() ?: return null
        if (seconds <= 0L) return null
        return (seconds * 1_000L).coerceAtMost(maxDelayMs)
    }

    fun mapHttpError(
        providerName: String,
        code: Int,
        rawMessage: String?,
        modelId: String,
        apiKeyUsed: String?
    ): AiChatError {
        val safeDetail = SecretRedactor.redact(
            rawMessage?.takeIf { it.isNotBlank() } ?: "Unexpected HTTP error.",
            explicitSecret = apiKeyUsed
        )
        return when (code) {
            400 -> if (isBillingOrQuotaMessage(safeDetail)) {
                AiChatError.BillingQuotaExceeded(safeDetail)
            } else {
                AiChatError.InvalidRequest(safeDetail)
            }

            401 -> {
                val lower = safeDetail.lowercase()
                when {
                    lower.contains("model") && (lower.contains("access") || lower.contains("permission") || lower.contains("not allowed") || lower.contains("unauthorized") || lower.contains("tier") || lower.contains("plan")) ->
                        AiChatError.Forbidden("$providerName rejected access to model \"$modelId\" (HTTP 401): $safeDetail")
                    lower.contains("expired") ->
                        AiChatError.InvalidCredentials("$providerName API key appears expired (HTTP 401). $safeDetail")
                    else ->
                        AiChatError.InvalidCredentials(providerName)
                }
            }
            402 -> AiChatError.BillingQuotaExceeded(safeDetail)
            403 -> {
                val lower = safeDetail.lowercase()
                if (lower.contains("api_key") || lower.contains("api key invalid") || lower.contains("key not valid")) {
                    AiChatError.InvalidCredentials(providerName)
                } else {
                    AiChatError.Forbidden(safeDetail)
                }
            }
            404 -> AiChatError.ModelNotFound(modelId)
            408 -> AiChatError.RequestTimeout(safeDetail)
            429 -> if (isBillingOrQuotaMessage(safeDetail)) {
                AiChatError.BillingQuotaExceeded(safeDetail)
            } else {
                AiChatError.RateLimited(safeDetail)
            }

            in 500..599 -> AiChatError.ServerError(code, safeDetail)
            else -> AiChatError.ProviderSpecificError(providerName, "HTTP $code: $safeDetail")
        }
    }

    fun mapThrowable(
        throwable: Throwable,
        fallbackHost: String,
        apiKeyUsed: String?,
        isStreaming: Boolean = false
    ): AiChatError {
        if (throwable is CancellationException) throw throwable
        val safeMsg = SecretRedactor.redact(throwable.message ?: "Connection failed.", apiKeyUsed)
        return when (throwable) {
            is UnknownHostException -> AiChatError.DnsFailure(
                throwable.message?.takeIf { it.isNotBlank() }?.let { SecretRedactor.redact(it, apiKeyUsed) }
                    ?: fallbackHost
            )

            is SocketTimeoutException -> AiChatError.Timeout(safeMsg)
            is SSLException -> classifySslException(throwable, safeMsg, isStreaming)
            is ConnectException -> AiChatError.NetworkUnavailable(safeMsg)
            is EOFException -> AiChatError.StreamingInterrupted(safeMsg)
            is IOException -> if (isStreaming) {
                AiChatError.StreamingInterrupted(safeMsg)
            } else {
                AiChatError.NetworkError(safeMsg)
            }

            else -> AiChatError.NetworkError(safeMsg)
        }
    }

    private fun classifySslException(
        throwable: SSLException,
        safeMsg: String,
        isStreaming: Boolean
    ): AiChatError {
        val lower = safeMsg.lowercase()
        val hasCertOrHandshakeCause = generateSequence<Throwable>(throwable) { it.cause }
            .take(5)
            .any {
                it is SSLHandshakeException ||
                    it is SSLPeerUnverifiedException ||
                    it is CertificateException
            }
        val isConnectionDrop = lower.contains("connection closed") ||
            lower.contains("connection reset") ||
            lower.contains("broken pipe") ||
            lower.contains("unexpected end of stream") ||
            lower.contains("eof") ||
            lower.contains("socket closed") ||
            lower.contains("read error") && lower.contains("reset")
        val mentionsCertOrHandshake = lower.contains("handshake") ||
            lower.contains("certificate") ||
            lower.contains("certpath") ||
            lower.contains("trust anchor") ||
            lower.contains("untrusted") ||
            lower.contains("peer not authenticated") ||
            lower.contains("hostname") ||
            lower.contains("pin") ||
            lower.contains("cipher") ||
            lower.contains("protocol") ||
            lower.contains("pkix") ||
            lower.contains("sslv") ||
            lower.contains("tlsv")
        return when {
            hasCertOrHandshakeCause || (mentionsCertOrHandshake && !isConnectionDrop) ->
                AiChatError.TlsFailure(safeMsg)
            isStreaming ->
                AiChatError.StreamingInterrupted(safeMsg)
            else ->
                AiChatError.NetworkError("Endpoint closed TLS connection unexpectedly: $safeMsg")
        }
    }

    /**
     * Suspends while executing an OkHttp request and cancels the network call immediately
     * if the enclosing coroutine is cancelled.
     */
    suspend fun OkHttpClient.executeCancellable(
        request: Request,
        onActiveCall: ((Call?) -> Unit)? = null
    ): Response {
        val call = newCall(request)
        onActiveCall?.invoke(call)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                call.cancel()
                onActiveCall?.invoke(null)
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isCancelled) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, res, _ ->
                        res.close()
                    }
                }
            })
        }
    }

    /**
     * Executes a request with bounded exponential backoff + jitter strictly for retryable transient
     * errors (HTTP 408, 429 rate-limits, 5xx). Honors Retry-After (capped) and never retries
     * invalid credentials, billing/quota errors, or 400/403/404.
     */
    suspend fun executeWithBoundedRetry(
        client: OkHttpClient,
        request: Request,
        maxRetries: Int = 2,
        initialDelayMs: Long = 350L,
        maxDelayMs: Long = 5_000L,
        jitterProvider: (Long) -> Long = { base ->
            if (base <= 1L) 0L else (0..(base / 4L).coerceAtLeast(1L)).random()
        },
        shouldRetryResponse: (Response) -> Boolean = { isRetryableHttpCode(it.code) },
        onActiveCall: ((Call?) -> Unit)? = null
    ): Response {
        var attempt = 0
        var delayMs = initialDelayMs.coerceAtLeast(1L)
        while (true) {
            val response = client.executeCancellable(request, onActiveCall = onActiveCall)
            if (response.isSuccessful || attempt >= maxRetries || !shouldRetryResponse(response)) {
                return response
            }
            val bodyPreview = runCatching { response.peekBody(2048).string() }.getOrNull()
            if (isBillingOrQuotaMessage(bodyPreview)) {
                return response
            }
            val retryAfterMs = parseRetryAfterMs(response, maxDelayMs)
            response.close()
            attempt += 1
            val waitMs = (retryAfterMs ?: (delayMs + jitterProvider(delayMs))).coerceAtMost(maxDelayMs)
            delay(waitMs)
            delayMs = (delayMs * 2L).coerceAtMost(maxDelayMs)
        }
    }
}
