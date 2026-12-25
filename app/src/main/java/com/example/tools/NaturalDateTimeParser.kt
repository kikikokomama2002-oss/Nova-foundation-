package com.example.tools

import java.util.Calendar
import java.util.Locale

/**
 * Lightweight, timezone-aware natural language date/time parser for calendar event creation.
 * Parses relative dates ("today", "tomorrow", weekday names), explicit ISO dates ("YYYY-MM-DD"),
 * and 12h/24h times ("10 AM", "3:30 pm", "12 am", "12 pm", "14:45") in the device's local timezone.
 */
object NaturalDateTimeParser {

    data class ParsedDateTimeRange(
        val startMillis: Long,
        val endMillis: Long,
        val matchedText: String
    )

    private val isoDateTimeRegex = Regex(
        """\b(\d{4})-(\d{1,2})-(\d{1,2})(?:\s+(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)?)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val weekdayRegex = Regex(
        """\b(?:(next)\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""",
        RegexOption.IGNORE_CASE
    )
    private val timeRegex = Regex(
        """\b(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)\b|\b(?:at\s+)(\d{1,2}):(\d{2})\b""",
        RegexOption.IGNORE_CASE
    )
    private val relativeDayRegex = Regex("""\b(today|tomorrow|tonight)\b""", RegexOption.IGNORE_CASE)

    fun parse(
        text: String,
        referenceMillis: Long = System.currentTimeMillis(),
        defaultDurationMillis: Long = 60L * 60L * 1000L
    ): ParsedDateTimeRange? {
        if (text.isBlank()) return null

        val cal = Calendar.getInstance().apply {
            timeInMillis = referenceMillis
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        // 1. Check explicit ISO date (with optional time)
        val isoMatch = isoDateTimeRegex.find(text)
        if (isoMatch != null) {
            val year = isoMatch.groupValues[1].toIntOrNull() ?: return null
            val month = (isoMatch.groupValues[2].toIntOrNull() ?: return null) - 1
            val day = isoMatch.groupValues[3].toIntOrNull() ?: return null
            if (month !in 0..11 || day !in 1..31) return null
            cal.set(year, month, day)

            val rawHour = isoMatch.groupValues[4].toIntOrNull()
            val rawMinute = isoMatch.groupValues[5].toIntOrNull() ?: 0
            val ampm = isoMatch.groupValues[6].lowercase(Locale.ROOT)
            if (rawHour != null) {
                val h24 = resolveHour24(rawHour, ampm) ?: return null
                cal.set(Calendar.HOUR_OF_DAY, h24)
                cal.set(Calendar.MINUTE, rawMinute.coerceIn(0, 59))
            } else {
                // Default to 9:00 AM if only a date was given
                cal.set(Calendar.HOUR_OF_DAY, 9)
                cal.set(Calendar.MINUTE, 0)
            }
            val start = cal.timeInMillis
            return ParsedDateTimeRange(start, start + defaultDurationMillis, isoMatch.value)
        }

        var matchedDatePart: String? = null
        var hasExplicitDay = false

        // 2. Relative day ("today", "tomorrow", "tonight")
        val relMatch = relativeDayRegex.find(text)
        if (relMatch != null) {
            hasExplicitDay = true
            matchedDatePart = relMatch.value
            when (relMatch.groupValues[1].lowercase(Locale.ROOT)) {
                "tomorrow" -> cal.add(Calendar.DAY_OF_YEAR, 1)
                "tonight" -> {
                    cal.set(Calendar.HOUR_OF_DAY, 19)
                    cal.set(Calendar.MINUTE, 0)
                }
            }
        } else {
            // 3. Weekday name ("monday", "next monday", etc.)
            val wdMatch = weekdayRegex.find(text)
            if (wdMatch != null) {
                hasExplicitDay = true
                matchedDatePart = wdMatch.value
                val targetDay = parseWeekday(wdMatch.groupValues[2]) ?: return null
                val forceNext = wdMatch.groupValues[1].isNotBlank()
                val currentDay = cal.get(Calendar.DAY_OF_WEEK)
                var daysAhead = (targetDay - currentDay + 7) % 7
                if (daysAhead == 0 || (forceNext && daysAhead < 7)) {
                    daysAhead += 7
                }
                cal.add(Calendar.DAY_OF_YEAR, daysAhead)
            }
        }

        // 4. Time component ("10 AM", "3:30 pm", "at 14:30")
        val tMatch = timeRegex.find(text)
        if (tMatch != null) {
            val h12 = tMatch.groupValues[1].toIntOrNull()
            val m12 = tMatch.groupValues[2].toIntOrNull() ?: 0
            val ampm = tMatch.groupValues[3].lowercase(Locale.ROOT)
            val h24Only = tMatch.groupValues[4].toIntOrNull()
            val m24Only = tMatch.groupValues[5].toIntOrNull() ?: 0

            val resolvedHour = when {
                h12 != null -> resolveHour24(h12, ampm)
                h24Only != null && h24Only in 0..23 -> h24Only
                else -> null
            } ?: return null
            val resolvedMinute = (if (h12 != null) m12 else m24Only).coerceIn(0, 59)

            cal.set(Calendar.HOUR_OF_DAY, resolvedHour)
            cal.set(Calendar.MINUTE, resolvedMinute)

            // If only a time was given and it already passed today, move to tomorrow
            if (!hasExplicitDay && cal.timeInMillis < referenceMillis) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            val matched = listOfNotNull(matchedDatePart, tMatch.value).joinToString(" ")
            val start = cal.timeInMillis
            return ParsedDateTimeRange(start, start + defaultDurationMillis, matched)
        }

        if (hasExplicitDay) {
            if (!text.contains("tonight", ignoreCase = true)) {
                cal.set(Calendar.HOUR_OF_DAY, 9)
                cal.set(Calendar.MINUTE, 0)
            }
            val start = cal.timeInMillis
            return ParsedDateTimeRange(start, start + defaultDurationMillis, matchedDatePart.orEmpty())
        }

        return null
    }

    private fun resolveHour24(rawHour: Int, ampm: String): Int? {
        return when (ampm) {
            "am" -> when (rawHour) {
                12 -> 0
                in 1..11 -> rawHour
                else -> null
            }
            "pm" -> when (rawHour) {
                12 -> 12
                in 1..11 -> rawHour + 12
                else -> null
            }
            else -> if (rawHour in 0..23) rawHour else null
        }
    }

    private fun parseWeekday(name: String): Int? = when (name.lowercase(Locale.ROOT)) {
        "sunday" -> Calendar.SUNDAY
        "monday" -> Calendar.MONDAY
        "tuesday" -> Calendar.TUESDAY
        "wednesday" -> Calendar.WEDNESDAY
        "thursday" -> Calendar.THURSDAY
        "friday" -> Calendar.FRIDAY
        "saturday" -> Calendar.SATURDAY
        else -> null
    }
}
