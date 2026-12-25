package com.example.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import com.example.domain.model.ToolCategory
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolErrorType
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolImplementationStatus
import com.example.domain.model.ToolParameter
import com.example.domain.model.ToolParameterType
import com.example.domain.model.ToolResult
import com.example.domain.model.ToolRiskLevel
import com.example.domain.tool.ToolHandler

/**
 * Pure intent builder for zero-permission, Google Play Creator Program-compliant Android actions.
 * Hands off sensitive actions (email, SMS, dial, calendar, alarm) to the user's chosen system app.
 */
object DeviceActionIntentBuilder {

    fun build(action: String, params: Map<String, String>): Result<Pair<Intent, String>> = runCatching {
        when (action.trim().lowercase()) {
            "create_alarm" -> {
                val hour = params["hour"]?.trim()?.toIntOrNull()
                    ?: throw IllegalArgumentException("Provide hour (0-23).")
                val minute = params["minute"]?.trim()?.toIntOrNull() ?: 0
                require(hour in 0..23) { "Hour must be between 0 and 23." }
                require(minute in 0..59) { "Minute must be between 0 and 59." }
                val label = params["title"]?.trim().orEmpty()
                val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    if (label.isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val formatted = "%02d:%02d".format(hour, minute)
                intent to "Opened Clock alarm editor for $formatted${if (label.isNotEmpty()) " (\"$label\")" else ""}."
            }

            "start_timer" -> {
                val seconds = params["seconds"]?.trim()?.toIntOrNull()
                    ?: params["duration_seconds"]?.trim()?.toIntOrNull()
                    ?: throw IllegalArgumentException("Provide seconds (> 0).")
                require(seconds > 0) { "Timer duration must be greater than 0 seconds." }
                val label = params["title"]?.trim().orEmpty()
                val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    if (label.isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                intent to "Opened Clock timer for ${seconds}s${if (label.isNotEmpty()) " (\"$label\")" else ""}."
            }

            "add_calendar_event" -> {
                val title = params["title"]?.trim().orEmpty()
                require(title.isNotEmpty()) { "Provide an event title." }
                val body = params["body"]?.trim().orEmpty()
                val location = params["target"]?.trim().orEmpty()
                val beginMs = params["begin_time_ms"]?.trim()?.toLongOrNull()
                    ?: NaturalDateTimeParser.parse("$title $body")?.startMillis
                val endMs = params["end_time_ms"]?.trim()?.toLongOrNull()
                    ?: beginMs?.let { it + 60L * 60L * 1000L }
                val intent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, title)
                    if (body.isNotEmpty()) putExtra(CalendarContract.Events.DESCRIPTION, body)
                    if (location.isNotEmpty()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
                    if (beginMs != null) putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
                    if (endMs != null) putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val whenSuffix = if (beginMs != null) {
                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    " starting ${fmt.format(java.util.Date(beginMs))}"
                } else ""
                intent to "Opened Calendar editor for \"$title\"$whenSuffix."
            }

            "share_text" -> {
                val text = params["body"]?.trim()?.ifBlank { params["title"]?.trim().orEmpty() }.orEmpty()
                require(text.isNotEmpty()) { "Provide text in body or title to share." }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    val subject = params["title"]?.trim().orEmpty()
                    if (subject.isNotEmpty() && subject != text) putExtra(Intent.EXTRA_SUBJECT, subject)
                }
                val chooser = Intent.createChooser(sendIntent, "Share via").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                chooser to "Opened Android share sheet (${text.length} chars)."
            }

            "compose_email" -> {
                val recipient = params["target"]?.trim().orEmpty()
                val subject = params["title"]?.trim().orEmpty()
                val body = params["body"]?.trim().orEmpty()
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:")
                    if (recipient.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(recipient))
                    if (subject.isNotEmpty()) putExtra(Intent.EXTRA_SUBJECT, subject)
                    if (body.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val dest = recipient.ifBlank { "recipient" }
                intent to "Opened email composer for $dest (not sent automatically)."
            }

            "compose_sms" -> {
                val phone = params["target"]?.trim().orEmpty()
                val sanitized = phone.filter { it.isDigit() || it == '+' }
                val body = params["body"]?.trim().orEmpty()
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("smsto:$sanitized")
                    if (body.isNotEmpty()) putExtra("sms_body", body)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val dest = sanitized.ifBlank { "recipient" }
                intent to "Opened SMS composer for $dest (not sent automatically)."
            }

            "compose_whatsapp" -> {
                val rawTarget = params["target"]?.trim().orEmpty()
                val digits = rawTarget.filter { it.isDigit() }
                val body = params["body"]?.trim().orEmpty()
                if (digits.length >= 6) {
                    val encodedText = Uri.encode(body)
                    val uri = if (body.isNotEmpty()) {
                        Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=$encodedText")
                    } else {
                        Uri.parse("https://api.whatsapp.com/send?phone=$digits")
                    }
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    intent to "Opened WhatsApp compose screen for $rawTarget (not sent automatically)."
                } else {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        setPackage("com.whatsapp")
                        if (body.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val targetNote = if (rawTarget.isNotBlank()) " for \"$rawTarget\"" else ""
                    intent to "Opened WhatsApp share picker$targetNote — direct chat by contact name requires a phone number (not sent automatically)."
                }
            }

            "dial_number" -> {
                val phone = params["target"]?.trim().orEmpty()
                val sanitized = phone.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                require(sanitized.isNotEmpty()) { "Provide a valid phone number in target." }
                val intent = Intent(Intent.ACTION_DIAL).apply {
                    data = Uri.parse("tel:$sanitized")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                intent to "Opened phone dialer with $sanitized (call is not placed automatically)."
            }

            "open_camera" -> {
                val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                intent to "Opened camera app."
            }

            "open_maps" -> {
                val query = params["target"]?.trim()?.ifBlank { params["title"]?.trim().orEmpty() }.orEmpty()
                require(query.isNotEmpty()) { "Provide a place or address in target." }
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(query)}")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                intent to "Opened maps for \"$query\"."
            }

            "create_note" -> {
                val text = listOfNotNull(
                    params["title"]?.trim()?.takeIf { it.isNotEmpty() },
                    params["body"]?.trim()?.takeIf { it.isNotEmpty() }
                ).joinToString("\n\n")
                require(text.isNotEmpty()) { "Provide note title or body." }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, params["title"]?.trim().orEmpty())
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                val chooser = Intent.createChooser(sendIntent, "Save note with").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                chooser to "Opened note/share picker to save note (${text.length} chars)."
            }

            else -> throw IllegalArgumentException(
                "Unsupported action \"$action\". Supported: ${DeviceActionsTool.SUPPORTED_ACTIONS.joinToString(", ")}"
            )
        }
    }
}

/**
 * Safe, Play Creator Program-compliant Android device action tool backed purely by official implicit Intents.
 */
class DeviceActionsTool(
    private val context: Context,
    private val contactResolver: ContactResolver? = null
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Device Actions (Intents)",
        category = ToolCategory.SYSTEM_SETTINGS,
        description = "Triggers safe Android system actions via official Intents: alarm, timer, calendar event, share text, compose email/SMS/WhatsApp, dialer, camera, maps, and note sharing.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.MODERATE,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Device action to invoke",
                required = true,
                enumValues = SUPPORTED_ACTIONS,
                defaultValue = "create_alarm"
            ),
            ToolParameter(
                name = "target",
                type = ToolParameterType.STRING,
                description = "Recipient, phone number, map place, or event location",
                required = false
            ),
            ToolParameter(
                name = "title",
                type = ToolParameterType.STRING,
                description = "Label, event title, email subject, or note title",
                required = false
            ),
            ToolParameter(
                name = "body",
                type = ToolParameterType.STRING,
                description = "Message body, note text, event notes, or text to share",
                required = false
            ),
            ToolParameter(
                name = "hour",
                type = ToolParameterType.STRING,
                description = "Alarm hour (0-23)",
                required = false
            ),
            ToolParameter(
                name = "minute",
                type = ToolParameterType.STRING,
                description = "Alarm minute (0-59)",
                required = false
            ),
            ToolParameter(
                name = "seconds",
                type = ToolParameterType.STRING,
                description = "Timer length in seconds",
                required = false
            ),
            ToolParameter(
                name = "begin_time_ms",
                type = ToolParameterType.STRING,
                description = "Event start timestamp in epoch milliseconds",
                required = false
            ),
            ToolParameter(
                name = "end_time_ms",
                type = ToolParameterType.STRING,
                description = "Event end timestamp in epoch milliseconds",
                required = false
            )
        ),
        limitationNote = "Uses official Android Intents only: opens the user's chosen app to confirm/send (no SEND_SMS, CALL_PHONE, or background hijacking)."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase().orEmpty()
        val rawTarget = parameters["target"]?.trim().orEmpty()
        val body = parameters["body"]?.trim().orEmpty()
        var effectiveParams = parameters
        var contactNote: String? = null
        var targetResolved = when {
            action in setOf("compose_whatsapp", "compose_sms", "dial_number") ->
                rawTarget.filter { it.isDigit() }.length >= 6 || (action == "dial_number" && rawTarget.any { it.isDigit() })
            action == "compose_email" -> rawTarget.contains('@')
            else -> rawTarget.isNotBlank()
        }

