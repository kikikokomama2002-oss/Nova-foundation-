package com.example.presentation.tools

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.domain.model.PermissionStatus
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolCompatibilityReport
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionRequest
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolHealthRecord
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.repository.PermissionRepository
import com.example.domain.repository.PreferencesRepository
import com.example.domain.repository.SafGrantRepository
import com.example.domain.repository.ToolHealthRepository
import com.example.tools.ToolExecutionEngine
import com.example.tools.intelligence.ToolCompatibilityResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ToolsUiState(
    val tools: List<ToolDefinition> = emptyList(),
    val selectedCategory: ToolCategory? = null,
    val permissionStatuses: Map<String, PermissionStatus> = emptyMap(),
    val compatibilityReports: Map<String, ToolCompatibilityReport> = emptyMap(),
    val healthByTool: Map<String, ToolHealthRecord> = emptyMap(),
    val activeDialogTool: ToolDefinition? = null,
    val draftArgs: Map<String, String> = emptyMap(),
    val isRunning: Boolean = false,
    val lastResult: ToolExecutionResult? = null,
    val pendingConfirmation: ToolExecutionResult.NeedsConfirmation? = null,
    val safActiveTreeUri: String? = null,
    val safFolderLabel: String? = null,
    val safStatusSummary: String = "Not Granted",
    val safFeedback: String? = null,
    val discoveredAppCount: Int? = null
) {
    val filteredTools: List<ToolDefinition>
        get() = if (selectedCategory == null) tools else tools.filter { it.category == selectedCategory }

    val operationalCount: Int
        get() = tools.count { it.status == ToolImplementationStatus.OPERATIONAL }
}

class ToolsViewModel(
    private val toolExecutionEngine: ToolExecutionEngine,
    private val permissionRepository: PermissionRepository,
    private val preferencesRepository: PreferencesRepository,
    private val toolHealthRepository: ToolHealthRepository? = null,
    private val compatibilityResolver: ToolCompatibilityResolver? = null,
    private val safGrantRepository: SafGrantRepository? = null,
    private val dispatchGateway: com.example.agent.control.ExecutionDispatchGateway? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<ToolsUiState> = _uiState.asStateFlow()

    init {
        toolHealthRepository?.let { repo ->
            viewModelScope.launch {
                repo.observeAllHealth().collect { records ->
                    _uiState.update { state ->
                        state.copy(healthByTool = records.associateBy { it.toolId })
                    }
                }
            }
        }
    }

    private fun loadInitialState(): ToolsUiState {
        val permMap = permissionRepository.checkAllPermissions()
            .associate { it.type.id to it.status }
        val catalogue = toolExecutionEngine.getToolCatalogue()
        val compat = compatibilityResolver?.checkAll(catalogue).orEmpty()
        val treeUri = safGrantRepository?.getPersistedTreeUris()?.firstOrNull()
        val label = treeUri?.let { safGrantRepository?.getReadableFolderName(it) }
        val status = safGrantRepository?.getGrantStatusSummary(treeUri) ?: "Not Granted"
        return ToolsUiState(
            tools = catalogue,
            permissionStatuses = permMap,
            compatibilityReports = compat,
            safActiveTreeUri = treeUri,
            safFolderLabel = label,
            safStatusSummary = status
        )
    }

    fun refresh() {
        val permMap = permissionRepository.checkAllPermissions()
            .associate { it.type.id to it.status }
        val catalogue = toolExecutionEngine.getToolCatalogue()
        val compat = compatibilityResolver?.checkAll(catalogue).orEmpty()
        val treeUri = safGrantRepository?.getPersistedTreeUris()?.firstOrNull()
        val label = treeUri?.let { safGrantRepository?.getReadableFolderName(it) }
        val status = safGrantRepository?.getGrantStatusSummary(treeUri) ?: "Not Granted"
        _uiState.update {
            it.copy(
                tools = catalogue,
                permissionStatuses = permMap,
                compatibilityReports = compat,
                safActiveTreeUri = treeUri,
                safFolderLabel = label,
                safStatusSummary = status
            )
        }
    }

    fun persistSafTreeUri(uriString: String) {
        val repo = safGrantRepository ?: return
        val ok = repo.persistTreeUriWithResult(uriString)
        val label = repo.getReadableFolderName(uriString)
        val status = repo.getGrantStatusSummary(uriString)
        _uiState.update {
            it.copy(
                safFeedback = if (ok) "Working folder set to \"$label\" ($status)."
                else "Could not persist folder permission. Try selecting a different folder."
            )
        }
        refresh()
    }

    fun revokeSafTreeUri(uriString: String) {
        val repo = safGrantRepository ?: return
        repo.revokeTreeUri(uriString)
        _uiState.update { it.copy(safFeedback = "Working folder access revoked.") }
        refresh()
    }

    fun selectCategory(category: ToolCategory?) {
        _uiState.update { it.copy(selectedCategory = category) }
    }

    fun openRunDialog(tool: ToolDefinition) {
        val defaults = tool.parameters.associate { param ->
            param.name to (param.defaultValue ?: param.enumValues.firstOrNull().orEmpty())
        }
        _uiState.update {
            it.copy(
                activeDialogTool = tool,
                draftArgs = defaults,
                lastResult = null,
                pendingConfirmation = null
            )
        }
    }

    fun dismissDialog() {
        _uiState.update {
            it.copy(
                activeDialogTool = null,
                draftArgs = emptyMap(),
                lastResult = null,
                pendingConfirmation = null,
                isRunning = false
            )
        }
    }

    fun updateArg(name: String, value: String) {
        _uiState.update { state ->
            state.copy(draftArgs = state.draftArgs + (name to value))
        }
    }

    fun executeActiveTool(userConfirmed: Boolean = false) {
        val tool = _uiState.value.activeDialogTool ?: return
        val args = _uiState.value.draftArgs
            .filterValues { it.isNotBlank() }

        _uiState.update { it.copy(isRunning = true, pendingConfirmation = null) }
        viewModelScope.launch {
            val redact = runCatching {
                preferencesRepository.preferencesFlow.first().privacyRedactLogs
            }.getOrDefault(true)
            val gateway = dispatchGateway
            val result = if (gateway != null) {
                gateway.dispatchToolAction(
                    request = ToolExecutionRequest(
                        toolId = tool.id,
                        parameters = args,
                        requestedByConversationId = null,
                        userConfirmed = userConfirmed,
                        context = ToolExecutionContext(
                            source = com.example.agent.control.ExecutionDispatchGateway.SOURCE_TOOLS_UI,
                            userConfirmed = userConfirmed,
                            privacyRedactLogs = redact
                        )
                    ),
                    sourceTag = com.example.agent.control.ExecutionDispatchGateway.SOURCE_TOOLS_UI,
                    objective = "Tools UI ${tool.name}"
                )
            } else {
                ToolExecutionResult.Failed(
                    error = "ExecutionDispatchGateway unavailable; direct unserialized tool dispatch is disabled.",
                    errorType = com.example.domain.model.ToolErrorType.EXECUTION_FAILED
                )
            }
            _uiState.update {
                it.copy(
                    isRunning = false,
                    lastResult = result,
                    pendingConfirmation = result as? ToolExecutionResult.NeedsConfirmation
                )
            }
            refresh()
        }
    }
}
