package com.example.ai

import com.example.domain.model.AiProviderConfig
import com.example.domain.model.AiProviderType
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRole
import com.example.domain.model.ToolCallProposal
import com.example.domain.model.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Provider-independent tool schema encoder and tool-call proposal parser
 * supporting OpenAI, Google Gemini, and Anthropic Claude REST API formats.
 */
object ToolCallProtocolAdapter {

    fun buildOpenAiToolRequestBody(
        config: AiProviderConfig,
        modelId: String,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): String {
        val root = JSONObject()
        root.put("model", modelId)
        root.put("stream", false)
        if (config.maxOutputTokens > 0) {
            if (AiHttpSupport.isOpenAiReasoningModel(modelId)) {
                root.put("max_completion_tokens", config.maxOutputTokens)
            } else {
                root.put("max_tokens", config.maxOutputTokens)
            }
        }

        val msgArray = JSONArray()
        if (config.systemPrompt.isNotBlank()) {
            msgArray.put(JSONObject().put("role", "system").put("content", config.systemPrompt))
        }
        var contentCount = 0
        messages.forEach { msg ->
            if (msg.content.isBlank()) return@forEach
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "assistant"
                ChatRole.SYSTEM -> "system"
            }
            msgArray.put(JSONObject().put("role", role).put("content", msg.content))
            if (msg.role != ChatRole.SYSTEM) contentCount += 1
        }
        require(contentCount > 0) { "Cannot send a tool request with no user or assistant messages." }
        root.put("messages", msgArray)
        root.put("tools", encodeOpenAiTools(tools))
        root.put("tool_choice", "auto")
        return root.toString()
    }

    fun buildGeminiToolRequestBody(
        config: AiProviderConfig,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): String {
        val root = JSONObject()
        if (config.systemPrompt.isNotBlank()) {
            root.put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", config.systemPrompt)))
            )
        }
        // Merge consecutive same-role turns and strip leading model turns to prevent Gemini HTTP 400.
        val merged = mutableListOf<Pair<String, MutableList<String>>>()
        messages.forEach { msg ->
            if (msg.content.isBlank()) return@forEach
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "model"
                ChatRole.SYSTEM -> return@forEach
            }
            if (merged.isEmpty() && role == "model") return@forEach
            val last = merged.lastOrNull()
            if (last != null && last.first == role) {
                last.second.add(msg.content)
            } else {
                merged.add(role to mutableListOf(msg.content))
            }
        }
        require(merged.isNotEmpty()) { "Cannot send a Gemini tool request with no conversation turns." }
        val contents = JSONArray()
        merged.forEach { (role, texts) ->
            val parts = JSONArray()
            texts.forEach { parts.put(JSONObject().put("text", it)) }
            contents.put(JSONObject().put("role", role).put("parts", parts))
        }
        root.put("contents", contents)
        root.put("tools", encodeGeminiTools(tools))
        if (config.maxOutputTokens > 0) {
            root.put("generationConfig", JSONObject().put("maxOutputTokens", config.maxOutputTokens))
        }
        return root.toString()
    }

    fun buildAnthropicToolRequestBody(
        config: AiProviderConfig,
        modelId: String,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>
    ): String {
        val root = JSONObject()
        root.put("model", modelId)
        root.put("max_tokens", config.maxOutputTokens.coerceAtLeast(1))
        root.put("stream", false)
        if (config.systemPrompt.isNotBlank()) {
            root.put("system", config.systemPrompt)
        }
        // Merge consecutive same-role turns and ensure first turn is user to prevent Anthropic HTTP 400.
        val merged = mutableListOf<Pair<String, StringBuilder>>()
        messages.forEach { msg ->
            if (msg.content.isBlank()) return@forEach
            val role = when (msg.role) {
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "assistant"
                ChatRole.SYSTEM -> return@forEach
            }
            if (merged.isEmpty() && role == "assistant") return@forEach
            val last = merged.lastOrNull()
            if (last != null && last.first == role) {
                last.second.append("\n\n").append(msg.content)
            } else {
                merged.add(role to StringBuilder(msg.content))
            }
        }
        require(merged.isNotEmpty()) { "Cannot send an Anthropic tool request with no conversation turns." }
        val msgArray = JSONArray()
        merged.forEach { (role, sb) ->
            msgArray.put(JSONObject().put("role", role).put("content", sb.toString()))
        }
        root.put("messages", msgArray)
        root.put("tools", encodeAnthropicTools(tools))
        return root.toString()
    }

    fun encodeOpenAiTools(tools: List<ToolDefinition>): JSONArray {
        val arr = JSONArray()
        tools.forEach { tool ->
            val fn = JSONObject()
                .put("name", tool.id)
                .put("description", formatToolDescription(tool))
                .put("parameters", buildJsonSchemaObject(tool))
            arr.put(JSONObject().put("type", "function").put("function", fn))
        }
        return arr
    }

    fun encodeGeminiTools(tools: List<ToolDefinition>): JSONArray {
        val declarations = JSONArray()
        tools.forEach { tool ->
            val decl = JSONObject()
                .put("name", tool.id)
                .put("description", formatToolDescription(tool))
            // Gemini v1beta rejects OBJECT schemas with empty properties map with HTTP 400.
            if (tool.parameters.isNotEmpty()) {
                decl.put("parameters", buildJsonSchemaObject(tool))
            }
            declarations.put(decl)
        }
        return JSONArray().put(JSONObject().put("functionDeclarations", declarations))
    }

    fun encodeAnthropicTools(tools: List<ToolDefinition>): JSONArray {
        val arr = JSONArray()
        tools.forEach { tool ->
            arr.put(
                JSONObject()
                    .put("name", tool.id)
                    .put("description", formatToolDescription(tool))
                    .put("input_schema", buildJsonSchemaObject(tool))
            )
        }
        return arr
    }

    internal fun formatToolDescription(tool: ToolDefinition): String = buildString {
        append(tool.description.trim())
        val notes = mutableListOf<String>()
        notes.add("Risk: ${tool.riskLevel.label}")
        if (tool.requiresUserConfirmation || tool.riskLevel.requiresApprovalByDefault) {
            notes.add("Requires user approval")
        }
        if (tool.requiredPermissionIds.isNotEmpty()) {
            notes.add("Permissions: ${tool.requiredPermissionIds.joinToString(", ")}")
        }
        if (!tool.limitationNote.isNullOrBlank()) {
            notes.add("Limits: ${tool.limitationNote.trim()}")
        }
        append(" [")
        append(notes.joinToString(" | "))
        append("]")
    }

    private fun buildJsonSchemaObject(tool: ToolDefinition): JSONObject {
        val properties = JSONObject()
        val required = JSONArray()
        tool.parameters.forEach { param ->
            val spec = JSONObject()
                .put("type", param.type.jsonType)
                .put("description", param.description)
            if (param.enumValues.isNotEmpty()) {
                spec.put("enum", JSONArray(param.enumValues))
            }
            properties.put(param.name, spec)
            if (param.required) required.put(param.name)
        }
        return JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .apply {
                if (required.length() > 0) put("required", required)
            }
    }

    data class ParsedToolOrTextResponse(
        val text: String,
        val toolCalls: List<ToolCallProposal>,
        val modelId: String? = null
    )

    fun parseOpenAiResponse(json: String): Result<ParsedToolOrTextResponse> = runCatching {
        val root = JSONObject(json)
        val model = root.optString("model").takeIf { it.isNotBlank() }
        val message = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val text = message.optString("content", "").takeUnless { it == "null" }.orEmpty()
        val calls = mutableListOf<ToolCallProposal>()
        val toolCallsArr = message.optJSONArray("tool_calls")
        if (toolCallsArr != null) {
            for (i in 0 until toolCallsArr.length()) {
                val item = toolCallsArr.getJSONObject(i)
                val fn = item.getJSONObject("function")
                val name = fn.getString("name")
                val rawArgs = fn.optString("arguments", "{}")
                calls.add(
                    ToolCallProposal(
                        callId = item.optString("id", UUID.randomUUID().toString()),
                        toolId = name,
                        arguments = jsonObjectToStringMap(runCatching { JSONObject(rawArgs) }.getOrNull()),
                        providerType = AiProviderType.OPENAI
                    )
                )
            }
        }
        ParsedToolOrTextResponse(text = text, toolCalls = calls, modelId = model)
    }

    fun parseGeminiResponse(json: String): Result<ParsedToolOrTextResponse> = runCatching {
        val root = JSONObject(json)
        val model = root.optString("modelVersion").takeIf { it.isNotBlank() }
        val candidates = root.optJSONArray("candidates") ?: JSONArray()
        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCallProposal>()
        if (candidates.length() > 0) {
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("text")) {
                    textParts.add(part.optString("text", ""))
                }
                val fnCall = part.optJSONObject("functionCall")
                if (fnCall != null) {
                    val name = fnCall.getString("name")
                    calls.add(
                        ToolCallProposal(
                            callId = UUID.randomUUID().toString(),
                            toolId = name,
                            arguments = jsonObjectToStringMap(fnCall.optJSONObject("args")),
                            providerType = AiProviderType.GEMINI
                        )
                    )
                }
            }
        }
        ParsedToolOrTextResponse(text = textParts.joinToString(""), toolCalls = calls, modelId = model)
    }

    fun parseAnthropicResponse(json: String): Result<ParsedToolOrTextResponse> = runCatching {
        val root = JSONObject(json)
        val model = root.optString("model").takeIf { it.isNotBlank() }
        val content = root.optJSONArray("content") ?: JSONArray()
        val textParts = mutableListOf<String>()
        val calls = mutableListOf<ToolCallProposal>()
        for (i in 0 until content.length()) {
            val block = content.getJSONObject(i)
            when (block.optString("type")) {
                "text" -> textParts.add(block.optString("text", ""))
                "tool_use" -> calls.add(
                    ToolCallProposal(
                        callId = block.optString("id", UUID.randomUUID().toString()),
                        toolId = block.getString("name"),
                        arguments = jsonObjectToStringMap(block.optJSONObject("input")),
                        providerType = AiProviderType.ANTHROPIC
                    )
                )
            }
        }
        ParsedToolOrTextResponse(text = textParts.joinToString(""), toolCalls = calls, modelId = model)
    }

    private fun jsonObjectToStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = linkedMapOf<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            if (value != null && value != JSONObject.NULL) {
                map[key] = value.toString()
            }
        }
        return map
    }
}
