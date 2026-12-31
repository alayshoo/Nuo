package com.alayshoo.nuo.ui.chat

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TimeOfDay = DateTimeFormatter.ofPattern("H:mm", Locale.UK)
private val DayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val DayMonthYear = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

/** "today at 14:02", "yesterday", "3 Dec", "3 Dec 2025". */
internal fun moment(ms: Long, today: LocalDate = LocalDate.now()): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val d = t.toLocalDate()
    return when {
        d == today -> "today at ${TimeOfDay.format(t)}"
        d == today.minusDays(1) -> "yesterday"
        d.year == today.year -> DayMonth.format(t)
        else -> DayMonthYear.format(t)
    }
}