        if (!targetResolved && rawTarget.isNotBlank() && contactResolver != null) {
            when (action) {
                "compose_whatsapp", "compose_sms", "dial_number" -> {
                    when (val lookup = contactResolver.resolvePhone(rawTarget)) {
                        is ContactLookupResult.Resolved -> {
                            effectiveParams = parameters + ("target" to lookup.value)
                            targetResolved = true
                            contactNote = "Resolved contact \"${lookup.displayName}\" -> ${lookup.value}."
                        }
                        is ContactLookupResult.Ambiguous -> {
                            contactNote = "Multiple contacts matched \"$rawTarget\": ${lookup.matches.joinToString(", ") { "${it.first} (${it.second})" }}."
                        }
                        is ContactLookupResult.PermissionRequired -> contactNote = lookup.reason
                        is ContactLookupResult.NotFound -> contactNote = "No contact matched \"$rawTarget\"."
                    }
                }
                "compose_email" -> {
                    when (val lookup = contactResolver.resolveEmail(rawTarget)) {
                        is ContactLookupResult.Resolved -> {
                            effectiveParams = parameters + ("target" to lookup.value)
                            targetResolved = true
                            contactNote = "Resolved contact \"${lookup.displayName}\" -> ${lookup.value}."
                        }
                        is ContactLookupResult.Ambiguous -> {
                            contactNote = "Multiple contacts matched \"$rawTarget\": ${lookup.matches.joinToString(", ") { "${it.first} (${it.second})" }}."
                        }
                        is ContactLookupResult.PermissionRequired -> contactNote = lookup.reason
                        is ContactLookupResult.NotFound -> contactNote = "No contact email matched \"$rawTarget\"."
                    }
                }
            }
        }

