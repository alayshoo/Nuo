package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.Repeat
import com.alayshoo.nuo.ui.calendar.RepeatRule
import com.alayshoo.nuo.ui.calendar.RepeatUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One occurrence of an event, as the server sends it: [event] is the event every occurrence shares. */
data class Occurrence(val event: CalEvent, val eventId: Long, val firstStart: LocalDateTime?)

/** The calendar's JSON both ways: calendars and occurrences in, events and changes out. */
object CalendarJson {
    private val Minute = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

    fun tint(s: String?): EventTint? = EventTint.entries.firstOrNull { it.name.equals(s, ignoreCase = true) }
    fun tintName(t: EventTint): String = t.name.lowercase()

    fun calendar(o: JsonObject) = Cal(
        id = o.long("id"),
        name = o.strOrNull("name").orEmpty(),
        tint = tint(o.strOrNull("tint")) ?: EventTint.Stone,
        kind = if (o.strOrNull("kind") == "link") Cal.Kind.Link else Cal.Kind.Own,
        url = o.strOrNull("url"),
        refreshedAt = o.longOrNull("refreshed_at"),
        error = o.strOrNull("error"),
        count = o.longOrNull("count")?.toInt() ?: 0,
        hidden = o.strOrNull("hidden") == "true",
    )

    fun calendars(json: JsonElement): List<Cal> = (json as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::calendar) }

    private fun time(s: String, allDay: Boolean): LocalDateTime =
        if (allDay) LocalDate.parse(s.take(10)).atStartOfDay() else LocalDateTime.parse(s)

    /** An occurrence; [calendarTint] colours it when it has no colour of its own. Null if it can't be read. */
    fun occurrence(o: JsonObject, calendarTint: (Long) -> EventTint?): Occurrence? = runCatching {
        val allDay = o.strOrNull("all_day") == "true"
        val cal = o.long("calendar")
        val (repeat, rule) = rule(o["rule"] as? JsonObject)
        Occurrence(
            CalEvent(
                id = 0,
                title = o.strOrNull("title").orEmpty(),
                start = time(o.str("start"), allDay),
                end = time(o.str("end"), allDay),
                allDay = allDay,
                tint = tint(o.strOrNull("tint")) ?: calendarTint(cal) ?: EventTint.Stone,
                place = o.strOrNull("place"),
                calendar = cal,
                zone = o.strOrNull("zone")?.let { runCatching { ZoneId.of(it) }.getOrNull() },
                repeat = repeat,
                reminders = (o["reminders"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() },
                notes = o.strOrNull("notes"),
                task = o.strOrNull("task") == "true",
                done = o.strOrNull("done") == "true",
                rule = rule,
            ),
            o.long("id"),
            o.strOrNull("first_start")?.let { time(it, allDay) },
        )
    }.getOrNull()

    // What the phone keeps of the calendar (see CalendarSnapshot): written as the server sends it, so it reads back the same way.

    private fun calendarJson(c: Cal): JsonObject = buildJsonObject {
        put("id", c.id)
        put("name", c.name)
        put("tint", tintName(c.tint))
        put("kind", if (c.kind == Cal.Kind.Link) "link" else "own")
        c.url?.let { put("url", it) }
        c.refreshedAt?.let { put("refreshed_at", it) }
        c.error?.let { put("error", it) }
        put("count", c.count)
        put("hidden", c.hidden)
    }

    fun calendarsJson(all: List<Cal>): JsonArray = JsonArray(all.map(::calendarJson))

    private fun occurrenceJson(o: Occurrence): JsonObject = JsonObject(
        fields(o.event, null) + buildMap {
            put("id", JsonPrimitive(o.eventId))
            // A rule the form can't show may look like a plain one without what's missing: it stays custom.
            if (o.event.repeat == Repeat.Custom) put("rule", JsonObject(ruleJson(o.event.repeat, o.event.rule) as JsonObject + ("custom" to JsonPrimitive(true))))
            o.firstStart?.let { put("first_start", JsonPrimitive(when_(it, o.event.allDay))) }
        },
    )

    fun snapshotJson(s: CalendarSnapshot): JsonObject = buildJsonObject {
        put("saved_at", s.savedAt)
        put("calendars", calendarsJson(s.calendars))
        put("events", JsonArray(s.occurrences.map(::occurrenceJson)))
    }

    fun snapshot(o: JsonObject): CalendarSnapshot {
        val cals = calendars(o["calendars"] ?: JsonArray(emptyList()))
        val tints = cals.associate { it.id to it.tint }
        return CalendarSnapshot(cals, (o["events"] as? JsonArray).orEmpty().mapNotNull { e -> (e as? JsonObject)?.let { j -> occurrence(j) { tints[it] } } }, o.longOrNull("saved_at") ?: 0L)
    }

    private val Days = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

    /**
     * A server rule as the form's choices: a plain one is one of the presets,
     * anything else custom. Numbered weekdays and days of the month have no
     * place on the form, so they read as custom without them; such an event
     * keeps its rule unless the repeat is changed.
     */
    fun rule(o: JsonObject?): Pair<Repeat, RepeatRule?> {
        if (o == null) return Repeat.Never to null
        val unit = when (o.strOrNull("freq")) {
            "daily" -> RepeatUnit.Day
            "weekly" -> RepeatUnit.Week
            "monthly" -> RepeatUnit.Month
            "yearly" -> RepeatUnit.Year
            else -> return Repeat.Never to null
        }
        val every = o.longOrNull("interval")?.toInt() ?: 1
        val byDay = (o["by_day"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        val byMonthDay = (o["by_month_day"] as? JsonArray).orEmpty()
        val until = o.strOrNull("until")?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
        val times = o.longOrNull("count")?.toInt()
        if (o.strOrNull("custom") != "true" && every == 1 && byDay.isEmpty() && byMonthDay.isEmpty() && until == null && times == null) {
            return when (unit) {
                RepeatUnit.Day -> Repeat.Daily
                RepeatUnit.Week -> Repeat.Weekly
                RepeatUnit.Month -> Repeat.Monthly
                RepeatUnit.Year -> Repeat.Yearly
            } to null
        }
        val days = byDay.mapNotNull { d -> Days.indexOf(d).takeIf { it >= 0 }?.let { DayOfWeek.of(it + 1) } }.toSet()
        return Repeat.Custom to RepeatRule(every, unit, if (unit == RepeatUnit.Week) days else emptySet(), until, times)
    }

    /** The form's repeat as a server rule; null when it doesn't repeat. */
    fun ruleJson(repeat: Repeat, rule: RepeatRule?): JsonElement = when (repeat) {
        Repeat.Never -> JsonNull
        Repeat.Daily -> buildJsonObject { put("freq", "daily") }
        Repeat.Weekly -> buildJsonObject { put("freq", "weekly") }
        Repeat.Monthly -> buildJsonObject { put("freq", "monthly") }
        Repeat.Yearly -> buildJsonObject { put("freq", "yearly") }
        Repeat.Custom -> {
            val r = rule ?: RepeatRule()
            buildJsonObject {
                put("freq", when (r.unit) { RepeatUnit.Day -> "daily"; RepeatUnit.Week -> "weekly"; RepeatUnit.Month -> "monthly"; RepeatUnit.Year -> "yearly" })
                if (r.every != 1) put("interval", r.every)
                if (r.unit == RepeatUnit.Week && r.days.isNotEmpty()) put("by_day", buildJsonArray { r.days.sorted().forEach { add(JsonPrimitive(Days[it.ordinal])) } })
                r.until?.let { put("until", it.toString()) }
                r.times?.let { put("count", it) }
            }
        }
    }

    private fun when_(t: LocalDateTime, allDay: Boolean): String = if (allDay) t.toLocalDate().toString() else Minute.format(t)

    /** Every field of [e], for a new event; its colour only when it isn't its calendar's. */
    fun eventJson(e: CalEvent, calendarTint: EventTint?): JsonObject = JsonObject(fields(e, calendarTint))

    private fun fields(e: CalEvent, calendarTint: EventTint?): Map<String, JsonElement> = buildMap {
        put("calendar", JsonPrimitive(e.calendar))
        put("title", JsonPrimitive(e.title))
        put("all_day", JsonPrimitive(e.allDay))
        put("start", JsonPrimitive(when_(e.start, e.allDay)))
        put("end", JsonPrimitive(when_(e.end, e.allDay)))
        put("zone", e.zone?.id?.let(::JsonPrimitive) ?: JsonNull)
        put("task", JsonPrimitive(e.task))
        put("done", JsonPrimitive(e.done))
        put("tint", if (e.tint == calendarTint) JsonNull else JsonPrimitive(tintName(e.tint)))
        put("place", e.place?.let(::JsonPrimitive) ?: JsonNull)
        put("notes", e.notes?.let(::JsonPrimitive) ?: JsonNull)
        put("reminders", JsonArray(e.reminders.map(::JsonPrimitive)))
        put("rule", ruleJson(e.repeat, e.rule))
    }

    /**
     * What changed from [was] to [now], as a patch: only the fields that
     * differ, so a rule the form can't show stays as it is unless the repeat
     * itself was changed. A repeating task's tick goes with the start of the
     * occurrence it's on, [was]'s. Empty when nothing did. When it was [moved] its
     * times and zone all go, whatever [was] says: that may be older than a
     * change just made here.
     */
    fun patch(was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean = false): JsonObject {
        val a = fields(was, calendarTint)
        val b = fields(now, calendarTint)
        val repeatSame = was.repeat == now.repeat && was.rule == now.rule
        val tick = if (now.task && was.repeat != Repeat.Never && was.done != now.done) mapOf("occurrences" to JsonArray(listOf(a.getValue("start")))) else emptyMap()
        return JsonObject(
            b.filter { (k, v) ->
                when (k) {
                    "rule" -> !repeatSame
                    "start", "end", "all_day", "zone" -> moved || a[k] != v
                    // The colour is sent when it was picked, even if it matches the calendar's now.
                    "tint" -> was.tint != now.tint || was.calendar != now.calendar
                    else -> a[k] != v
                }
            } + tick,
        )
    }
}
