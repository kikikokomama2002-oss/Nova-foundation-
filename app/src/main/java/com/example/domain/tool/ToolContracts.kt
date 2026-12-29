package com.example.domain.tool

import com.example.domain.model.NotificationRecord
import com.example.domain.model.ToolDefinition
import com.example.domain.model.ToolExecutionContext
import com.example.domain.model.ToolExecutionResult
import com.example.domain.model.ToolResult

/**
 * Contract implemented by each real, registered Android tool handler.
 * Arbitrary shell/code execution handlers are intentionally disallowed.
 */
interface ToolHandler {
    val definition: ToolDefinition
    suspend fun execute(
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolResult
}

interface ToolValidator {
    fun validate(
        definition: ToolDefinition,
        parameters: Map<String, String>
    ): ToolValidationResult
}

sealed interface ToolValidationResult {
    data class Valid(val sanitizedParameters: Map<String, String>) : ToolValidationResult
    data class Invalid(val reason: String) : ToolValidationResult
}

interface ToolPermissionManager {
    fun checkMissingPermissions(definition: ToolDefinition): List<String>
    fun isPermissionGranted(permissionId: String): Boolean
    fun isAwaitingServiceConnection(permissionId: String): Boolean = false
    fun getCapabilityNote(permissionId: String): String?
}

interface ToolDispatcher {
    suspend fun dispatch(
        handler: ToolHandler,
        parameters: Map<String, String>,
        context: ToolExecutionContext
    ): ToolExecutionResult
}

/**
 * Abstraction for UI inspection & accessibility automation.
 * In Creator Program-compliant builds, system-wide AccessibilityService is omitted
 * and this bridge reports honest availability without bypassing Android restrictions.
 */
interface UiAutomationBridge {
    val isServiceDeclared: Boolean
    val isServiceConnected: Boolean
    val statusSummary: String
    val isEnabledInSettings: Boolean
        get() = false
    fun listLimitations(): List<String>
    suspend fun inspectActiveUi(contextDescription: String?): ToolResult
    suspend fun executeUiAction(parameters: Map<String, String>): ToolResult = ToolResult(
        toolId = "ui_automation",
        success = false,
        summary = statusSummary,
        errorType = com.example.domain.model.ToolErrorType.UNSUPPORTED_OPERATION,
        errorMessage = "UI automation action execution is unavailable on this bridge.",
        requiresUserAction = true
    )
}

/**
 * Abstraction for notification access & NOVA's own local notifications.
 * In Creator Program-compliant builds, NotificationListenerService is omitted;
 * NOVA can post its own contextual notifications when POST_NOTIFICATIONS is granted.
 */
interface NotificationBridge {
    val isListenerDeclared: Boolean
    val isListenerConnected: Boolean
    val canPostLocalNotifications: Boolean
    val statusSummary: String
    suspend fun postLocalNotification(
        title: String,
        body: String,
        channelId: String = "nova_assistant",
        tag: String? = null,
        notificationId: Int? = null
    ): ToolResult
    suspend fun cancelNotification(tag: String? = null, notificationId: Int): Boolean = false
    suspend fun listAvailableNotifications(redactSensitive: Boolean): List<NotificationRecord>
}

/**
 * Optional Shizuku privileged bridge contract.
 * NOVA always operates normally without Shizuku installed or authorized.
 */
interface ShizukuBridge {
    val isInstalled: Boolean
    val isBinderAvailable: Boolean
    val isAuthorized: Boolean
    val statusSummary: String
    fun explainCapabilities(): String
}
