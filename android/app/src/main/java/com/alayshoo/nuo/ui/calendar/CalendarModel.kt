package com.alayshoo.nuo.ui.calendar

import androidx.compose.ui.graphics.Color
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** The ways of looking at the calendar, in the menu's order. */
enum class CalendarView(val label: String, val days: Int) {
    Agenda("Agenda", 0),
    Day("Day", 1),
    ThreeDays("3 days", 3),
    Week("Week", 7),
    Month("Month", 0),
}

/**
 * An event's colour: Nuo's pink and teal, and six calmer companions. Soft,
 * light shades in both themes, so dark text reads on every card alike; only
 * public holidays are a deep one, under white text.
 */
enum class EventTint(val label: String, private val value: Long) {
    Pink("Pink", 0xFFF286BB),
    Teal("Teal", 0xFF5EC3D1),
    Lavender("Lavender", 0xFFA890F4),
    Sage("Sage", 0xFF7DBE7A),
    Amber("Amber", 0xFFE3AB45),
    Sky("Sky", 0xFF6EA8EE),
    Coral("Coral", 0xFFF27D72),
    Stone("Stone", 0xFFBDB5AB),
    /** Between Nuo's own teal and [Sage]. Kept for countries' public holidays: nothing else can be picked to be this colour. */
    Holiday("Holiday", 0xFF2A7570),
    ;

    val color: Color get() = Color(value)

    /** Text on the colour: near-black on the light shades, white on the holidays' deep teal-green. */
    val ink: Color get() = if (this == Holiday) Color.White else Color(0xFF141414)

    companion object {
        /** The colours to pick from. */
        val choices = entries - Holiday
    }
}

/** How often an event comes round again. Shown only, for now: nothing repeats yet. */
enum class Repeat(val label: String) {
    Never("Does not repeat"),
    Daily("Every day"),
    Weekly("Every week"),
    Monthly("Every month"),
    Yearly("Every year"),
    Custom("Custom"),
}

/** The steps a custom repeat counts in. */
enum class RepeatUnit(val one: String, val many: String) {
    Day("day", "days"), Week("week", "weeks"), Month("month", "months"), Year("year", "years"),
}

/** A custom repeat: every [every] [unit]s, on [days] when weekly, until a date, for a number of times, or for ever. */
data class RepeatRule(
    val every: Int = 1,
    val unit: RepeatUnit = RepeatUnit.Week,
    val days: Set<DayOfWeek> = emptySet(),
    val until: LocalDate? = null,
    val times: Int? = null,
) : java.io.Serializable {
    /** "Every 2 weeks on Mon and Thu, until 3 Mar 2027", "Every day, 10 times". */
    fun label(): String {
        val step = if (every == 1) "Every ${unit.one}" else "Every $every ${unit.many}"
        val on = if (unit == RepeatUnit.Week && days.isNotEmpty())
            " on " + days.sorted().map { weekdayShort(LocalDate.of(2024, 1, 1).plusDays(it.ordinal.toLong())) }.let {
                if (it.size == 1) it[0] else it.dropLast(1).joinToString(", ") + " and " + it.last()
            } else ""
        val end = when {
            until != null -> ", until ${until.dayOfMonth} ${monthShort(until)} ${until.year}"
            times != null -> ", $times time${if (times == 1) "" else "s"}"
            else -> ""
        }
        return step + on + end
    }
}

/** What a repeat reads as on a form or an event: its rule's words when it's custom. */
fun repeatLabel(repeat: Repeat, rule: RepeatRule?): String = if (repeat == Repeat.Custom && rule != null) rule.label() else repeat.label

/** The notifications on offer, in minutes before the start. */
val ReminderChoices = listOf(0, 10, 30, 60, 120, 8 * 60, 24 * 60)

