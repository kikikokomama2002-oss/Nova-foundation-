package com.example.automation

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.example.domain.model.ExecutionMethod
import com.example.tools.AppDiscoveryEngine
import com.example.tools.AppMatchResult
import com.example.tools.ContactLookupResult
import com.example.tools.ContactResolver
import com.example.tools.DeviceActionIntentBuilder
import com.example.tools.DiscoveredApp
import kotlinx.coroutines.delay

/**
 * Resolves explicit ComponentName targets for standard Android actions so NOVA can
 * bypass generic Share Sheets and application choosers for arbitrary installed apps.
 */
object DirectShareComponentResolver {
    const val ACTION_CREATE_NOTE = "com.google.android.gms.actions.CREATE_NOTE"

    fun resolveCreateNoteComponent(context: Context, packageName: String): ComponentName? {
        val intent = Intent(ACTION_CREATE_NOTE).apply {
            setPackage(packageName)
            type = "text/plain"
        }
        val typed = queryBestExportedComponent(context, intent, packageName)
        if (typed != null) return typed
        val untyped = Intent(ACTION_CREATE_NOTE).apply { setPackage(packageName) }
        return queryBestExportedComponent(context, untyped, packageName)
    }

    fun resolveDirectSendComponent(
        context: Context,
        packageName: String,
        mimeType: String = "text/plain"
    ): ComponentName? {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            setPackage(packageName)
        }
        return queryBestExportedComponent(
            context = context,
            intent = intent,
            packageName = packageName,
            preferredNameTokens = listOf("note", "memo", "composer", "compose", "editor", "create", "share", "send")
        )
    }

    fun resolveDirectViewComponent(
        context: Context,
        packageName: String?,
        uri: Uri
    ): ComponentName? {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            if (!packageName.isNullOrBlank()) setPackage(packageName)
        }
        return queryBestExportedComponent(context, intent, packageName)
    }

    fun resolveLaunchComponent(context: Context, packageName: String): ComponentName? {
        return runCatching {
            val launch = context.packageManager.getLaunchIntentForPackage(packageName) ?: return null
            launch.component ?: queryBestExportedComponent(context, launch, packageName)
        }.getOrNull()
    }

    fun resolveDefaultIntentComponent(context: Context, intent: Intent): ComponentName? {
        return queryBestExportedComponent(context, intent, intent.`package`)
    }

    fun findAppsAcceptingMime(context: Context, mimeType: String = "text/plain"): List<DiscoveredApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_SEND).apply { type = mimeType }
        return runCatching {
            val matches = queryActivitiesCompat(pm, intent)
            matches.mapNotNull { info ->
                val ai = info.activityInfo ?: return@mapNotNull null
                if (!ai.exported) return@mapNotNull null
                val pkg = ai.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim()?.ifBlank { pkg } ?: pkg
                DiscoveredApp(
                    appName = label,
                    packageName = pkg,
                    canLaunch = true,
                    activityName = ai.name
                )
            }.distinctBy { it.packageName }
        }.getOrDefault(emptyList())
    }

    private fun queryBestExportedComponent(
        context: Context,
        intent: Intent,
        packageName: String?,
        preferredNameTokens: List<String> = emptyList()
    ): ComponentName? {
        val pm = context.packageManager
        return runCatching {
            val candidates = queryActivitiesCompat(pm, intent).mapNotNull { info ->
                val ai = info.activityInfo ?: return@mapNotNull null
                if (!ai.exported) return@mapNotNull null
                val pkg = ai.packageName ?: return@mapNotNull null
                if (!packageName.isNullOrBlank() && !pkg.equals(packageName, ignoreCase = true)) {
                    return@mapNotNull null
                }
                val name = ai.name ?: return@mapNotNull null
                ComponentName(pkg, name)
            }
            if (candidates.isEmpty()) return null
            if (preferredNameTokens.isEmpty()) return candidates.first()
            candidates.maxByOrNull { comp ->
                val lower = comp.className.lowercase()
                preferredNameTokens.withIndex().firstOrNull { (_, tok) -> lower.contains(tok) }
                    ?.let { preferredNameTokens.size - it.index } ?: 0
            }
        }.getOrNull()
    }

    private fun queryActivitiesCompat(pm: PackageManager, intent: Intent) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
}

internal fun defaultIntentLauncher(context: Context, intent: Intent): Result<Unit> = runCatching {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

internal fun resolveTargetApp(
    request: CrossAppRequest,
    discoveryEngine: AppDiscoveryEngine,
    fallbackSemanticQuery: String? = null
): AppMatchResult {
    val explicitPkg = request.targetPackage?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitPkg != null) {
        return discoveryEngine.resolve(explicitPkg)
    }
    val query = request.targetAppQuery?.trim()?.takeIf { it.isNotEmpty() }
        ?: fallbackSemanticQuery?.trim()?.takeIf { it.isNotEmpty() }
        ?: return AppMatchResult.NotFound(
            query = "",
            reason = "No target application was specified."
        )
    return discoveryEngine.resolve(query)
}

/**
 * Generic note-creation integration adapter supporting any installed notes app
 * (Samsung Notes, Google Keep, Notion, Joplin, OneNote, etc.) via:
 * 1. Explicit CREATE_NOTE ComponentName
 * 2. Explicit ACTION_SEND ComponentName (bypasses Android Share Sheet chooser!)
 * 3. Optional Accessibility UI automation continuation when NovaAccessibilityService is active
 */
