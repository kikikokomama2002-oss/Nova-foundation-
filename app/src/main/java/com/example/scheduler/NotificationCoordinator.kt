package com.example.scheduler

import com.example.domain.repository.PreferencesRepository
import com.example.domain.tool.NotificationBridge
import com.example.security.SecretRedactor
import kotlinx.coroutines.flow.first

/**
 * Coordinates local NOVA notifications for scheduled background runs and approval gates.
 * Honors user notification preferences and Android 13+ POST_NOTIFICATIONS runtime state.
 */
class NotificationCoordinator(
    private val notificationBridge: NotificationBridge,
    private val preferencesRepository: PreferencesRepository
) {
    suspend fun notifyApprovalNeeded(
        taskTitle: String,
        reason: String,
        agentRunId: String?
    ): Boolean {
        val cleanTitle = "Approval Needed: ${SecretRedactor.redact(taskTitle)}".take(80)
        val cleanBody = buildString {
            append(SecretRedactor.redact(reason))
            if (!agentRunId.isNullOrBlank()) {
                append(" (Run ${agentRunId.take(8)})")
            }
        }.take(240)
        val tag = agentRunId?.let { approvalTag(it) }
        val id = agentRunId?.let { stableId("approval:$it") }
        return postIfAllowed(cleanTitle, cleanBody, tag = tag, notificationId = id)
    }

    suspend fun cancelApprovalNotification(agentRunId: String): Boolean {
        return runCatching {
            notificationBridge.cancelNotification(
                tag = approvalTag(agentRunId),
                notificationId = stableId("approval:$agentRunId")
            )
        }.getOrDefault(false)
    }

    suspend fun notifyScheduleOutcome(
        taskTitle: String,
        summary: String,
        isError: Boolean,
        taskKey: String? = null
    ): Boolean {
        val prefix = if (isError) "Schedule Issue" else "Schedule Complete"
        val cleanTitle = "$prefix: ${SecretRedactor.redact(taskTitle)}".take(80)
        val cleanBody = SecretRedactor.redact(summary).take(240)
        val key = taskKey ?: taskTitle
        return postIfAllowed(
            cleanTitle,
            cleanBody,
            tag = taskTag(key),
            notificationId = stableId("task:$key")
        )
    }

    suspend fun cancelTaskNotification(taskKey: String): Boolean {
        return runCatching {
            notificationBridge.cancelNotification(
                tag = taskTag(taskKey),
                notificationId = stableId("task:$taskKey")
            )
        }.getOrDefault(false)
    }

    private suspend fun postIfAllowed(
        title: String,
        body: String,
        tag: String? = null,
        notificationId: Int? = null
    ): Boolean {
        val prefs = runCatching { preferencesRepository.preferencesFlow.first() }.getOrNull()
        if (prefs != null && !prefs.notificationsEnabled) {
            return false
        }
        if (!notificationBridge.canPostLocalNotifications) {
            return false
        }
        val result = runCatching {
            notificationBridge.postLocalNotification(
                title = title,
                body = body,
                channelId = CHANNEL_BACKGROUND_AUTOMATION,
                tag = tag,
                notificationId = notificationId
            )
        }.getOrNull()
        return result?.success == true
    }

    companion object {
        const val CHANNEL_BACKGROUND_AUTOMATION = "nova_background_automation"
        fun approvalTag(runId: String): String = "nova_approval_${runId.take(24)}"
        fun taskTag(taskKey: String): String = "nova_task_${taskKey.hashCode().toUInt()}"
        fun stableId(seed: String): Int = (seed.hashCode() and 0x7FFFFFFF).coerceAtLeast(1000)
    }
}