/** "At the start", "10 minutes before", "1 hour before", "1 day before". */
fun reminderLabel(minutes: Int): String = when {
    minutes == 0 -> "At the start"
    minutes % (7 * 24 * 60) == 0 -> (minutes / (7 * 24 * 60)).let { "$it week${if (it == 1) "" else "s"} before" }
    minutes % (24 * 60) == 0 -> (minutes / (24 * 60)).let { "$it day${if (it == 1) "" else "s"} before" }
    minutes % 60 == 0 -> (minutes / 60).let { "$it hour${if (it == 1) "" else "s"} before" }
    else -> "$minutes minute${if (minutes == 1) "" else "s"} before"
}

/**
 * A calendar events belong to. Nuo's own are made here or filled from an
 * .ics file, and can be changed; a link's are fetched from its address now
 * and then, and only read. Each can be hidden from the menu.
 */
data class Cal(
    val id: Long,
    val name: String,
    val tint: EventTint,
    val kind: Kind = Kind.Own,
    /** A link's address. */
    val url: String? = null,
    /** When a link was last fetched, in Unix milliseconds. */
    val refreshedAt: Long? = null,
    /** Why the last fetch failed, when it did. */
    val error: String? = null,
    /** How many events it holds. */
    val count: Int = 0,
    val hidden: Boolean = false,
) : java.io.Serializable {
    enum class Kind { Own, Link }

    /** Its events come from elsewhere and can't be changed here. */
    val readOnly: Boolean get() = kind == Kind.Link

    /** The country's code when it's a country's public holidays, null for any other calendar. */
    val holidaysOf: String? get() = url?.takeIf { it.startsWith(HolidayScheme) }?.removePrefix(HolidayScheme)
}

/** The address of a country's holidays, which the server has itself: `holidays:PT`. */
const val HolidayScheme = "holidays:"

/** A country whose public holidays the server has. */
data class HolidayCountry(val code: String, val name: String) {
    /** Its calendar's name. */
    val calendar: String get() = "Holidays in $name"
}

/** A country's flag, as an emoji: its two letters in regional indicators. */
fun flag(code: String): String = code.uppercase().map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")

/** A country's name from its code: "PT" is Portugal. */
fun countryName(code: String): String = Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.ENGLISH)

/**
 * With several countries' holidays shown, one they share (the same name on
 * the same day) is one event naming them all, in place of one each. A
 * holiday's [CalEvent.place] is its countries.
 */
fun List<CalEvent>.joinHolidays(calendars: List<Cal>): List<CalEvent> {
    val countries = calendars.mapNotNull { c -> c.holidaysOf?.let { c.id to countryName(it) } }.toMap()
    if (countries.isEmpty()) return this
    val (holidays, rest) = partition { it.calendar in countries }
    return rest + holidays.groupBy { it.firstDay to it.title }.values.map { same ->
        same.first().copy(place = same.mapNotNull { countries[it.calendar] }.distinct().sorted().joinToString(", "))
    }
}

/** The calendars, for the sheets and form that name one or pick one. */
val LocalCalendars = androidx.compose.runtime.staticCompositionLocalOf { emptyList<Cal>() }

/** A calendar by id, or a stand-in when it has gone. */
fun List<Cal>.of(id: Long): Cal = firstOrNull { it.id == id } ?: Cal(id, "Calendar", EventTint.Stone)

/**
 * One event. An all-day event runs from [start]'s date to [end]'s date, both
 * included; a timed one from [start] to [end].
 */
data class CalEvent(
    val id: Long,
    val title: String,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val allDay: Boolean = false,
    val tint: EventTint = EventTint.Pink,
    val place: String? = null,
    /** The calendar it's in. */
    val calendar: Long = DemoCalendar.PERSONAL,
    /** The zone its times are in, when it isn't the phone's own. */
    val zone: java.time.ZoneId? = null,
    val repeat: Repeat = Repeat.Never,
    /** Notifications, as minutes before it starts. */
    val reminders: List<Int> = emptyList(),
    val notes: String? = null,
    /** A task rather than an event: due at [start], and ticked off when [done]. */
    val task: Boolean = false,
    val done: Boolean = false,
    /** How it repeats when [repeat] is [Repeat.Custom]. */
    val rule: RepeatRule? = null,
) : java.io.Serializable {
    val firstDay: LocalDate get() = start.toLocalDate()

    /** The last day it touches: a timed event ending at midnight ends the day before. */
    val lastDay: LocalDate
        get() = if (allDay) end.toLocalDate()
        else if (end.toLocalTime() == LocalTime.MIDNIGHT && end.toLocalDate() > start.toLocalDate()) end.toLocalDate().minusDays(1)
        else end.toLocalDate()

    fun occursOn(day: LocalDate) = day in firstDay..lastDay

    val multiDay: Boolean get() = lastDay > firstDay

    /** A country's public holiday. */
    val holiday: Boolean get() = tint == EventTint.Holiday
}