class NotesIntegrationAdapter(
    private val appDiscoveryEngine: AppDiscoveryEngine,
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val editorPollAttempts: Int = 12,
    private val editorPollIntervalMs: Long = 300L,
    private val postSavePollAttempts: Int = 10,
    private val postSaveIntervalMs: Long = 250L
) : AppIntegrationAdapter {

    override val id: String = "generic_notes_adapter"
    override val displayName: String = "Direct Notes Integration Adapter"
    override val supportedCapabilities: Set<CrossAppCapability> = setOf(CrossAppCapability.CREATE_NOTE)
    override val priority: Int = 10

    override fun canHandle(request: CrossAppRequest, context: Context): Boolean {
        val match = resolveTargetApp(request, appDiscoveryEngine, fallbackSemanticQuery = "notes")
        return match is AppMatchResult.Exact || match is AppMatchResult.Ambiguous
    }

    override suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult {
        val title = request.title?.trim().orEmpty()
        val body = request.body?.trim().orEmpty()
        val combinedText = listOfNotNull(
            title.takeIf { it.isNotEmpty() },
            body.takeIf { it.isNotEmpty() }
        ).joinToString("\n\n")

        if (combinedText.isEmpty()) {
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                executionMethod = ExecutionMethod.UNAVAILABLE,
                executionMethodDetail = "Validation Failed (Empty Note Content)",
                targetAppName = request.targetAppQuery,
                targetPackage = request.targetPackage,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                remainingUserAction = "Provide a note title or body before creating a note.",
                verified = false,
                summary = "Cannot create note: both title and body were empty.",
                errorDetail = "Note content is empty."
            )
        }

        val match = resolveTargetApp(request, appDiscoveryEngine, fallbackSemanticQuery = "notes")
        val targetApp = when (match) {
            is AppMatchResult.Exact -> match.app
            is AppMatchResult.Ambiguous -> {
                val options = match.candidates.joinToString(", ") { "${it.app.appName} (${it.app.packageName})" }
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                    executionMethod = ExecutionMethod.LOCAL_REGISTRY,
                    executionMethodDetail = "AppDiscoveryEngine (Ambiguous Match)",
                    targetAppName = null,
                    targetPackage = null,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.AMBIGUOUS_TARGET,
                    remainingUserAction = "Specify which notes app to use: $options",
                    verified = false,
                    summary = "Multiple matching notes apps found: $options.",
                    contentPreview = combinedText.take(240),
                    errorDetail = "Ambiguous target app."
                )
            }
            is AppMatchResult.NotFound -> {
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "AppDiscoveryEngine (Target Not Found)",
                    targetAppName = request.targetAppQuery,
                    targetPackage = request.targetPackage,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                    remainingUserAction = "Install a notes app or specify an installed app name.",
                    verified = false,
                    summary = match.reason,
                    contentPreview = combinedText.take(240),
                    errorDetail = match.reason
                )
            }
        }

        val createNoteComp = DirectShareComponentResolver.resolveCreateNoteComponent(context, targetApp.packageName)
        val sendComp = if (createNoteComp == null) {
            DirectShareComponentResolver.resolveDirectSendComponent(context, targetApp.packageName, "text/plain")
        } else {
            null
        }

        val chosenComp = createNoteComp ?: sendComp
        val intent = when {
            createNoteComp != null -> Intent(DirectShareComponentResolver.ACTION_CREATE_NOTE).apply {
                component = createNoteComp
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title.ifBlank { "NOVA Note" })
                putExtra(Intent.EXTRA_TEXT, body.ifBlank { title })
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            sendComp != null -> Intent(Intent.ACTION_SEND).apply {
                component = sendComp
                type = "text/plain"
                if (title.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, combinedText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            else -> {
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "PackageManager (No Direct Note/Send Activity)",
                    targetAppName = targetApp.appName,
                    targetPackage = targetApp.packageName,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                    remainingUserAction = "Open ${targetApp.appName} directly or allow Share Sheet fallback.",
                    verified = false,
                    summary = "${targetApp.appName} does not expose a direct CREATE_NOTE or ACTION_SEND text activity.",
                    contentPreview = combinedText.take(240),
                    errorDetail = "No exported CREATE_NOTE or ACTION_SEND activity for ${targetApp.packageName}."
                )
            }
        }

        val launchResult = intentLauncher(context, intent)
        if (launchResult.isFailure) {
            val err = launchResult.exceptionOrNull()
            val reason = when (err) {
                is ActivityNotFoundException -> "Target activity not found in ${targetApp.appName}."
                is SecurityException -> "Android blocked launching ${chosenComp?.flattenToShortString()} directly."
                else -> err?.message ?: "Failed to launch ${targetApp.appName}."
            }
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Targeted Intent Launch Failed",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = if (err is SecurityException) {
                    ManualInterventionReason.ANDROID_RESTRICTION
                } else {
                    ManualInterventionReason.UNSUPPORTED_APP_FLOW
                },
                remainingUserAction = "Open ${targetApp.appName} manually and paste the prepared note content.",
                verified = false,
                summary = reason,
                contentPreview = combinedText.take(240),
                errorDetail = reason
            )
        }

        val mechanismLabel = if (createNoteComp != null) {
            "Direct CREATE_NOTE ComponentName (${createNoteComp.flattenToShortString()})"
        } else {
            "Direct ACTION_SEND ComponentName (${sendComp!!.flattenToShortString()})"
        }

        // If Accessibility UI automation is genuinely connected AND explicit steps are provided, run them.
        if (uiDriver != null && uiDriver.isConnected && request.automationSteps.isNotEmpty()) {
            val machine = UiAutomationStateMachine(uiDriver, delayFn = delayFn, clockFn = clockFn)
            val uiReport = machine.executeWorkflow(request.automationSteps)
            val reached = if (uiReport.completed && uiReport.reachedStage.isFullyVerifiedCompletion) {
                uiReport.reachedStage
            } else if (uiReport.reachedStage.ordinal > WorkflowStage.CONTENT_COMPOSED.ordinal && uiReport.completed) {
                uiReport.reachedStage
            } else {
                WorkflowStage.CONTENT_COMPOSED
            }
            val verifiedSaved = uiReport.completed && reached.isFullyVerifiedCompletion
            return CrossAppExecutionResult(
                success = uiReport.completed,
                stage = reached,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "$mechanismLabel + AccessibilityService (${uiDriver.driverLabel})",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = !verifiedSaved || uiReport.manualInterventionRequired,
                manualInterventionReason = if (verifiedSaved) {
                    ManualInterventionReason.NONE
                } else {
                    uiReport.manualInterventionReason.takeIf { it != ManualInterventionReason.NONE }
                        ?: ManualInterventionReason.UI_AUTOMATION_STOPPED
                },
                remainingUserAction = if (verifiedSaved) {
                    null
                } else {
                    uiReport.failureReason ?: "Verify and tap Save inside ${targetApp.appName}."
                },
                verified = verifiedSaved,
                summary = if (verifiedSaved) {
                    "Created and verified note saved in ${targetApp.appName} (Share Sheet bypassed)."
                } else {
                    "Opened ${targetApp.appName} directly with note content (Share Sheet bypassed), but UI automation stopped before confirmed save: ${uiReport.failureReason}"
                },
                contentPreview = combinedText.take(240),
                errorDetail = uiReport.failureReason,
                uiTransitions = uiReport.transitions
            )
        }

        // When Accessibility is connected and no explicit steps were supplied, run the
        // deterministic Notes Save & Persistence Verification pipeline:
        // OPEN_NOTES -> CONTENT_COMPOSED -> COMMIT_ACTION_READY -> COMMIT_ACTION_DISPATCHED
        // -> COMMIT_ACTION_OBSERVED -> VERIFY_PERSISTENCE (CONTENT_SAVED only with evidence).
        if (uiDriver != null && uiDriver.isConnected) {
            return executeDeterministicNotesSave(
                uiDriver = uiDriver,
                targetApp = targetApp,
                chosenComp = chosenComp,
                mechanismLabel = mechanismLabel,
                intentAction = intent.action.orEmpty(),
                title = title,
                body = body,
                combinedText = combinedText
            )
        }

        val noAutoReason = if (runCatching { NovaAccessibilityService.isServiceEnabledInSettings(context) }.getOrDefault(false)) {
            ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
        } else {
            ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
        }
        val remainingText = if (noAutoReason == ManualInterventionReason.ACCESSIBILITY_DISCONNECTED) {
            "NOVA UI Automation is enabled in Settings, but its binder is disconnected. Toggle it off/on in Accessibility Settings, or tap Save inside ${targetApp.appName}."
        } else {
            "Confirm and tap Save inside ${targetApp.appName} (enable NOVA UI Automation in Accessibility Settings for automated save verification)."
        }
        val summaryText = if (noAutoReason == ManualInterventionReason.ACCESSIBILITY_DISCONNECTED) {
            "Opened ${targetApp.appName} directly with the prepared note (Share Sheet bypassed). Automated save was skipped because AccessibilityService is enabled but disconnected."
        } else {
            "Opened ${targetApp.appName} directly with the prepared note (Share Sheet bypassed). Save state cannot be verified without an active AccessibilityService."
        }
        return CrossAppExecutionResult(
            success = true,
            stage = WorkflowStage.CONTENT_COMPOSED,
            selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
            executionMethod = ExecutionMethod.INTENT_HANDOFF,
            executionMethodDetail = "$mechanismLabel — Share Sheet Bypassed",
            targetAppName = targetApp.appName,
            targetPackage = targetApp.packageName,
            targetComponent = chosenComp?.flattenToShortString(),
            chooserBypassed = true,
            manualInterventionRequired = true,
            manualInterventionReason = noAutoReason,
            remainingUserAction = remainingText,
            verified = false,
            summary = summaryText,
            contentPreview = combinedText.take(240),
            metadata = mapOf(
                "note_title" to title.ifBlank { "NOVA Note" },
                "note_length_chars" to combinedText.length.toString(),
                "intent_action" to intent.action.orEmpty(),
                "accessibility_connected" to "false"
            )
        )
    }

    private suspend fun executeDeterministicNotesSave(
        uiDriver: UiAutomationDriver,
        targetApp: DiscoveredApp,
        chosenComp: android.content.ComponentName?,
        mechanismLabel: String,
        intentAction: String,
        title: String,
        body: String,
        combinedText: String
    ): CrossAppExecutionResult {
        val transitions = mutableListOf<UiStateTransitionRecord>()
        val uniqueMarker = title.takeIf { it.isNotBlank() } ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.take(36).orEmpty()

        // 1. Observe post-launch editor screen (poll generously for cold launch).
        var preSave: UiScreenSnapshot? = null
        val maxEditorPolls = editorPollAttempts.coerceAtLeast(1)
        for (attempt in 1..maxEditorPolls) {
            delayFn(editorPollIntervalMs)
            val candidate = uiDriver.captureScreen()
            if (candidate != null && candidate.packageName.equals(targetApp.packageName, ignoreCase = true)) {
                preSave = candidate
                break
            }
            if (attempt == maxEditorPolls) {
                preSave = candidate
            }
        }

        if (preSave == null || !preSave.packageName.equals(targetApp.packageName, ignoreCase = true)) {
            val observedPkg = preSave?.packageName ?: "none"
            transitions += UiStateTransitionRecord(
                stepId = "notes_observe_editor",
                state = UiAutomationRunState.FAILED,
                actionLabel = "ObserveEditor(${targetApp.packageName})",
                screenPackage = preSave?.packageName,
                outcome = "Expected ${targetApp.packageName}, observed $observedPkg",
                timestampMs = clockFn(),
                executionMethod = uiDriver.driverLabel
            )
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "$mechanismLabel + AccessibilityService (Editor Not Observed)",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remainingUserAction = "Switch to ${targetApp.appName}, verify the note content, and tap Save.",
                verified = false,
                summary = "Launched ${targetApp.appName}, but foreground screen was $observedPkg instead of the note editor; save was not attempted.",
                contentPreview = combinedText.take(240),
                uiTransitions = transitions,
                metadata = mapOf(
                    "note_title" to title.ifBlank { "NOVA Note" },
                    "intent_action" to intentAction,
                    "accessibility_connected" to "true",
                    "observed_package" to observedPkg
                )
            )
        }

        transitions += UiStateTransitionRecord(
            stepId = "notes_compose_observed",
            state = UiAutomationRunState.VERIFYING_STATE,
            actionLabel = "VerifyEditorForeground",
            screenPackage = preSave.packageName,
            outcome = "CONTENT_COMPOSED observed in ${preSave.packageName}",
            timestampMs = clockFn(),
            executionMethod = uiDriver.driverLabel
        )

        // 2. Locate concrete Save / Done / Check control on the live screen.
        val saveMatch = findUniqueNoteSaveControl(preSave)
        if (saveMatch !is SaveControlMatch.Found) {
            // Modern auto-save note apps (Samsung Notes / Keep) often commit on Navigate Up / Back instead of a "Save" button.
            val isAutoSaveApp = targetApp.packageName.lowercase() in AUTO_SAVE_NOTE_PACKAGES
            val markerInEditor = uniqueMarker.isNotBlank() && preSave.containsText(uniqueMarker)
            if (saveMatch is SaveControlMatch.NotFound && isAutoSaveApp && markerInEditor) {
                val navUpNode = findUniqueAutoSaveNavigateUpControl(preSave)
                val navLabel = navUpNode?.let {
                    it.contentDescription?.takeIf { d -> d.isNotBlank() }
                        ?: it.text?.takeIf { t -> t.isNotBlank() }
                        ?: it.viewIdResourceName?.substringAfterLast("/")
                        ?: "Navigate up"
                } ?: "Back"
                val exitDispatched = if (navUpNode != null) {
                    uiDriver.performClick(navUpNode.nodeId)
                } else {
                    uiDriver.performBack()
                }
                if (exitDispatched) {
                    transitions += UiStateTransitionRecord(
                        stepId = "notes_autosave_exit",
                        state = UiAutomationRunState.EXECUTING_ACTION,
                        actionLabel = "AutoSaveExit($navLabel)",
                        screenPackage = preSave.packageName,
                        outcome = "COMMIT_ACTION_DISPATCHED (auto-save exit via $navLabel)",
                        timestampMs = clockFn(),
                        executionMethod = uiDriver.driverLabel
                    )
                    var postSave: UiScreenSnapshot? = null
                    var persistence = PersistenceCheck(false, "Post-exit screen observation was unavailable.")
                    for (attempt in 1..postSavePollAttempts.coerceAtLeast(1)) {
                        delayFn(postSaveIntervalMs)
                        val candidate = uiDriver.captureScreen() ?: continue
                        postSave = candidate
                        persistence = evaluateNoteSavePersistence(preSave, candidate, navUpNode?.nodeId ?: "__autosave_back__", uniqueMarker, requireScreenOrActivityChange = true)
                        if (persistence.verified) break
                    }
                    transitions += UiStateTransitionRecord(
                        stepId = "notes_verify_persistence",
                        state = if (persistence.verified) UiAutomationRunState.COMPLETED else UiAutomationRunState.PAUSED_FOR_USER,
                        actionLabel = "VerifyAutoSavePersistence",
                        screenPackage = postSave?.packageName,
                        outcome = persistence.evidence,
                        timestampMs = clockFn(),
                        executionMethod = uiDriver.driverLabel
                    )
                    return if (persistence.verified) {
                        CrossAppExecutionResult(
                            success = true,
                            stage = WorkflowStage.CONTENT_SAVED,
                            selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                            executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                            executionMethodDetail = "$mechanismLabel + Auto-Save Exit Verified ($navLabel)",
                            targetAppName = targetApp.appName,
                            targetPackage = targetApp.packageName,
                            targetComponent = chosenComp?.flattenToShortString(),
                            chooserBypassed = true,
                            manualInterventionRequired = false,
                            manualInterventionReason = ManualInterventionReason.NONE,
                            remainingUserAction = null,
                            verified = true,
                            summary = "Created and verified auto-saved note in ${targetApp.appName}: ${persistence.evidence}",
                            contentPreview = combinedText.take(240),
                            uiTransitions = transitions,
                            metadata = mapOf(
                                "note_title" to title.ifBlank { "NOVA Note" },
                                "save_control" to navLabel,
                                "save_mode" to "autosave_exit",
                                "persistence_evidence" to persistence.evidence,
                                "accessibility_connected" to "true"
                            )
                        )
                    } else {
                        CrossAppExecutionResult(
                            success = false,
                            stage = WorkflowStage.COMMIT_ACTION_OBSERVED,
                            selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                            executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                            executionMethodDetail = "$mechanismLabel + Auto-Save Exit Unverified",
                            targetAppName = targetApp.appName,
                            targetPackage = targetApp.packageName,
                            targetComponent = chosenComp?.flattenToShortString(),
                            chooserBypassed = true,
                            manualInterventionRequired = true,
                            manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                            remainingUserAction = "Verify that the note was auto-saved in ${targetApp.appName}.",
                            verified = false,
                            summary = "Exited ${targetApp.appName} editor via $navLabel, but auto-save persistence could not be verified: ${persistence.evidence}",
                            contentPreview = combinedText.take(240),
                            errorDetail = persistence.evidence,
                            uiTransitions = transitions,
                            metadata = mapOf(
                                "note_title" to title.ifBlank { "NOVA Note" },
                                "save_control" to navLabel,
                                "save_mode" to "autosave_exit",
                                "persistence_evidence" to persistence.evidence,
                                "accessibility_connected" to "true"
                            )
                        )
                    }
                }
            }

            val (reason, detail) = when (saveMatch) {
                is SaveControlMatch.Ambiguous -> ManualInterventionReason.AMBIGUOUS_TARGET to
                    "Multiple matching Save controls found (${saveMatch.labels.joinToString(", ")}); refused to guess."
                SaveControlMatch.NotFound -> ManualInterventionReason.UNSUPPORTED_APP_FLOW to
                    "No unambiguous Save/Done control was visible in ${targetApp.appName}; stopped truthfully at CONTENT_COMPOSED."
                is SaveControlMatch.Found -> error("Unreachable: handled above")
            }
            transitions += UiStateTransitionRecord(
                stepId = "notes_locate_save",
                state = UiAutomationRunState.PAUSED_FOR_USER,
                actionLabel = "LocateSaveControl",
                screenPackage = preSave.packageName,
                outcome = detail,
                timestampMs = clockFn(),
                executionMethod = uiDriver.driverLabel
            )
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.CONTENT_COMPOSED,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "$mechanismLabel + AccessibilityService (Save Control Unavailable)",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = reason,
                remainingUserAction = "Confirm and tap Save inside ${targetApp.appName}.",
                verified = false,
                summary = "Opened ${targetApp.appName} with note content (Share Sheet bypassed). $detail",
                contentPreview = combinedText.take(240),
                errorDetail = detail,
                uiTransitions = transitions,
                metadata = mapOf(
                    "note_title" to title.ifBlank { "NOVA Note" },
                    "note_length_chars" to combinedText.length.toString(),
                    "intent_action" to intentAction,
                    "accessibility_connected" to "true"
                )
            )
        }

        val saveNode = saveMatch.node
        val saveLabel = saveNode.text?.takeIf { it.isNotBlank() }
            ?: saveNode.contentDescription?.takeIf { it.isNotBlank() }
            ?: saveNode.viewIdResourceName?.substringAfterLast("/")
            ?: saveNode.nodeId
        transitions += UiStateTransitionRecord(
            stepId = "notes_save_ready",
            state = UiAutomationRunState.RESOLVING_ELEMENT,
            actionLabel = "CommitActionReady($saveLabel)",
            screenPackage = preSave.packageName,
            outcome = "COMMIT_ACTION_READY: matched unique Save control \"$saveLabel\"",
            timestampMs = clockFn(),
            executionMethod = uiDriver.driverLabel
        )

        // 3. Dispatch Save AT MOST ONCE (reject stale/missing target before clicking).
        val clicked = uiDriver.performClick(saveNode.nodeId)
        if (!clicked) {
            val clickErr = uiDriver.lastActionError ?: "performClick returned false for \"$saveLabel\""
            transitions += UiStateTransitionRecord(
                stepId = "notes_save_dispatch",
                state = UiAutomationRunState.FAILED,
                actionLabel = "ActivateSave($saveLabel)",
                screenPackage = preSave.packageName,
                outcome = clickErr,
                timestampMs = clockFn(),
                executionMethod = uiDriver.driverLabel
            )
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.COMMIT_ACTION_READY,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                executionMethodDetail = "$mechanismLabel + Save Click Failed",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remainingUserAction = "Tap Save manually inside ${targetApp.appName}.",
                verified = false,
                summary = "Located Save control \"$saveLabel\" in ${targetApp.appName}, but clicking it failed: $clickErr",
                contentPreview = combinedText.take(240),
                errorDetail = clickErr,
                uiTransitions = transitions
            )
        }

        transitions += UiStateTransitionRecord(
            stepId = "notes_save_dispatch",
            state = UiAutomationRunState.EXECUTING_ACTION,
            actionLabel = "ActivateSave($saveLabel)",
            screenPackage = preSave.packageName,
            outcome = "COMMIT_ACTION_DISPATCHED (single dispatch)",
            timestampMs = clockFn(),
            executionMethod = uiDriver.driverLabel
        )

        // 4. Poll post-save screen & independently verify persistence (never trust click==true alone).
        var postSave: UiScreenSnapshot? = null
        var persistence = PersistenceCheck(false, "Post-save screen observation was unavailable.")
        for (attempt in 1..postSavePollAttempts.coerceAtLeast(1)) {
            delayFn(postSaveIntervalMs)
            val candidate = uiDriver.captureScreen() ?: continue
            postSave = candidate
            persistence = evaluateNoteSavePersistence(preSave, candidate, saveNode.nodeId, uniqueMarker)
            if (persistence.verified) break
        }
        transitions += UiStateTransitionRecord(
            stepId = "notes_observe_post_save",
            state = UiAutomationRunState.WAITING_FOR_TRANSITION,
            actionLabel = "ObservePostSave",
            screenPackage = postSave?.packageName,
            outcome = "COMMIT_ACTION_OBSERVED (activity=${postSave?.activityName ?: "unknown"})",
            timestampMs = clockFn(),
            executionMethod = uiDriver.driverLabel
        )
        transitions += UiStateTransitionRecord(
            stepId = "notes_verify_persistence",
            state = if (persistence.verified) UiAutomationRunState.COMPLETED else UiAutomationRunState.PAUSED_FOR_USER,
            actionLabel = "VerifyPersistence",
            screenPackage = postSave?.packageName,
            outcome = persistence.evidence,
            timestampMs = clockFn(),
            executionMethod = uiDriver.driverLabel
        )

        return if (persistence.verified) {
            CrossAppExecutionResult(
                success = true,
                stage = WorkflowStage.CONTENT_SAVED,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                executionMethodDetail = "$mechanismLabel + AccessibilityService Save Verified",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                remainingUserAction = null,
                verified = true,
                summary = "Created and verified note saved in ${targetApp.appName}: ${persistence.evidence}",
                contentPreview = combinedText.take(240),
                uiTransitions = transitions,
                metadata = mapOf(
                    "note_title" to title.ifBlank { "NOVA Note" },
                    "save_control" to saveLabel,
                    "persistence_evidence" to persistence.evidence,
                    "accessibility_connected" to "true"
                )
            )
        } else {
            CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.COMMIT_ACTION_OBSERVED,
                selectedStrategy = ExecutionStrategy.ACCESSIBILITY_AUTOMATION,
                executionMethod = ExecutionMethod.ACCESSIBILITY_SERVICE,
                executionMethodDetail = "$mechanismLabel + Save Dispatched (Persistence Unverified)",
                targetAppName = targetApp.appName,
                targetPackage = targetApp.packageName,
                targetComponent = chosenComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UI_AUTOMATION_STOPPED,
                remainingUserAction = "Verify that the note was actually saved in ${targetApp.appName} (NOVA did not re-tap Save).",
                verified = false,
                summary = "Tapped Save (\"$saveLabel\") in ${targetApp.appName}, but persistence could not be independently verified: ${persistence.evidence}",
                contentPreview = combinedText.take(240),
                errorDetail = persistence.evidence,
                uiTransitions = transitions,
                metadata = mapOf(
                    "note_title" to title.ifBlank { "NOVA Note" },
                    "save_control" to saveLabel,
                    "persistence_evidence" to persistence.evidence,
                    "accessibility_connected" to "true"
                )
            )
        }
    }

    internal sealed interface SaveControlMatch {
        data class Found(val node: AccessibleNode) : SaveControlMatch
        data class Ambiguous(val labels: List<String>) : SaveControlMatch
        data object NotFound : SaveControlMatch
    }

    internal data class PersistenceCheck(val verified: Boolean, val evidence: String)

    internal fun findUniqueNoteSaveControl(snapshot: UiScreenSnapshot): SaveControlMatch {
        val candidates = snapshot.allNodes.filter { node ->
            node.isVisible && node.isEnabled && node.isEffectivelyClickable
        }.mapNotNull { node ->
            val label = node.text?.trim().orEmpty()
            val desc = node.contentDescription?.trim().orEmpty()
            val resSuffix = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
            val combined = "$label $desc $resSuffix".lowercase()
            if (NEGATIVE_SAVE_TOKENS.any { combined.contains(it) }) return@mapNotNull null

            val exactScore = when {
                label.equals("save", ignoreCase = true) || desc.equals("save", ignoreCase = true) -> 100
                label.equals("save note", ignoreCase = true) || desc.equals("save note", ignoreCase = true) -> 100
                resSuffix in SAVE_RESOURCE_IDS -> 95
                label.equals("done", ignoreCase = true) || desc.equals("done", ignoreCase = true) -> 90
                desc.equals("save changes", ignoreCase = true) || desc.equals("confirm", ignoreCase = true) ||
                    label.equals("save changes", ignoreCase = true) || resSuffix.contains("save_note") ||
                    resSuffix.contains("save_and_close") -> 90
                else -> 0
            }
            if (exactScore > 0) node to exactScore else null
        }

        if (candidates.isEmpty()) return SaveControlMatch.NotFound
        val topScore = candidates.maxOf { it.second }
        val topNodes = candidates.filter { it.second == topScore }.map { it.first }
        return if (topNodes.size == 1) {
            SaveControlMatch.Found(topNodes.single())
        } else {
            SaveControlMatch.Ambiguous(
                topNodes.map {
                    it.text?.takeIf { t -> t.isNotBlank() }
                        ?: it.contentDescription?.takeIf { d -> d.isNotBlank() }
                        ?: it.viewIdResourceName
                        ?: it.nodeId
                }
            )
        }
    }

    internal fun findUniqueAutoSaveNavigateUpControl(snapshot: UiScreenSnapshot): AccessibleNode? {
        val candidates = snapshot.allNodes.filter { node ->
            if (!node.isVisible || !node.isEnabled || !node.isEffectivelyClickable) return@filter false
            val label = node.text?.trim()?.lowercase().orEmpty()
            val desc = node.contentDescription?.trim()?.lowercase().orEmpty()
            val resSuffix = node.viewIdResourceName?.substringAfterLast("/")?.trim()?.lowercase().orEmpty()
            val combined = "$label $desc $resSuffix"
            if (NEGATIVE_SAVE_TOKENS.any { combined.contains(it) }) return@filter false
            desc == "navigate up" ||
                desc == "back" ||
                label == "navigate up" ||
                resSuffix in NAVIGATE_UP_RESOURCE_IDS
        }.distinctBy { n ->
            if (n.bounds.isValid) "${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}" else n.nodeId
        }
        return candidates.singleOrNull()
    }

    internal fun evaluateNoteSavePersistence(
        preSave: UiScreenSnapshot,
        postSave: UiScreenSnapshot?,
        saveNodeId: String,
        uniqueMarker: String,
        requireScreenOrActivityChange: Boolean = false
    ): PersistenceCheck {
        if (postSave == null) {
            return PersistenceCheck(false, "Post-save screen observation was unavailable.")
        }
        val saveStillVisible = postSave.allNodes.any {
            it.isVisible && it.isEnabled && it.isEffectivelyClickable && (
                it.nodeId == saveNodeId ||
                    it.text?.equals("save", ignoreCase = true) == true ||
                    it.contentDescription?.equals("save", ignoreCase = true) == true
                )
        }
        val activityChanged = !preSave.activityName.isNullOrBlank() &&
            !postSave.activityName.isNullOrBlank() &&
            !preSave.activityName.equals(postSave.activityName, ignoreCase = true)
        val exitedEditableEditor = preSave.allNodes.any { it.isVisible && it.isEffectivelyEditable } &&
            postSave.allNodes.none { it.isVisible && it.isEffectivelyEditable }
        val markerVisible = uniqueMarker.isNotBlank() && postSave.containsText(uniqueMarker)
        val visibleTexts = postSave.allNodes
            .filter { it.isVisible }
            .flatMap { listOfNotNull(it.text?.trim(), it.contentDescription?.trim()) }
            .filter { it.isNotBlank() }
        val negativeIndicatorFound = visibleTexts.firstOrNull { txt ->
            val lower = txt.lowercase()
            NEGATIVE_PERSISTENCE_TOKENS.any { token -> lower.contains(token) }
        }
        val explicitSavedIndicator = visibleTexts.any { txt ->
            val lower = txt.lowercase()
            NEGATIVE_PERSISTENCE_TOKENS.none { token -> lower.contains(token) } &&
                POSITIVE_SAVED_REGEX.containsMatchIn(lower)
        }

        return when {
            negativeIndicatorFound != null ->
                PersistenceCheck(false, "Negative save status observed on screen (\"${negativeIndicatorFound.take(60)}\"); note is not confirmed saved.")
            saveStillVisible ->
                PersistenceCheck(false, "Save control is still visible on screen after click; note may not be saved.")
            requireScreenOrActivityChange && !activityChanged && !exitedEditableEditor && !explicitSavedIndicator ->
                PersistenceCheck(false, "Editor did not exit and no explicit saved confirmation appeared after auto-save exit.")
            !saveStillVisible && markerVisible && (activityChanged || exitedEditableEditor) ->
                PersistenceCheck(true, "Editor exited (${postSave.activityName ?: "list view"}), Save control cleared, and note \"$uniqueMarker\" is visible.")
            !saveStillVisible && markerVisible ->
                PersistenceCheck(true, "Save control cleared and note \"$uniqueMarker\" persisted on screen.")
            !saveStillVisible && explicitSavedIndicator ->
                PersistenceCheck(true, "Save control cleared and explicit saved confirmation observed.")
            else ->
                PersistenceCheck(false, "Save control cleared, but note marker \"$uniqueMarker\" was not observed on post-save screen.")
        }
    }

    companion object {
        private val AUTO_SAVE_NOTE_PACKAGES = setOf(
            "com.samsung.android.app.notes",
            "com.google.android.keep"
        )
        private val SAVE_RESOURCE_IDS = setOf(
            "save", "menu_save", "btn_save", "save_btn", "save_button", "action_save",
            "toolbar_save", "composer_save", "ic_save", "done", "menu_done", "btn_done",
            "done_button", "menu_confirm", "confirm"
        )
        private val NAVIGATE_UP_RESOURCE_IDS = setOf(
            "navigate_up", "action_back", "ic_back", "toolbar_back", "up", "home"
        )
        private val NEGATIVE_SAVE_TOKENS = listOf("discard", "cancel", "delete", "trash", "remove", "unsaved", "don't save", "do not save")
        private val NEGATIVE_PERSISTENCE_TOKENS = listOf("unsaved", "not saved", "save failed", "failed to save", "could not save", "couldn't save", "don't save", "do not save")
        private val POSITIVE_SAVED_REGEX = Regex("""\b(note\s+saved|changes\s+saved|auto[\s-]?saved|saved)\b""", RegexOption.IGNORE_CASE)
    }
}

