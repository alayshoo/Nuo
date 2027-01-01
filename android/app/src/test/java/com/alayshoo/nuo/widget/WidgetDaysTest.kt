package com.alayshoo.nuo.widget

import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.Occurrence
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** What goes into the open bucket, and what the widget makes of it on the days after. */
class WidgetDaysTest {
    private val today = LocalDate.of(2026, 12, 23)
    private val home = ZoneId.of("Europe/Lisbon")
    private val cals = listOf(
        Cal(1, "Personal", EventTint.Pink),
        Cal(2, "Secret", EventTint.Sky, Cal.Kind.Link, "https://example.com/private-token.ics", hidden = true),
    )

    private fun timed(title: String, day: Long, hour: Int, calendar: Long = 1) =
        CalEvent(day + 100, title, today.plusDays(day).atTime(hour, 0), today.plusDays(day).atTime(hour + 1, 0), calendar = calendar, place = "Clínica", notes = "Bring papers")
    private fun allDay(title: String, from: Long, to: Long = from) =
        CalEvent(from, title, today.plusDays(from).atStartOfDay(), today.plusDays(to).atStartOfDay(), allDay = true, calendar = 1)
    private fun task(title: String, day: Long, done: Boolean = false) = allDay(title, day).copy(task = true, done = done)

    private fun days(vararg e: CalEvent, hide: Boolean = false) =
        WidgetDays.of(CalendarSnapshot(cals, e.map { Occurrence(it, it.id, null) }, 0), today, home, hide)

    /** Through the bytes, as the widget gets them. */
    private fun WidgetDays.kept() = WidgetDays.parse(json())!!

    @Test
    fun `a holiday two countries share is one card, first in its day`() {
        fun cal(id: Long, code: String) = Cal(id, "Holidays", EventTint.Holiday, Cal.Kind.Link, "holidays:$code")
        val day = java.time.LocalDate.of(2026, 12, 25)
        fun e(id: Long, title: String, calendar: Long, tint: EventTint) = CalEvent(id, title, day.atStartOfDay(), day.atStartOfDay(), allDay = true, tint = tint, calendar = calendar)
        val cals = listOf(Cal(1, "Personal", EventTint.Pink), cal(2, "PT"), cal(3, "ES"))
        val events = listOf(e(1, "Dinner at Mum's", 1, EventTint.Pink), e(2, "Christmas Day", 2, EventTint.Holiday), e(3, "Christmas Day", 3, EventTint.Holiday))
        val snapshot = CalendarSnapshot(cals, events.map { Occurrence(it, it.id, null) }, 0)
        fun titles(hide: Boolean) = widgetRows(WidgetDays.of(snapshot, day, home, hide), day, home, true).filterIsInstance<WidgetRow.Card>().map { it.title }
        assertEquals(listOf("Christmas Day", "Dinner at Mum's"), titles(false))
        assertEquals(listOf("Holiday", "Busy"), titles(true))
    }

    @Test
    fun onlyWhatTheWidgetShowsIsKept() {
        val d = days(
            timed("Dentist", 0, 9), timed("Hidden one", 0, 10, calendar = 2), timed("Yesterday's", -1, 9), timed("Last day", 14, 9), timed("Too far", 15, 9),
            allDay("Trip", -2, 1), task("Late", -3), task("Too late", -4), task("Late but done", -1, done = true),
        )
        assertEquals(setOf("Dentist", "Last day", "Trip", "Late"), d.kept().events.map { it.title }.toSet())
        val text = d.json().decodeToString()
        for (secret in listOf("Clínica", "Bring papers", "private-token", "Personal", "Secret")) assertFalse(secret, secret in text)
    }

    @Test
    fun hiddenTitlesAreNotWrittenAtAll() {
        val d = days(timed("Dentist", 0, 9), task("Call the bank", 0), hide = true)
        assertFalse("Dentist" in d.json().decodeToString() || "bank" in d.json().decodeToString())
        assertEquals(setOf("Busy", "Task"), d.kept().events.map { it.title }.toSet())
        assertEquals(today.atTime(9, 0), d.kept().events.first { it.title == "Busy" }.start)
    }

    @Test
    fun todayIsAlwaysThereAndDaysWithNothingAreNot() {
        val d = days(allDay("Christmas", 2), timed("Dinner", 10, 20)).kept()
        assertEquals(
            listOf(
                WidgetRow.Free(today, Lead("Wed", "23", true)),
                WidgetRow.Card(today.plusDays(2), Lead("Fri", "25", false), "Christmas", null, EventTint.Pink, false, false),
                WidgetRow.Heading("January", today.plusDays(10)),
                WidgetRow.Card(today.plusDays(10), Lead("Sat", "2", false), "Dinner", "20:00 – 21:00", EventTint.Pink, false, false),
            ),
            widgetRows(d, today, home, wide = true),
        )
        val narrow = widgetRows(d, today, home, wide = false)
        assertEquals(listOf("Fri, 25 Dec", "Sat, 2 Jan 2027"), narrow.filterIsInstance<WidgetRow.Heading>().map { it.text })
        assertTrue(narrow.filterIsInstance<WidgetRow.Card>().all { it.lead == null })
    }

