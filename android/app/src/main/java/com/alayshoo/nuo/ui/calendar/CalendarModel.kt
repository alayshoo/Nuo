package com.alayshoo.nuo.ui.calendar

import androidx.compose.ui.graphics.Color
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * The calendar is a shell for now: everything here lives in memory, with a
 * few made-up events around today, and nothing goes to the server.
 */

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
 * light shades in both themes, so dark text reads on every card alike.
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
    ;

    val color: Color get() = Color(value)
}

/** How often an event comes round again. Shown only, for now: nothing repeats yet. */
enum class Repeat(val label: String) {
    Never("Does not repeat"),
    Daily("Every day"),
    Weekly("Every week"),
    Monthly("Every month"),
    Yearly("Every year"),
}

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

/** The calendars events belong to; each can be hidden from the menu. */
enum class CalendarSource(val label: String, val tint: EventTint) {
    Personal("Personal", EventTint.Pink),
    Work("Work", EventTint.Teal),
    Imported("Imported from Proton", EventTint.Sky),
}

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
    val source: CalendarSource = CalendarSource.Personal,
    /** The zone its times are in, when it isn't the phone's own. */
    val zone: java.time.ZoneId? = null,
    val repeat: Repeat = Repeat.Never,
    /** Notifications, as minutes before it starts. */
    val reminders: List<Int> = emptyList(),
    val notes: String? = null,
) : java.io.Serializable {
    val firstDay: LocalDate get() = start.toLocalDate()

    /** The last day it touches: a timed event ending at midnight ends the day before. */
    val lastDay: LocalDate
        get() = if (allDay) end.toLocalDate()
        else if (end.toLocalTime() == LocalTime.MIDNIGHT && end.toLocalDate() > start.toLocalDate()) end.toLocalDate().minusDays(1)
        else end.toLocalDate()

    fun occursOn(day: LocalDate) = day in firstDay..lastDay

    val multiDay: Boolean get() = lastDay > firstDay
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

/** Events touching [day]: all-day first, then by start. */
fun List<CalEvent>.on(day: LocalDate): List<CalEvent> =
    filter { it.occursOn(day) }.sortedWith(compareBy<CalEvent>({ !it.allDay && !it.multiDay }, { it.start }))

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
    fun events(today: LocalDate): List<CalEvent> {
        var id = 0L
        fun at(day: Long, h: Int, m: Int = 0) = today.plusDays(day).atTime(h, m)
        fun timed(title: String, day: Long, from: Pair<Int, Int>, to: Pair<Int, Int>, tint: EventTint, place: String? = null, source: CalendarSource = CalendarSource.Personal) =
            CalEvent(++id, title, at(day, from.first, from.second), at(day, to.first, to.second), tint = tint, place = place, source = source)
        fun allDay(title: String, from: Long, to: Long, tint: EventTint, place: String? = null, source: CalendarSource = CalendarSource.Personal) =
            CalEvent(++id, title, at(from, 0), at(to, 0), allDay = true, tint = tint, place = place, source = source)
        return listOf(
            timed("Book club", -6, 19 to 0, 20 to 30, EventTint.Lavender, "Livraria Ferin"),
            allDay("Pay rent", -2, -2, EventTint.Amber),
            timed("Haircut", -1, 16 to 0, 16 to 45, EventTint.Stone, "Rua da Rosa"),
            timed("Gym", 0, 7 to 30, 8 to 30, EventTint.Sage, "Fitness Hut").copy(repeat = Repeat.Weekly),
            timed("Call with the accountant", 0, 10 to 0, 11 to 0, EventTint.Teal, source = CalendarSource.Work),
            timed("Lunch with Marta", 0, 13 to 0, 14 to 0, EventTint.Pink, "Time Out Market").copy(reminders = listOf(30), notes = "Table booked under Marta. She owes me the book back."),
            timed("Dentist", 0, 13 to 30, 14 to 30, EventTint.Coral, "Clínica Sorriso"),
            timed("Design review", 0, 16 to 0, 17 to 30, EventTint.Teal, source = CalendarSource.Work),
            allDay("Mum's birthday", 1, 1, EventTint.Pink),
            timed("Car service", 1, 9 to 0, 10 to 0, EventTint.Sky, "Auto Lumiar"),
            timed("Team standup", 1, 9 to 30, 9 to 45, EventTint.Teal, source = CalendarSource.Work),
            timed("Yoga", 2, 18 to 0, 19 to 0, EventTint.Lavender, "Yoga Lab"),
            timed("Sprint planning", 2, 10 to 0, 12 to 0, EventTint.Teal, source = CalendarSource.Work),
            allDay("Porto trip", 3, 5, EventTint.Sky, "Porto", CalendarSource.Imported),
            timed("Train to Porto", 3, 7 to 10, 10 to 15, EventTint.Sky, "Santa Apolónia", CalendarSource.Imported),
            timed("Dinner at Cantina", 4, 20 to 0, 22 to 0, EventTint.Pink, "Porto"),
            timed("Train home", 5, 17 to 40, 20 to 45, EventTint.Sky, "Campanhã", CalendarSource.Imported),
            timed("Concert", 7, 21 to 0, 23 to 30, EventTint.Coral, "Coliseu"),
            allDay("Electricity bill due", 9, 9, EventTint.Amber),
            timed("Coffee with Rui", 11, 11 to 0, 12 to 0, EventTint.Sage, "Fábrica Coffee"),
            timed("Call with Tokyo office", 13, 17 to 0, 18 to 0, EventTint.Teal, source = CalendarSource.Work).copy(zone = java.time.ZoneId.of("Asia/Tokyo")),
            timed("Friends' dinner", 17, 20 to 0, 23 to 0, EventTint.Pink),
            allDay("Holiday", 20, 23, EventTint.Sage),
            timed("Flight to Berlin", 24, 6 to 55, 10 to 40, EventTint.Sky, "Lisbon airport", CalendarSource.Imported),
        )
    }
}