/**
 * Generic direct-share adapter that bypasses Android's Share Sheet chooser for ANY installed
 * application accepting ACTION_SEND text/plain by targeting its explicit ComponentName.
 */
class DirectShareTargetAdapter(
    private val appDiscoveryEngine: AppDiscoveryEngine,
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher
) : AppIntegrationAdapter {

    override val id: String = "generic_direct_share_adapter"
    override val displayName: String = "Direct Share Target Adapter"
    override val supportedCapabilities: Set<CrossAppCapability> = setOf(CrossAppCapability.SHARE_TEXT)
    override val priority: Int = 20

    override fun canHandle(request: CrossAppRequest, context: Context): Boolean {
        if (request.targetAppQuery.isNullOrBlank() && request.targetPackage.isNullOrBlank()) return false
        val match = resolveTargetApp(request, appDiscoveryEngine)
        if (match !is AppMatchResult.Exact) return false
        return DirectShareComponentResolver.resolveDirectSendComponent(context, match.app.packageName, "text/plain") != null
    }

    override suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult {
        val text = request.body?.trim()?.ifBlank { request.title?.trim().orEmpty() }.orEmpty()
        if (text.isEmpty()) {
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.UNAVAILABLE,
                executionMethodDetail = "Validation Failed (Empty Share Text)",
                targetAppName = request.targetAppQuery,
                targetPackage = request.targetPackage,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                remainingUserAction = "Provide text to share.",
                verified = false,
                summary = "Cannot share: text was empty.",
                errorDetail = "Empty share text."
            )
        }

        val match = resolveTargetApp(request, appDiscoveryEngine)
        val app = when (match) {
            is AppMatchResult.Exact -> match.app
            is AppMatchResult.Ambiguous -> {
                val options = match.candidates.joinToString(", ") { "${it.app.appName} (${it.app.packageName})" }
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                    executionMethod = ExecutionMethod.LOCAL_REGISTRY,
                    executionMethodDetail = "AppDiscoveryEngine (Ambiguous Match)",
                    targetAppName = null,
                    targetPackage = null,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.AMBIGUOUS_TARGET,
                    remainingUserAction = "Choose one app: $options",
                    verified = false,
                    summary = "Ambiguous share target: $options."
                )
            }
            is AppMatchResult.NotFound -> {
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "AppDiscoveryEngine (Target Not Found)",
                    targetAppName = request.targetAppQuery,
                    targetPackage = request.targetPackage,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                    remainingUserAction = "Verify the target app is installed.",
                    verified = false,
                    summary = match.reason
                )
            }
        }

        val comp = DirectShareComponentResolver.resolveDirectSendComponent(context, app.packageName, "text/plain")
            ?: return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.UNAVAILABLE,
                executionMethodDetail = "PackageManager (No Direct ACTION_SEND Activity)",
                targetAppName = app.appName,
                targetPackage = app.packageName,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remainingUserAction = "Choose a different destination app or allow Share Sheet fallback.",
                verified = false,
                summary = "${app.appName} does not expose an exported text/plain ACTION_SEND target."
            )

        val intent = Intent(Intent.ACTION_SEND).apply {
            component = comp
            type = "text/plain"
            val title = request.title?.trim().orEmpty()
            if (title.isNotEmpty() && title != text) putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val launched = intentLauncher(context, intent)
        return if (launched.isSuccess) {
            CrossAppExecutionResult(
                success = true,
                stage = WorkflowStage.CONTENT_COMPOSED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Direct ACTION_SEND ComponentName (${comp.flattenToShortString()}) — Share Sheet Bypassed",
                targetAppName = app.appName,
                targetPackage = app.packageName,
                targetComponent = comp.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = when {
                    uiDriver?.isConnected == true -> ManualInterventionReason.UNSUPPORTED_APP_FLOW
                    runCatching { NovaAccessibilityService.isServiceEnabledInSettings(context) }.getOrDefault(false) ->
                        ManualInterventionReason.ACCESSIBILITY_DISCONNECTED
                    else -> ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
                },
                remainingUserAction = "Review and finish submitting inside ${app.appName}.",
                verified = false,
                summary = "Delivered text directly to ${app.appName} (Share Sheet bypassed). Final submission inside ${app.appName} was not automatically confirmed.",
                contentPreview = text.take(240)
            )
        } else {
            val err = launched.exceptionOrNull()?.message ?: "Failed to start ${comp.flattenToShortString()}."
            CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Targeted Intent Launch Failed",
                targetAppName = app.appName,
                targetPackage = app.packageName,
                targetComponent = comp.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.ANDROID_RESTRICTION,
                remainingUserAction = "Open ${app.appName} manually.",
                verified = false,
                summary = err,
                errorDetail = err
            )
        }
    }
}