        val built = DeviceActionIntentBuilder.build(action, effectiveParams)
        val (intent, successSummary) = built.getOrElse { err ->
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = err.message ?: "Invalid device action arguments.",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = err.message ?: "Check required parameters."
            )
        }

        // Verify an app can handle the intent before launching (except chooser which always wraps).
        val isChooser = intent.action == Intent.ACTION_CHOOSER
        var resolvedIntent = intent
        if (!isChooser && resolvedIntent.resolveActivity(this.context.packageManager) == null) {
            if (action == "compose_whatsapp" && resolvedIntent.`package` == "com.whatsapp") {
                val businessIntent = Intent(resolvedIntent).apply { setPackage("com.whatsapp.w4b") }
                if (businessIntent.resolveActivity(this.context.packageManager) != null) {
                    resolvedIntent = businessIntent
                }
            }
        }
        if (!isChooser && resolvedIntent.resolveActivity(this.context.packageManager) == null) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "No installed app can handle \"$action\" on this device.",
                data = mapOf(
                    com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label,
                    "action" to action,
                    "target_resolved" to targetResolved.toString()
                ),
                errorType = ToolErrorType.TARGET_NOT_FOUND,
                errorMessage = "Intent ${resolvedIntent.action} did not resolve to any visible activity."
            )
        }

        val isMessaging = action in setOf("compose_whatsapp", "compose_sms", "compose_email")
        val remainingAction = when (action) {
            "compose_whatsapp" -> if (targetResolved) {
                "Review the pre-filled message and tap Send inside WhatsApp."
            } else {
                "Select the recipient inside WhatsApp and tap Send."
            }
            "compose_sms" -> if (targetResolved) "Review the message and tap Send in your SMS app." else "Select the recipient and tap Send in your SMS app."
            "compose_email" -> if (targetResolved) "Review the email and tap Send in your email app." else "Enter/select the recipient and tap Send in your email app."
            "dial_number" -> "Tap Call inside the phone dialer to place the call."
            "create_alarm" -> "Confirm and save the alarm inside Clock."
            "start_timer" -> "Confirm or start the timer inside Clock."
            "add_calendar_event" -> "Review and tap Save inside your Calendar app."
            "share_text" -> "Choose a destination app in the Android share sheet."
            "create_note" -> "Choose your notes app in the share sheet and tap Save."
            else -> "Complete any further action inside the opened app."
        }
        val finalSummary = listOfNotNull(successSummary, contactNote).joinToString(" ")

        return try {
            this.context.startActivity(resolvedIntent)
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = finalSummary,
                data = buildMap {
                    put("action", action)
                    put("intent_action", resolvedIntent.action ?: "unknown")
                    resolvedIntent.`package`?.let { put("target_package", it) }
                    put(com.example.domain.model.ExecutionMethod.EVIDENCE_KEY, com.example.domain.model.ExecutionMethod.INTENT_HANDOFF.label)
                    put(com.example.domain.model.ExecutionMethod.TARGET_KEY, effectiveParams["target"] ?: rawTarget.ifBlank { action })
                    put(com.example.domain.model.ExecutionMethod.TARGET_RESOLVED_KEY, targetResolved.toString())
                    put(com.example.domain.model.ExecutionMethod.REQUIRES_USER_INTERACTION_KEY, "true")
                    put(com.example.domain.model.ExecutionMethod.REMAINING_ACTION_KEY, remainingAction)
                    put(com.example.domain.model.ExecutionMethod.VERIFIED_KEY, "false")
                    if (isMessaging) {
                        put(com.example.domain.model.ExecutionMethod.MESSAGE_COMPOSED_KEY, body.isNotEmpty().toString())
                        put(com.example.domain.model.ExecutionMethod.MESSAGE_SENT_KEY, "false")
                    }
                    if (body.isNotEmpty()) put("body_preview", body.take(120))
                    if (contactNote != null) put("contact_note", contactNote)
                    if (resolvedIntent.hasExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME)) {
                        put("begin_time_ms", resolvedIntent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0L).toString())
                    }
                    if (resolvedIntent.hasExtra(CalendarContract.EXTRA_EVENT_END_TIME)) {
                        put("end_time_ms", resolvedIntent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0L).toString())
                    }
                },
                requiresUserAction = true
            )
        } catch (se: SecurityException) {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Permission denied while launching \"$action\" (check Clock/SET_ALARM or target app permissions).",
                errorType = ToolErrorType.PERMISSION_DENIED,
                errorMessage = se.message ?: "SecurityException while starting activity."
            )
        } catch (err: Exception) {
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Failed to launch \"$action\".",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "Activity start failed."
            )
        }
    }

    companion object {
        const val TOOL_ID = "device_actions"
        val SUPPORTED_ACTIONS = listOf(
            "create_alarm",
            "start_timer",
            "add_calendar_event",
            "share_text",
            "compose_email",
            "compose_sms",
            "compose_whatsapp",
            "dial_number",
            "open_camera",
            "open_maps",
            "create_note"
        )
    }
}
