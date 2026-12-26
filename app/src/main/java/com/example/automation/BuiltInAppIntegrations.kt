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
    private val clockFn: () -> Long = { System.currentTimeMillis() }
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

        // If Accessibility UI automation is genuinely connected AND steps are provided, finish and verify save.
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

        val driverConnected = uiDriver != null && uiDriver.isConnected
        val noAutoReason = if (!driverConnected) {
            ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
        } else {
            ManualInterventionReason.UNSUPPORTED_APP_FLOW
        }
        val remainingText = if (driverConnected) {
            "Confirm and tap Save inside ${targetApp.appName} (AccessibilityService is connected, but no save-button workflow steps were provided for this app)."
        } else {
            "Confirm and tap Save inside ${targetApp.appName} (enable NOVA UI Automation in Accessibility Settings for automated save verification)."
        }
        val summaryText = if (driverConnected) {
            "Opened ${targetApp.appName} directly with the prepared note (Share Sheet bypassed). AccessibilityService is connected, but no app-specific save steps were supplied so save state was not auto-verified."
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
                "accessibility_connected" to driverConnected.toString()
            )
        )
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
                manualInterventionReason = if (uiDriver?.isConnected == true) {
                    ManualInterventionReason.UNSUPPORTED_APP_FLOW
                } else {
                    ManualInterventionReason.ACCESSIBILITY_NOT_ENABLED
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
            return whatsAppSendWorkflow.execute(
                context = context,
                targetAppName = request.targetAppQuery ?: "WhatsApp",
                targetPackage = request.targetPackage ?: explicitComp?.packageName ?: intent.`package`,
                recipientDisplayName = rawTarget.takeIf { it.isNotEmpty() && !it.all { c -> c.isDigit() || c == '+' || c == ' ' || c == '-' } },
                recipientAddress = resolvedAddress,
                messageBody = body,
                targetResolved = targetResolved,
                userApprovedForSend = request.extras["user_approved_send"] == "true",
                uiDriver = uiDriver,
                intent = intent,
                explicitComponent = explicitComp,
                resolutionNote = resolutionNote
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
