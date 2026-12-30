package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventForm
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.Repeat
import com.alayshoo.nuo.ui.calendar.RepeatRule
import com.alayshoo.nuo.ui.calendar.RepeatUnit
import com.alayshoo.nuo.ui.calendar.local
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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

    /** A form brought back in a new process, its event out of what's fetched: no second event, and it says so. */
    @Test
    fun aFormWhoseEventIsntHereMakesNoSecondOne() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val far = CalEvent(10, "Trip", day.plusDays(200).atTime(9, 0), day.plusDays(200).atTime(10, 0), calendar = 1)
        val inner = MemoryCalendarBackend { _, _ -> listOf(Cal(1, "Personal", EventTint.Pink)) to emptyList() }
        val backend = object : CalendarBackend by inner {
            override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?): Long { calls += "create"; return 1 }
            override suspend fun deleteEvent(id: Long) { calls += "delete" }
        }
        val store = withContext(pool) { CalendarStore(backend, scope).also { it.open(day, 0) } }
        until("loaded") { withContext(pool) { store.loaded } }
        withContext(pool) {
            store.save(far.copy(title = "Trip 2"), far)
            assertTrue(store.unsaved != null)
            store.clearUnsaved()
            store.delete(far)
            assertTrue(store.unsaved != null)
            assertTrue(store.events.isEmpty())
        }
        delay(200)
        assertEquals(emptyList<String>(), calls.toList())
        scope.cancel()
        pool.close()
    }

    /** A backend that can go away, over one in memory. */
    private class Flaky(val inner: CalendarBackend) : CalendarBackend by inner {
        @Volatile var away = false
        private fun up() { if (away) throw java.io.IOException("Couldn't reach the server.") }
        override suspend fun calendars() = run { up(); inner.calendars() }
        override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) = run { up(); inner.occurrences(from, to, tints) }
        override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?) = run { up(); inner.createEvent(e, calendarTint) }
        override suspend fun deleteEvent(id: Long) = run { up(); inner.deleteEvent(id) }
    }

    /** Keeps the snapshot sealed, as the phone does. */
    private class Sealed : CalendarKeeper {
        private val key = ByteArray(32) { it.toByte() }
        @Volatile var blob: ByteArray? = null
        override suspend fun read() = blob?.let { CalendarSeal.open(key, it) }
        override fun keep(snapshot: CalendarSnapshot) { blob = CalendarSeal.seal(key, snapshot) }
    }

    private suspend fun until(what: String, done: suspend () -> Boolean) {
        repeat(300) { if (done()) return; delay(10) }
        throw AssertionError("never: $what")
    }

    @Test
    fun whatIsKeptReadsBackTheSame() {
        val cals = listOf(Cal(1, "Personal", EventTint.Pink, count = 2), Cal(2, "Proton", EventTint.Sky, Cal.Kind.Link, "https://x/y.ics", 5L, "404", 3, hidden = true))
        val occ = listOf(
            Occurrence(
                CalEvent(0, "Flight", day.atTime(18, 5), day.atTime(21, 40), tint = EventTint.Sage, place = "LIS", calendar = 1, zone = ZoneId.of("Asia/Tokyo"), repeat = Repeat.Custom,
                    reminders = listOf(60), notes = "Seat 4A", rule = RepeatRule(2, RepeatUnit.Week, setOf(DayOfWeek.MONDAY), times = 4)), 7, day.minusDays(14).atTime(18, 5),
            ),
            Occurrence(CalEvent(0, "Trip", day.atStartOfDay(), day.plusDays(2).atStartOfDay(), allDay = true, calendar = 2, tint = EventTint.Sky, task = true, done = true), 8, null),
        )
        val key = ByteArray(32) { 3 }
        val blob = CalendarSeal.seal(key, CalendarSnapshot(cals, occ, 42))
        val back = CalendarSeal.open(key, blob)!!
        assertEquals(cals, back.calendars)
        assertEquals(occ, back.occurrences)
        assertEquals(42L, back.savedAt)
        assertNull(CalendarSeal.open(ByteArray(32) { 4 }, blob))
        // The ledger's key doesn't open it: each copy has its own.
        assertNull(LedgerSeal.open(key, blob))
        assertTrue("Flight" !in blob.decodeToString())
    }

    /** "The 2nd Tuesday" has no place on the form: kept on the phone it mustn't turn into plain monthly. */
    @Test
    fun aRuleTheFormCantShowStaysCustomWhenKept() {
        val rule = CalendarJson.rule(Json.parseToJsonElement("""{"freq":"monthly","by_day":["2TU"]}""") as JsonObject)
        assertEquals(Repeat.Custom, rule.first)
        val occ = Occurrence(CalEvent(0, "Club", day.atTime(18, 0), day.atTime(19, 0), calendar = 1, repeat = rule.first, rule = rule.second), 7, day.atTime(18, 0))
        val key = ByteArray(32) { 3 }
        val back = CalendarSeal.open(key, CalendarSeal.seal(key, CalendarSnapshot(listOf(Cal(1, "Personal", EventTint.Pink)), listOf(occ), 42)))!!
        assertEquals(rule, back.occurrences.single().event.let { it.repeat to it.rule })
    }

    /** A fetch that lands while the form is open: only what was changed on the form is sent, to the same event. */
    @Test
    fun aFetchDuringAnEditIsNotUndone() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val patches = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, JsonObject>>()
        val created = java.util.concurrent.atomic.AtomicInteger()
        var start = day.atTime(9, 0)
        val inner = MemoryCalendarBackend()
        val backend = object : CalendarBackend by inner {
            override suspend fun calendars() = listOf(Cal(1, "Personal", EventTint.Pink))
            // Weekly, so its entry's id goes by when it starts.
            override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) =
                listOf(Occurrence(CalEvent(0, "Dentist", start, start.plusHours(1), calendar = 1, repeat = Repeat.Weekly), 7, start))
            override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?): Long = created.incrementAndGet().toLong()
            override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) { patches += id to CalendarJson.patch(was, now, calendarTint, moved) }
        }
        val store = withContext(pool) { CalendarStore(backend, scope).also { it.open(day, 0) } }
        until("loaded") { withContext(pool) { store.sync == LedgerSync.Synced } }
        val opened = withContext(pool) { store.events.single() }
        // Nuo moves it to the next day.
        start = day.plusDays(1).atTime(15, 0)
        withContext(pool) { store.reload() }
        until("moved") { withContext(pool) { store.events.single().start == start } }
        withContext(pool) { store.save(opened.copy(title = "Dentist, Ana"), opened) }
        until("saved") { patches.isNotEmpty() }
        assertEquals(0, created.get())
        assertEquals(7L, patches.single().first)
        assertEquals(setOf("title"), patches.single().second.keys)
        scope.cancel()
        pool.close()
    }

    /** The form works in the event's own zone, the screen on the phone's clock: renaming a series mustn't move it. */
    @Test
    fun renamingAnEventFromAnotherZoneLeavesItsTimes() {
        val home = ZoneId.of("Europe/Lisbon")
        val at = LocalDate.of(2027, 3, 8).atTime(17, 0)
        val patches = mutableListOf<JsonObject>()
        val event = CalEvent(0, "Call", at, at.plusHours(1), calendar = 1, zone = ZoneId.of("Asia/Tokyo"), repeat = Repeat.Weekly)
        val backend = object : CalendarBackend by MemoryCalendarBackend() {
            override suspend fun calendars() = listOf(Cal(1, "Personal", EventTint.Pink))
            override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) = listOf(Occurrence(event, 7, at.minusDays(7)))
            override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) { patches += CalendarJson.patch(was, now, calendarTint, moved) }
        }
        val store = CalendarStore(backend, CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).also { it.open(at.toLocalDate(), 0) }
        val opened = store.events.single().local(home)
        fun form(change: EventForm.() -> Unit) = EventForm.of(opened, home).apply(change).event(home).copy(id = opened.id)
        store.save(form { title = "Call Ana" }, form {})
        assertEquals(setOf("title"), patches.last().keys)
        // Moved an hour on the form: the series starts an hour later, in its own zone.
        store.save(form { moveStart(start.plusHours(1)) }, form {})
        assertEquals("2027-03-01T18:00", patches.last().str("start"))
        assertEquals("Asia/Tokyo", patches.last().str("zone"))
        assertEquals(setOf("start", "end", "all_day", "zone"), patches.last().keys)
    }

    /** The form says a task's times on the phone's clock: moved, the zone it was in has to go with them. */
    @Test
    fun aTaskFromAnotherZoneIsMovedToWhatTheFormSays() {
        val home = ZoneId.of("Europe/Lisbon")
        val at = LocalDate.of(2027, 3, 8).atTime(17, 0)
        val patches = mutableListOf<JsonObject>()
        var first: java.time.LocalDateTime? = null
        val task = CalEvent(0, "File it", at, at.plusMinutes(30), calendar = 1, zone = ZoneId.of("Asia/Tokyo"), task = true)
        val backend = object : CalendarBackend by MemoryCalendarBackend() {
            override suspend fun calendars() = listOf(Cal(1, "Personal", EventTint.Pink))
            override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) =
                listOf(Occurrence(if (first == null) task else task.copy(repeat = Repeat.Weekly), 7, first))
            override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) { patches += CalendarJson.patch(was, now, calendarTint, moved) }
        }
        fun saved(change: EventForm.() -> Unit): JsonObject {
            val store = CalendarStore(backend, CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).also { it.open(at.toLocalDate(), 0) }
            val opened = store.events.single().local(home)
            assertEquals(LocalDate.of(2027, 3, 8).atTime(8, 0), opened.start)
            fun form(f: EventForm.() -> Unit) = EventForm.of(opened, home).apply(f).event(home).copy(id = opened.id)
            store.save(form(change), form {})
            return patches.last()
        }
        assertEquals(setOf("title"), saved { title = "File them" }.keys)
        saved { moveStart(start.plusHours(1)) }.let {
            assertEquals("2027-03-08T09:00", it.str("start"))
            assertEquals(JsonNull, it["zone"])
        }
        // An all-day one has no zone: the server refuses it otherwise.
        assertEquals(JsonNull, saved { allDay = true }["zone"])
        // Repeating, the series starts a week before.
        first = at.minusDays(7)
        assertEquals(setOf("title"), saved { title = "File them" }.keys)
        saved { moveStart(start.plusHours(1)) }.let {
            assertEquals("2027-03-01T09:00", it.str("start"))
            assertEquals(JsonNull, it["zone"])
        }
    }

    /** Moved, then put straight back before the server has answered with the first move: the second is sent too. */
    @Test
    fun anEventPutBackBeforeTheNextFetchIsPutBack() {
        for (first in listOf(null, day.minusDays(7).atTime(10, 0))) {
            val event = CalEvent(0, "Dentist", day.atTime(10, 0), day.atTime(11, 0), calendar = 1, repeat = if (first == null) Repeat.Never else Repeat.Weekly)
            val patches = mutableListOf<JsonObject>()
            var away = false
            val backend = object : CalendarBackend by MemoryCalendarBackend() {
                override suspend fun calendars() = if (away) throw java.io.IOException() else listOf(Cal(1, "Personal", EventTint.Pink))
                override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) = listOf(Occurrence(event, 7, first))
                override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) { patches += CalendarJson.patch(was, now, calendarTint, moved) }
            }
            val store = CalendarStore(backend, CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).also { it.open(day, 0) }
            away = true
            fun move(h: Int, to: Int) = store.events.single().let { store.save(it.copy(start = day.atTime(h, 0), end = day.atTime(to, 0)), it) }
            val on = first?.toLocalDate() ?: day
            move(12, 13)
            assertEquals("${on}T12:00", patches.last().str("start"))
            // Renamed meanwhile, it stays where it was moved to.
            store.events.single().let { store.save(it.copy(title = "Dentist, Ana"), it) }
            assertEquals(setOf("title"), patches.last().keys)
            assertEquals(day.atTime(12, 0), store.events.single().start)
            move(10, 12)
            assertEquals("${on}T10:00", patches.last().str("start"))
            assertEquals("${on}T12:00", patches.last().str("end"))
            move(10, 11)
            assertEquals("${on}T10:00", patches.last().str("start"))
            assertEquals("${on}T11:00", patches.last().str("end"))
        }
    }

    /** Hidden on the server, a calendar leaves what is kept even if the fetch after it fails. */
    @Test
    fun aHiddenCalendarIsLeftOutThoughTheNextFetchFails() = runBlocking {
        val inner = MemoryCalendarBackend { _, _ -> listOf(Cal(1, "Personal", EventTint.Pink), Cal(2, "Work", EventTint.Sky)) to emptyList() }
        inner.open(day, 0)
        val left = mutableListOf<Long>()
        val keeper = object : CalendarKeeper {
            override suspend fun read(): CalendarSnapshot? = null
            override fun keep(snapshot: CalendarSnapshot) {}
            override fun leaveOut(calendar: Long) { left += calendar }
        }
        val backend = Flaky(inner)
        val store = CalendarStore(backend, CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), keeper = keeper).also { it.open(day, 0) }
        backend.away = true
        store.toggleHidden(store.calendars.first { it.id == 1L })
        assertEquals(LedgerSync.Failed, store.sync)
        store.remove(2) {}
        assertEquals(listOf(1L, 2L), left)
        // Shown again: that waits for the fetch.
        store.toggleHidden(store.calendars.first { it.id == 1L })
        assertEquals(listOf(1L, 2L), left)
    }

    @Test
    fun withTheServerAwayTheKeptCalendarShowsAndChangesAreUndone() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val backend = Flaky(MemoryCalendarBackend { _, _ -> listOf(Cal(1, "Personal", EventTint.Pink)) to emptyList() })
        val keeper = Sealed()
        (backend.inner as MemoryCalendarBackend).open(day, 0)
        backend.inner.createEvent(CalEvent(0, "Dentist", day.atTime(9, 0), day.atTime(10, 0), calendar = 1), null)

        val first = withContext(pool) { CalendarStore(backend, scope, keeper = keeper).also { it.open(day, 0) } }
        until("synced and kept") { withContext(pool) { first.sync == LedgerSync.Synced } && keeper.blob != null }

        // Looking at days far off still keeps the ones around today.
        withContext(pool) { first.near(day.plusDays(300)) }
        until("fetched far off") { withContext(pool) { first.sync == LedgerSync.Synced && first.events.isEmpty() } }
        delay(50)
        assertEquals(listOf("Dentist"), keeper.read()!!.occurrences.map { it.event.title })

        backend.away = true
        // The views may ask for their days before the calendar is opened on today.
        val store = withContext(pool) { CalendarStore(backend, scope, keeper = keeper).also { it.near(day); it.open(day, 0) } }
        until("failed") { withContext(pool) { store.sync == LedgerSync.Failed && store.events.isNotEmpty() } }
        withContext(pool) {
            assertEquals(listOf("Dentist"), store.events.map { it.title })
            assertEquals("Couldn't reach the server.", store.syncProblem)
            assertTrue(store.asOf != null)
            store.delete(store.events.single())
            assertTrue(store.events.isEmpty())
        }
        until("undone") { withContext(pool) { store.unsaved != null } }
        withContext(pool) {
            assertEquals(listOf("Dentist"), store.events.map { it.title })
            store.clearUnsaved()
        }
        backend.away = false
        withContext(pool) { store.reload() }
        until("synced again") { withContext(pool) { store.sync == LedgerSync.Synced && store.syncProblem == null } }
        scope.cancel()
        pool.close()
    }
}
