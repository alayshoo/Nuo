package com.alayshoo.nuo.ui.calendar

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

/** The month's lines: an event over several days is one bar, and every day still accounts for all it has. */
class InWeekTest {
    private val monday = LocalDate.of(2026, 12, 14)
    private var id = 0L

    private fun event(title: String, from: Long, to: Long = from, hour: Int? = null) = CalEvent(
        ++id, title, monday.plusDays(from).atTime(hour ?: 0, 0), if (hour == null) monday.plusDays(to).atStartOfDay() else monday.plusDays(to).atTime(hour + 1, 0),
        allDay = hour == null,
    )

    private fun List<InWeek>.said() = map { "${it.event.title} ${it.from}-${it.to} @${it.line}" }.sorted()

    @Test
    fun aTripIsOneBarAndTheRestFitsAroundIt() {
        val placed = inWeek(
            monday,
            listOf(
                event("Gym", 3, hour = 7), event("Trip", 3, 5), event("Lunch", 1, hour = 12),
                event("Course", -4, 1), event("Fair", 5, 9), event("Before", -5, -1), event("Night", 6, 7, hour = 22),
            ),
        )
        // Cut to the week at both ends; a night out past midnight is a bar too, and nothing shares a line on a day.
        assertEquals(listOf("Course 0-1 @0", "Fair 5-6 @1", "Gym 3-3 @1", "Lunch 1-1 @1", "Night 6-6 @0", "Trip 3-5 @0"), placed.said())
    }

    @Test
    fun aFullDayKeepsALineForHowManyMoreAndBreaksNoBar() {
        val events = listOf(event("Long", 0, 6), event("Trip", 1, 3)) + List(3) { event("Meeting $it", 2, hour = 9 + it) } + event("Dentist", 1, hour = 9)
        val placed = inWeek(monday, events)
        assertEquals(6, placed.fitting(5).size)
        // Two lines: the second is for "+4" on Wednesday, so the trip gives way on all of its days.
        assertEquals(listOf("Long 0-6 @0"), placed.fitting(2).said())
        // Three: Wednesday has room for both bars, and Tuesday for its dentist.
        assertEquals(listOf("Dentist 1-1 @2", "Long 0-6 @0", "Trip 1-3 @1"), placed.fitting(3).said())
        // No room for any: each day only says how many.
        assertEquals(0, placed.fitting(0).size)
    }
}