/**
 * Messaging and email adapter that resolves contacts strictly through authorized ContactsContract
 * queries, targets explicit composers/deep links, and NEVER falsely claims a message was sent.
 */
class MessagingIntegrationAdapter(
    private val contactResolver: ContactResolver,
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher,
    private val whatsAppSendWorkflow: WhatsAppSendWorkflow = WhatsAppSendWorkflow(intentLauncher = intentLauncher)
) : AppIntegrationAdapter {

    override val id: String = "generic_messaging_adapter"
    override val displayName: String = "Messaging & Email Integration Adapter"
    override val supportedCapabilities: Set<CrossAppCapability> = setOf(
        CrossAppCapability.SEND_MESSAGE,
        CrossAppCapability.SEND_EMAIL
    )
    override val priority: Int = 15

    override fun canHandle(request: CrossAppRequest, context: Context): Boolean = true

    override suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult {
        val isEmail = request.capability == CrossAppCapability.SEND_EMAIL
        val rawTarget = request.targetContactOrAddress?.trim().orEmpty()
        val body = request.body?.trim().orEmpty()
        val subject = request.title?.trim().orEmpty()

        var resolvedAddress = rawTarget
        var resolvedDisplayName: String? = null
        var targetResolved = false
        var resolutionNote: String? = null

        if (rawTarget.isNotEmpty()) {
            if (isEmail) {
                if (rawTarget.contains("@")) {
                    targetResolved = true
                } else {
                    when (val lookup = contactResolver.resolveEmail(rawTarget)) {
                        is ContactLookupResult.Resolved -> {
                            resolvedAddress = lookup.value
                            resolvedDisplayName = lookup.displayName
                            targetResolved = true
                            resolutionNote = "Resolved \"${lookup.displayName}\" -> ${lookup.value}"
                        }
                        is ContactLookupResult.Ambiguous -> {
                            val opts = lookup.matches.joinToString(", ") { "${it.first} (${it.second})" }
                            return blockedResult(
                                reason = ManualInterventionReason.AMBIGUOUS_TARGET,
                                summary = "Ambiguous contact \"$rawTarget\": $opts.",
                                remaining = "Specify the exact email address: $opts"
                            )
                        }
                        is ContactLookupResult.PermissionRequired -> resolutionNote = lookup.reason
                        is ContactLookupResult.NotFound -> resolutionNote = "No contact matched \"$rawTarget\"."
                    }
                }
            } else {
                val digits = rawTarget.filter { it.isDigit() }
                if (digits.length >= 6) {
                    targetResolved = true
                } else {
                    when (val lookup = contactResolver.resolvePhone(rawTarget)) {
                        is ContactLookupResult.Resolved -> {
                            resolvedAddress = lookup.value
                            resolvedDisplayName = lookup.displayName
                            targetResolved = true
                            resolutionNote = "Resolved \"${lookup.displayName}\" -> ${lookup.value}"
                        }
                        is ContactLookupResult.Ambiguous -> {
                            val opts = lookup.matches.joinToString(", ") { "${it.first} (${it.second})" }
                            return blockedResult(
                                reason = ManualInterventionReason.AMBIGUOUS_TARGET,
                                summary = "Ambiguous contact \"$rawTarget\": $opts.",
                                remaining = "Specify the exact phone number: $opts"
                            )
                        }
                        is ContactLookupResult.PermissionRequired -> resolutionNote = lookup.reason
                        is ContactLookupResult.NotFound -> resolutionNote = "No contact matched \"$rawTarget\"."
                    }
                }
            }
        }

        val targetAppLower = request.targetAppQuery?.trim()?.lowercase().orEmpty()
        val targetPkgLower = request.targetPackage?.trim()?.lowercase().orEmpty()
        val isWhatsApp = targetAppLower.contains("whatsapp") || targetPkgLower.contains("whatsapp")
        val isExplicitSms = targetAppLower.isEmpty() && targetPkgLower.isEmpty() ||
            targetAppLower in setOf("sms", "text", "messages", "messaging", "mms", "google messages", "samsung messages") ||
            targetAppLower.contains("sms") ||
            targetPkgLower.contains("mms") ||
            targetPkgLower.contains("messaging") ||
            targetPkgLower.contains("sms")

        val actionKey = when {
            isEmail -> "compose_email"
            isWhatsApp -> "compose_whatsapp"
            isExplicitSms -> "compose_sms"
            else -> {
                val label = request.targetAppQuery ?: request.targetPackage ?: "requested app"
                return blockedResult(
                    reason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                    summary = "No direct messaging adapter is available for \"$label\". Refusing to fall back to SMS.",
                    remaining = "Open $label directly or specify SMS/Email/WhatsApp."
                )
            }
        }

        val built = DeviceActionIntentBuilder.build(
            action = actionKey,
            params = buildMap {
                if (resolvedAddress.isNotEmpty()) put("target", resolvedAddress)
                if (subject.isNotEmpty()) put("title", subject)
                if (body.isNotEmpty()) put("body", body)
            }
        ).getOrElse { err ->
            return blockedResult(
                reason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                summary = err.message ?: "Unable to build messaging intent.",
                remaining = "Check recipient and message content."
            )
        }

        val (intent, baseSummary) = built
        var explicitComp: android.content.ComponentName? = null
        if (!request.targetPackage.isNullOrBlank()) {
            intent.setPackage(request.targetPackage)
            explicitComp = DirectShareComponentResolver.resolveDefaultIntentComponent(context, intent)
        } else if (isWhatsApp) {
            intent.setPackage("com.whatsapp")
            explicitComp = DirectShareComponentResolver.resolveDefaultIntentComponent(context, intent)
            if (explicitComp == null) {
                intent.setPackage("com.whatsapp.w4b")
                explicitComp = DirectShareComponentResolver.resolveDefaultIntentComponent(context, intent)
            }
            if (explicitComp == null) {
                // Keep package pinned to com.whatsapp so https://api.whatsapp.com/send does not fall back to a browser.
                intent.setPackage("com.whatsapp")
            }
        } else {
            explicitComp = DirectShareComponentResolver.resolveDefaultIntentComponent(context, intent)
        }
        val chooserBypassed = explicitComp != null
        if (explicitComp != null) {
            intent.component = explicitComp
        }

        if (isWhatsApp && (
                request.capability == CrossAppCapability.SEND_MESSAGE ||
                    request.extras["explicit_send_requested"] == "true" ||
                    request.extras["user_approved_send"] == "true"
                )
        ) {
            val rawName = rawTarget.takeIf { it.isNotEmpty() && !it.all { c -> c.isDigit() || c == '+' || c == ' ' || c == '-' } }
            return whatsAppSendWorkflow.execute(
                context = context,
                targetAppName = request.targetAppQuery ?: "WhatsApp",
                targetPackage = request.targetPackage ?: explicitComp?.packageName ?: intent.`package`,
                recipientDisplayName = resolvedDisplayName ?: rawName,
                recipientAddress = resolvedAddress,
                messageBody = body,
                targetResolved = targetResolved,
                userApprovedForSend = request.extras["user_approved_send"] == "true",
                uiDriver = uiDriver,
                intent = intent,
                explicitComponent = explicitComp,
                resolutionNote = resolutionNote,
                alternateRecipientName = rawName?.takeIf { it != resolvedDisplayName }
            )
        }

        val launch = intentLauncher(context, intent)
        if (launch.isFailure) {
            val errMsg = launch.exceptionOrNull()?.message ?: "Failed to open messaging composer."
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Messaging Intent Launch Failed",
                targetAppName = request.targetAppQuery,
                targetPackage = intent.`package`,
                targetComponent = explicitComp?.flattenToShortString(),
                chooserBypassed = chooserBypassed,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remainingUserAction = "Verify an app supporting $actionKey is installed.",
                verified = false,
                summary = errMsg,
                errorDetail = errMsg
            )
        }

        val composed = body.isNotEmpty() || subject.isNotEmpty()
        val stage = if (composed && targetResolved) WorkflowStage.CONTENT_COMPOSED else WorkflowStage.DESTINATION_OPENED
        val summary = buildString {
            append(baseSummary)
            if (resolutionNote != null) append(" $resolutionNote")
        }

        val a11yConnected = uiDriver?.isConnected == true
        return CrossAppExecutionResult(
            success = true,
            stage = stage,
            selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
            executionMethod = ExecutionMethod.INTENT_HANDOFF,
            executionMethodDetail = if (chooserBypassed) {
                "Targeted Messaging Composer (${explicitComp!!.flattenToShortString()})"
            } else {
                "Android Messaging Intent Handoff ($actionKey)"
            },
            targetAppName = request.targetAppQuery ?: if (isEmail) "Email" else "Messaging",
            targetPackage = explicitComp?.packageName ?: intent.`package`,
            targetComponent = explicitComp?.flattenToShortString(),
            chooserBypassed = chooserBypassed,
            manualInterventionRequired = true,
            manualInterventionReason = ManualInterventionReason.SENSITIVE_CONFIRMATION,
            remainingUserAction = "Review the recipient and tap Send manually. NOVA never sends messages without explicit confirmation.",
            verified = false,
            summary = summary,
            contentPreview = body.take(240).ifBlank { null },
            metadata = mapOf(
                ExecutionMethod.TARGET_RESOLVED_KEY to targetResolved.toString(),
                ExecutionMethod.MESSAGE_COMPOSED_KEY to composed.toString(),
                ExecutionMethod.MESSAGE_SENT_KEY to "false",
                "accessibility_connected" to a11yConnected.toString()
            )
        )
    }

    private fun blockedResult(
        reason: ManualInterventionReason,
        summary: String,
        remaining: String
    ) = CrossAppExecutionResult(
        success = false,
        stage = WorkflowStage.BLOCKED,
        selectedStrategy = ExecutionStrategy.APP_INTEGRATION,
        executionMethod = ExecutionMethod.CONTENT_PROVIDER,
        executionMethodDetail = "ContactResolver / Messaging Validation",
        targetAppName = null,
        targetPackage = null,
        targetComponent = null,
        chooserBypassed = false,
        manualInterventionRequired = true,
        manualInterventionReason = reason,
        remainingUserAction = remaining,
        verified = false,
        summary = summary,
        errorDetail = summary
    )
}