/**
 * The event as the phone's clock sees it: one set in another zone moves to
 * the same moment at [home]. All-day events stay on their dates.
 */
fun CalEvent.local(home: java.time.ZoneId): CalEvent =
    if (zone == null || allDay || zone.rules == home.rules) this
    else copy(start = start.atZone(zone).withZoneSameInstant(home).toLocalDateTime(), end = end.atZone(zone).withZoneSameInstant(home).toLocalDateTime())

/** The other way: a time on the phone's clock, as it reads in the event's own zone. */
fun CalEvent.inOwnZone(t: LocalDateTime, home: java.time.ZoneId): LocalDateTime =
    if (zone == null) t else t.atZone(home).withZoneSameInstant(zone).toLocalDateTime()

/** Events touching [day]: public holidays first, then the other all-day ones, then by start. */
fun List<CalEvent>.on(day: LocalDate): List<CalEvent> = filter { it.occursOn(day) }.sortedWith(InADay)

private val InADay = compareBy<CalEvent>({ !it.holiday }, { !it.allDay && !it.multiDay }, { it.start })

/** The days from [first] to [last], both included, that have something on, each with what [on] gives for it: for many days at once. */
fun List<CalEvent>.byDay(first: LocalDate, last: LocalDate): Map<LocalDate, List<CalEvent>> {
    val days = HashMap<LocalDate, MutableList<CalEvent>>()
    for (e in this) {
        var d = maxOf(e.firstDay, first)
        val until = minOf(e.lastDay, last)
        while (d <= until) {
            days.getOrPut(d) { mutableListOf() } += e
            d = d.plusDays(1)
        }
    }
    return days.mapValues { (_, l) -> l.sortedWith(InADay) }
}

private val Hm = java.time.format.DateTimeFormatter.ofPattern("H:mm")

fun hm(t: LocalTime): String = Hm.format(t)

fun weekdayShort(d: LocalDate): String = d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

fun monthName(d: LocalDate): String = d.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)

fun monthShort(d: LocalDate): String = d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

/** "Tuesday, 15 December 2026", as a form spells it out. */
fun dayLong(d: LocalDate): String =
    "${d.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}, ${d.dayOfMonth} ${monthName(d)} ${d.year}"

/** "Tue, 15 Dec", with the year when it isn't this one. */
fun dayLabel(d: LocalDate, today: LocalDate): String =
    "${weekdayShort(d)}, ${d.dayOfMonth} ${monthShort(d)}" + if (d.year != today.year) " ${d.year}" else ""

/** When an event happens, in words: "10:00 – 11:00", "All day", "Day 2 of 3". */
fun CalEvent.whenOn(day: LocalDate): String = when {
    task && done -> "Done"
    task -> if (allDay) "All day" else "Due ${hm(start.toLocalTime())}"
    multiDay -> {
        val n = java.time.temporal.ChronoUnit.DAYS.between(firstDay, lastDay) + 1
        val i = java.time.temporal.ChronoUnit.DAYS.between(firstDay, day) + 1
        if (allDay) "Day $i of $n" else when (day) {
            firstDay -> "From ${hm(start.toLocalTime())}"
            lastDay -> if (end.toLocalTime() == LocalTime.MIDNIGHT) "Until midnight" else "Until ${hm(end.toLocalTime())}"
            else -> "Day $i of $n"
        }
    }
    allDay -> "All day"
    else -> "${hm(start.toLocalTime())} – ${hm(end.toLocalTime())}"
}

