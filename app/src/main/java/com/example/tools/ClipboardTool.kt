package com.example.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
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
import com.example.security.SecretRedactor

/**
 * Play-policy-safe clipboard tool using Android ClipboardManager.
 * Status checks run non-destructively; read, set, and clear require explicit user confirmation.
 */
class ClipboardTool(
    private val context: Context
) : ToolHandler {

    override val definition = ToolDefinition(
        id = TOOL_ID,
        name = "Clipboard Manager",
        category = ToolCategory.CLIPBOARD,
        description = "Checks clipboard status, reads text (confirmed), sets text, or clears clipboard using Android ClipboardManager.",
        status = ToolImplementationStatus.OPERATIONAL,
        requiredPermissionIds = emptyList(),
        requiresUserConfirmation = false, // status is safe; read/set/clear gated in ToolExecutionEngine & execute()
        riskLevel = ToolRiskLevel.MODERATE,
        parameters = listOf(
            ToolParameter(
                name = "action",
                type = ToolParameterType.STRING,
                description = "Clipboard action",
                required = true,
                enumValues = SUPPORTED_ACTIONS,
                defaultValue = "status"
            ),
            ToolParameter(
                name = "text",
                type = ToolParameterType.STRING,
                description = "Text to copy into clipboard (for set action)",
                required = false
            )
        ),
        limitationNote = "Android 10+ limits background clipboard reads when the app is not focused; values are redacted in logs."
    )

    override suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult {
        val action = parameters["action"]?.trim()?.lowercase() ?: "status"
        val clipboard = this.context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "ClipboardManager service is unavailable on this device.",
                errorType = ToolErrorType.UNSUPPORTED_OPERATION,
                errorMessage = "Clipboard service not present."
            )

        if (action != "status" && !context.userConfirmed) {
            return ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Clipboard \"$action\" requires explicit user confirmation.",
                errorType = ToolErrorType.CONFIRMATION_REQUIRED,
                errorMessage = "Confirm clipboard access before reading or modifying clipboard contents.",
                requiresUserAction = true
            )
        }

        return runCatching {
            when (action) {
                "status" -> {
                    val hasClip = clipboard.hasPrimaryClip()
                    val mimeCount = clipboard.primaryClipDescription?.mimeTypeCount ?: 0
                    ToolResult(
                        toolId = definition.id,
                        success = true,
                        summary = if (hasClip) {
                            "Clipboard contains active clip ($mimeCount MIME type(s))."
                        } else {
                            "Clipboard is currently empty."
                        },
                        data = mapOf(
                            "has_clip" to hasClip.toString(),
                            "mime_count" to mimeCount.toString()
                        )
                    )
                }

                "read" -> {
                    val clip = clipboard.primaryClip
                    if (clip == null || clip.itemCount == 0) {
                        ToolResult(
                            toolId = definition.id,
                            success = true,
                            summary = "Clipboard is empty (or blocked while app is backgrounded).",
                            data = mapOf("has_clip" to "false", "char_count" to "0")
                        )
                    } else {
                        val rawText = clip.getItemAt(0).coerceToText(this.context)?.toString().orEmpty()
                        val redacted = SecretRedactor.redact(rawText)
                        val preview = redacted.take(300)
                        ToolResult(
                            toolId = definition.id,
                            success = true,
                            summary = "Read ${rawText.length} char(s) from clipboard: $preview",
                            data = mapOf(
                                "has_clip" to "true",
                                "char_count" to rawText.length.toString(),
                                "preview" to preview
                            )
                        )
                    }
                }

                "set" -> {
                    val text = parameters["text"]?.take(MAX_CLIPBOARD_CHARS).orEmpty()
                    if (text.isBlank()) {
                        return ToolResult(
                            toolId = definition.id,
                            success = false,
                            summary = "Text parameter is required for clipboard set.",
                            errorType = ToolErrorType.INVALID_ARGUMENTS,
                            errorMessage = "Provide non-empty text."
                        )
                    }
                    clipboard.setPrimaryClip(ClipData.newPlainText("NOVA", text))
                    ToolResult(
                        toolId = definition.id,
                        success = true,
                        summary = "Copied ${text.length} char(s) to clipboard.",
                        data = mapOf("char_count" to text.length.toString())
                    )
                }

                "clear" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        clipboard.clearPrimaryClip()
                    } else {
                        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                    }
                    ToolResult(
                        toolId = definition.id,
                        success = true,
                        summary = "Clipboard cleared.",
                        data = mapOf("cleared" to "true")
                    )
                }

                else -> ToolResult(
                    toolId = definition.id,
                    success = false,
                    summary = "Unsupported clipboard action: \"$action\".",
                    errorType = ToolErrorType.INVALID_ARGUMENTS,
                    errorMessage = "Supported actions: ${SUPPORTED_ACTIONS.joinToString(", ")}"
                )
            }
        }.getOrElse { err ->
            ToolResult(
                toolId = definition.id,
                success = false,
                summary = "Clipboard operation failed.",
                errorType = ToolErrorType.EXECUTION_FAILED,
                errorMessage = err.message ?: "Clipboard error."
            )
        }
    }

    companion object {
        const val TOOL_ID = "clipboard"
        private const val MAX_CLIPBOARD_CHARS = 4096
        val SUPPORTED_ACTIONS = listOf("status", "read", "set", "clear")
    }
}
