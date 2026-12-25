package com.example.presentation.voice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.domain.model.VoiceInputEngine
import com.example.domain.model.VoiceSettings
import com.example.domain.repository.PreferencesRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class VoiceViewModel(
    private val preferencesRepository: PreferencesRepository
) : ViewModel() {

    val voiceSettings: StateFlow<VoiceSettings> = preferencesRepository.preferencesFlow
        .map { it.voiceSettings }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = VoiceSettings()
        )

    fun setEngine(engine: VoiceInputEngine) {
        update { it.copy(speechInputEngine = engine) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        update { it.copy(ttsEnabled = enabled) }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        update { it.copy(wakeWordEnabled = enabled) }
    }

    fun setAutoReadResponses(enabled: Boolean) {
        update { it.copy(autoReadResponses = enabled) }
    }

    fun setLanguageCode(code: String) {
        update { it.copy(languageCode = code) }
    }

    fun setSpeechRate(rate: Float) {
        update { it.copy(ttsSpeechRate = rate) }
    }

    private fun update(transform: (VoiceSettings) -> VoiceSettings) {
        viewModelScope.launch {
            preferencesRepository.updateVoiceSettings(transform(voiceSettings.value))
        }
    }
}