/**
 * Official Android API/Intent adapter for Calendar events, Alarms, and Timers.
 */
class CalendarAlarmIntegrationAdapter(
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher
) : AppIntegrationAdapter {

    override val id: String = "native_calendar_alarm_adapter"
    override val displayName: String = "Calendar & Clock Official Intent Adapter"
    override val supportedCapabilities: Set<CrossAppCapability> = setOf(
        CrossAppCapability.ADD_CALENDAR_EVENT,
        CrossAppCapability.CREATE_ALARM,
        CrossAppCapability.START_TIMER
    )
    override val priority: Int = 5

    override fun canHandle(request: CrossAppRequest, context: Context): Boolean = true

    override suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult {
        val actionKey = when (request.capability) {
            CrossAppCapability.ADD_CALENDAR_EVENT -> "add_calendar_event"
            CrossAppCapability.CREATE_ALARM -> "create_alarm"
            CrossAppCapability.START_TIMER -> "start_timer"
            else -> return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.NATIVE_API,
                executionMethod = ExecutionMethod.UNAVAILABLE,
                executionMethodDetail = "Unsupported Capability",
                targetAppName = null,
                targetPackage = null,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remainingUserAction = null,
                verified = false,
                summary = "Unsupported calendar/clock capability: ${request.capability.label}"
            )
        }

        val params = linkedMapOf<String, String>().apply {
            request.title?.let { put("title", it) }
            request.body?.let { put("body", it) }
            request.targetContactOrAddress?.let { put("target", it) }
            putAll(request.extras)
        }
        val (intent, summary) = DeviceActionIntentBuilder.build(actionKey, params).getOrElse { err ->
            return CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.NATIVE_API,
                executionMethod = ExecutionMethod.UNAVAILABLE,
                executionMethodDetail = "Intent Build Validation Failed",
                targetAppName = null,
                targetPackage = null,
                targetComponent = null,
                chooserBypassed = false,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                remainingUserAction = "Provide valid alarm/timer/event parameters.",
                verified = false,
                summary = err.message ?: "Invalid parameters for $actionKey.",
                errorDetail = err.message
            )
        }

        val comp = DirectShareComponentResolver.resolveDefaultIntentComponent(context, intent)
        val bypassed = comp != null
        if (comp != null) intent.component = comp

        val launch = intentLauncher(context, intent)
        return if (launch.isSuccess) {
            CrossAppExecutionResult(
                success = true,
                stage = WorkflowStage.DESTINATION_OPENED,
                selectedStrategy = ExecutionStrategy.NATIVE_API,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = if (bypassed) {
                    "Official Android Contract Intent (${comp!!.flattenToShortString()})"
                } else {
                    "Official Android Contract Intent ($actionKey)"
                },
                targetAppName = request.capability.label,
                targetPackage = comp?.packageName,
                targetComponent = comp?.flattenToShortString(),
                chooserBypassed = bypassed,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remainingUserAction = "Confirm and save inside the opened system app.",
                verified = false,
                summary = summary
            )
        } else {
            val err = launch.exceptionOrNull()?.message ?: "No system app handled $actionKey."
            CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.NATIVE_API,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Official Android Contract Intent Failed",
                targetAppName = null,
                targetPackage = null,
                targetComponent = comp?.flattenToShortString(),
                chooserBypassed = bypassed,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                remainingUserAction = "Install a compatible Clock or Calendar app.",
                verified = false,
                summary = err,
                errorDetail = err
            )
        }
    }
}

