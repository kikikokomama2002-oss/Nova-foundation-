package com.example.core.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object TimeFormatter {
    fun formatClock(epochMillis: Long): String {
        val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
        return formatter.format(Date(epochMillis))
    }

    fun formatShortDateTime(epochMillis: Long): String {
        val formatter = SimpleDateFormat("MMM d • HH:mm", Locale.getDefault())
        return formatter.format(Date(epochMillis))
    }

    fun formatRelative(epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        val diffSeconds = ((nowMillis - epochMillis) / 1000L).coerceAtLeast(0L)
        return when {
            diffSeconds < 60 -> "Just now"
            diffSeconds < 3600 -> "${diffSeconds / 60}m ago"
            diffSeconds < 86_400 -> "${diffSeconds / 3600}h ago"
            else -> formatShortDateTime(epochMillis)
        }
    }
}
