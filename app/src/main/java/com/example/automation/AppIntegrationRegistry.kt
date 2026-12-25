package com.example.automation

import android.content.Context

/**
 * Modular integration contract allowing per-capability or per-application integrations
 * to plug into CrossAppExecutionEngine without modifying the Agent planner or orchestrator.
 */
interface AppIntegrationAdapter {
    val id: String
    val displayName: String
    val supportedCapabilities: Set<CrossAppCapability>
    val priority: Int get() = 50

    /**
     * Returns true when this adapter can genuinely handle the request on this device.
     */
    fun canHandle(request: CrossAppRequest, context: Context): Boolean

    /**
     * Executes the integration honestly and reports the real WorkflowStage achieved.
     */
    suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult
}

/**
 * Extensible registry storing all available AppIntegrationAdapter implementations.
 */
class AppIntegrationRegistry(
    initialAdapters: List<AppIntegrationAdapter> = emptyList()
) {
    private val adapters = mutableListOf<AppIntegrationAdapter>().apply {
        addAll(initialAdapters)
    }

    fun register(adapter: AppIntegrationAdapter) {
        synchronized(adapters) {
            adapters.removeAll { it.id == adapter.id }
            adapters.add(adapter)
            adapters.sortBy { it.priority }
        }
    }

    fun listAdapters(): List<AppIntegrationAdapter> = synchronized(adapters) {
        adapters.toList()
    }

    fun findCandidates(request: CrossAppRequest, context: Context): List<AppIntegrationAdapter> =
        synchronized(adapters) {
            adapters
                .filter { request.capability in it.supportedCapabilities && it.canHandle(request, context) }
                .sortedBy { it.priority }
        }
}
