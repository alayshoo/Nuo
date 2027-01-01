package com.alayshoo.nuo.widget

import com.alayshoo.nuo.server.CalendarJson
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.str
import com.alayshoo.nuo.server.strOrNull
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.dayLabel
import com.alayshoo.nuo.ui.calendar.hm
import com.alayshoo.nuo.ui.calendar.joinHolidays
import com.alayshoo.nuo.ui.calendar.local
import com.alayshoo.nuo.ui.calendar.monthName
import com.alayshoo.nuo.ui.calendar.on
import com.alayshoo.nuo.ui.calendar.weekdayShort
import com.alayshoo.nuo.ui.calendar.whenOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The days the widget can show, [from] the day they came from the server [through]
 * the last one covered. An event here is only its title, times, colour and
 * whether it's a task and done: no place, notes, calendar or link.
 */
class WidgetDays(val from: LocalDate, val through: LocalDate, val events: List<CalEvent>) {

    fun json(): ByteArray = buildJsonObject {
        put("from", from.toString())
        put("through", through.toString())
        put("events", buildJsonArray {
            events.forEach { e ->
                add(buildJsonObject {
                    put("title", e.title)
                    put("start", e.start.toString())
                    put("end", e.end.toString())
                    // The zone is part of its times: without it they can't be told on this phone's clock.
                    e.zone?.let { put("zone", it.id) }
                    if (e.allDay) put("all_day", true)
                    put("tint", CalendarJson.tintName(e.tint))
                    if (e.task) put("task", true)
                    if (e.done) put("done", true)
                })
            }
        })
    }.toString().toByteArray()

    companion object {
        /** How many days after today are kept. */
        const val Ahead = 14L
        /** How long after it was due a task still to do is kept. */
        const val Overdue = 3L

        /** What the widget may have of [snapshot]: hidden calendars stay out, and with [hideTitles] so do the titles. */
        fun of(snapshot: CalendarSnapshot, today: LocalDate, home: ZoneId, hideTitles: Boolean): WidgetDays {
            val shown = snapshot.calendars.filter { !it.hidden }.map { it.id }.toSet()
            // Written again from what was kept, it's still only as fresh as its sync, and covers no more than that did.
            val synced = snapshot.savedAt.takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it).atZone(home).toLocalDate() }?.coerceAtMost(today) ?: today
            val through = minOf(today.plusDays(Ahead), synced.plusDays(com.alayshoo.nuo.server.CalendarStore.After))
            val events = snapshot.occurrences.map { it.event }.filter { e ->
                val at = e.local(home)
                e.calendar in shown && (at.lastDay >= today && at.firstDay <= through || at.overdue(today))
            }.joinHolidays(snapshot.calendars).map { e ->
                val title = if (!hideTitles) e.title else if (e.task) "Task" else if (e.holiday) "Holiday" else "Busy"
                CalEvent(0, title, e.start, e.end, e.allDay, e.tint, zone = e.zone, task = e.task, done = e.done)
            }
            return WidgetDays(synced, through, events)
        }

        fun parse(plain: ByteArray): WidgetDays? = runCatching {
            val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            WidgetDays(
                LocalDate.parse(o.str("from")), LocalDate.parse(o.str("through")),
                (o["events"] as JsonArray).map { it as JsonObject }.map { e ->
                    CalEvent(
                        0, e.str("title"), LocalDateTime.parse(e.str("start")), LocalDateTime.parse(e.str("end")),
                        allDay = e.strOrNull("all_day") == "true",
                        tint = CalendarJson.tint(e.strOrNull("tint")) ?: EventTint.Stone,
                        zone = e.strOrNull("zone")?.let(ZoneId::of),
                        task = e.strOrNull("task") == "true",
                        done = e.strOrNull("done") == "true",
                    )
                },
            )
        }.getOrNull()
    }
}

private fun CalEvent.overdue(today: LocalDate) = task && !done && lastDay < today && lastDay >= today.minusDays(WidgetDays.Overdue)

/** One line of the widget's list. */
sealed interface WidgetRow {
    /** A day's name in the narrow widget, or a new month's in the wide one. */
    data class Heading(val text: String, val day: LocalDate) : WidgetRow
    /** An event or task. */
    data class Card(
        val day: LocalDate, val lead: Lead?, val title: String,
        /** Under an event's title, or after a task's; null when it needs no more said: all day, or a task that's done. */
        val line: String?,
        val tint: EventTint, val task: Boolean, val done: Boolean,
        /** [line] in full, for a screen reader, where the narrow widget shortens it. */
        val spoken: String? = line,
    ) : WidgetRow
    /** Today, with nothing on. */
    data class Free(val day: LocalDate, val lead: Lead?) : WidgetRow
    /** What was kept is from an earlier day. */
    data class Note(val text: String) : WidgetRow
}

/** The day beside its first card, in the wide widget. */
data class Lead(val weekday: String, val number: String, val today: Boolean)

/** The widget's title: the month over the wide one's day column, today over the narrow one's list. */
fun widgetTitle(today: LocalDate, wide: Boolean): String = if (wide) monthName(today) else dayLabel(today, today)

/**
 * The widget's list on [today], whatever day [days] was written: today
 * first, even when it's empty, then each day with something on. Empty when
 * there is nothing kept that reaches today, which reads as "open Nuo", never
 * as a free day.
 */
fun widgetRows(days: WidgetDays?, today: LocalDate, home: ZoneId, wide: Boolean): List<WidgetRow> {
    if (days == null || today > days.through || today < days.from) return emptyList()
    val events = days.events.map { it.local(home) }
    val out = mutableListOf<WidgetRow>()
    var month = today.withDayOfMonth(1)
    var d = today
    while (d <= days.through) {
        val on = events.on(d)
        val late = if (d == today) events.filter { it.overdue(today) }.sortedBy { it.start } else emptyList()
        if (on.isNotEmpty() || d == today) {
            // Whole days only: past what a widget can hold, the rest is in the app.
            if (out.size + on.size > MaxRows && out.isNotEmpty()) {
                out += WidgetRow.Note("There's more in Nuo.")
                break
            }
            if (wide && d.withDayOfMonth(1) != month) {
                month = d.withDayOfMonth(1)
                out += WidgetRow.Heading(monthName(d), d)
            }
            if (!wide && d != today) out += WidgetRow.Heading(dayLabel(d, today), d)
            var lead = if (wide) Lead(weekdayShort(d), "${d.dayOfMonth}", d == today) else null
            for (e in (late + on).take(MaxRows)) {
                val said = when {
                    // Its weekday is enough, at most [WidgetDays.Overdue] days on.
                    e in late -> "Was due ${weekdayShort(e.lastDay)}"
                    e.task -> e.whenOn(d).takeIf { !e.done && !e.allDay }
                    else -> e.whenOn(d).takeIf { !e.allDay || e.multiDay }
                }
                // Beside a task's title, the narrow widget has room for just the day or time.
                val line = if (wide || !e.task || said == null) said else if (e in late) weekdayShort(e.lastDay) else hm(e.start.toLocalTime())
                out += WidgetRow.Card(d, lead, e.title.ifBlank { "Untitled" }, line, e.tint, e.task, e.done, said)
                lead = null
            }
            if (late.isEmpty() && on.isEmpty()) out += WidgetRow.Free(d, lead)
        }
        d = d.plusDays(1)
    }
    if (days.from < today) out += WidgetRow.Note("Last updated ${dayLabel(days.from, today)}. Open Nuo to update.")
    return out
}

/** Every row is a layout of its own on its way to the launcher, which takes about a megabyte in all. */
private const val MaxRows = 80
