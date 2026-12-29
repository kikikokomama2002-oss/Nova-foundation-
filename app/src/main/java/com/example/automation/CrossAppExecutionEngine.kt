package com.example.automation

import android.content.Context
import android.content.Intent
import com.example.domain.model.ExecutionMethod
import com.example.shizuku.ShizukuManager
import com.example.tools.AppDiscoveryEngine
import com.example.tools.AppMatchResult
import kotlinx.coroutines.delay

/**
 * Unified, extensible Cross-Application Execution Engine.
 *
 * Evaluates execution strategies in deterministic reliability order:
 * 1. NATIVE_API (Calendar/Clock/official contracts when applicable)
 * 2. APP_INTEGRATION (modular AppIntegrationAdapter registry)
 * 3. TARGETED_INTENT (explicit ComponentName ACTION_SEND/LAUNCH bypassing Share Sheets)
 * 4. SHIZUKU_ENHANCED (honestly reports availability & limits; NOT a universal UI automation replacement)
 * 5. ACCESSIBILITY_AUTOMATION (UiAutomationStateMachine when NovaAccessibilityService is connected)
 * 6. USER_HANDOFF (last resort, only when allowShareSheetFallback = true or no direct path exists)
 */
class CrossAppExecutionEngine(
    private val context: Context,
    val integrationRegistry: AppIntegrationRegistry,
    private val uiAutomationBridge: AccessibilityUiAutomationBridge,
    private val shizukuManager: ShizukuManager? = null,
    private val appDiscoveryEngine: AppDiscoveryEngine = AppDiscoveryEngine(context),
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() }
) {

    fun listRegisteredStrategies(): List<ExecutionStrategy> = ExecutionStrategy.entries.sortedBy { it.priority }

    fun describeAutomationReadiness(): Map<String, String> {
        val shizukuStatus = shizukuManager?.statusFlow?.value
        return linkedMapOf(
            "accessibility_declared" to uiAutomationBridge.isServiceDeclared.toString(),
            "accessibility_enabled_in_settings" to uiAutomationBridge.isEnabledInSettings.toString(),
            "accessibility_connected" to uiAutomationBridge.isServiceConnected.toString(),
            "accessibility_status" to uiAutomationBridge.statusSummary,
            "accessibility_config_xml" to "res/xml/nova_accessibility_service.xml",
            "shizuku_authorized" to (shizukuStatus?.isAuthorized == true).toString(),
            "shizuku_access_mode" to (shizukuStatus?.accessMode?.label ?: "Unavailable"),
            "registered_adapters" to integrationRegistry.listAdapters().joinToString(", ") { it.id },
            "direct_share_bypass_available" to "true",
            "limitations" to uiAutomationBridge.listLimitations().joinToString(" | ")
        )
    }

    suspend fun runSettingsBatterySelfTest(
        isCancelled: () -> Boolean = { false }
    ): AccessibilitySelfTestReport = uiAutomationBridge.runSettingsBatterySelfTest(isCancelled = isCancelled)

    val isAccessibilityConnected: Boolean
        get() = uiAutomationBridge.isServiceConnected

    fun accessibilityUnavailableErrorType(): com.example.domain.model.ToolErrorType = when {
        !uiAutomationBridge.isServiceDeclared -> com.example.domain.model.ToolErrorType.UNSUPPORTED_OPERATION
        uiAutomationBridge.isEnabledInSettings && !uiAutomationBridge.isServiceConnected ->
            com.example.domain.model.ToolErrorType.EXECUTION_FAILED
        else -> com.example.domain.model.ToolErrorType.PERMISSION_DENIED
    }

    suspend fun execute(
        request: CrossAppRequest,
        isCancelled: () -> Boolean = { false }
    ): CrossAppExecutionResult {
        val attempts = mutableListOf<StrategyAttemptRecord>()
        val activeDriver = uiAutomationBridge.currentDriver()

        // Strict Accessibility-only mode: NEVER substitute Intents, native APIs, Shizuku, or Share Sheets.
        if (request.accessibilityOnly) {
            if (activeDriver == null || !activeDriver.isConnected) {
                val reason = uiAutomationBridge.statusSummary
                attempts.add(
                    StrategyAttemptRecord(
                        strategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                        attempted = false,
                        succeeded = false,
                        reason = reason
                    )
                )
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "Accessibility-Only Mode (Service Not Active)",
                    targetAppName = request.targetAppQuery,
                    targetPackage = request.targetPackage,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = if (uiAutomationBridge.isEnabledInSettings) {
                        ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
                    } else {
                        ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
                    },
                    remainingUserAction = uiAutomationBridge.getServiceStatus().detailMessage,
                    verified = false,
                    summary = "Accessibility-only execution blocked: $reason",
                    errorDetail = uiAutomationBridge.getServiceStatus().detailMessage,
                    strategyAttempts = attempts
                )
            }
            if (request.automationSteps.isEmpty()) {
                val msg = "Accessibility-only mode requires explicit automation steps."
                attempts.add(
                    StrategyAttemptRecord(
                        strategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                        attempted = false,
                        succeeded = false,
                        reason = msg
                    )
                )
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "Accessibility-Only Mode (No Steps Provided)",
                    targetAppName = request.targetAppQuery,
                    targetPackage = request.targetPackage,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = false,
                    manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                    remainingUserAction = null,
                    verified = false,
                    summary = msg,
                    errorDetail = msg,
                    strategyAttempts = attempts
                )
            }
            val machine = UiAutomationStateMachine(
                driver = activeDriver,
                delayFn = delayFn,
                clockFn = clockFn,
                ownPackageName = context.packageName
            )
            val uiReport = machine.executeWorkflow(request.automationSteps, isCancelled = isCancelled)
            val verified = uiReport.completed && uiReport.reachedStage.isFullyVerifiedCompletion
            attempts.add(
                StrategyAttemptRecord(
                    strategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                    attempted = true,
                    succeeded = uiReport.completed,
                    reason = "${uiReport.finalState.label}: ${uiReport.reachedStage.label}"
                )
            )
            return CrossAppExecutionResult(
                success = uiReport.completed,
                stage = uiReport.reachedStage,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                executionMethodDetail = "Accessibility-Only (${activeDriver.driverLabel})",
                targetAppName = request.targetAppQuery,
                targetPackage = uiReport.lastSnapshot?.packageName ?: request.targetPackage,
                targetComponent = uiReport.lastSnapshot?.activityName,
                chooserBypassed = true,
                manualInterventionRequired = !verified || uiReport.manualInterventionRequired,
                manualInterventionReason = uiReport.manualInterventionReason,
                remainingUserAction = if (verified) null else uiReport.failureReason,
                verified = verified,
                summary = if (uiReport.completed) {
                    "Accessibility-only workflow completed at stage ${uiReport.reachedStage.label}."
                } else {
                    "Accessibility-only workflow stopped (${uiReport.finalState.label}): ${uiReport.failureReason}"
                },
                contentPreview = request.body?.take(240),
                errorDetail = uiReport.failureReason,
                strategyAttempts = attempts,
                uiTransitions = uiReport.transitions
            )
        }

        // 1 & 2. Evaluate registered modular adapters (sorted by priority; NATIVE_API adapters have priority <= 5)
        var lastMeaningfulAdapterFailure: CrossAppExecutionResult? = null
        val candidates = integrationRegistry.findCandidates(request, context)
        if (candidates.isEmpty()) {
            attempts.add(
                StrategyAttemptRecord(
                    strategy = ExecutionStrategy.APP_INTEGRATION,
                    attempted = false,
                    succeeded = false,
                    reason = "No matching adapter registered for ${request.capability.label}"
                )
            )
        } else {
            for (adapter in candidates) {
                val adapterStrategy = if (adapter.priority <= 5) {
                    ExecutionStrategy.NATIVE_API
                } else {
                    ExecutionStrategy.APP_INTEGRATION
                }
                val result = adapter.execute(request, context, activeDriver)
                attempts.add(
                    StrategyAttemptRecord(
                        strategy = result.selectedStrategy,
                        attempted = true,
                        succeeded = result.success,
                        reason = "${adapter.id}: ${result.stage.label}"
                    )
                )
                if (result.success) {
                    return result.copy(strategyAttempts = attempts + result.strategyAttempts)
                }
                // Stop immediately on ambiguous target, confirmation gates, or uncertain send outcomes (never retry).
                if (result.manualInterventionReason == ManualInterventionReason.AMBIGUOUS_TARGET ||
                    result.manualInterventionReason == ManualInterventionReason.SENSITIVE_CONFIRMATION ||
                    result.metadata["do_not_retry"] == "true" ||
                    result.metadata["whatsapp_send_state"] == WhatsAppSendState.SEND_OUTCOME_UNCERTAIN.name
                ) {
                    return result.copy(strategyAttempts = attempts + result.strategyAttempts)
                }
                // Preserve real adapter failures so we don't overwrite them with generic boilerplate at the end.
                if (lastMeaningfulAdapterFailure == null ||
                    result.metadata.containsKey("whatsapp_send_state") ||
                    result.uiTransitions.isNotEmpty() ||
                    !result.errorDetail.isNullOrBlank()
                ) {
                    lastMeaningfulAdapterFailure = result
                }
                // If adapter failed because app doesn't expose direct flow, continue evaluating fallbacks
                if (adapterStrategy == ExecutionStrategy.NATIVE_API && candidates.size == 1) {
                    return result.copy(strategyAttempts = attempts + result.strategyAttempts)
                }
            }
        }

        // 3. Generic TARGETED_INTENT fallback bypassing Share Sheet chooser for arbitrary apps.
        // Never overwrite an adapter failure that already entered Accessibility automation.
        val adapterRanUiAutomation = lastMeaningfulAdapterFailure?.let {
            it.uiTransitions.isNotEmpty() || it.selectedStrategy == ExecutionStrategy.ACCESSIBILITY_AUTOMATION
        } == true
        if (!adapterRanUiAutomation && (
                request.capability == CrossAppCapability.CREATE_NOTE ||
                    request.capability == CrossAppCapability.SHARE_TEXT
                )
        ) {
            val targeted = tryGenericTargetedShare(request)
            if (targeted != null) {
                attempts.add(
                    StrategyAttemptRecord(
                        strategy = ExecutionStrategy.TARGETED_INTENT,
                        attempted = true,
                        succeeded = targeted.success,
                        reason = if (targeted.success) "Direct ComponentName launched" else (targeted.errorDetail ?: "failed")
                    )
                )
                if (targeted.success) {
                    return targeted.copy(strategyAttempts = attempts)
                }
            } else {
                attempts.add(
                    StrategyAttemptRecord(
                        strategy = ExecutionStrategy.TARGETED_INTENT,
                        attempted = false,
                        succeeded = false,
                        reason = "No explicit exported ACTION_SEND ComponentName resolved"
                    )
                )
            }
        }

        // 4. Shizuku Enhanced Mode check (explicitly truthful: Shizuku does NOT replace Accessibility UI control)
        val shizukuStatus = shizukuManager?.statusFlow?.value
        val shizukuReason = when {
            shizukuStatus == null -> "Shizuku manager not configured"
            !shizukuStatus.isAuthorized -> "Shizuku not running or authorized (${shizukuStatus.connectionState.label})"
            else -> "Shizuku (${shizukuStatus.accessMode.label}) active, but Shizuku does not provide universal arbitrary-app UI interaction"
        }
        attempts.add(
            StrategyAttemptRecord(
                strategy = ExecutionStrategy.SHIZUKU_ENHANCED,
                attempted = false,
                succeeded = false,
                reason = shizukuReason
            )
        )

        // 5. Standalone Accessibility UI Automation if connected AND explicit automation steps were provided
        if (activeDriver != null && activeDriver.isConnected && request.automationSteps.isNotEmpty()) {
            val machine = UiAutomationStateMachine(
                driver = activeDriver,
                delayFn = delayFn,
                clockFn = clockFn,
                ownPackageName = context.packageName
            )
            val uiReport = machine.executeWorkflow(request.automationSteps, isCancelled = isCancelled)
            val verified = uiReport.completed && uiReport.reachedStage.isFullyVerifiedCompletion
            attempts.add(
                StrategyAttemptRecord(
                    strategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                    attempted = true,
                    succeeded = uiReport.completed,
                    reason = "${uiReport.finalState.label}: ${uiReport.reachedStage.label}"
                )
            )
            return CrossAppExecutionResult(
                success = uiReport.completed,
                stage = uiReport.reachedStage,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                executionMethodDetail = "AccessibilityService (${activeDriver.driverLabel})",
                targetAppName = request.targetAppQuery,
                targetPackage = uiReport.lastSnapshot?.packageName ?: request.targetPackage,
                targetComponent = uiReport.lastSnapshot?.activityName,
                chooserBypassed = true,
                manualInterventionRequired = !verified || uiReport.manualInterventionRequired,
                manualInterventionReason = uiReport.manualInterventionReason,
                remainingUserAction = if (verified) null else uiReport.failureReason,
                verified = verified,
                summary = if (uiReport.completed) {
                    "UI automation completed at stage ${uiReport.reachedStage.label}."
                } else {
                    "UI automation stopped (${uiReport.finalState.label}): ${uiReport.failureReason}"
                },
                contentPreview = request.body?.take(240),
                errorDetail = uiReport.failureReason,
                strategyAttempts = attempts,
                uiTransitions = uiReport.transitions
            )
        } else {
            attempts.add(
                StrategyAttemptRecord(
                    strategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                    attempted = false,
                    succeeded = false,
                    reason = when {
                        activeDriver == null -> uiAutomationBridge.statusSummary
                        request.automationSteps.isEmpty() -> "No UI automation steps provided"
                        else -> "AccessibilityService disconnected"
                    }
                )
            )
        }

        // 6. Last-resort USER_HANDOFF (Android Share Sheet) ONLY when explicitly allowed
        val textPayload = listOfNotNull(
            request.title?.trim()?.takeIf { it.isNotEmpty() },
            request.body?.trim()?.takeIf { it.isNotEmpty() }
        ).joinToString("\n\n")

        if (request.allowShareSheetFallback && textPayload.isNotEmpty() &&
            (request.capability == CrossAppCapability.CREATE_NOTE || request.capability == CrossAppCapability.SHARE_TEXT)
        ) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                request.title?.trim()?.takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                putExtra(Intent.EXTRA_TEXT, textPayload)
            }
            val chooser = Intent.createChooser(sendIntent, "Complete action with").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val launched = intentLauncher(context, chooser)
            attempts.add(
                StrategyAttemptRecord(
                    strategy = ExecutionStrategy.USER_HANDOFF,
                    attempted = true,
                    succeeded = launched.isSuccess,
                    reason = if (launched.isSuccess) "Android Share Sheet opened (last resort)" else "Chooser launch failed"
                )
            )
            return CrossAppExecutionResult(
                success = launched.isSuccess,
                stage = if (launched.isSuccess) WorkflowStage.DESTINATION_OPENED else WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.USER_HANDOFF,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Android Share Sheet Chooser (Last-Resort Fallback)",
                targetAppName = request.targetAppQuery,
                targetPackage = request.targetPackage,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = true,
                manualInterventionReason = when {
                    !uiAutomationBridge.isServiceConnected && uiAutomationBridge.isEnabledInSettings ->
                        ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
                    !uiAutomationBridge.isServiceConnected ->
                        ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
                    else -> ManualInterventionReason.UNSUPPORTED_APP_FLOW
                },
                remainingUserAction = "Select your destination app in the Android Share Sheet and confirm saving.",
                verified = false,
                summary = if (launched.isSuccess) {
                    "No direct target could be resolved; fell back to Android Share Sheet for manual selection."
                } else {
                    "Failed to open Android Share Sheet fallback."
                },
                contentPreview = textPayload.take(240),
                errorDetail = launched.exceptionOrNull()?.message,
                strategyAttempts = attempts
            )
        }

        if (lastMeaningfulAdapterFailure != null) {
            return lastMeaningfulAdapterFailure.copy(
                strategyAttempts = attempts + lastMeaningfulAdapterFailure.strategyAttempts
            )
        }

        val finalReason = when {
            !uiAutomationBridge.isServiceConnected && uiAutomationBridge.isEnabledInSettings ->
                ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
            !uiAutomationBridge.isServiceConnected -> ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
            shizukuStatus?.isAuthorized != true -> ManualInterventionReason.SHIZUKU_NOT_AUTHORIZED
            else -> ManualInterventionReason.UNSUPPORTED_APP_FLOW
        }
        val targetLabel = request.targetAppQuery ?: request.targetPackage ?: request.capability.label
        val nextAction = when (finalReason) {
            ManualInterventionReason.ACCESSIBILITY_DISCONNECTED ->
                "NOVA Accessibility is already enabled in Settings, but its binder is disconnected. Wait briefly or toggle it off and back on, or re-run with allow_share_sheet=true."
            else ->
                "Enable optional Accessibility automation or re-run with allow_share_sheet=true to pick an app manually."
        }
        return CrossAppExecutionResult(
            success = false,
            stage = WorkflowStage.BLOCKED,
            selectedStrategy = ExecutionStrategy.USER_HANDOFF,
            executionMethod = ExecutionMethod.UNAVAILABLE,
            executionMethodDetail = "No Direct Strategy Available",
            targetAppName = request.targetAppQuery,
            targetPackage = request.targetPackage,
            targetComponent = null,
            chooserBypassed = false,
            manualInterventionRequired = true,
            manualInterventionReason = finalReason,
            remainingUserAction = nextAction,
            verified = false,
            summary = "Could not complete ${request.capability.label} for \"$targetLabel\" without user handoff.",
            contentPreview = textPayload.take(240).ifBlank { null },
            errorDetail = "All direct strategies unavailable or failed.",
            strategyAttempts = attempts
        )
    }

    private fun tryGenericTargetedShare(request: CrossAppRequest): CrossAppExecutionResult? {
        val targetQuery = request.targetPackage?.takeIf { it.isNotBlank() }
            ?: request.targetAppQuery?.takeIf { it.isNotBlank() }
            ?: return null
        val match = appDiscoveryEngine.resolve(targetQuery)
        val app = (match as? AppMatchResult.Exact)?.app ?: return null
        val comp = DirectShareComponentResolver.resolveDirectSendComponent(context, app.packageName, "text/plain")
            ?: return null
        val payload = listOfNotNull(
            request.title?.trim()?.takeIf { it.isNotEmpty() },
            request.body?.trim()?.takeIf { it.isNotEmpty() }
        ).joinToString("\n\n")
        if (payload.isEmpty()) return null

        val intent = Intent(Intent.ACTION_SEND).apply {
            component = comp
            type = "text/plain"
            request.title?.trim()?.takeIf { it.isNotEmpty() }?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            putExtra(Intent.EXTRA_TEXT, payload)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = intentLauncher(context, intent)
        return CrossAppExecutionResult(
            success = launched.isSuccess,
            stage = if (launched.isSuccess) WorkflowStage.CONTENT_COMPOSED else WorkflowStage.BLOCKED,
            selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
            executionMethod = ExecutionMethod.INTENT_HANDOFF,
            executionMethodDetail = "Direct ACTION_SEND ComponentName (${comp.flattenToShortString()}) — Share Sheet Bypassed",
            targetAppName = app.appName,
            targetPackage = app.packageName,
            targetComponent = comp.flattenToShortString(),
            chooserBypassed = true,
            manualInterventionRequired = true,
            manualInterventionReason = when {
                !uiAutomationBridge.isServiceConnected && uiAutomationBridge.isEnabledInSettings ->
                    ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
                !uiAutomationBridge.isServiceConnected ->
                    ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
                else -> ManualInterventionReason.UNSUPPORTED_APP_FLOW
            },
            remainingUserAction = "Finish and confirm inside ${app.appName}.",
            verified = false,
            summary = if (launched.isSuccess) {
                "Opened ${app.appName} directly with prepared text (Share Sheet bypassed)."
            } else {
                launched.exceptionOrNull()?.message ?: "Failed to launch ${app.appName}."
            },
            contentPreview = payload.take(240),
            errorDetail = launched.exceptionOrNull()?.message
        )
    }
}
