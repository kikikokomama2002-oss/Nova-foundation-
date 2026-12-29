package com.example.skydiving

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

/**
 * Events emitted by speech-to-text listening sessions.
 */
sealed interface SkydivingSpeechEvent {
    data object ReadyForSpeech : SkydivingSpeechEvent
    data object SpeechStarted : SkydivingSpeechEvent
    data class PartialResult(val text: String) : SkydivingSpeechEvent
    data class FinalResult(val text: String, val confidence: Float? = null) : SkydivingSpeechEvent
    data class RmsChanged(val rmsDb: Float) : SkydivingSpeechEvent
    data class Error(val code: Int, val message: String, val isNoMatchOrTimeout: Boolean) : SkydivingSpeechEvent
    data object Stopped : SkydivingSpeechEvent
}

/**
 * Abstract STT + TTS contract so SKYDIVING voice lifecycle, barge-in interruption,
 * and recognition error handling can be tested deterministically on the JVM.
 */
interface SkydivingVoiceController {
    val isListening: StateFlow<Boolean>
    val isSpeaking: StateFlow<Boolean>
    val isTtsReady: StateFlow<Boolean>
    val ttsError: StateFlow<String?>
        get() = MutableStateFlow(null)

    fun isRecognitionAvailable(): Boolean
    fun startListening(languageCode: String, onEvent: (SkydivingSpeechEvent) -> Unit)
    fun stopListening()
    fun speak(
        text: String,
        speechRate: Float = 1.0f,
        languageCode: String = "en-US",
        onComplete: () -> Unit = {}
    )
    fun interruptSpeech()
    fun release()
}

/**
 * Android SpeechRecognizer + TextToSpeech implementation.
 * All SpeechRecognizer calls are marshaled onto the main Looper as required by Android SDK.
 * Supports immediate TTS interruption (barge-in) and clean resource teardown on stop.
 */
