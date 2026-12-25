package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.AiProviderType
import com.example.security.CipherProvider
import com.example.security.SecretRedactor
import com.example.security.SecureCredentialStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CredentialProtectionTest {

    private class TestReversibleCipher : CipherProvider {
        override val backendDescription: String = "Test Cipher"
        override fun encrypt(plaintext: String): String {
            return "ENC:" + Base64.getEncoder().encodeToString(plaintext.reversed().toByteArray())
        }

        override fun decrypt(ciphertext: String): String? {
            if (!ciphertext.startsWith("ENC:")) return null
            return runCatching {
                String(Base64.getDecoder().decode(ciphertext.removePrefix("ENC:"))).reversed()
            }.getOrNull()
        }
    }

    @Test
    fun `stores encrypted key, exposes masked hint only, and clears cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_creds", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = SecureCredentialStore(prefs, TestReversibleCipher())

        val rawKey = "sk-proj-TestKeyValue9876"
        assertFalse(store.hasApiKey(AiProviderType.OPENAI))
        assertTrue(store.saveApiKey(AiProviderType.OPENAI, rawKey))

        val storedRaw = prefs.all.values.joinToString(" ")
        assertFalse(storedRaw.contains(rawKey))
        assertNotEquals(rawKey, store.getMaskedHint(AiProviderType.OPENAI))
        assertEquals("sk-••••9876", store.getMaskedHint(AiProviderType.OPENAI))
        assertEquals(rawKey, store.getApiKey(AiProviderType.OPENAI))

        store.clearApiKey(AiProviderType.OPENAI)
        assertFalse(store.hasApiKey(AiProviderType.OPENAI))
        assertNull(store.getApiKey(AiProviderType.OPENAI))
    }

    @Test
    fun `isolates encrypted credentials independently across OpenAI, Gemini, and Anthropic`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_creds_multi", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = SecureCredentialStore(prefs, TestReversibleCipher())

        val openAiKey = "sk-proj-OpenAiSecret1111"
        val geminiKey = "AIzaSyGeminiSecretKey2222"
        val anthropicKey = "sk-ant-api03-Anthropic3333"

        assertTrue(store.saveApiKey(AiProviderType.OPENAI, openAiKey))
        assertTrue(store.saveApiKey(AiProviderType.GEMINI, geminiKey))
        assertTrue(store.saveApiKey(AiProviderType.ANTHROPIC, anthropicKey))

        // No raw secret stored anywhere in SharedPreferences
        val dumped = prefs.all.values.joinToString(" ")
        assertFalse(dumped.contains(openAiKey))
        assertFalse(dumped.contains(geminiKey))
        assertFalse(dumped.contains(anthropicKey))

        assertEquals(openAiKey, store.getApiKey(AiProviderType.OPENAI))
        assertEquals(geminiKey, store.getApiKey(AiProviderType.GEMINI))
        assertEquals(anthropicKey, store.getApiKey(AiProviderType.ANTHROPIC))

        // Clearing Gemini must not affect OpenAI or Anthropic
        store.clearApiKey(AiProviderType.GEMINI)
        assertFalse(store.hasApiKey(AiProviderType.GEMINI))
        assertNull(store.getApiKey(AiProviderType.GEMINI))
        assertEquals(openAiKey, store.getApiKey(AiProviderType.OPENAI))
        assertEquals(anthropicKey, store.getApiKey(AiProviderType.ANTHROPIC))

        // Updating Anthropic must not affect OpenAI
        val newAnthropic = "sk-ant-api03-Updated9999"
        assertTrue(store.saveApiKey(AiProviderType.ANTHROPIC, newAnthropic))
        assertEquals(newAnthropic, store.getApiKey(AiProviderType.ANTHROPIC))
        assertEquals(openAiKey, store.getApiKey(AiProviderType.OPENAI))
    }

    @Test
    fun `corrupted ciphertext returns null safely`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_creds_corrupt", Context.MODE_PRIVATE)
        prefs.edit().putString("enc_key_openai", "NOT_VALID_CIPHERTEXT").commit()
        val store = SecureCredentialStore(prefs, TestReversibleCipher())
        assertNull(store.getApiKey(AiProviderType.OPENAI))
    }

    @Test
    fun `redactor strips OpenAI, Anthropic, Gemini keys, headers, and query params`() {
        val raw = buildString {
            append("Authorization: Bearer abcdefghij12345 ")
            append("openai=sk-1234567890abcdefghij ")
            append("anthropic=sk-ant-api03-secretvalue123456 ")
            append("gemini=AIzaSyA1B2C3D4E5F6G7H8I9J0K1L2M3N4 ")
            append("x-api-key: raw_header_secret_12345 ")
            append("x-goog-api-key: goog_header_secret_98765 ")
            append("https://generativelanguage.googleapis.com/v1beta/models?key=MY_QUERY_SECRET_KEY&alt=sse")
        }
        val clean = SecretRedactor.redact(raw)
        assertFalse(clean.contains("abcdefghij12345"))
        assertFalse(clean.contains("sk-1234567890abcdefghij"))
        assertFalse(clean.contains("sk-ant-api03-secretvalue123456"))
        assertFalse(clean.contains("AIzaSyA1B2C3D4E5F6G7H8I9J0K1L2M3N4"))
        assertFalse(clean.contains("raw_header_secret_12345"))
        assertFalse(clean.contains("goog_header_secret_98765"))
        assertFalse(clean.contains("MY_QUERY_SECRET_KEY"))
        assertTrue(clean.contains("[REDACTED]"))
    }
}