/**
 * Generic app launch adapter using real PackageManager discovery and explicit launcher ComponentName.
 */
class GenericAppLaunchAdapter(
    private val appDiscoveryEngine: AppDiscoveryEngine,
    private val intentLauncher: (Context, Intent) -> Result<Unit> = ::defaultIntentLauncher
) : AppIntegrationAdapter {

    override val id: String = "generic_app_launch_adapter"
    override val displayName: String = "Generic App Launcher Adapter"
    override val supportedCapabilities: Set<CrossAppCapability> = setOf(CrossAppCapability.OPEN_DESTINATION)
    override val priority: Int = 30

    override fun canHandle(request: CrossAppRequest, context: Context): Boolean =
        !request.targetAppQuery.isNullOrBlank() || !request.targetPackage.isNullOrBlank()

    override suspend fun execute(
        request: CrossAppRequest,
        context: Context,
        uiDriver: UiAutomationDriver?
    ): CrossAppExecutionResult {
        val match = resolveTargetApp(request, appDiscoveryEngine)
        val app = when (match) {
            is AppMatchResult.Exact -> match.app
            is AppMatchResult.Ambiguous -> {
                val opts = match.candidates.joinToString(", ") { "${it.app.appName} (${it.app.packageName})" }
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                    executionMethod = ExecutionMethod.LOCAL_REGISTRY,
                    executionMethodDetail = "AppDiscoveryEngine (Ambiguous Match)",
                    targetAppName = null,
                    targetPackage = null,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.AMBIGUOUS_TARGET,
                    remainingUserAction = "Specify which app to open: $opts",
                    verified = false,
                    summary = "Multiple matching apps found: $opts."
                )
            }
            is AppMatchResult.NotFound -> {
                return CrossAppExecutionResult(
                    success = false,
                    stage = WorkflowStage.BLOCKED,
                    selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                    executionMethod = ExecutionMethod.UNAVAILABLE,
                    executionMethodDetail = "AppDiscoveryEngine (Not Found)",
                    targetAppName = request.targetAppQuery,
                    targetPackage = request.targetPackage,
                    targetComponent = null,
                    chooserBypassed = false,
                    manualInterventionRequired = true,
                    manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
                    remainingUserAction = "Check that the requested app is installed.",
                    verified = false,
                    summary = match.reason
                )
            }
        }

        val launchComp = DirectShareComponentResolver.resolveLaunchComponent(context, app.packageName)
        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
            if (launchComp != null) component = launchComp
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return CrossAppExecutionResult(
            success = false,
            stage = WorkflowStage.BLOCKED,
            selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
            executionMethod = ExecutionMethod.UNAVAILABLE,
            executionMethodDetail = "PackageManager (No Launch Intent)",
            targetAppName = app.appName,
            targetPackage = app.packageName,
            targetComponent = null,
            chooserBypassed = false,
            manualInterventionRequired = true,
            manualInterventionReason = ManualInterventionReason.UNSUPPORTED_APP_FLOW,
            remainingUserAction = "App has no launchable activity.",
            verified = false,
            summary = "${app.appName} (${app.packageName}) cannot be launched directly."
        )

        val launched = intentLauncher(context, intent)
        return if (launched.isSuccess) {
            CrossAppExecutionResult(
                success = true,
                stage = WorkflowStage.APP_OPENED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Explicit Launcher Intent (${launchComp?.flattenToShortString() ?: app.packageName})",
                targetAppName = app.appName,
                targetPackage = app.packageName,
                targetComponent = launchComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = false,
                manualInterventionReason = ManualInterventionReason.NONE,
                remainingUserAction = null,
                verified = false,
                summary = "Launched ${app.appName} (${app.packageName}). Foreground state cannot be independently confirmed without an active AccessibilityService."
            )
        } else {
            val err = launched.exceptionOrNull()?.message ?: "Failed to launch ${app.appName}."
            CrossAppExecutionResult(
                success = false,
                stage = WorkflowStage.BLOCKED,
                selectedStrategy = ExecutionStrategy.TARGETED_INTENT,
                executionMethod = ExecutionMethod.INTENT_HANDOFF,
                executionMethodDetail = "Launcher Intent Failed",
                targetAppName = app.appName,
                targetPackage = app.packageName,
                targetComponent = launchComp?.flattenToShortString(),
                chooserBypassed = true,
                manualInterventionRequired = true,
                manualInterventionReason = ManualInterventionReason.ANDROID_RESTRICTION,
                remainingUserAction = "Open ${app.appName} from your home screen.",
                verified = false,
                summary = err,
                errorDetail = err
            )
        }
    }
}
