package com.example.presentation.permissions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.automation.NovaAccessibilityService
import com.example.domain.model.SystemPermissionState
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.SafGrantRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

data class PermissionsUiState(
    val permissions: List<SystemPermissionState> = emptyList(),
    val safGrantedUris: List<String> = emptyList(),
    val lastCheckedMillis: Long = System.currentTimeMillis(),
    val feedbackMessage: String? = null
)

class PermissionsViewModel(
    private val permissionRepository: PermissionRepository,
    private val safGrantRepository: SafGrantRepository? = null,
    accessibilityStateFlow: StateFlow<NovaAccessibilityService.AccessibilityConnectionState> =
        NovaAccessibilityService.connectionStateFlow
) : ViewModel() {

    private val _uiState = MutableStateFlow(loadState())
    val uiState: StateFlow<PermissionsUiState> = _uiState.asStateFlow()

    init {
        var lastAccessibilityState = accessibilityStateFlow.value
        viewModelScope.launch {
            accessibilityStateFlow.collect { state ->
                if (state != lastAccessibilityState) {
                    lastAccessibilityState = state
                    refresh()
                }
            }
        }
    }

    private fun loadState(feedback: String? = null): PermissionsUiState = PermissionsUiState(
        permissions = permissionRepository.checkAllPermissions(),
        safGrantedUris = safGrantRepository?.getPersistedTreeUris().orEmpty(),
        lastCheckedMillis = System.currentTimeMillis(),
        feedbackMessage = feedback
    )

    fun refresh(feedback: String? = null) {
        _uiState.value = loadState(feedback)
    }

    fun onSafTreeGranted(uriString: String) {
        safGrantRepository?.persistTreeUri(uriString)
        refresh(feedback = "Folder access granted via Storage Access Framework.")
    }

    fun revokeSafTree(uriString: String) {
        safGrantRepository?.revokeTreeUri(uriString)
        refresh(feedback = "Revoked folder access.")
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        refresh(
            feedback = if (granted) {
                "Local NOVA notification permission granted."
            } else {
                "Notification permission denied. Local reminders remain disabled."
            }
        )
    }
}