/** A zone's city: "Europe/Lisbon" is Lisbon, "America/Argentina/Buenos_Aires" is Buenos Aires. */
fun city(z: java.time.ZoneId): String = z.id.substringAfterLast('/').replace('_', ' ')

/** Where the city is: "Europe", or "America · Argentina". */
fun region(z: java.time.ZoneId): String = z.id.split('/').dropLast(1).joinToString("  ·  ") { it.replace('_', ' ') }

/** Its offset from Greenwich at a moment: "GMT", "GMT+1", "GMT+5:30". */
fun gmt(z: java.time.ZoneId, at: LocalDateTime): String {
    val secs = z.rules.getOffset(at).totalSeconds
    if (secs == 0) return "GMT"
    val h = Math.abs(secs) / 3600
    val m = Math.abs(secs) % 3600 / 60
    return "GMT" + (if (secs < 0) "−" else "+") + h + if (m != 0) ":%02d".format(m) else ""
}

/** The week's Monday. */
fun LocalDate.weekStart(): LocalDate = with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** A handful of made-up events around [today], so every view has something in it. */
object DemoCalendar {
    const val PERSONAL = 1L
    const val WORK = 2L
    const val PROTON = 3L
    const val HOLIDAYS = 4L
    const val FOOTBALL = 5L

    /** The calendars: two of Nuo's own and three links, one of which failed its last refresh. */
    fun calendars(now: Long): List<Cal> = listOf(
        Cal(PERSONAL, "Personal", EventTint.Pink, count = 21),
        Cal(WORK, "Work", EventTint.Teal, count = 6),
        Cal(PROTON, "Proton", EventTint.Sky, Cal.Kind.Link, "https://calendar.proton.me/api/calendar/v1/url/Xk2p9Qa/calendar.ics", now - 12 * 60_000L, count = 4),
        Cal(HOLIDAYS, "School holidays", EventTint.Sage, Cal.Kind.Link, "https://calendar.google.com/calendar/ical/school-holidays/public/basic.ics", now - 3 * 3_600_000L, count = 14, hidden = true),
        Cal(FOOTBALL, "Benfica fixtures", EventTint.Coral, Cal.Kind.Link, "https://fixtur.es/en/team/sl-benfica.ics", now - 2 * 86_400_000L, "The address answered 404: it may have changed.", count = 0),
    )

    /** Some of the countries the server has holidays for, and a winter's worth of a few's. */
    val holidayCountries: List<HolidayCountry> =
        listOf("AU", "AT", "BE", "BR", "CA", "CV", "DK", "FI", "FR", "DE", "IE", "IT", "JP", "MX", "NL", "PL", "PT", "ES", "SE", "CH", "GB", "US").map { HolidayCountry(it, countryName(it)) }

    fun holidays(code: String): List<Pair<LocalDate, String>> = listOf(
        LocalDate.of(2026, 12, 1) to "Restoration of Independence Day".takeIf { code == "PT" },
        LocalDate.of(2026, 12, 8) to "Immaculate Conception".takeIf { code in setOf("PT", "ES", "AT", "IT") },
        LocalDate.of(2026, 12, 25) to "Christmas Day".takeIf { code != "JP" },
        LocalDate.of(2026, 12, 26) to "Boxing Day".takeIf { code in setOf("GB", "AU") },
        LocalDate.of(2026, 12, 26) to "Second Day of Christmas".takeIf { code == "DE" },
        LocalDate.of(2027, 1, 1) to "New Year's Day",
        LocalDate.of(2027, 1, 6) to "Epiphany".takeIf { code == "ES" },
    ).mapNotNull { (day, title) -> title?.let { day to it } }

