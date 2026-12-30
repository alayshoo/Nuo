package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.EventTint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * An event as the server keeps it: a repeating one once, with its rule, the
 * starts it skips, those ticked off if it's a task, and for a moved occurrence the event it belongs to and
 * the slot it had. Its JSON is kept whole, so a rule the form can't show
 * isn't lost.
 */
class KeptEvent(val json: JsonObject) {
    val id: Long = json.long("id")
    val calendar: Long = json.long("calendar")
    val allDay: Boolean = json.strOrNull("all_day") == "true"
    val task: Boolean = json.strOrNull("task") == "true"
    /** Never on a repeating one: see [doneOn]. */
    val done: Boolean = json.strOrNull("done") == "true"
    val start: String = json.str("start")
    val end: String = json.str("end")
    val seriesId: Long? = json.longOrNull("recurrence_of")
    val slot: String? = json.strOrNull("recurrence_id")
    val rule: Recurrence? = (json["rule"] as? JsonObject)?.let(Recurrence::of)
    val exdates: List<String> = (json["exdates"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }

    /** The starts of a repeating task's occurrences that are ticked off, in order. */
    val doneOn: List<String> = (json["done_on"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }

    fun with(vararg changes: Pair<String, JsonElement>) = with(changes.toMap())
    fun with(changes: Map<String, JsonElement>) = KeptEvent(JsonObject(json + changes))
}

/** The calendars and events themselves, repeats not worked out: what the phone keeps, and what its changes make of it. */
class CalendarContents(val calendars: List<Cal>, val events: List<KeptEvent>) {

    private fun counting(calendar: Long, by: Int, events: List<KeptEvent>) =
        CalendarContents(calendars.map { if (it.id == calendar) it.copy(count = maxOf(0, it.count + by)) else it }, events)

    /** With [c] made, as the server makes it (`calendar::update` and `delete_event`). One to something that isn't here changes nothing. */
    fun with(c: CalendarChange): CalendarContents = when (c.op) {
        CalendarChange.Op.CreateEvent -> {
            val made = KeptEvent(JsonObject(c.body + ("id" to JsonPrimitive(c.id))))
            // A copy that came since may have it already.
            if (events.any { it.id == c.id }) this else counting(made.calendar, 1, events + made)
        }
        CalendarChange.Op.ChangeEvent -> events.firstOrNull { it.id == c.id }?.let { was -> changed(was, c.body) } ?: this
        CalendarChange.Op.DeleteEvent -> events.firstOrNull { it.id == c.id }?.let(::without) ?: this
        CalendarChange.Op.CreateCalendar -> if (calendars.any { it.id == c.id }) this else {
            val made = Cal(c.id, c.body.str("name"), CalendarJson.tint(c.body.str("tint")) ?: EventTint.Stone)
            // Nuo's own come first, then the links.
            CalendarContents(calendars.filter { !it.readOnly } + made + calendars.filter { it.readOnly }, events)
        }
        CalendarChange.Op.ChangeCalendar -> CalendarContents(
            calendars.map {
                if (it.id != c.id) it else it.copy(
                    name = c.body.strOrNull("name") ?: it.name,
                    tint = CalendarJson.tint(c.body.strOrNull("tint")) ?: it.tint,
                    hidden = c.body.strOrNull("hidden")?.toBoolean() ?: it.hidden,
                )
            },
            events,
        )
        CalendarChange.Op.DeleteCalendar -> CalendarContents(calendars.filter { it.id != c.id }, events.filter { it.calendar != c.id })
    }

    /**
     * A repeating event whose start moves, or turns from a time to a whole day or back, takes its skipped days, ticks and
     * moved occurrences with it; those follow it to another calendar too.
     */
    private fun changed(was: KeptEvent, patch: JsonObject): CalendarContents {
        val now = was.with(patch - "occurrences")
        val moves = was.rule != null && was.start != now.start
        val from = moment(was.start)
        val to = moment(now.start)
        fun shifted(s: String): String {
            // One written the other way (a day in a timed series) isn't an occurrence.
            if ((s.length == 10) != was.allDay) return s
            val t = moment(s)
            // Made all-day, one at another time than the start's isn't an occurrence.
            if (now.allDay && !was.allDay && t.toLocalTime() != from.toLocalTime()) return s
            return written(t.plus(Duration.between(from, to)), now.allDay)
        }
        // A repeating task has a tick for each occurrence; `done` says how those in the patch are now.
        val about = (patch["occurrences"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }
        val ticks = if (was.rule == null || "done" !in patch) was.doneOn
            else (was.doneOn - about.toSet() + if (now.done) about else emptyList()).sorted()
        // They move with the series, but never past the last day ticked: one still to come would then count as done.
        val last = ticks.maxOfOrNull { it.take(10) }.orEmpty()
        val ticked = if (moves) ticks.map(::shifted).filter { it.take(10) <= last } else ticks
        // One that stops or starts repeating: its own tick is its first occurrence's.
        val done = when {
            !now.task || now.rule != null -> false
            was.rule == null || "done" in patch -> now.done
            else -> now.start in ticked
        }
        val doneOn = when {
            !now.task || now.rule == null -> emptyList()
            was.rule == null && now.done -> listOf(now.start)
            else -> ticked
        }
        val settled = now.with("done" to JsonPrimitive(done), "done_on" to JsonArray(doneOn.map(::JsonPrimitive)))
        val after = if (moves) settled.with("exdates" to JsonArray(was.exdates.map { JsonPrimitive(shifted(it)) })) else settled
        val all = events.map { e ->
            when {
                e.id == was.id -> after
                e.seriesId != was.id -> e
                !moves || e.slot == null -> e.with("calendar" to JsonPrimitive(after.calendar))
                else -> e.with("calendar" to JsonPrimitive(after.calendar), "recurrence_id" to JsonPrimitive(shifted(e.slot)))
            }
        }
        if (was.calendar == after.calendar || was.seriesId != null) return CalendarContents(calendars, all)
        return counting(was.calendar, -1, all).let { it.counting(after.calendar, 1, it.events) }
    }

    /** Every occurrence goes, the moved ones too. A moved one deleted stays gone: its slot becomes a skipped day. */
    private fun without(gone: KeptEvent): CalendarContents {
        val left = events.filter { it.id != gone.id && it.seriesId != gone.id }
        if (gone.seriesId == null) return counting(gone.calendar, -1, left)
        val slot = gone.slot ?: return CalendarContents(calendars, left)
        return CalendarContents(calendars, left.map { e ->
            if (e.id == gone.seriesId && slot !in e.exdates) e.with("exdates" to JsonArray((e.exdates + slot).map(::JsonPrimitive))) else e
        })
    }

    /**
     * Every occurrence that overlaps [from] to [to], days on the clock of
     * [home], soonest first: the server's `calendar::occurrences`, which
     * shares its test cases with this (`server/tests/fixtures/calendar.json`).
     */
    fun occurrences(from: LocalDate, to: LocalDate, home: ZoneId, tints: (Long) -> EventTint? = tints()): List<Occurrence> {
        val lo = from.atStartOfDay()
        val hi = to.plusDays(1).atStartOfDay()
        // Padded by two days for time zones; the exact test is below.
        val padLo = from.minusDays(2).toString()
        val padHi = to.plusDays(2).toString() + "Z"
        val here = calendars.map { it.id }.toSet()
        val moved = HashMap<Long, MutableSet<String>>()
        for (e in events) if (e.seriesId != null && e.slot != null) moved.getOrPut(e.seriesId) { HashSet() } += e.slot
        val out = ArrayList<Pair<LocalDateTime, Occurrence>>()
        for (e in events) {
            if (e.calendar !in here || e.start >= padHi || e.rule == null && e.end < padLo) continue
            val base = CalendarJson.occurrence(e.json, tints) ?: continue
            val zone = base.event.zone
            fun place(t: LocalDateTime) = if (e.allDay || zone == null || zone == home) t else t.atZone(zone).withZoneSameInstant(home).toLocalDateTime()
            val ticked = e.doneOn.toHashSet()
            fun add(start: LocalDateTime, end: LocalDateTime, first: LocalDateTime?) {
                val a = place(start)
                val b = place(end).let { if (e.allDay) it.plusDays(1) else it }
                if (a < hi && (b > lo || a == b && a >= lo)) out += a to Occurrence(base.event.copy(start = start, end = end, done = base.event.done || written(start, e.allDay) in ticked), e.id, first)
            }
            val first = base.event.start
            val last = base.event.end
            if (e.rule == null) { add(first, last, null); continue }
            val length = Duration.between(first, last)
            val gone = e.exdates.toHashSet().apply { moved[e.id]?.let(::addAll) }
            e.rule.starts(first, lo.minus(length).minusDays(2), hi.plusDays(2)) { written(it, e.allDay) in gone }
                .forEach { add(it, it.plus(length), first.takeIf { f -> f != it }) }
        }
        return out.sortedWith(compareBy({ it.first }, { !it.second.event.allDay }, { it.second.eventId })).map { it.second }
    }

    fun tints(): (Long) -> EventTint? = calendars.associate { it.id to it.tint }.let { all -> { all[it] } }

    private companion object {
        val Minute: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
        fun moment(s: String): LocalDateTime = if (s.length == 10) LocalDate.parse(s).atStartOfDay() else LocalDateTime.parse(s)
        fun written(t: LocalDateTime, allDay: Boolean): String = if (allDay) t.toLocalDate().toString() else Minute.format(t)
    }
}

/** What the server has between [from] and [to], as of [savedAt] (epoch ms). [version] tells the server which events these are. */
class CalendarCopy(val from: LocalDate, val to: LocalDate, val version: String, val contents: CalendarContents, val savedAt: Long) {
    fun json(): JsonObject = buildJsonObject {
        put("from", from.toString())
        put("to", to.toString())
        put("version", version)
        put("saved_at", savedAt)
        put("calendars", CalendarJson.calendarsJson(contents.calendars))
        put("events", JsonArray(contents.events.map { it.json }))
    }

    companion object {
        fun parse(o: JsonObject) = CalendarCopy(
            LocalDate.parse(o.str("from")), LocalDate.parse(o.str("to")), o.str("version"),
            CalendarContents(CalendarJson.calendars(o.getValue("calendars")), events(o.getValue("events"))), o.long("saved_at"),
        )

        fun events(json: JsonElement): List<KeptEvent> = (json as JsonArray).mapNotNull { e -> (e as? JsonObject)?.let { runCatching { KeptEvent(it) }.getOrNull() } }
    }
}

/**
 * A repeat rule, worked out in the event's own wall-clock time: the server's
 * `calendar::recur`, step for step.
 */
class Recurrence(
    private val freq: String,
    private val interval: Int,
    /** Weekdays, numbered in a monthly rule: (2, Tuesday), (-1, Friday). */
    private val byDay: List<Pair<Int?, DayOfWeek>>,
    private val byMonthDay: List<Int>,
    private val count: Int?,
    private val until: LocalDateTime?,
) {
    /** The starts from [after] and before [before] of what first starts at [start], in order, but those to [skip]. Skipped and earlier ones count. */
    fun starts(start: LocalDateTime, after: LocalDateTime, before: LocalDateTime, skip: (LocalDateTime) -> Boolean): List<LocalDateTime> {
        val out = ArrayList<LocalDateTime>()
        var made = 0
        // False: stop.
        fun emit(t: LocalDateTime): Boolean {
            if (t >= before || until != null && t > until || count != null && made >= count) return false
            made++
            if (t >= after && !skip(t)) out += t
            return out.size < MaxOccurrences
        }
        val time = start.toLocalTime()
        val step = interval.toLong()
        when (freq) {
            "daily" -> {
                var d = start.toLocalDate()
                for (i in 0 until MaxSteps) {
                    if (byDay.isEmpty() || byDay.any { it.second == d.dayOfWeek }) { if (!emit(d.atTime(time))) break }
                    else if (d.atTime(time) >= before) break
                    d = d.plusDays(step)
                }
            }
            "weekly" -> {
                val wanted = byDay.map { it.second }.ifEmpty { listOf(start.dayOfWeek) }.distinct().sorted()
                var monday = start.toLocalDate().minusDays(start.dayOfWeek.ordinal.toLong())
                weeks@ for (i in 0 until MaxSteps) {
                    if (monday.atTime(time) >= before) break
                    for (w in wanted) {
                        val t = monday.plusDays(w.ordinal.toLong()).atTime(time)
                        if (t >= start && !emit(t)) break@weeks
                    }
                    monday = monday.plusWeeks(step)
                }
            }
            "monthly" -> {
                var month = YearMonth.from(start)
                months@ for (i in 0 until MaxSteps) {
                    if (month.atDay(1).atTime(time) >= before) break
                    for (d in daysOf(month, start.dayOfMonth)) {
                        val t = d.atTime(time)
                        if (t >= start && !emit(t)) break@months
                    }
                    month = month.plusMonths(step)
                }
            }
            "yearly" -> {
                var y = start.year
                while (y <= 9999) {
                    // The 29th of February only comes in leap years.
                    if (YearMonth.of(y, start.month).isValidDay(start.dayOfMonth) && !emit(LocalDate.of(y, start.month, start.dayOfMonth).atTime(time))) break
                    y += interval
                }
            }
        }
        return out
    }

    /**
     * The days a monthly rule picks: the start's when it names none, in the months that have it. With days of the
     * month and weekdays both, those that are both: Friday the 13th.
     */
    private fun daysOf(month: YearMonth, startDay: Int): List<LocalDate> {
        val len = month.lengthOfMonth()
        val dates = byMonthDay.map { if (it > 0) it else len + 1 + it }
        val days = ArrayList<Int>()
        for ((n, w) in byDay) {
            val all = (1..len).filter { month.atDay(it).dayOfWeek == w }
            when {
                n == null -> days += all
                n > 0 -> all.getOrNull(n - 1)?.let(days::add)
                else -> all.getOrNull(all.size + n)?.let(days::add)
            }
        }
        val picked = when {
            byMonthDay.isEmpty() && byDay.isEmpty() -> listOf(startDay)
            byMonthDay.isEmpty() -> days
            byDay.isEmpty() -> dates
            else -> dates.filter { it in days }
        }
        return picked.filter { it in 1..len }.distinct().sorted().map(month::atDay)
    }

    companion object {
        private const val MaxSteps = 100_000
        private const val MaxOccurrences = 5_000
        private val Weekdays = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

        fun of(o: JsonObject) = Recurrence(
            freq = o.str("freq"),
            interval = o.longOrNull("interval")?.toInt()?.coerceAtLeast(1) ?: 1,
            byDay = (o["by_day"] as? JsonArray).orEmpty().mapNotNull { d ->
                val s = (d as JsonPrimitive).content.trim().uppercase()
                val day = Weekdays.indexOf(s.takeLast(2)).takeIf { it >= 0 } ?: return@mapNotNull null
                s.dropLast(2).removePrefix("+").toIntOrNull() to DayOfWeek.of(day + 1)
            },
            byMonthDay = (o["by_month_day"] as? JsonArray).orEmpty().mapNotNull { (it as JsonPrimitive).content.toIntOrNull() },
            count = o.longOrNull("count")?.toInt(),
            // A day means the end of it.
            until = o.strOrNull("until")?.let { if (it.length == 10) LocalDate.parse(it).atTime(LocalTime.of(23, 59, 59)) else LocalDateTime.parse(it) },
        )
    }
}
