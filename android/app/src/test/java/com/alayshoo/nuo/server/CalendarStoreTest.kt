package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.Repeat
import com.alayshoo.nuo.ui.calendar.RepeatRule
import com.alayshoo.nuo.ui.calendar.RepeatUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/** The calendar's JSON both ways, and the store the Calendar tab reads. */
class CalendarStoreTest {
    private val day = LocalDate.of(2027, 3, 1)

    @Test
    fun occurrencesReadAsTheFormHasThem() {
        val o = Json.parseToJsonElement(
            """{"id":7,"calendar":2,"title":"Flight","all_day":false,"start":"2027-03-01T18:05","end":"2027-03-01T21:40","zone":"Europe/London",
               "task":false,"done":false,"tint":null,"place":"LIS","notes":null,"reminders":[60,1440],"read_only":false,
               "rule":{"freq":"weekly","interval":2,"by_day":["MO","TH"],"until":"2027-06-30"},"first_start":"2027-02-15T18:05"}""",
        ).jsonObject
        val occ = CalendarJson.occurrence(o) { if (it == 2L) EventTint.Teal else null }!!
        assertEquals(7L, occ.eventId)
        assertEquals(day.atTime(18, 5), occ.event.start)
        assertEquals(ZoneId.of("Europe/London"), occ.event.zone)
        assertEquals(EventTint.Teal, occ.event.tint)
        assertEquals(listOf(60, 1440), occ.event.reminders)
        assertEquals(Repeat.Custom, occ.event.repeat)
        assertEquals(RepeatRule(2, RepeatUnit.Week, setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY), LocalDate.of(2027, 6, 30)), occ.event.rule)
        assertEquals(day.minusDays(14).atTime(18, 5), occ.firstStart)

        // An all-day event's end is its last day, as on the phone.
        val trip = CalendarJson.occurrence(
            Json.parseToJsonElement("""{"id":8,"calendar":2,"title":"Porto","all_day":true,"start":"2027-03-05","end":"2027-03-07","task":false,"done":false,"reminders":[],"rule":{"freq":"yearly"}}""").jsonObject,
        ) { null }!!
        assertEquals(LocalDate.of(2027, 3, 7), trip.event.lastDay)
        assertEquals(Repeat.Yearly, trip.event.repeat)
        assertNull(trip.event.rule)
    }

    @Test
    fun rulesAndPatchesGoOutAsTheServerTakesThem() {
        assertEquals(JsonNull, CalendarJson.ruleJson(Repeat.Never, null))
        assertEquals("""{"freq":"monthly"}""", CalendarJson.ruleJson(Repeat.Monthly, null).toString())
        assertEquals(
            """{"freq":"weekly","interval":2,"by_day":["MO","FR"],"count":10}""",
            CalendarJson.ruleJson(Repeat.Custom, RepeatRule(2, RepeatUnit.Week, setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY), times = 10)).toString(),
        )
        val e = CalEvent(1, "Gym", day.atTime(7, 0), day.atTime(8, 0), calendar = 3, tint = EventTint.Sage, repeat = Repeat.Weekly)
        val all = CalendarJson.eventJson(e, EventTint.Sage)
        assertEquals("2027-03-01T07:00", (all["start"] as JsonPrimitive).content)
        // Its calendar's colour isn't stored as its own.
        assertEquals(JsonNull, all["tint"])
        // A rename sends only the title, so a rule the form can't show stays as it is.
        assertEquals(setOf("title"), CalendarJson.patch(e, e.copy(title = "Gym, legs"), EventTint.Sage).keys)
        assertEquals(setOf("start", "end"), CalendarJson.patch(e, e.copy(start = day.atTime(7, 30), end = day.atTime(8, 30)), EventTint.Sage).keys)
        assertEquals(setOf("all_day", "start", "end"), CalendarJson.patch(e, e.copy(allDay = true, start = day.atStartOfDay(), end = day.atStartOfDay()), EventTint.Sage).keys)
        assertTrue(CalendarJson.patch(e, e, EventTint.Sage).isEmpty())
    }

    @Test
    fun theStoreChangesAtOnceAndKeepsWhatTheBackendHas() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val backend = MemoryCalendarBackend { _, _ ->
            listOf(Cal(1, "Personal", EventTint.Pink), Cal(2, "Proton", EventTint.Sky, Cal.Kind.Link)) to
                listOf(
                    CalEvent(10, "Dentist", day.atTime(9, 0), day.atTime(10, 0), calendar = 1),
                    CalEvent(11, "Water plants", day.atTime(18, 0), day.atTime(18, 30), calendar = 1, task = true),
                )
        }
        val store = withContext(pool) { CalendarStore(backend, scope).also { it.open(day, 0) } }
        suspend fun settle() { repeat(50) { delay(10); if (withContext(pool) { store.loaded }) return } }
        settle()
        withContext(pool) {
            assertEquals(2, store.events.size)
            assertEquals(listOf("Personal", "Proton"), store.calendars.map { it.name })
            store.toggle(store.events.single { it.task })
            assertTrue(store.events.single { it.task }.done)
            store.save(CalEvent(99, "Lunch", day.atTime(13, 0), day.atTime(14, 0), calendar = 1))
            store.delete(store.events.single { it.title == "Dentist" })
            assertEquals(listOf("Water plants", "Lunch"), store.events.map { it.title })
        }
        delay(200)
        withContext(pool) {
            assertEquals(setOf("Water plants", "Lunch"), store.events.map { it.title }.toSet())
            assertTrue(store.events.single { it.task }.done)
            // The new one has the backend's id now.
            assertTrue(store.events.single { it.title == "Lunch" }.id != 99L)
            store.toggleHidden(store.calendars.single { it.id == 2L })
        }
        delay(200)
        withContext(pool) {
            assertTrue(store.calendars.single { it.id == 2L }.hidden)
            assertNull(store.notice)
        }
        scope.cancel()
        pool.close()
    }
}
