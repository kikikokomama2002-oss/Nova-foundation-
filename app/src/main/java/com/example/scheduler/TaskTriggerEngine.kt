package com.example.scheduler

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.NetworkType
import com.example.domain.model.ScheduleConstraintSpec
import com.example.domain.model.ScheduledTask
import com.example.domain.model.ScheduledTaskStatus
import com.example.domain.model.ScheduledTriggerType

sealed interface TriggerEvaluation {
    data object Eligible : TriggerEvaluation
    data class SkipDuplicate(val reason: String) : TriggerEvaluation
    data class SkipDisabled(val reason: String) : TriggerEvaluation
    data class SkipConstraint(val reason: String) : TriggerEvaluation
    data class SkipStatus(val reason: String) : TriggerEvaluation
}

/**
 * Evaluates schedule trigger conditions, duplicate-execution cooldowns, and WorkManager constraints.
 */
class TaskTriggerEngine(
    private val context: Context
) {
    fun evaluateEligibility(
        task: ScheduledTask,
        backgroundExecutionEnabled: Boolean,
        triggeredByWorker: Boolean,
        now: Long = System.currentTimeMillis(),
        duplicateCooldownMs: Long = DEFAULT_DUPLICATE_COOLDOWN_MS
    ): TriggerEvaluation {
        if (triggeredByWorker && !backgroundExecutionEnabled) {
            return TriggerEvaluation.SkipDisabled("Background automation is disabled in Settings.")
        }

        when (task.status) {
            ScheduledTaskStatus.CANCELLED ->
                return TriggerEvaluation.SkipStatus("Schedule was cancelled.")
            ScheduledTaskStatus.PAUSED ->
                if (triggeredByWorker) {
                    return TriggerEvaluation.SkipStatus("Schedule is paused.")
                }
            ScheduledTaskStatus.AWAITING_APPROVAL ->
                if (triggeredByWorker) {
                    return TriggerEvaluation.SkipStatus("Schedule is waiting for user approval.")
                }
            ScheduledTaskStatus.NEEDS_RECOVERY ->
                if (triggeredByWorker) {
                    return TriggerEvaluation.SkipStatus("Schedule needs recovery review before running again.")
                }
            ScheduledTaskStatus.RUNNING ->
                return TriggerEvaluation.SkipDuplicate("Schedule is already running.")
            ScheduledTaskStatus.COMPLETED ->
                if (triggeredByWorker && task.triggerType == ScheduledTriggerType.ONE_TIME) {
                    return TriggerEvaluation.SkipDuplicate("One-time schedule already completed.")
                }
            else -> Unit
        }

        if (triggeredByWorker && task.lastRunAt != null && (now - task.lastRunAt) < duplicateCooldownMs) {
            return TriggerEvaluation.SkipDuplicate(
                "Skipped duplicate trigger inside ${duplicateCooldownMs / 1000L}s cooldown window."
            )
        }

        if (triggeredByWorker) {
            val constraintIssue = checkRuntimeConstraints(task.constraints)
            if (constraintIssue != null) {
                return TriggerEvaluation.SkipConstraint(constraintIssue)
            }
        }

        return TriggerEvaluation.Eligible
    }

    fun computeNextRunAt(
        triggerType: ScheduledTriggerType,
        intervalMinutes: Long,
        initialDelayMinutes: Long,
        fromMs: Long = System.currentTimeMillis()
    ): Long? {
        return when (triggerType) {
            ScheduledTriggerType.ONE_TIME -> fromMs + initialDelayMinutes.coerceAtLeast(0L) * 60_000L
            ScheduledTriggerType.PERIODIC,
            ScheduledTriggerType.CONSTRAINT_BASED -> {
                val safeInterval = intervalMinutes.coerceAtLeast(ScheduledTask.MIN_PERIODIC_INTERVAL_MINUTES)
                fromMs + safeInterval * 60_000L
            }
        }
    }

    fun toWorkManagerConstraints(spec: ScheduleConstraintSpec): Constraints {
        return Constraints.Builder()
            .setRequiredNetworkType(
                if (spec.requiresUnmeteredNetwork) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED
            )
            .setRequiresCharging(spec.requiresCharging)
            .setRequiresBatteryNotLow(spec.requiresBatteryNotLow)
            .build()
    }

    fun checkRuntimeConstraints(spec: ScheduleConstraintSpec): String? {
        if (spec.requiresUnmeteredNetwork && !isUnmeteredNetworkConnected()) {
            return "Requires unmetered Wi-Fi network."
        }
        if (spec.requiresCharging && !isDeviceCharging()) {
            return "Requires device charging."
        }
        if (spec.requiresBatteryNotLow && isBatteryLow()) {
            return "Paused because battery level is low."
        }
        return null
    }

    private fun isUnmeteredNetworkConnected(): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }.getOrDefault(true)
    }

    private fun isDeviceCharging(): Boolean {
        return runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            if (bm != null && bm.isCharging) return true
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        }.getOrDefault(false)
    }

    private fun isBatteryLow(): Boolean {
        return runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return false
            (level * 100 / scale) < 15
        }.getOrDefault(false)
    }

    companion object {
        const val DEFAULT_DUPLICATE_COOLDOWN_MS = 60_000L
    }
}