    fun events(today: LocalDate): List<CalEvent> {
        var id = 0L
        fun at(day: Long, h: Int, m: Int = 0) = today.plusDays(day).atTime(h, m)
        fun timed(title: String, day: Long, from: Pair<Int, Int>, to: Pair<Int, Int>, tint: EventTint, place: String? = null, calendar: Long = PERSONAL) =
            CalEvent(++id, title, at(day, from.first, from.second), at(day, to.first, to.second), tint = tint, place = place, calendar = calendar)
        fun allDay(title: String, from: Long, to: Long, tint: EventTint, place: String? = null, calendar: Long = PERSONAL) =
            CalEvent(++id, title, at(from, 0), at(to, 0), allDay = true, tint = tint, place = place, calendar = calendar)
        fun task(title: String, day: Long, h: Int?, tint: EventTint, done: Boolean = false) =
            if (h == null) CalEvent(++id, title, at(day, 0), at(day, 0), allDay = true, tint = tint, task = true, done = done)
            else CalEvent(++id, title, at(day, h), at(day, h, 30), tint = tint, task = true, done = done)
        return listOf(
            task("Book flights to Porto", -1, 18, EventTint.Sky, done = true),
            task("Send invoice to Joana", 0, 11, EventTint.Amber),
            task("Water the plants", 0, null, EventTint.Sage, done = true),
            task("Buy flowers for Mum", 1, null, EventTint.Pink),
            task("Pack for Porto", 2, 20, EventTint.Sky),
            timed("Book club", -6, 19 to 0, 20 to 30, EventTint.Lavender, "Livraria Ferin"),
            allDay("Pay rent", -2, -2, EventTint.Amber),
            timed("Haircut", -1, 16 to 0, 16 to 45, EventTint.Stone, "Rua da Rosa"),
            timed("Gym", 0, 7 to 30, 8 to 30, EventTint.Sage, "Fitness Hut").copy(repeat = Repeat.Weekly),
            timed("Call with the accountant", 0, 10 to 0, 11 to 0, EventTint.Teal, calendar = WORK),
            timed("Lunch with Marta", 0, 13 to 0, 14 to 0, EventTint.Pink, "Time Out Market").copy(reminders = listOf(30), notes = "Table booked under Marta. She owes me the book back."),
            timed("Dentist", 0, 13 to 30, 14 to 30, EventTint.Coral, "Clínica Sorriso"),
            timed("Design review", 0, 16 to 0, 17 to 30, EventTint.Teal, calendar = WORK),
            allDay("Mum's birthday", 1, 1, EventTint.Pink),
            timed("Car service", 1, 9 to 0, 10 to 0, EventTint.Sky, "Auto Lumiar"),
            timed("Team standup", 1, 9 to 30, 9 to 45, EventTint.Teal, calendar = WORK),
            timed("Yoga", 2, 18 to 0, 19 to 0, EventTint.Lavender, "Yoga Lab"),
            timed("Sprint planning", 2, 10 to 0, 12 to 0, EventTint.Teal, calendar = WORK),
            allDay("Porto trip", 3, 5, EventTint.Sky, "Porto", PROTON),
            timed("Train to Porto", 3, 7 to 10, 10 to 15, EventTint.Sky, "Santa Apolónia", PROTON),
            timed("Dinner at Cantina", 4, 20 to 0, 22 to 0, EventTint.Pink, "Porto"),
            timed("Train home", 5, 17 to 40, 20 to 45, EventTint.Sky, "Campanhã", PROTON),
            timed("Concert", 7, 21 to 0, 23 to 30, EventTint.Coral, "Coliseu"),
            allDay("Electricity bill due", 9, 9, EventTint.Amber),
            timed("Coffee with Rui", 11, 11 to 0, 12 to 0, EventTint.Sage, "Fábrica Coffee"),
            timed("Call with Tokyo office", 13, 17 to 0, 18 to 0, EventTint.Teal, calendar = WORK).copy(zone = java.time.ZoneId.of("Asia/Tokyo")),
            timed("Friends' dinner", 17, 20 to 0, 23 to 0, EventTint.Pink),
            allDay("Holiday", 20, 23, EventTint.Sage),
            timed("Flight to Berlin", 24, 6 to 55, 10 to 40, EventTint.Sky, "Lisbon airport", PROTON),
        )
    }
}
