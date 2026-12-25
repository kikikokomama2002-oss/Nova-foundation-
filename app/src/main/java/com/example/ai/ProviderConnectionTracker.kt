package com.example.ai

import android.content.Context
import android.content.SharedPreferences
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderType
import com.example.domain.model.ConnectionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProviderConnectionRecord(
    val providerType: AiProviderType,
    val status: ConnectionStatus,
    val lastUpdatedMs: Long = 0L,
    val latencyMs: Long? = null,
    val detail: String? = null
)

/**
 * Lightweight persistent connection status tracker for built-in AI providers.
 * Updated by manual Test Connection calls as well as live Chat and Agent requests
 * so UI badges accurately reflect real recent health across restarts.
 */
class ProviderConnectionTracker(
    private val prefs: SharedPreferences? = null
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val _records = MutableStateFlow(loadInitial())
    val records: StateFlow<Map<AiProviderType, ProviderConnectionRecord>> = _records.asStateFlow()

    fun statusFor(providerType: AiProviderType): ConnectionStatus =
        _records.value[providerType]?.status ?: ConnectionStatus.NOT_TESTED

    fun recordFor(providerType: AiProviderType): ProviderConnectionRecord? =
        _records.value[providerType]

    fun markTesting(providerType: AiProviderType) {
        update(
            ProviderConnectionRecord(
                providerType = providerType,
                status = ConnectionStatus.TESTING,
                lastUpdatedMs = System.currentTimeMillis(),
                detail = "Testing connection…"
            ),
            persist = false
        )
    }

    fun markSuccess(
        providerType: AiProviderType,
        latencyMs: Long? = null,
        detail: String? = null
    ) {
        update(
            ProviderConnectionRecord(
                providerType = providerType,
                status = ConnectionStatus.CONNECTED,
                lastUpdatedMs = System.currentTimeMillis(),
                latencyMs = latencyMs,
                detail = detail?.take(MAX_DETAIL_LENGTH)
            ),
            persist = true
        )
    }

    fun markFailure(
        providerType: AiProviderType,
        error: AiChatError,
        latencyMs: Long? = null
    ) {
        if (error is AiChatError.Cancelled) return
        val status = ConnectionStatus.fromError(error)
        update(
            ProviderConnectionRecord(
                providerType = providerType,
                status = status,
                lastUpdatedMs = System.currentTimeMillis(),
                latencyMs = latencyMs,
                detail = redactPotentialSecret(error.userMessage).take(MAX_DETAIL_LENGTH)
            ),
            persist = true
        )
    }

    fun markReadyUntested(providerType: AiProviderType) {
        update(
            ProviderConnectionRecord(
                providerType = providerType,
                status = ConnectionStatus.NOT_TESTED,
                lastUpdatedMs = System.currentTimeMillis(),
                detail = "Key saved — not tested yet."
            ),
            persist = true
        )
    }

    fun markCleared(providerType: AiProviderType) {
        val next = _records.value.toMutableMap().apply { remove(providerType) }
        _records.value = next
        prefs?.edit()?.apply {
            remove(keyStatus(providerType))
            remove(keyTs(providerType))
            remove(keyLatency(providerType))
            remove(keyDetail(providerType))
            apply()
        }
    }

    private fun update(record: ProviderConnectionRecord, persist: Boolean) {
        _records.value = _records.value + (record.providerType to record)
        if (!persist) return
        prefs?.edit()?.apply {
            putString(keyStatus(record.providerType), record.status.name)
            putLong(keyTs(record.providerType), record.lastUpdatedMs)
            if (record.latencyMs != null) {
                putLong(keyLatency(record.providerType), record.latencyMs)
            } else {
                remove(keyLatency(record.providerType))
            }
            if (!record.detail.isNullOrBlank()) {
                putString(keyDetail(record.providerType), record.detail)
            } else {
                remove(keyDetail(record.providerType))
            }
            apply()
        }
    }

    private fun loadInitial(): Map<AiProviderType, ProviderConnectionRecord> {
        val store = prefs ?: return emptyMap()
        val result = linkedMapOf<AiProviderType, ProviderConnectionRecord>()
        AiProviderType.entries.forEach { provider ->
            val rawStatus = store.getString(keyStatus(provider), null) ?: return@forEach
            val parsed = ConnectionStatus.fromStorageName(rawStatus)
            val ts = store.getLong(keyTs(provider), 0L)
            val lat = if (store.contains(keyLatency(provider))) store.getLong(keyLatency(provider), 0L) else null
            val detail = store.getString(keyDetail(provider), null)
            result[provider] = ProviderConnectionRecord(
                providerType = provider,
                status = if (parsed == ConnectionStatus.TESTING) ConnectionStatus.NOT_TESTED else parsed,
                lastUpdatedMs = ts,
                latencyMs = lat,
                detail = detail
            )
        }
        return result
    }

    private fun redactPotentialSecret(raw: String): String =
        raw.replace(Regex("""(sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{8,}|gsk_[A-Za-z0-9_-]{8,})"""), "[redacted]")

    private fun keyStatus(type: AiProviderType) = "status_${type.name}"
    private fun keyTs(type: AiProviderType) = "ts_${type.name}"
    private fun keyLatency(type: AiProviderType) = "latency_${type.name}"
    private fun keyDetail(type: AiProviderType) = "detail_${type.name}"

    companion object {
        private const val PREFS_NAME = "nova_provider_connection_status"
        private const val MAX_DETAIL_LENGTH = 180
    }
}
