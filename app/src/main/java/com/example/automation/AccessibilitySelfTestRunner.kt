package com.example.automation

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.delay

enum class SelfTestStepStatus {
    PASS,
    FAIL,
    SKIPPED
}

data class AccessibilitySelfTestStep(
    val number: Int,
    val name: String,
    val status: SelfTestStepStatus,
    val detail: String,
    val usedCoordinateFallback: Boolean = false,
    val observedPackage: String? = null,
    val durationMs: Long = 0L,
    val executionMethod: String? = null
)

data class AccessibilitySelfTestReport(
    val passed: Boolean,
    val summary: String,
    val steps: List<AccessibilitySelfTestStep>,
    val settingsPackage: String? = null,
    val driverLabel: String? = null,
    val usedCoordinateFallback: Boolean = false,
    val totalDurationMs: Long = 0L,
    val failureReason: String? = null,
    val observedFinalScreenPreview: String? = null
) {
    fun toEvidenceMap(): Map<String, String> = linkedMapOf<String, String>().apply {
        put("self_test_passed", passed.toString())
        put("test_mode", "ACCESSIBILITY_ONLY")
        put("used_shizuku", "false")
        put("used_shell", "false")
        put("used_direct_battery_intent", "false")
        put("used_coordinate_fallback", usedCoordinateFallback.toString())
        put("total_duration_ms", totalDurationMs.toString())
        put("steps_passed", "${steps.count { it.status == SelfTestStepStatus.PASS }}/${steps.size}")
        settingsPackage?.let { put("settings_package", it) }
        driverLabel?.let { put("driver", it) }
        failureReason?.let { put("failure_reason", it) }
        observedFinalScreenPreview?.let { put("final_screen_preview", it.take(300)) }
        put("step_log", formatStepLog())
        put("workflow_stage", if (passed) WorkflowStage.FINAL_VERIFIED.label else WorkflowStage.BLOCKED.label)
        put("workflow_stage_code", if (passed) WorkflowStage.FINAL_VERIFIED.name else WorkflowStage.BLOCKED.name)
        val methods = steps.mapNotNull { it.executionMethod?.takeIf(String::isNotBlank) }.distinct()
        if (methods.isNotEmpty()) {
            put("ui_execution_methods", methods.joinToString(", "))
        }
        put(com.example.domain.model.ExecutionMethod.EVIDENCE_KEY, "NovaAccessibilityService (Accessibility-Only Self-Test)")
        put(com.example.domain.model.ExecutionMethod.VERIFIED_KEY, passed.toString())
        put(com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY, (!passed).toString())
    }

    fun formatStepLog(): String = steps.joinToString("\n") { s ->
        val fb = if (s.usedCoordinateFallback) " [bounds-tap]" else ""
        val method = s.executionMethod?.let { " [$it]" }.orEmpty()
        "${s.number}. [${s.status.name}] ${s.name}$method$fb: ${s.detail}"
    }
}

/**
 * Executes the mandatory Accessibility-only end-to-end functional test:
 * 1. Verify NovaAccessibilityService is declared, enabled in Settings, and connected.
 * 2. Launch Android Settings via the normal PackageManager launcher Intent (NO Battery Intent).
 * 3. Acquire the active Accessibility node tree.
 * 4. Locate the Settings Search control semantically.
 * 5. Click the Search control via real Accessibility action (controlled bounds-tap fallback if needed).
 * 6. Enter "Battery" into the editable search field via Accessibility ACTION_SET_TEXT and verify text.
 * 7. Locate the "Battery" search result in the updated node tree (excluding the search input itself).
 * 8. Click the "Battery" search result via real Accessibility action.
 * 9. Verify the Battery Settings screen actually opened.
 *
 * Strictly does NOT use Shizuku, shell commands, direct Settings APIs, or a Battery Settings Intent.
 */
