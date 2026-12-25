package com.example.tools

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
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

class MediaControlTool(
    private val context: Context
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Media Control",
        category = ToolCategory.MEDIA_CONTROL,
        description = "Inspects audio playback & volume state, dispatches standard media key events, adjusts media volume, or opens the music app.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false,
        riskLevel = ToolRiskLevel.LOW,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Media command",
                required = true,
                enumValues = SUPPORTED_ACTIONS,
                defaultValue = "status"
            ),
            ToolParameter(
                name = "volume_percent",
                type = ToolParameterType.INTEGER,
                description = "Target media volume percent (0-100) for set_volume",
                required = false
            )
        ),
        limitationNote = "Without NotificationListenerService, active track metadata cannot be inspected; playback commands rely on Android AudioManager media key dispatch."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val am = this.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Android AudioManager is unavailable.",
                errorType = ToolErrorType.UNSUPPORTED_OPERATION,
                errorMessage = "Audio service returned null."
            )
        val action = parameters["action"]?.trim()?.lowercase().orEmpty()

        return when (action) {
            "status" -> {
                val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val pct = (vol * 100) / max
                val active = am.isMusicActive
                ToolResult(
                    toolId = definition.id,
                    success = true,
                    summary = "Media ${if (active) "playing" else "idle"} • Volume: $pct% ($vol/$max).",
                    data = mapOf(
                        "is_music_active" to active.toString(),
                        "volume_percent" to pct.toString(),
                        "volume_level" to "$vol/$max",
                        com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Android System Service (AudioManager)",
                        com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "true"
                    )
                )
            }

            "play" -> dispatchKey(am, KeyEvent.KEYCODE_MEDIA_PLAY, "play")
            "pause" -> dispatchKey(am, KeyEvent.KEYCODE_MEDIA_PAUSE, "pause")
            "play_pause", "resume" -> dispatchKey(am, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "play/pause")
            "next" -> dispatchKey(am, KeyEvent.KEYCODE_MEDIA_NEXT, "next track")
            "previous" -> dispatchKey(am, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "previous track")

            "volume_up" -> adjustVolume(am, AudioManager.ADJUST_RAISE, "Raised media volume")
            "volume_down" -> adjustVolume(am, AudioManager.ADJUST_LOWER, "Lowered media volume")

            "set_volume" -> {
                val pct = parameters["volume_percent"]?.toIntOrNull()
                    ?: return ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Missing or invalid volume_percent.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Provide an integer from 0 to 100."
                    )
                if (pct !in 0..100) {
                    return ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "volume_percent must be between 0 and 100.",
                        errorType = ToolErrorType.INVALID_ARGUMENTS,
                        errorMessage = "Received $pct."
                    )
                }
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val target = (pct * max) / 100
                runCatching {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                    val verified = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val verifiedPct = (verified * 100) / max
                    ToolResult(
                        toolId = definition.id,
                        success = true,
                        summary = "Media volume set to $verifiedPct% ($verified/$max).",
                        data = mapOf(
                            "volume_percent" to verifiedPct.toString(),
                            "requested_percent" to pct.toString(),
                            "volume_level" to "$verified/$max",
                            com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Android System Service (AudioManager)",
                            com.example.domain.model.ExecutionMethod.VERIFIED_KEY to (verified == target).toString()
                        )
                    )
                }.getOrElse { err ->
                    ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "Failed to change media volume.",
                        errorType = ToolErrorType.EXECUTION_FAILED,
                        errorMessage = err.message ?: "AudioManager error."
                    )
                }
            }

            "launch_music_app" -> {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_APP_MUSIC)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent.resolveActivity(this.context.packageManager) == null) {
                    return ToolResult(
                        toolId = definition.id,
                        success = false,
                        summary = "No default music app found.",
                        errorType = ToolErrorType.TARGET_NOT_FOUND,
                        errorMessage = "No activity resolved CATEGORY_APP_MUSIC."
                    )
                }
                runCatching {
                    this.context.startActivity(intent)
                }.fold(
                    onSuccess = {
                        ToolResult(
                            toolId = definition.id,
                            success = true,
                            summary = "Launched default music application."
                        )
                    },
                    onFailure = { err ->
                        ToolResult(
                            toolId = definition.id,
                            success = false,
                            summary = "Failed to open music app.",
                            errorType = ToolErrorType.EXECUTION_FAILED,
                            errorMessage = err.message ?: "Activity error."
                        )
                    }
                )
            }

            else -> ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Unsupported media action: \"$action\".",
                errorType = ToolErrorType.INVALID_ARGUMENTS,
                errorMessage = "Supported actions: ${SUPPORTED_ACTIONS.joinToString(", ")}"
            )
        }
    }

    private fun dispatchKey(am: AudioManager, keyCode: Int, label: String): ToolResult {
        return runCatching {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0))
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "Dispatched $label command to the active media session (playback confirmation depends on the receiving player).",
                data = mapOf(
                    "command" to label,
                    "is_music_active_after" to am.isMusicActive.toString(),
                    com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Android System Service (AudioManager.dispatchMediaKeyEvent)",
                    com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "false"
                )
            )
        }.getOrElse { err ->
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Failed to dispatch $label command.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "Media key dispatch error."
            )
        }
    }

    private fun adjustVolume(am: AudioManager, direction: Int, verb: String): ToolResult {
        return runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
            val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val pct = (vol * 100) / max
            ToolResult(
                toolId = definition.id,
                success = true,
                summary = "$verb to $pct% ($vol/$max).",
                data = mapOf(
                    "volume_percent" to pct.toString(),
                    "volume_level" to "$vol/$max",
                    com.example.domain.model.ExecutionMethod.EVIDENCE_KEY to "Android System Service (AudioManager)",
                    com.example.domain.model.ExecutionMethod.VERIFIED_KEY to "true"
                )
            )
        }.getOrElse { err ->
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Failed to adjust media volume.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "Volume adjustment error."
            )
        }
    }

    companion object {
        const val TOOL_ID = "media_control"
        val SUPPORTED_ACTIONS = listOf(
            "status", "play", "pause", "play_pause", "resume",
            "next", "previous", "volume_up", "volume_down",
            "set_volume", "launch_music_app"
        )
    }
}
