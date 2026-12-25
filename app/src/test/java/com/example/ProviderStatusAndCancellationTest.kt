package com.example

import com.example.ai.ProviderConnectionTracker
import com.example.domain.model.AiChatError
import com.example.domain.model.AiProviderType
import com.example.domain.model.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderStatusAndCancellationTest {

    @Test
    fun connectionStatus_mapsAiChatErrorsAccurately() {
        assertEquals(ConnectionStatus.NO_API_KEY, ConnectionStatus.fromError(AiChatError.MissingCredentials("OpenAI")))
        assertEquals(ConnectionStatus.AUTH_FAILURE, ConnectionStatus.fromError(AiChatError.InvalidCredentials("OpenAI")))
        assertEquals(ConnectionStatus.AUTH_FAILURE, ConnectionStatus.fromError(AiChatError.Forbidden()))
        assertEquals(ConnectionStatus.RATE_LIMITED, ConnectionStatus.fromError(AiChatError.RateLimited()))
        assertEquals(ConnectionStatus.MODEL_UNAVAILABLE, ConnectionStatus.fromError(AiChatError.ModelNotFound("bad-model")))
        assertEquals(ConnectionStatus.PROVIDER_UNAVAILABLE, ConnectionStatus.fromError(AiChatError.ServerError(503, "down")))
        assertEquals(ConnectionStatus.NETWORK_ERROR, ConnectionStatus.fromError(AiChatError.Timeout()))
        assertEquals(ConnectionStatus.NETWORK_ERROR, ConnectionStatus.fromError(AiChatError.DnsFailure("example.invalid")))
        assertTrue(ConnectionStatus.AUTH_FAILURE.isFailure)
        assertFalse(ConnectionStatus.CONNECTED.isFailure)
    }

    @Test
    fun providerConnectionTracker_persistsAcrossInstancesAndRedactsSecrets() {
        val context = RuntimeEnvironment.getApplication()
        val tracker1 = ProviderConnectionTracker(context)
        tracker1.markCleared(AiProviderType.OPENAI)
        tracker1.markFailure(
            providerType = AiProviderType.OPENAI,
            error = AiChatError.Unauthorized("Bad key sk-1234567890abcdef"),
            latencyMs = 142L
        )

        val tracker2 = ProviderConnectionTracker(context)
        val record = tracker2.recordFor(AiProviderType.OPENAI)
        assertNotNull(record)
        assertEquals(ConnectionStatus.AUTH_FAILURE, record!!.status)
        assertEquals(142L, record.latencyMs)
        assertFalse(record.detail.orEmpty().contains("sk-1234567890abcdef"))
        assertTrue(record.detail.orEmpty().contains("[redacted]"))

        tracker2.markSuccess(AiProviderType.OPENAI, latencyMs = 88L, detail = "OK")
        val tracker3 = ProviderConnectionTracker(context)
        assertEquals(ConnectionStatus.CONNECTED, tracker3.statusFor(AiProviderType.OPENAI))
        tracker3.markCleared(AiProviderType.OPENAI)
    }
}
