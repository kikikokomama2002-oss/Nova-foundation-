package com.example.presentation.shizuku

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.shizuku.CapabilitySummaryCounts
import com.example.shizuku.DeviceCapabilityManager
import com.example.shizuku.DeviceCapabilitySpec
import com.example.shizuku.SetupGuideStep
import com.example.shizuku.ShizukuManager
import com.example.shizuku.ShizukuStatusSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class ShizukuUiState(
    val snapshot: ShizukuStatusSnapshot = ShizukuStatusSnapshot(),
    val capabilities: List<DeviceCapabilitySpec> = emptyList(),
    val summary: CapabilitySummaryCounts = CapabilitySummaryCounts(),
    val diagnostics: Map<String, String> = emptyMap(),
    val feedbackMessage: String? = null,
    val wirelessGuideSteps: List<SetupGuideStep> = ShizukuManager.wirelessDebuggingGuideSteps(),
    val rootGuideSteps: List<SetupGuideStep> = ShizukuManager.rootModeGuideSteps(),
    val postRebootNote: String = ShizukuManager.postRebootNote()
)

class ShizukuViewModel(
    private val shizukuManager: ShizukuManager,
    private val capabilityManager: DeviceCapabilityManager
) : ViewModel() {

    private val capabilitiesFlow = MutableStateFlow<List<DeviceCapabilitySpec>>(emptyList())
    private val diagnosticsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    private val feedbackFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<ShizukuUiState> = combine(
        shizukuManager.statusFlow,
        capabilitiesFlow,
        diagnosticsFlow,
        feedbackFlow
    ) { snapshot, capabilities, diagnostics, feedback ->
        ShizukuUiState(
            snapshot = snapshot,
            capabilities = capabilities,
            summary = capabilityManager.summaryCounts(capabilities),
            diagnostics = diagnostics,
            feedbackMessage = feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ShizukuUiState(snapshot = shizukuManager.statusFlow.value)
    )

    init {
        refreshAll()
    }

    fun refreshAll() {
        val snap = shizukuManager.refreshStatus()
        val specs = capabilityManager.evaluateAll()
        capabilitiesFlow.value = specs
        diagnosticsFlow.value = shizukuManager.readDiagnosticSettings()
        if (feedbackFlow.value == null && snap.lastError != null) {
            feedbackFlow.value = snap.lastError
        }
    }

    fun checkConnectionAndRefresh() {
        val snap = shizukuManager.refreshStatus()
        capabilitiesFlow.value = capabilityManager.evaluateAll()
        diagnosticsFlow.value = shizukuManager.readDiagnosticSettings()
        feedbackFlow.value = "${snap.connectionState.label}: ${snap.statusDetail}"
    }

    fun requestPermission() {
        val (ok, message) = shizukuManager.requestPermission()
        capabilitiesFlow.value = capabilityManager.evaluateAll()
        feedbackFlow.value = if (ok) message else message
    }

    fun clearFeedback() {
        feedbackFlow.value = null
    }
}
