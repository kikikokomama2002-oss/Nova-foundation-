package com.example.presentation.skydiving

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.skydiving.SkydivingSessionManager
import com.example.skydiving.SkydivingUiState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SkydivingViewModel(
    private val sessionManager: SkydivingSessionManager
) : ViewModel() {

    val uiState: StateFlow<SkydivingUiState> = sessionManager.uiState

    fun refreshCapabilities() {
        viewModelScope.launch {
            sessionManager.refreshCapabilities()
        }
    }

    fun refreshObservation() {
        viewModelScope.launch {
            sessionManager.refreshScreenObservation()
        }
    }

    fun reportMicPermissionDenied(permanentlyDenied: Boolean = false) {
        sessionManager.reportMicPermissionDenied(permanentlyDenied)
    }

    fun startSession() {
        viewModelScope.launch {
            sessionManager.startSession(launchOverlayIfPermitted = true)
        }
    }

    fun pauseSession() {
        sessionManager.pauseSession()
    }

    fun resumeSession() {
        viewModelScope.launch {
            sessionManager.resumeSession()
        }
    }

    fun stopSession() {
        sessionManager.stopSession()
    }

    fun toggleListening() {
        sessionManager.toggleListening()
    }

    fun interruptSpeech() {
        sessionManager.interruptSpeech()
    }

    fun toggleResponseVisibility() {
        sessionManager.toggleResponseAreaVisibility()
    }

    fun toggleResponseExpanded() {
        sessionManager.toggleResponseExpanded()
    }

    fun dismissResponseArea() {
        sessionManager.dismissResponseArea()
    }

    fun setContinuousListening(enabled: Boolean) {
        sessionManager.setContinuousListening(enabled)
    }

    fun setVoiceFeedbackEnabled(enabled: Boolean) {
        sessionManager.setVoiceFeedbackEnabled(enabled)
    }

    fun approvePendingAuthorization() {
        viewModelScope.launch {
            sessionManager.approvePendingAuthorization()
        }
    }

    fun denyPendingAuthorization() {
        sessionManager.denyPendingAuthorization()
    }

    fun submitTextCommand(command: String) {
        val clean = command.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            sessionManager.handleVoiceCommand(clean)
        }
    }
}
