package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.Repeat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

/** The calendar with the server away: what the phone shows, and what it sends once it's back. */
class OfflineCalendarTest {
    private val day = LocalDate.of(2027, 3, 1)
    private val lisbon = ZoneId.of("Europe/Lisbon")

    /** Repeats and changes come out as the server works them out: its own test writes this fixture. */
    @Test
    fun theServersFixture() {
        val f = Json.parseToJsonElement(File("../../server/tests/fixtures/calendar.json").readText()).jsonObject
        val cals = listOf(Cal(1, "One", EventTint.Pink), Cal(2, "Two", EventTint.Sky))
        var contents = CalendarContents(cals, CalendarCopy.events(f.getValue("events")))
        assertEquals(f.getValue("events").jsonArray.size, contents.events.size)
        for (step in f.getValue("steps").jsonArray.map { it.jsonObject }) {
            (step["change"] as? JsonObject)?.let { c ->
                val op = if (c.str("op") == "delete") CalendarChange.Op.DeleteEvent else CalendarChange.Op.ChangeEvent
                contents = contents.with(CalendarChange("k", op, c.long("id"), c["patch"] as? JsonObject ?: JsonObject(emptyMap()), ""))
            }
            val shows = f.getValue("ranges").jsonArray.map { r ->
                val (from, to) = r.jsonArray.map { LocalDate.parse(it.jsonPrimitive.content) }
                contents.occurrences(from, to, ZoneId.of(f.str("home"))).map { o ->
                    fun w(t: java.time.LocalDateTime) = if (o.event.allDay) t.toLocalDate().toString() else t.toString()
                    "${o.eventId} c${o.event.calendar} ${w(o.event.start)}..${w(o.event.end)} first ${o.firstStart?.let(::w) ?: "-"}${if (o.event.done) " done" else ""}"
                }
            }
            val expected = step.getValue("shows").jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.content } }
            assertTrue(expected.first().isNotEmpty())
            assertEquals("after ${step["change"]}", expected, shows)
        }
    }

    /** A server in memory that can go away, or lose an answer after doing what was asked. */
    private class Server : CalendarServer, CalendarBackend by MemoryCalendarBackend() {
        @Volatile var away = false
        /** Refreshing a link takes until this is done. */
        val refreshed = kotlinx.coroutines.CompletableDeferred<Unit>()
        override suspend fun refreshCalendar(id: Long): Cal { asked += "refresh"; refreshed.await(); return now.calendars.first { it.id == id } }
        /** Do the next thing asked, but never say so. */
        @Volatile var loseNext = false
        @Volatile var now = CalendarContents(listOf(Cal(1, "Personal", EventTint.Pink), Cal(2, "Proton", EventTint.Sky, Cal.Kind.Link)), emptyList())
        private var next = 100L
        private val keys = HashMap<String, Long>()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

        private fun <T> up(what: String, block: () -> T): T {
            if (away) throw Unreachable(IOException())
            asked += what
            val out = block()
            if (loseNext) { loseNext = false; away = true; throw Unreachable(IOException()) }
            return out
        }
        fun apply(op: CalendarChange.Op, id: Long, body: JsonObject = JsonObject(emptyMap())) { now = now.with(CalendarChange("", op, id, body, "")) }
        fun add(title: String, start: String, end: String, vararg more: Pair<String, kotlinx.serialization.json.JsonElement>): Long {
            val id = next++
            apply(CalendarChange.Op.CreateEvent, id, JsonObject(mapOf("calendar" to JsonPrimitive(1), "title" to JsonPrimitive(title), "start" to JsonPrimitive(start), "end" to JsonPrimitive(end)) + more))
            return id
        }
        private fun has(id: Long) { if (now.events.none { it.id == id }) throw ServerError(404, "calendar_not_found", null) }
        private fun own(calendar: Long?) {
            if (calendar != null && now.calendars.none { it.id == calendar }) throw ServerError(422, "invalid_calendar", "calendar $calendar: no such calendar")
        }

        override suspend fun calendars() = up("calendars") { now.calendars }
        override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) = up("occurrences") { now.occurrences(from, to, ZoneId.of("Europe/Lisbon")) }
        override suspend fun copy(from: LocalDate, to: LocalDate, have: String?) = up("copy") {
            val v = "v" + now.events.map { it.json }.hashCode()
            Triple(v, now.calendars, now.events.takeIf { v != have })
        }
        override suspend fun sendEvent(key: String, body: JsonObject) = up("create ${body.str("title")}") {
            keys.getOrPut(key) { own(body.long("calendar")); next++.also { apply(CalendarChange.Op.CreateEvent, it, body) } }
        }
        override suspend fun sendCalendar(key: String, name: String, tint: String) = up("calendar $name") {
            keys.getOrPut(key) {
                next++.also { apply(CalendarChange.Op.CreateCalendar, it, JsonObject(mapOf("name" to JsonPrimitive(name), "tint" to JsonPrimitive(tint)))) }
            }
        }
        override suspend fun sendChange(id: Long, patch: JsonObject) = up("change $id ${patch.keys.sorted()}") { has(id); own(patch.longOrNull("calendar")); apply(CalendarChange.Op.ChangeEvent, id, patch) }
        override suspend fun deleteEvent(id: Long) = up("delete $id") { has(id); apply(CalendarChange.Op.DeleteEvent, id) }
        override suspend fun changeCalendar(id: Long, name: String?, tint: EventTint?, hidden: Boolean?) = up("change calendar $id") {
            apply(CalendarChange.Op.ChangeCalendar, id, JsonObject(buildMap { name?.let { put("name", JsonPrimitive(it)) }; hidden?.let { put("hidden", JsonPrimitive(it)) } }))
            now.calendars.first { it.id == id }
        }
        override suspend fun mergeCalendar(from: Long, into: Long) = up("merge $from into $into") {
            if (now.calendars.none { it.id == from }) throw ServerError(404, "calendar_not_found", null)
            now.events.filter { it.calendar == from }.forEach { apply(CalendarChange.Op.ChangeEvent, it.id, JsonObject(mapOf("calendar" to JsonPrimitive(into)))) }
            apply(CalendarChange.Op.DeleteCalendar, from)
            now.calendars.first { it.id == into }
        }
        override suspend fun deleteCalendar(id: Long) = up("delete calendar $id") { apply(CalendarChange.Op.DeleteCalendar, id) }
    }

    /** What the phone keeps, as text, so it's read back as after the app was closed. */
    private class Files : CalendarFiles {
        @Volatile var copy: String? = null
        @Volatile var changes: String? = null
        override suspend fun copy() = copy?.let { CalendarCopy.parse(Json.parseToJsonElement(it).jsonObject) }
        override suspend fun changes() = changes?.let { CalendarChanges.parse(Json.parseToJsonElement(it).jsonObject) }
        override suspend fun keepCopy(copy: CalendarCopy) { this.copy = copy.json().toString() }
        override suspend fun keepChanges(changes: CalendarChanges) { this.changes = changes.json().toString() }
    }

    private val server = Server()
    private val files = Files()

    private fun phone(test: suspend Phone.() -> Unit) = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try { Phone(pool).apply { start() }.test() } finally { pool.close() }
    }

    private inner class Phone(val pool: kotlinx.coroutines.CoroutineDispatcher) {
        lateinit var store: CalendarStore
        private var scope: CoroutineScope? = null

        /** Opens the app, closing the one before as if it had been killed. */
        suspend fun start() {
            scope?.cancel()
            scope = CoroutineScope(SupervisorJob() + pool)
            on { store = CalendarStore(OfflineCalendar(server, files, today = { day }, home = { lisbon }), scope!!, Session::describe).also { it.open(day, 0) } }
            settle()
        }
        suspend fun <T> on(block: () -> T): T = withContext(pool) { block() }
        suspend fun settle() {
            repeat(500) { delay(10); if (on { store.sync != LedgerSync.Syncing }) return }
            throw AssertionError("never settled")
        }
        suspend fun act(block: CalendarStore.() -> Unit) { on { store.block() }; settle() }
        suspend fun titles() = on { store.events.map { it.title } }
        suspend fun event(title: String) = on { store.events.first { it.title == title } }
        suspend fun back() { server.away = false; act { reload() } }
    }

    private fun event(title: String, h: Int, calendar: Long = 1, on: LocalDate = day) = CalEvent(System.nanoTime(), title, on.atTime(h, 0), on.atTime(h + 1, 0), calendar = calendar)

    @Test
    fun yearsShowWithTheServerAway() {
        server.add("Long ago", "2022-04-01T10:00", "2022-04-01T11:00")
        server.add("Far off", "2031-12-01T10:00", "2031-12-01T11:00")
        server.add("Gym", "2020-01-06T07:00", "2020-01-06T08:00", "rule" to JsonObject(mapOf("freq" to JsonPrimitive("weekly"))))
        phone {
            assertEquals(LedgerSync.Synced, store.sync)
            server.away = true
            start()
            assertEquals(LedgerSync.Failed, store.sync)
            assertTrue(titles().all { it == "Gym" } && titles().size > 20)
            assertTrue(store.asOf != null)
            act { near(LocalDate.of(2022, 4, 1)) }
            assertTrue("Long ago" in titles() && "Gym" in titles())
            act { near(LocalDate.of(2031, 12, 1)) }
            assertTrue("Far off" in titles() && "Gym" in titles())
        }
    }

    /** Ticking one week off leaves the others to do, here and on the server, in the event's own zone too. */
    @Test
    fun aRepeatingTaskIsTickedOffOneOccurrenceAtATime() {
        val weekly = JsonObject(mapOf("freq" to JsonPrimitive("weekly")))
        val bins = server.add("Bins", "2027-02-22T09:00", "2027-02-22T09:00", "task" to JsonPrimitive(true), "rule" to weekly, "zone" to JsonPrimitive("America/New_York"))
        phone {
            suspend fun done() = on { store.events.filter { it.title == "Bins" && it.done }.map { it.start.toLocalDate() } }
            suspend fun on(date: LocalDate) = on { store.events.first { it.title == "Bins" && it.start.toLocalDate() == date } }
            server.away = true
            val second = on(day)
            act { toggle(second) }
            assertEquals(listOf(day), done())
            start()
            assertEquals(listOf(day), done())
            server.asked.clear()
            back()
            assertEquals(listOf("change $bins [done, occurrences]", "copy"), server.asked.toList())
            assertEquals(listOf("2027-03-01T09:00"), server.now.events.single().doneOn)
            // Another, and the first back on.
            val third = on(day.plusWeeks(1))
            act { toggle(third) }
            assertEquals(listOf(day, day.plusWeeks(1)), done())
            val again = on(day)
            act { toggle(again) }
            assertEquals(listOf(day.plusWeeks(1)), done())
            assertNull(store.unsaved)
        }
    }

    @Test
    fun changesMadeOfflineSurviveAndAreSentInOrder() {
        val dentist = server.add("Dentist", "2027-03-01T09:00", "2027-03-01T10:00")
        val old = server.add("Old", "2027-03-02T09:00", "2027-03-02T10:00")
        phone {
            server.away = true
            act { save(event("Lunch", 13)) }
            // Changed before the server knows of it, and an event it does know.
            val lunch = event("Lunch")
            act { save(lunch.copy(title = "Lunch, Ana"), lunch) }
            val d = event("Dentist")
            act { save(d.copy(notes = "Bring the form"), d) }
            val o = event("Old")
            act { delete(o) }
            // A calendar made here, with an event in it, and one hidden.
            act { create("Trips", EventTint.Sage) {} }
            val trips = on { store.calendars.single { it.name == "Trips" } }
            assertEquals(listOf("Personal", "Trips", "Proton"), on { store.calendars.map { it.name } })
            act { save(event("Train", 7, trips.id).copy(repeat = Repeat.Weekly)) }
            act { toggleHidden(store.calendars.single { it.id == 2L }) }
            assertNull(store.unsaved)
            assertEquals(7, store.waiting)
            assertTrue(store.syncProblem!!.contains("7 changes"))

            // The app is closed and opened again, still away.
            start()
            assertEquals(7, store.waiting)
            assertTrue("Lunch, Ana" in titles() && "Old" !in titles() && titles().count { it == "Train" } > 10)

            // Meanwhile the dentist moved on the server.
            server.apply(CalendarChange.Op.ChangeEvent, dentist, JsonObject(mapOf("start" to JsonPrimitive("2027-03-01T15:00"), "end" to JsonPrimitive("2027-03-01T16:00"))))
            server.asked.clear()
            back()
            assertEquals(LedgerSync.Synced, store.sync)
            assertEquals(0, store.waiting)
            assertEquals(
                listOf("create Lunch", "change 102 [title]", "change $dentist [notes]", "delete $old", "calendar Trips", "create Train", "change calendar 2", "copy"),
                server.asked.toList(),
            )
            assertEquals(setOf("Lunch, Ana", "Dentist", "Train"), titles().toSet())
            // Both changes to the dentist are there: the time from the server, the notes from here.
            event("Dentist").let { assertEquals(day.atTime(15, 0), it.start); assertEquals("Bring the form", it.notes) }
            val made = on { store.calendars.single { it.name == "Trips" } }
            assertTrue(made.id > 0)
            assertEquals(made.id, event("Train").calendar)
            assertTrue(on { store.calendars.single { it.id == 2L }.hidden })
            assertTrue(on { store.events.all { it.id > 0 } })
            // Nothing is left to send after another start.
            start()
            assertEquals(0, store.waiting)
            assertEquals(1, server.now.events.count { it.json.str("title") == "Lunch, Ana" })
        }
    }

    @Test
    fun anAnswerLostOnItsWayMakesNothingTwice() = phone {
        server.loseNext = true
        act { save(event("Lunch", 13)) }
        assertEquals(1, server.now.events.size)
        assertEquals(1, store.waiting)
        assertEquals(listOf("Lunch"), titles())
        start()
        back()
        assertEquals(1, server.now.events.size)
        assertEquals(listOf("Lunch"), titles())
        assertEquals(0, store.waiting)
    }

    @Test
    fun aChangeSentStaysOnScreenIfTheCopyAfterItFails() = phone {
        server.away = true
        act { save(event("Lunch", 13)) }
        val opened = event("Lunch")
        server.away = false
        server.asked.clear()
        // It arrives, and the server goes away before sending the copy.
        val sent = object : CalendarServer by server {
            override suspend fun copy(from: LocalDate, to: LocalDate, have: String?): Nothing = throw Unreachable(IOException())
        }
        val scope = CoroutineScope(SupervisorJob() + pool)
        on { store = CalendarStore(OfflineCalendar(sent, files, today = { day }, home = { lisbon }), scope).also { it.open(day, 0) } }
        settle()
        assertEquals(LedgerSync.Failed, store.sync)
        assertEquals(0, store.waiting)
        assertEquals(listOf("Lunch"), titles())
        // A form still open on what the event was called before the server named it changes the same one.
        act { save(opened.copy(title = "Brunch"), opened) }
        assertEquals(listOf("Brunch"), server.now.events.map { it.json.str("title") })
        scope.cancel()
    }

    @Test
    fun whatTheServerWontHaveIsSaidAndTheRestIsSent() {
        val dentist = server.add("Dentist", "2027-03-01T09:00", "2027-03-01T10:00")
        val gym = server.add("Gym", "2027-03-01T18:00", "2027-03-01T19:00")
        phone {
            server.away = true
            val d = event("Dentist")
            act { save(d.copy(title = "Dentist, Ana"), d) }
            val g = event("Gym")
            act { delete(g) }
            act { save(event("Lunch", 13)) }
            // Both deleted on the server meanwhile.
            server.apply(CalendarChange.Op.DeleteEvent, dentist)
            server.apply(CalendarChange.Op.DeleteEvent, gym)
            back()
            assertEquals(listOf("Lunch"), titles())
            assertTrue(store.unsaved!!, store.unsaved!!.contains("“Dentist, Ana”: That isn't on the server any more.") && !store.unsaved!!.contains("Gym"))
            assertEquals(0, store.waiting)
        }
    }

    /** Merging needs the server, which first gets what was made here: a calendar and an event it doesn't know yet. */
    @Test
    fun aCalendarMadeHereMergesOnceTheServerHasIt() = phone {
        server.away = true
        act { create("Trips", EventTint.Sage) {} }
        val trips = on { store.calendars.single { it.name == "Trips" } }
        act { save(event("Train", 7, trips.id)) }
        suspend fun merge(): String? {
            val said = kotlinx.coroutines.CompletableDeferred<String?>()
            on { store.merge(trips.id, 1) { said.complete(it) } }
            return kotlinx.coroutines.withTimeout(5_000) { said.await() }.also { settle() }
        }
        // Away: it says so, and nothing has moved.
        assertTrue(merge()!!.contains("reach the server"))
        assertEquals(trips.id, event("Train").calendar)
        server.away = false
        assertNull(merge())
        repeat(500) { if (on { store.calendars.size } != 2) delay(10) }
        assertEquals(listOf("Personal", "Proton"), on { store.calendars.map { it.name } })
        assertEquals(1L, event("Train").calendar)
        assertEquals(1, on { store.calendars.first().count })
        assertEquals(0, store.waiting)
    }

    @Test
    fun aRefusedChangeIsToldUntilItsRead() {
        val dentist = server.add("Dentist", "2027-03-01T09:00", "2027-03-01T10:00")
        phone {
            server.away = true
            val d = event("Dentist")
            act { save(d.copy(title = "Dentist, Ana"), d) }
            server.apply(CalendarChange.Op.DeleteEvent, dentist)
            back()
            assertTrue(store.unsaved!!.contains("Dentist, Ana"))
            // Closed before it's been read.
            server.away = true
            start()
            assertTrue(store.unsaved!!.contains("Dentist, Ana"))
            on { store.clearUnsaved() }
            // Kept in the background: closed before that, it would rightly be told again.
            repeat(500) { if (files.changes?.contains("Dentist, Ana") == true) delay(10) }
            start()
            assertNull(store.unsaved)
        }
    }

    @Test
    fun aChangeIsKeptWhileALinkIsBeingRefreshed() = phone {
        on { store.refresh(2) {} }
        repeat(100) { if ("refresh" !in server.asked) delay(10) }
        assertTrue("refresh" in server.asked)
        server.away = true
        on { store.save(event("Lunch", 13)) }
        repeat(100) { if (files.changes?.contains("Lunch") != true) delay(10) }
        assertTrue(files.changes!!.contains("Lunch"))
        settle()
        // Shown as the event it is, so changing it doesn't make another.
        val lunch = event("Lunch")
        act { save(lunch.copy(title = "Brunch"), lunch) }
        assertEquals(listOf("Brunch"), titles())
        server.away = false
        server.refreshed.complete(Unit)
        back()
        assertEquals(listOf("Brunch"), server.now.events.map { it.json.str("title") })
    }

    /** The form comes back after the app was closed, on what the event was called before the server named it. */
    @Test
    fun aFormFromBeforeTheServersIdChangesTheSameEvent() = phone {
        server.away = true
        act { save(event("Lunch", 13)) }
        act { save(event("Gym", 7).copy(repeat = Repeat.Weekly)) }
        val lunch = event("Lunch")
        val gym = event("Gym")
        back()
        start()
        act { save(lunch.copy(title = "Brunch"), lunch) }
        act { save(gym.copy(title = "Yoga"), gym) }
        assertEquals(listOf("Brunch", "Yoga"), server.now.events.map { it.json.str("title") })
    }

    @Test
    fun longerThanTheServerTakesIsSaidAtOnce() = phone {
        act { save(event("Year out", 13).let { it.copy(end = it.end.plusDays(400)) }) }
        assertTrue(store.unsaved!!.startsWith("That's too long"))
        assertEquals(0, server.now.events.size)
    }

    @Test
    fun tooLongIsSaidAtOnce() = phone {
        server.away = true
        act { save(event("x".repeat(301), 13)) }
        assertEquals("The title is too long: up to 300 characters.", store.unsaved)
        assertEquals(emptyList<String>(), titles())
        assertEquals(0, store.waiting)
    }

    @Test
    fun lockedItForgetsAndOpensAgainOnWhatWasKept() = phone {
        server.away = true
        act { save(event("Lunch", 13)) }
        on { store.reset() }
        assertEquals(0, store.waiting)
        assertEquals(emptyList<String>(), titles())
        act { open(day, 0) }
        assertEquals(listOf("Lunch"), titles())
        assertEquals(1, store.waiting)
    }

    /** Beyond the years kept, the server says what there is. */
    @Test
    fun furtherOffComesFromTheServer() = phone {
        server.asked.clear()
        act { near(day.plusYears(8)) }
        assertTrue("occurrences" in server.asked)
        server.asked.clear()
        act { near(day.plusYears(2)) }
        assertTrue("occurrences" !in server.asked)
    }

    @Test
    fun aServerFromBeforeCopiesIsUsedDirectly() = runBlocking {
        val old = object : CalendarServer by server {
            override suspend fun copy(from: LocalDate, to: LocalDate, have: String?) = null
            override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?) = server.sendEvent(e.title, CalendarJson.eventJson(e, calendarTint))
        }
        phone {
            val scope = CoroutineScope(SupervisorJob() + pool)
            files.copy = null
            on { store = CalendarStore(OfflineCalendar(old, files, today = { day }, home = { lisbon }), scope).also { it.open(day, 0) } }
            settle()
            act { save(event("Lunch", 13)) }
            assertEquals(listOf("Lunch"), titles())
            assertEquals(LedgerSync.Synced, store.sync)
            assertEquals(0, store.waiting)
            scope.cancel()
        }
    }
}
