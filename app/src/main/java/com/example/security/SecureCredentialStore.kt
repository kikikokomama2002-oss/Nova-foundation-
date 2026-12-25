package com.example.security

import android.content.Context
import android.content.SharedPreferences
import com.example.domain.model.AiProviderType
import com.example.domain.repository.CredentialRepository

/**
 * Stores encrypted AI provider credentials inside private app SharedPreferences
 * excluded from cloud backups and device transfers.
 */
class SecureCredentialStore(
    private val prefs: SharedPreferences,
    private val cipherProvider: CipherProvider
) : CredentialRepository {

    override fun hasApiKey(providerType: AiProviderType): Boolean {
        return getApiKey(providerType) != null
    }

    override fun getApiKey(providerType: AiProviderType): String? {
        val stored = prefs.getString(encryptedKeyFor(providerType), null) ?: return null
        if (stored.isBlank()) return null
        val decrypted = cipherProvider.decrypt(stored)
        return sanitizeKey(decrypted)?.takeIf { it.isNotEmpty() }
    }

    override fun saveApiKey(providerType: AiProviderType, apiKey: String): Boolean {
        val clean = sanitizeKey(apiKey) ?: return false
        return try {
            val encrypted = cipherProvider.encrypt(clean)
            val masked = SecretRedactor.maskForDisplay(clean)
            prefs.edit()
                .putString(encryptedKeyFor(providerType), encrypted)
                .putString(maskedHintKeyFor(providerType), masked)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    override fun clearApiKey(providerType: AiProviderType) {
        prefs.edit()
            .remove(encryptedKeyFor(providerType))
            .remove(maskedHintKeyFor(providerType))
            .commit()
    }

    override fun getMaskedHint(providerType: AiProviderType): String? {
        return prefs.getString(maskedHintKeyFor(providerType), null)?.takeIf { it.isNotBlank() }
    }

    override fun hasCustomApiKey(providerId: String): Boolean {
        return getCustomApiKey(providerId) != null
    }

    override fun getCustomApiKey(providerId: String): String? {
        val stored = prefs.getString(encryptedCustomKeyFor(providerId), null) ?: return null
        if (stored.isBlank()) return null
        return sanitizeKey(cipherProvider.decrypt(stored))?.takeIf { it.isNotEmpty() }
    }

    override fun saveCustomApiKey(providerId: String, apiKey: String): Boolean {
        val clean = sanitizeKey(apiKey) ?: return false
        if (providerId.isBlank()) return false
        return try {
            val encrypted = cipherProvider.encrypt(clean)
            val masked = SecretRedactor.maskForDisplay(clean)
            prefs.edit()
                .putString(encryptedCustomKeyFor(providerId), encrypted)
                .putString(maskedCustomHintKeyFor(providerId), masked)
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    override fun clearCustomApiKey(providerId: String) {
        prefs.edit()
            .remove(encryptedCustomKeyFor(providerId))
            .remove(maskedCustomHintKeyFor(providerId))
            .commit()
    }

    override fun clearAllCustomApiKeys() {
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("enc_custom_key_") || it.startsWith("hint_custom_key_") }
            .forEach { editor.remove(it) }
        editor.commit()
    }

    override fun getCustomMaskedHint(providerId: String): String? {
        return prefs.getString(maskedCustomHintKeyFor(providerId), null)?.takeIf { it.isNotBlank() }
    }

    override fun getKeyStorageStatus(): String = cipherProvider.backendDescription

    private fun encryptedKeyFor(providerType: AiProviderType): String =
        "enc_key_${providerType.name.lowercase()}"

    private fun maskedHintKeyFor(providerType: AiProviderType): String =
        "hint_key_${providerType.name.lowercase()}"

    private fun encryptedCustomKeyFor(providerId: String): String =
        "enc_custom_key_${providerId.trim()}"

    private fun maskedCustomHintKeyFor(providerId: String): String =
        "hint_custom_key_${providerId.trim()}"

    companion object {
        const val PREFS_NAME = "nova_secure_credentials"

        /**
         * Strips whitespace, pasted newlines, and accidental leading "Bearer " prefixes
         * so Authorization headers are never double-prefixed ("Bearer Bearer ...").
         */
        fun sanitizeKey(raw: String?): String? {
            if (raw == null) return null
            var clean = raw.replace("\r", "").replace("\n", "").trim()
            if (clean.startsWith("Bearer ", ignoreCase = true)) {
                clean = clean.substring(7).trim()
            }
            return clean.takeIf { it.isNotEmpty() }
        }

        fun create(context: Context): SecureCredentialStore {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return SecureCredentialStore(prefs, AndroidKeystoreCipher())
        }
    }
}
