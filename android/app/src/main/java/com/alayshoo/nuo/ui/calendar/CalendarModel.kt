package com.alayshoo.nuo.ui.calendar

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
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

/** An event's colour: Nuo's pink and teal, and four calmer companions. */
enum class EventTint(val label: String, private val light: Long, private val dark: Long) {
    Pink("Pink", 0xFFDE4F96, 0xFFF286BB),
    Teal("Teal", 0xFF14899A, 0xFF5EC3D1),
    Lavender("Lavender", 0xFF7D5FD8, 0xFFA890F4),
    Sage("Sage", 0xFF4F9150, 0xFF7DBE7A),
    Amber("Amber", 0xFFC98314, 0xFFE3AB45),
    Sky("Sky", 0xFF2F7DD0, 0xFF6EA8EE),
    ;

    val color: Color
        @Composable @ReadOnlyComposable
        get() = Color(if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) dark else light)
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
) {
    val firstDay: LocalDate get() = start.toLocalDate()

    /** The last day it touches: a timed event ending at midnight ends the day before. */
    val lastDay: LocalDate
        get() = if (allDay) end.toLocalDate()
        else if (end.toLocalTime() == LocalTime.MIDNIGHT && end.toLocalDate() > start.toLocalDate()) end.toLocalDate().minusDays(1)
        else end.toLocalDate()

    fun occursOn(day: LocalDate) = day in firstDay..lastDay

    val multiDay: Boolean get() = lastDay > firstDay
}

/** Events touching [day]: all-day first, then by start. */
fun List<CalEvent>.on(day: LocalDate): List<CalEvent> =
    filter { it.occursOn(day) }.sortedWith(compareBy<CalEvent>({ !it.allDay && !it.multiDay }, { it.start }))

private val Hm = java.time.format.DateTimeFormatter.ofPattern("H:mm")

fun hm(t: LocalTime): String = Hm.format(t)

fun weekdayShort(d: LocalDate): String = d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

fun monthName(d: LocalDate): String = d.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)

fun monthShort(d: LocalDate): String = d.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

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
            lastDay -> "Until ${hm(end.toLocalTime())}"
            else -> "Day $i of $n"
        }
    }
    allDay -> "All day"
    else -> "${hm(start.toLocalTime())} – ${hm(end.toLocalTime())}"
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
            timed("Haircut", -1, 16 to 0, 16 to 45, EventTint.Amber, "Rua da Rosa"),
            timed("Gym", 0, 7 to 30, 8 to 30, EventTint.Sage, "Fitness Hut"),
            timed("Call with the accountant", 0, 10 to 0, 11 to 0, EventTint.Teal, source = CalendarSource.Work),
            timed("Lunch with Marta", 0, 13 to 0, 14 to 0, EventTint.Pink, "Time Out Market"),
            timed("Dentist", 0, 13 to 30, 14 to 30, EventTint.Amber, "Clínica Sorriso"),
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
            timed("Concert", 7, 21 to 0, 23 to 30, EventTint.Lavender, "Coliseu"),
            allDay("Electricity bill due", 9, 9, EventTint.Amber),
            timed("Coffee with Rui", 11, 11 to 0, 12 to 0, EventTint.Sage, "Fábrica Coffee"),
            timed("Friends' dinner", 17, 20 to 0, 23 to 0, EventTint.Pink),
            allDay("Holiday", 20, 23, EventTint.Sage),
            timed("Flight to Berlin", 24, 6 to 55, 10 to 40, EventTint.Sky, "Lisbon airport", CalendarSource.Imported),
        )
    }
}