class AndroidSkydivingVoiceController(
    context: Context
) : SkydivingVoiceController {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isTtsReady = MutableStateFlow(false)
    override val isTtsReady: StateFlow<Boolean> = _isTtsReady.asStateFlow()

    private val _ttsError = MutableStateFlow<String?>(null)
    override val ttsError: StateFlow<String?> = _ttsError.asStateFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var activeCallback: ((SkydivingSpeechEvent) -> Unit)? = null
    private var pendingSpeechDone: (() -> Unit)? = null
    private var activeUtteranceId: String? = null
    private var released = false

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            textToSpeech = TextToSpeech(appContext) { status ->
                if (released) return@TextToSpeech
                val ready = status == TextToSpeech.SUCCESS
                _isTtsReady.value = ready
                _ttsError.value = if (ready) null else "Text-to-Speech unavailable (status $status)."
                if (ready) {
                    textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _isSpeaking.value = true
                        }

                        override fun onDone(utteranceId: String?) {
                            if (utteranceId == activeUtteranceId) {
                                _isSpeaking.value = false
                                val cb = pendingSpeechDone
                                pendingSpeechDone = null
                                activeUtteranceId = null
                                cb?.let { mainHandler.post(it) }
                            }
                        }

                        @Deprecated("Deprecated in Android API")
                        override fun onError(utteranceId: String?) {
                            handleTtsStopped(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            handleTtsStopped(utteranceId)
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            handleTtsStopped(utteranceId)
                        }
                    })
                }
            }
        }.onFailure { err ->
            _isTtsReady.value = false
            _ttsError.value = "Text-to-Speech failed to initialize: ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun handleTtsStopped(utteranceId: String?) {
        if (utteranceId == activeUtteranceId) {
            _isSpeaking.value = false
            val cb = pendingSpeechDone
            pendingSpeechDone = null
            activeUtteranceId = null
            cb?.let { mainHandler.post(it) }
        }
    }

    override fun isRecognitionAvailable(): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    override fun startListening(languageCode: String, onEvent: (SkydivingSpeechEvent) -> Unit) {
        runOnMain {
            if (released) return@runOnMain
            if (!isRecognitionAvailable()) {
                _isListening.value = false
                onEvent(
                    SkydivingSpeechEvent.Error(
                        code = SpeechRecognizer.ERROR_CLIENT,
                        message = "No speech recognition service is available on this device.",
                        isNoMatchOrTimeout = false
                    )
                )
                return@runOnMain
            }

            // Interrupt any active TTS playback before opening mic to avoid echo feedback.
            interruptSpeechInternal()

            stopListeningInternal(emitStopped = false)
            activeCallback = onEvent

            val recognizer = runCatching {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }.getOrElse { err ->
                _isListening.value = false
                onEvent(
                    SkydivingSpeechEvent.Error(
                        code = SpeechRecognizer.ERROR_CLIENT,
                        message = "Unable to start speech recognizer: ${err.message ?: err.javaClass.simpleName}",
                        isNoMatchOrTimeout = false
                    )
                )
                return@runOnMain
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _isListening.value = true
                    activeCallback?.invoke(SkydivingSpeechEvent.ReadyForSpeech)
                }

                override fun onBeginningOfSpeech() {
                    activeCallback?.invoke(SkydivingSpeechEvent.SpeechStarted)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    activeCallback?.invoke(SkydivingSpeechEvent.RmsChanged(rmsdB))
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    _isListening.value = false
                }

                override fun onError(error: Int) {
                    _isListening.value = false
                    val isSoft = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    val message = mapSpeechError(error)
                    val cb = activeCallback
                    activeCallback = null
                    cb?.invoke(SkydivingSpeechEvent.Error(error, message, isNoMatchOrTimeout = isSoft))
                }

                override fun onResults(results: Bundle?) {
                    _isListening.value = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                    val best = matches.firstOrNull()?.trim().orEmpty()
                    val cb = activeCallback
                    activeCallback = null
                    if (best.isBlank()) {
                        cb?.invoke(
                            SkydivingSpeechEvent.Error(
                                code = SpeechRecognizer.ERROR_NO_MATCH,
                                message = "Didn't catch a command.",
                                isNoMatchOrTimeout = true
                            )
                        )
                    } else {
                        cb?.invoke(
                            SkydivingSpeechEvent.FinalResult(
                                text = best,
                                confidence = scores?.firstOrNull()
                            )
                        )
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        activeCallback?.invoke(SkydivingSpeechEvent.PartialResult(partial))
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode.ifBlank { "en-US" })
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_400L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_200L)
            }

            speechRecognizer = recognizer
            val started = runCatching {
                recognizer.startListening(intent)
                true
            }.getOrElse { err ->
                _isListening.value = false
                activeCallback = null
                runCatching { recognizer.cancel() }
                runCatching { recognizer.destroy() }
                speechRecognizer = null
                onEvent(
                    SkydivingSpeechEvent.Error(
                        code = SpeechRecognizer.ERROR_CLIENT,
                        message = "Speech listening failed: ${err.message ?: err.javaClass.simpleName}",
                        isNoMatchOrTimeout = false
                    )
                )
                false
            }
            if (started) {
                _isListening.value = true
            }
        }
    }

    override fun stopListening() {
        runOnMain {
            stopListeningInternal(emitStopped = true)
        }
    }

    private fun stopListeningInternal(emitStopped: Boolean) {
        val cb = activeCallback
        activeCallback = null
        _isListening.value = false
        speechRecognizer?.let { recognizer ->
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
        speechRecognizer = null
        if (emitStopped) {
            cb?.invoke(SkydivingSpeechEvent.Stopped)
        }
    }

    override fun speak(
        text: String,
        speechRate: Float,
        languageCode: String,
        onComplete: () -> Unit
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            mainHandler.post(onComplete)
            return
        }
        runOnMain {
            val tts = textToSpeech
            if (released || !_isTtsReady.value || tts == null) {
                mainHandler.post(onComplete)
                return@runOnMain
            }
            interruptSpeechInternal()
            val locale = Locale.forLanguageTag(languageCode.ifBlank { "en-US" })
            runCatching { tts.language = locale }
            runCatching { tts.setSpeechRate(speechRate.coerceIn(0.65f, 1.6f)) }
            val id = "skydiving_${UUID.randomUUID()}"
            activeUtteranceId = id
            pendingSpeechDone = onComplete
            _isSpeaking.value = true
            val result = runCatching {
                tts.speak(clean.take(420), TextToSpeech.QUEUE_FLUSH, null, id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                activeUtteranceId = null
                pendingSpeechDone = null
                _isSpeaking.value = false
                mainHandler.post(onComplete)
            }
        }
    }

    override fun interruptSpeech() {
        runOnMain {
            interruptSpeechInternal()
        }
    }

    private fun interruptSpeechInternal() {
        activeUtteranceId = null
        pendingSpeechDone = null
        if (_isSpeaking.value) {
            _isSpeaking.value = false
        }
        textToSpeech?.let { tts ->
            runCatching { tts.stop() }
        }
    }

    override fun release() {
        released = true
        runOnMain {
            stopListeningInternal(emitStopped = false)
            interruptSpeechInternal()
            _isTtsReady.value = false
            textToSpeech?.let { tts ->
                runCatching { tts.shutdown() }
            }
            textToSpeech = null
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        fun mapSpeechError(errorCode: Int): String = when (errorCode) {
            SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error."
            SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer client error."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
            SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition."
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network timed out."
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch a command."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy; wait a moment."
            SpeechRecognizer.ERROR_SERVER -> "Speech recognition service error."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
            else -> "Speech recognition failed (code $errorCode)."
        }
    }
}