    @Test
    fun aTaskSaysOnlyWhenItsDue() {
        val timed = timed("Call the bank", 0, 9).copy(task = true)
        val d = days(task("Water plants", 0), task("Renew passport", 0, done = true), timed, timed.copy(id = 1, title = "Called", done = true)).kept()
        assertEquals(
            mapOf("Water plants" to null, "Renew passport" to null, "Call the bank" to "Due 9:00", "Called" to null),
            widgetRows(d, today, home, true).filterIsInstance<WidgetRow.Card>().associate { it.title to it.line },
        )
        val narrow = widgetRows(d, today, home, false).filterIsInstance<WidgetRow.Card>().first { it.title == "Call the bank" }
        assertEquals("9:00" to "Due 9:00", narrow.line to narrow.spoken)
    }

    @Test
    fun aTaskFirstInItsDaySharesItsItemWithTheNext() {
        fun items(wide: Boolean, vararg e: CalEvent) = WidgetViews.items(widgetRows(days(*e).kept(), today, home, wide))
            .map { (it.row as? WidgetRow.Card)?.title to it.second?.title }
        val day = arrayOf(task("Water plants", 0), timed("Dentist", 0, 9), timed("Lunch", 0, 13))
        assertEquals(listOf("Water plants" to "Dentist", "Lunch" to null), items(true, *day))
        assertEquals(listOf("Water plants" to null, "Dentist" to null, "Lunch" to null), items(false, *day))
        // Not with another day's, nor when an event comes first.
        assertEquals(listOf("Water plants" to null, "Order cake" to null), items(true, task("Water plants", 0), task("Order cake", 1)))
        assertEquals(listOf("Dentist" to null, "Call" to null), items(true, timed("Dentist", 0, 9), timed("Call", 0, 11).copy(task = true)))
    }

    @Test
    fun laterDaysMoveOnThenRunOut() {
        val d = days(timed("Dentist", 0, 9), timed("Lunch", 3, 13), task("Late", -2)).kept()
        assertEquals("Was due Mon", (widgetRows(d, today, home, true).first() as WidgetRow.Card).line)
        val later = widgetRows(d, today.plusDays(3), home, true)
        assertEquals("Lunch", (later.first() as WidgetRow.Card).title)
        assertEquals("Last updated Wed, 23 Dec. Open Nuo to update.", (later.last() as WidgetRow.Note).text)
        // Past the last day kept there's no telling, so nothing is said to be free.
        assertTrue(widgetRows(d, today.plusDays(14), home, true).first() is WidgetRow.Free)
        assertTrue(widgetRows(d, today.plusDays(15), home, true).isEmpty())
        assertTrue(widgetRows(null, today, home, true).isEmpty())
        assertNull(WidgetDays.parse("nonsense".toByteArray()))
    }

    @Test
    fun timesFollowThePhonesZone() {
        val call = timed("Call", 1, 1).copy(zone = ZoneId.of("Asia/Tokyo"))
        val row = widgetRows(days(call).kept(), today, home, true).first() as WidgetRow.Card
        assertEquals("16:00 – 17:00", row.line)
        assertEquals(today, row.day)
    }

    @Test
    fun aCrowdedFortnightSaysThereIsMore() {
        val rows = widgetRows(days(*(0L..14L).flatMap { d -> (8..19).map { timed("e", d, it) } }.toTypedArray()), today, home, false)
        assertTrue(rows.size <= 82)
        assertEquals(WidgetRow.Note("There's more in Nuo."), rows.last())
    }

    /** Written again without a sync, as when titles are hidden with the server away, it still says how old it is. */
    @Test
    fun writtenAgainItIsNoFresherThanItsSync() {
        val home = java.time.ZoneId.of("Europe/Lisbon")
        val synced = java.time.LocalDate.of(2026, 12, 20)
        val kept = com.alayshoo.nuo.server.CalendarSnapshot(emptyList(), emptyList(), synced.atTime(9, 0).atZone(home).toInstant().toEpochMilli())
        val days = WidgetDays.of(kept, synced.plusDays(3), home, false)
        assertEquals(synced, days.from)
        assertEquals(synced.plusDays(3 + WidgetDays.Ahead), days.through)
        assertTrue(widgetRows(days, synced.plusDays(3), home, true).last() is WidgetRow.Note)
        // Long after, it covers no more than the sync did.
        assertTrue(widgetRows(WidgetDays.of(kept, synced.plusDays(200), home, false), synced.plusDays(200), home, true).isEmpty())
    }
}
