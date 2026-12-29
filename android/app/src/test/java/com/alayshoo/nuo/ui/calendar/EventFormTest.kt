package com.alayshoo.nuo.ui.calendar

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** What the event form makes of the days and times picked in it. */
class EventFormTest {
    private val home = ZoneId.of("Europe/Lisbon")
    private fun day(d: Int) = LocalDate.of(2026, 12, d).atStartOfDay()
    private fun form(first: Int, last: Int) =
        EventForm.of(CalEvent(1, "Trip", day(first), day(last), allDay = true, tint = EventTint.Pink), home)

    /** An end picked before the start brings the start to that day, not to the one before it. */
    @Test
    fun aWholeDayEventMovedBackByItsEndIsThatOneDay() {
        val f = form(10, 12)
        f.moveEnd(day(8))
        val e = f.event(home)
        assertEquals(day(8), e.start)
        assertEquals(day(8), e.end)
    }

    @Test
    fun anEndBeforeATimedStartKeepsAnHour() {
        val f = EventForm(day(10).plusHours(10), home)
        f.moveEnd(day(8).plusHours(11))
        assertEquals(day(8).plusHours(10), f.start)
        assertEquals(day(8).plusHours(11), f.end)
    }
}