class AccessibilitySelfTestRunner(
    private val context: Context,
    private val bridge: AccessibilityUiAutomationBridge,
    private val appLauncher: (Context, Intent) -> Result<String> = ::defaultSettingsAppLauncher,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val clockFn: () -> Long = { System.currentTimeMillis() },
    private val waitTimeoutMs: Long = 5_000L,
    private val pollIntervalMs: Long = 220L
) {

    suspend fun runSettingsBatteryTest(
        isCancelled: () -> Boolean = { false }
    ): AccessibilitySelfTestReport {
        val startedAt = clockFn()
        val steps = mutableListOf<AccessibilitySelfTestStep>()
        var usedFallback = false
        var settingsPkg: String? = null

        fun finish(
            passed: Boolean,
            summary: String,
            failureReason: String? = null,
            driverLabel: String? = null,
            finalPreview: String? = null
        ): AccessibilitySelfTestReport {
            return AccessibilitySelfTestReport(
                passed = passed,
                summary = summary,
                steps = steps.toList(),
                settingsPackage = settingsPkg,
                driverLabel = driverLabel,
                usedCoordinateFallback = usedFallback,
                totalDurationMs = (clockFn() - startedAt).coerceAtLeast(0L),
                failureReason = failureReason,
                observedFinalScreenPreview = finalPreview
            )
        }

        // Step 1: Verify NovaAccessibilityService is registered, enabled, and connected
        val s1Start = clockFn()
        val status = bridge.getServiceStatus()
        val driver = bridge.currentDriver()
        if (!status.isServiceRegistered || !status.isServiceConnected || driver == null) {
            val detail = buildString {
                append("registered=${status.isServiceRegistered}, ")
                append("enabled=${status.isPermissionEnabled}, ")
                append("connected=${status.isServiceConnected}. ")
                append(status.detailMessage)
            }
            steps.add(
                AccessibilitySelfTestStep(
                    number = 1,
                    name = "Verify Accessibility Service",
                    status = SelfTestStepStatus.FAIL,
                    detail = detail,
                    durationMs = (clockFn() - s1Start).coerceAtLeast(0L)
                )
            )
            return finish(
                passed = false,
                summary = "Self-test aborted: NovaAccessibilityService is not active (${status.statusSummary}).",
                failureReason = detail
            )
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 1,
                name = "Verify Accessibility Service",
                status = SelfTestStepStatus.PASS,
                detail = "Connected to ${driver.driverLabel} (enabled=${status.isPermissionEnabled}).",
                durationMs = (clockFn() - s1Start).coerceAtLeast(0L)
            )
        )

        if (isCancelled()) return finish(false, "Self-test cancelled.", "Cancelled by user.", driver.driverLabel)

        // Step 2: Launch Android Settings via normal app launcher (NOT Battery Settings Intent!)
        val s2Start = clockFn()
        val launchIntent = context.packageManager.getLaunchIntentForPackage(DEFAULT_SETTINGS_PACKAGE)
            ?: Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Guardrail: never allow direct Battery Intent action.
        if (launchIntent.action?.contains("BATTERY", ignoreCase = true) == true ||
            launchIntent.action?.contains("POWER_USAGE", ignoreCase = true) == true
        ) {
            val msg = "Refused forbidden direct Battery Settings Intent."
            steps.add(AccessibilitySelfTestStep(2, "Open Android Settings", SelfTestStepStatus.FAIL, msg))
            return finish(false, msg, msg, driver.driverLabel)
        }
        val launchedPkgResult = appLauncher(context, launchIntent)
        if (launchedPkgResult.isFailure) {
            val msg = launchedPkgResult.exceptionOrNull()?.message ?: "Failed to launch Android Settings."
            steps.add(
                AccessibilitySelfTestStep(
                    2, "Open Android Settings", SelfTestStepStatus.FAIL, msg,
                    durationMs = (clockFn() - s2Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Could not open Android Settings: $msg", msg, driver.driverLabel)
        }
        settingsPkg = launchedPkgResult.getOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_SETTINGS_PACKAGE
        steps.add(
            AccessibilitySelfTestStep(
                number = 2,
                name = "Open Android Settings",
                status = SelfTestStepStatus.PASS,
                detail = "Launched $settingsPkg via normal launcher Intent (no Battery Intent, no Shizuku).",
                observedPackage = settingsPkg,
                durationMs = (clockFn() - s2Start).coerceAtLeast(0L),
                executionMethod = "Android Intent"
            )
        )

        // Step 3: Acquire live Accessibility node tree for Settings
        val s3Start = clockFn()
        val settingsSnap = waitForSnapshot(driver, isCancelled) { snap ->
            isSettingsPackage(snap.packageName, settingsPkg)
        }
        if (settingsSnap == null) {
            val last = driver.captureScreen()
            val msg = driver.lastActionError
                ?: "Timed out waiting for Settings node tree (saw ${last?.packageName ?: "no window"})."
            steps.add(
                AccessibilitySelfTestStep(
                    3, "Acquire Settings Node Tree", SelfTestStepStatus.FAIL, msg,
                    observedPackage = last?.packageName,
                    durationMs = (clockFn() - s3Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Failed to acquire Settings node tree: $msg", msg, driver.driverLabel, previewNodes(last))
        }
        settingsPkg = settingsSnap.packageName
        steps.add(
            AccessibilitySelfTestStep(
                number = 3,
                name = "Acquire Settings Node Tree",
                status = SelfTestStepStatus.PASS,
                detail = "Captured ${settingsSnap.allNodes.size} node(s) from ${settingsSnap.packageName}.",
                observedPackage = settingsSnap.packageName,
                durationMs = (clockFn() - s3Start).coerceAtLeast(0L)
            )
        )

        if (isCancelled()) return finish(false, "Self-test cancelled.", "Cancelled by user.", driver.driverLabel)

        // Step 4: Locate the Settings search control semantically
        val s4Start = clockFn()
        val searchMatch = findSearchControl(settingsSnap)
        if (searchMatch == null) {
            val preview = previewNodes(settingsSnap)
            val msg = "Could not locate Settings Search control in node tree. Visible nodes: $preview"
            steps.add(
                AccessibilitySelfTestStep(
                    4, "Find Settings Search Control", SelfTestStepStatus.FAIL, msg,
                    observedPackage = settingsSnap.packageName,
                    durationMs = (clockFn() - s4Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Settings Search control not found.", msg, driver.driverLabel, preview)
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 4,
                name = "Find Settings Search Control",
                status = SelfTestStepStatus.PASS,
                detail = "Matched ${searchMatch.node.nodeId} via ${searchMatch.matchedBy} (${describeNode(searchMatch.node)}).",
                observedPackage = settingsSnap.packageName,
                durationMs = (clockFn() - s4Start).coerceAtLeast(0L)
            )
        )

        // Step 5: Click Settings Search control via real Accessibility click (with controlled bounds-tap fallback)
        val s5Start = clockFn()
        val (clickSearchOk, searchUsedFallback, searchClickDetail) = clickNodeWithFallback(driver, searchMatch.node)
        if (searchUsedFallback) usedFallback = true
        if (!clickSearchOk) {
            steps.add(
                AccessibilitySelfTestStep(
                    5, "Click Settings Search", SelfTestStepStatus.FAIL, searchClickDetail,
                    usedCoordinateFallback = searchUsedFallback,
                    observedPackage = settingsSnap.packageName,
                    durationMs = (clockFn() - s5Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Failed to click Settings Search: $searchClickDetail", searchClickDetail, driver.driverLabel)
        }

        // Wait for search editable input to appear
        val searchScreenSnap = waitForSnapshot(driver, isCancelled) { snap ->
            findEditableSearchInput(snap) != null
        }
        if (searchScreenSnap == null) {
            val last = driver.captureScreen()
            val msg = "Clicked Search, but no editable search field appeared. Observed: ${previewNodes(last)}"
            steps.add(
                AccessibilitySelfTestStep(
                    5, "Click Settings Search", SelfTestStepStatus.FAIL, msg,
                    usedCoordinateFallback = searchUsedFallback,
                    observedPackage = last?.packageName,
                    durationMs = (clockFn() - s5Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Settings search input did not open.", msg, driver.driverLabel, previewNodes(last))
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 5,
                name = "Click Settings Search",
                status = SelfTestStepStatus.PASS,
                detail = "$searchClickDetail; search input opened on ${searchScreenSnap.packageName}.",
                usedCoordinateFallback = searchUsedFallback,
                observedPackage = searchScreenSnap.packageName,
                durationMs = (clockFn() - s5Start).coerceAtLeast(0L),
                executionMethod = if (searchUsedFallback) {
                    UiAutomationStateMachine.METHOD_A11Y_GESTURE
                } else {
                    UiAutomationStateMachine.METHOD_A11Y_SEMANTIC_CLICK
                }
            )
        )

        if (isCancelled()) return finish(false, "Self-test cancelled.", "Cancelled by user.", driver.driverLabel)

        // Step 6: Enter "Battery" using Accessibility ACTION_SET_TEXT and verify updated node tree
        val s6Start = clockFn()
        val editNode = findEditableSearchInput(searchScreenSnap)
        if (editNode == null) {
            val msg = "Editable search input disappeared before entering text."
            steps.add(AccessibilitySelfTestStep(6, "Enter \"Battery\"", SelfTestStepStatus.FAIL, msg))
            return finish(false, msg, msg, driver.driverLabel)
        }
        var setOk = driver.performSetText(editNode.nodeId, SEARCH_QUERY)
        var textFallback = false
        if (!setOk && editNode.bounds.isValid) {
            if (driver.performTapCoordinates(editNode.bounds.centerX, editNode.bounds.centerY)) {
                textFallback = true
                usedFallback = true
                delayFn(pollIntervalMs)
                val reSnap = driver.captureScreen()
                val reEdit = reSnap?.let { findEditableSearchInput(it) }
                if (reEdit != null) {
                    setOk = driver.performSetText(reEdit.nodeId, SEARCH_QUERY)
                }
            }
        }
        if (!setOk) {
            val msg = driver.lastActionError ?: "ACTION_SET_TEXT failed on ${editNode.nodeId}."
            steps.add(
                AccessibilitySelfTestStep(
                    6, "Enter \"Battery\"", SelfTestStepStatus.FAIL, msg,
                    usedCoordinateFallback = textFallback,
                    observedPackage = searchScreenSnap.packageName,
                    durationMs = (clockFn() - s6Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Failed to enter \"Battery\": $msg", msg, driver.driverLabel)
        }

        val typedSnap = waitForSnapshot(driver, isCancelled) { snap ->
            snap.allNodes.any {
                it.isVisible && it.isEffectivelyEditable &&
                    it.text?.contains(SEARCH_QUERY, ignoreCase = true) == true
            }
        }
        if (typedSnap == null) {
            val last = driver.captureScreen()
            val msg = "ACTION_SET_TEXT succeeded, but updated node tree did not confirm \"$SEARCH_QUERY\" in the search field."
            steps.add(
                AccessibilitySelfTestStep(
                    6, "Enter \"Battery\"", SelfTestStepStatus.FAIL, msg,
                    usedCoordinateFallback = textFallback,
                    observedPackage = last?.packageName,
                    durationMs = (clockFn() - s6Start).coerceAtLeast(0L)
                )
            )
            return finish(false, msg, msg, driver.driverLabel, previewNodes(last))
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 6,
                name = "Enter \"Battery\"",
                status = SelfTestStepStatus.PASS,
                detail = "Verified \"$SEARCH_QUERY\" inside editable search field via Accessibility node tree.",
                usedCoordinateFallback = textFallback,
                observedPackage = typedSnap.packageName,
                durationMs = (clockFn() - s6Start).coerceAtLeast(0L),
                executionMethod = if (textFallback) {
                    "${UiAutomationStateMachine.METHOD_A11Y_GESTURE} + ${UiAutomationStateMachine.METHOD_A11Y_SET_TEXT}"
                } else {
                    UiAutomationStateMachine.METHOD_A11Y_SET_TEXT
                }
            )
        )

        if (isCancelled()) return finish(false, "Self-test cancelled.", "Cancelled by user.", driver.driverLabel)

        // Step 7: Find the "Battery" search result in the updated node tree (exclude search input!)
        val s7Start = clockFn()
        var resultsSnap = waitForSnapshot(driver, isCancelled) { snap ->
            findBatteryResultNode(snap) != null
        }
        var searchActivationMethod: String? = null
        if (resultsSnap == null) {
            // Try an explicit clickable Search / Submit button before/alongside IME Search/Enter.
            val submitBtn = findSearchSubmitButton(typedSnap)
            if (submitBtn != null) {
                val (btnOk, btnFallback, _) = clickNodeWithFallback(driver, submitBtn)
                if (btnFallback) usedFallback = true
                if (btnOk) {
                    searchActivationMethod = if (btnFallback) {
                        UiAutomationStateMachine.METHOD_A11Y_GESTURE
                    } else {
                        UiAutomationStateMachine.METHOD_A11Y_SEMANTIC_CLICK
                    }
                    resultsSnap = waitForSnapshot(driver, isCancelled) { snap ->
                        findBatteryResultNode(snap) != null
                    }
                }
            }
        }
        if (resultsSnap == null) {
            // Some OEM Settings apps wait for IME Search/Enter before displaying results.
            val currentEdit = findEditableSearchInput(typedSnap)
            if (currentEdit != null) {
                val imeOk = driver.performImeEnter(currentEdit.nodeId)
                if (imeOk) {
                    searchActivationMethod = UiAutomationStateMachine.METHOD_A11Y_IME_ENTER
                }
                resultsSnap = waitForSnapshot(driver, isCancelled) { snap ->
                    findBatteryResultNode(snap) != null
                }
            }
        }
        val batteryResult = resultsSnap?.let { findBatteryResultNode(it) }
        if (resultsSnap == null || batteryResult == null) {
            val last = driver.captureScreen()
            val preview = previewNodes(last)
            val msg = "No clickable \"Battery\" search result found in updated node tree. Observed: $preview"
            steps.add(
                AccessibilitySelfTestStep(
                    7, "Find Battery Result", SelfTestStepStatus.FAIL, msg,
                    observedPackage = last?.packageName,
                    durationMs = (clockFn() - s7Start).coerceAtLeast(0L),
                    executionMethod = searchActivationMethod
                )
            )
            return finish(false, "Battery search result not found.", msg, driver.driverLabel, preview)
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 7,
                name = "Find Battery Result",
                status = SelfTestStepStatus.PASS,
                detail = buildString {
                    append("Matched ${batteryResult.nodeId} (${describeNode(batteryResult)})")
                    if (searchActivationMethod != null) append(" after search activation via $searchActivationMethod")
                    append(".")
                },
                observedPackage = resultsSnap.packageName,
                durationMs = (clockFn() - s7Start).coerceAtLeast(0L),
                executionMethod = searchActivationMethod
            )
        )

        // Step 8: Click the Battery result using Accessibility
        val s8Start = clockFn()
        val (clickBatteryOk, batteryUsedFallback, batteryClickDetail) = clickNodeWithFallback(driver, batteryResult)
        if (batteryUsedFallback) usedFallback = true
        if (!clickBatteryOk) {
            steps.add(
                AccessibilitySelfTestStep(
                    8, "Click Battery Result", SelfTestStepStatus.FAIL, batteryClickDetail,
                    usedCoordinateFallback = batteryUsedFallback,
                    observedPackage = resultsSnap.packageName,
                    durationMs = (clockFn() - s8Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Failed to click Battery result: $batteryClickDetail", batteryClickDetail, driver.driverLabel)
        }
        steps.add(
            AccessibilitySelfTestStep(
                number = 8,
                name = "Click Battery Result",
                status = SelfTestStepStatus.PASS,
                detail = batteryClickDetail,
                usedCoordinateFallback = batteryUsedFallback,
                observedPackage = resultsSnap.packageName,
                durationMs = (clockFn() - s8Start).coerceAtLeast(0L),
                executionMethod = if (batteryUsedFallback) {
                    UiAutomationStateMachine.METHOD_A11Y_GESTURE
                } else {
                    UiAutomationStateMachine.METHOD_A11Y_SEMANTIC_CLICK
                }
            )
        )

        // Step 9: Independently verify the Battery Settings screen actually opened
        val s9Start = clockFn()
        val batteryScreenSnap = waitForSnapshot(driver, isCancelled) { snap ->
            isBatterySettingsScreen(snap)
        }
        if (batteryScreenSnap == null) {
            val last = driver.captureScreen()
            val preview = previewNodes(last)
            val msg = "Clicked Battery result, but Battery Settings screen could not be confirmed. Observed (${last?.packageName ?: "none"} / ${last?.activityName ?: "unknown"}): $preview"
            steps.add(
                AccessibilitySelfTestStep(
                    9, "Verify Battery Screen Opened", SelfTestStepStatus.FAIL, msg,
                    observedPackage = last?.packageName,
                    durationMs = (clockFn() - s9Start).coerceAtLeast(0L)
                )
            )
            return finish(false, "Battery Settings screen not verified.", msg, driver.driverLabel, preview)
        }
        val finalPreview = previewNodes(batteryScreenSnap)
        steps.add(
            AccessibilitySelfTestStep(
                number = 9,
                name = "Verify Battery Screen Opened",
                status = SelfTestStepStatus.PASS,
                detail = "Confirmed Battery screen on ${batteryScreenSnap.packageName} (${batteryScreenSnap.activityName ?: "activity"}). Visible: $finalPreview",
                observedPackage = batteryScreenSnap.packageName,
                durationMs = (clockFn() - s9Start).coerceAtLeast(0L)
            )
        )

        return finish(
            passed = true,
            summary = "PASS: Accessibility-only Settings → Search → \"Battery\" test completed and verified via ${driver.driverLabel}" +
                if (usedFallback) " (used controlled node-bounds gesture fallback)." else ".",
            driverLabel = driver.driverLabel,
            finalPreview = finalPreview
        )
    }

    private suspend fun waitForSnapshot(
        driver: UiAutomationDriver,
        isCancelled: () -> Boolean,
        predicate: (UiScreenSnapshot) -> Boolean
    ): UiScreenSnapshot? {
        val deadline = clockFn() + waitTimeoutMs.coerceAtLeast(100L)
        while (true) {
            if (isCancelled() || !driver.isConnected) return null
            val snap = driver.captureScreen()
            if (snap != null && predicate(snap)) return snap
            if (clockFn() >= deadline) return null
            delayFn(pollIntervalMs)
        }
    }

    private suspend fun clickNodeWithFallback(
        driver: UiAutomationDriver,
        node: AccessibleNode
    ): Triple<Boolean, Boolean, String> {
        if (driver.performClick(node.nodeId)) {
            return Triple(true, false, "Clicked ${node.nodeId} via ACTION_CLICK")
        }
        val clickErr = driver.lastActionError ?: "ACTION_CLICK returned false"
        if (node.bounds.isValid) {
            val tapOk = driver.performTapCoordinates(node.bounds.centerX, node.bounds.centerY)
            if (tapOk) {
                return Triple(
                    true,
                    true,
                    "ACTION_CLICK failed ($clickErr); tapped node bounds center (${node.bounds.centerX},${node.bounds.centerY})"
                )
            }
            return Triple(false, true, "ACTION_CLICK failed ($clickErr) and bounds-tap failed (${driver.lastActionError ?: "cancelled"})")
        }
        return Triple(false, false, clickErr)
    }

    private fun isSettingsPackage(pkg: String, expectedPkg: String?): Boolean {
        val lower = pkg.lowercase()
        return lower == expectedPkg?.lowercase() ||
            lower == DEFAULT_SETTINGS_PACKAGE ||
            lower.endsWith(".settings") ||
            lower.contains("settings.intelligence")
    }

    private fun findSearchControl(snap: UiScreenSnapshot): ScoredUiNode? {
        val selectors = listOf(
            UiNodeSelector(resourceIdSuffix = "search_action_bar", requireClickable = true),
            UiNodeSelector(resourceIdSuffix = "menu_search", requireClickable = true),
            UiNodeSelector(resourceIdSuffix = "search_bar", requireClickable = true),
            UiNodeSelector(resourceIdSuffix = "search_button", requireClickable = true),
            UiNodeSelector(contentDescription = "Search settings", requireClickable = true),
            UiNodeSelector(containsText = "Search settings", requireClickable = true),
            UiNodeSelector(hintText = "Search settings", requireClickable = true),
            UiNodeSelector(contentDescription = "Search", requireClickable = true),
            UiNodeSelector(exactText = "Search", requireClickable = true),
            UiNodeSelector(hintText = "Search"),
            UiNodeSelector(containsText = "Search", requireClickable = true)
        )
        for (selector in selectors) {
            when (val match = UiElementFinder.find(snap, selector)) {
                is UiNodeMatchResult.Matched -> return match.candidate
                is UiNodeMatchResult.Ambiguous -> return match.candidates.firstOrNull()
                is UiNodeMatchResult.NotFound -> Unit
            }
        }
        return null
    }

    private fun findEditableSearchInput(snap: UiScreenSnapshot): AccessibleNode? {
        val selectors = listOf(
            UiNodeSelector(resourceIdSuffix = "search_src_text", requireEditable = true),
            UiNodeSelector(resourceIdSuffix = "search_view", requireEditable = true),
            UiNodeSelector(hintText = "Search", requireEditable = true),
            UiNodeSelector(requireEditable = true, classNameContains = "EditText"),
            UiNodeSelector(requireEditable = true)
        )
        for (selector in selectors) {
            when (val m = UiElementFinder.find(snap, selector)) {
                is UiNodeMatchResult.Matched -> return m.candidate.node
                is UiNodeMatchResult.Ambiguous -> return m.candidates.firstOrNull()?.node
                is UiNodeMatchResult.NotFound -> Unit
            }
        }
        return null
    }

    private fun findSearchSubmitButton(snap: UiScreenSnapshot): AccessibleNode? {
        val candidates = snap.allNodes.filter { node ->
            node.isVisible &&
                node.isEnabled &&
                node.isEffectivelyClickable &&
                !node.isEffectivelyEditable
        }
        val submitIdSuffixes = listOf("search_go_btn", "search_mag_icon", "action_search", "ime_search")
        for (suffix in submitIdSuffixes) {
            val match = candidates.firstOrNull {
                it.viewIdResourceName?.endsWith(suffix, ignoreCase = true) == true ||
                    it.viewIdResourceName?.contains(suffix, ignoreCase = true) == true
            }
            if (match != null) return match
        }
        return candidates.firstOrNull { node ->
            val label = node.text?.trim().orEmpty()
            val desc = node.contentDescription?.trim().orEmpty()
            label.equals("Search", ignoreCase = true) ||
                desc.equals("Submit query", ignoreCase = true) ||
                desc.equals("Search", ignoreCase = true)
        }
    }

    private fun findBatteryResultNode(snap: UiScreenSnapshot): AccessibleNode? {
        val candidates = snap.allNodes.filter { node ->
            node.isVisible &&
                node.isEnabled &&
                !node.isEffectivelyEditable &&
                !node.viewIdResourceName.orEmpty().contains("search_src_text", ignoreCase = true) &&
                !node.viewIdResourceName.orEmpty().contains("query", ignoreCase = true) &&
                (
                    node.text?.trim()?.equals(SEARCH_QUERY, ignoreCase = true) == true ||
                        node.contentDescription?.trim()?.equals(SEARCH_QUERY, ignoreCase = true) == true ||
                        (
                            node.text?.contains(SEARCH_QUERY, ignoreCase = true) == true &&
                                node.text.length <= 40 &&
                                node.isEffectivelyClickable
                            )
                    )
        }
        // Prefer exact "Battery" label that is effectively clickable, then clickable containing "Battery".
        return candidates
            .sortedWith(
                compareByDescending<AccessibleNode> { it.text?.trim().equals(SEARCH_QUERY, ignoreCase = true) }
                    .thenByDescending { it.isClickable || it.supportsClick }
                    .thenByDescending { it.isEffectivelyClickable }
                    .thenBy { it.text?.length ?: 999 }
            )
            .firstOrNull { it.isEffectivelyClickable || it.bounds.isValid }
    }

    private fun isBatterySettingsScreen(snap: UiScreenSnapshot): Boolean {
        val activity = snap.activityName.orEmpty().lowercase()
        val hasBatteryActivity = activity.contains("powerusage") ||
            activity.contains("battery") ||
            activity.contains("devicecare")

        // Ensure we are NOT merely still staring at the search query text box
        val hasSearchEditWithBattery = snap.allNodes.any {
            it.isVisible && it.isEffectivelyEditable &&
                it.text?.trim()?.equals(SEARCH_QUERY, ignoreCase = true) == true
        }
        if (hasSearchEditWithBattery && !hasBatteryActivity) {
            return false
        }

        val batterySignals = listOf(
            "battery usage",
            "battery saver",
            "power saving",
            "adaptive battery",
            "battery health",
            "battery percentage",
            "protect battery",
            "background usage",
            "charging",
            "app battery",
            "battery care",
            "show battery"
        )
        val matchedSignal = batterySignals.any { snap.containsText(it) }
        val hasBatteryTitleAndPercent = snap.containsText("Battery") && snap.containsText("%")
        return hasBatteryActivity || matchedSignal || hasBatteryTitleAndPercent
    }

    private fun describeNode(node: AccessibleNode): String {
        val label = node.text?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.takeIf { it.isNotBlank() }
            ?: node.hintText?.takeIf { it.isNotBlank() }
            ?: node.viewIdResourceName?.substringAfterLast('/')
            ?: node.className.substringAfterLast('.')
        return "\"$label\" clickable=${node.isEffectivelyClickable} editable=${node.isEffectivelyEditable}"
    }

    private fun previewNodes(snap: UiScreenSnapshot?): String {
        if (snap == null) return "none"
        return snap.allNodes
            .filter { it.isVisible }
            .mapNotNull { n ->
                n.text?.takeIf { it.isNotBlank() }
                    ?: n.contentDescription?.takeIf { it.isNotBlank() }
                    ?: n.hintText?.takeIf { it.isNotBlank() }
            }
            .distinct()
            .take(10)
            .joinToString(", ")
            .ifBlank { "no labeled visible nodes" }
    }

    companion object {
        const val DEFAULT_SETTINGS_PACKAGE = "com.android.settings"
        const val SEARCH_QUERY = "Battery"

        fun defaultSettingsAppLauncher(context: Context, intent: Intent): Result<String> = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            intent.component?.packageName ?: intent.`package` ?: DEFAULT_SETTINGS_PACKAGE
        }
    }
}
