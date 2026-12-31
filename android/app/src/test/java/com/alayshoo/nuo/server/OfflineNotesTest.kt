package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteItem
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NoteTint
import com.alayshoo.nuo.ui.parcels.untracked
import com.alayshoo.nuo.ui.parcels.tracking
import com.alayshoo.nuo.ui.notes.changedSince
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.util.concurrent.Executors

/** Notes with the server away: what the phone shows, and what it sends once it's back. */
class OfflineNotesTest {
    private val at = LocalDateTime.of(2027, 3, 1, 9, 0)
    private fun note(id: Long, title: String, vararg items: String) = Note(id, title, items = items.map { NoteItem(it) }, edited = at)

    @Test
    fun keptHereThenSentInOrder() = runBlocking {
        val server = MemoryNotesServer(listOf(note(1, "Groceries", "Eggs")))
        val files = MemoryNotesFiles()
        val notes = OfflineNotes(server, files)
        notes.sync()
        server.away = true
        val first = notes.notes()!!.single()
        notes.change(first, first.copy(items = first.items.map { it.copy(done = true) }, tint = NoteTint.Sage))
        notes.create(note(-5, "Porto").copy(events = listOf(7)))
        val made = notes.notes()!!.first { it.id == -5L }
        notes.change(made, made.copy(body = "Bridge at sunset"))
        // Away, it's all on the phone, and kept there.
        assertEquals(3, notes.waiting)
        assertEquals(3, files.changes!!.list.size)
        assertTrue(notes.notes()!!.single { it.id == 1L }.items.single().done)
        assertEquals("Bridge at sunset", notes.notes()!!.single { it.id == -5L }.body)
        // A new start reads it back.
        val again = OfflineNotes(server, files)
        assertEquals(2, again.notes()!!.size)
        assertEquals(3, again.waiting)

        server.away = false
        again.sync()
        assertEquals(0, again.waiting)
        val there = server.notes()
        assertEquals(setOf("Groceries", "Porto"), there.map { it.str("title") }.toSet())
        assertEquals("Bridge at sunset", there.single { it.str("title") == "Porto" }.str("body"))
        assertEquals("sage", there.single { it.str("title") == "Groceries" }.str("tint"))
        // The note made here keeps the id the app knows it by.
        val porto = again.notes()!!.single { it.title == "Porto" }
        assertEquals(-5L, porto.id)
        assertEquals(listOf(7L), porto.events)
        assertEquals(-5L, again.shown(there.single { it.str("title") == "Porto" }.long("id")))
    }

    @Test
    fun aParcelIsTrackedAndStoppedWithTheServerAway() = runBlocking {
        val server = MemoryNotesServer(listOf(note(1, "Shoes"), note(2, "Keys").copy(pinned = true)))
        val notes = OfflineNotes(server, MemoryNotesFiles())
        notes.sync()
        server.away = true
        suspend fun now(id: Long) = notes.notes()!!.single { it.id == id }
        val p = com.alayshoo.nuo.ui.parcels.Parcel("RR123456785PT", stage = "in_transit", checkedAt = 5)
        for (id in listOf(1L, 2L)) now(id).let { notes.change(it, it.tracking(p)) }
        assertTrue(now(1).pinned && now(2).pinned)
        assertEquals("in_transit", now(1).parcel?.stage)
        // Unpinned by hand while it's tracked: that's how it stays.
        now(2).let { notes.change(it, it.copy(pinned = false)) }
        assertNull(now(2).parcel?.wasPinned)
        // Not pinned again by a postcode, nor by the archive and back.
        now(2).let { notes.change(it, it.tracking(it.parcel!!.copy(details = mapOf("postcode" to "1000-001")))) }
        now(2).let { notes.change(it, it.copy(shelf = NoteShelf.Archive)) }
        now(2).let { notes.change(it, it.copy(shelf = NoteShelf.Notes)) }
        assertEquals(false, now(2).pinned)
        // Into the bin and back, it's pinned for its parcel again.
        now(1).let { notes.change(it, it.copy(shelf = NoteShelf.Trash, pinned = false)) }
        assertEquals(false, now(1).pinned)
        now(1).let { notes.change(it, it.copy(shelf = NoteShelf.Notes)) }
        assertTrue(now(1).pinned)
        for (id in listOf(1L, 2L)) now(id).let { notes.change(it, it.untracked()) }
        for (id in listOf(1L, 2L)) { assertEquals(false, now(id).pinned); assertNull(now(id).parcel) }
        server.away = false
        notes.sync()
        for (id in listOf(1L, 2L)) { assertEquals(false, now(id).pinned); assertNull(now(id).parcel) }
    }

    @Test
    fun theServerIsSentOnlyWhatToFollow() {
        val p = com.alayshoo.nuo.ui.parcels.Parcel(
            "RR123456785PT", carrierName = "CTT", details = mapOf("postcode" to "1000-001"), stage = "in_transit", checkedAt = 5,
            expected = java.time.LocalDate.of(2027, 3, 4), events = listOf(com.alayshoo.nuo.ui.parcels.ParcelEvent("2027-03-01T08:00:00Z", "Accepted", "Madrid")),
        )
        val was = note(1, "Shoes")
        val patch = NotesJson.patch(was, was.tracking(p))
        assertEquals(
            """{"pinned":true,"parcel":{"number":"RR123456785PT","carrier_name":"CTT","details":{"postcode":"1000-001"},"was_pinned":false}}""",
            NotesJson.sent(patch).toString(),
        )
        assertEquals(p.copy(wasPinned = false), NotesJson.parcel(patch["parcel"] as kotlinx.serialization.json.JsonObject))
        // News from the carrier isn't a change to send; stopping is.
        val tracked = was.tracking(p)
        assertTrue(NotesJson.patch(tracked, tracked.copy(parcel = tracked.parcel!!.copy(stage = "delivered"))).isEmpty())
        assertEquals("""{"parcel":null}""", NotesJson.patch(tracked, tracked.untracked()).toString())
    }

    @Test
    fun aNoteSentTwiceIsMadeOnce() = runBlocking {
        val server = MemoryNotesServer()
        val files = MemoryNotesFiles()
        val notes = OfflineNotes(server, files)
        notes.create(note(-1, "Once"))
        // The answer lost on its way: the change is still unsent, and goes again.
        val lost = object : NotesServer by server {
            var first = true
            override suspend fun create(key: String, body: JsonObject): Long {
                val id = server.create(key, body)
                if (first) { first = false; throw Unreachable(java.io.IOException("dropped")) }
                return id
            }
        }
        val flaky = OfflineNotes(lost, files)
        runCatching { flaky.sync() }
        assertEquals(1, flaky.waiting)
        flaky.sync()
        assertEquals(1, server.notes().size)
    }

    @Test
    fun refusedIsDroppedWithWhatFollowedIt() = runBlocking {
        val server = MemoryNotesServer(listOf(note(1, "Gone elsewhere")))
        val notes = OfflineNotes(server, MemoryNotesFiles(), describe = { "That note isn't on the server any more." })
        notes.sync()
        val n = notes.notes()!!.single()
        notes.change(n, n.copy(title = "Edited here"))
        // Deleted from another phone meanwhile.
        server.delete(1)
        notes.create(note(-2, "Fine"))
        notes.sync()
        assertEquals(listOf("“Edited here”: That note isn't on the server any more."), notes.refused)
        assertEquals(listOf("Fine"), notes.notes()!!.map { it.title })
        // Deleting what's gone already is what was asked.
        notes.delete(notes.notes()!!.single())
        server.delete(server.notes().single().long("id"))
        notes.sync()
        assertEquals(1, notes.refused.size)
        notes.refusedRead(1)
        assertTrue(notes.refused.isEmpty())
    }

    @Test
    fun onlyWhatChangedIsSent() = runBlocking {
        val sent = mutableListOf<JsonObject>()
        val server = MemoryNotesServer(listOf(note(1, "Shared", "A")))
        val watching = object : NotesServer by server {
            override suspend fun change(id: Long, patch: JsonObject) { sent += patch; server.change(id, patch) }
        }
        val notes = OfflineNotes(watching, MemoryNotesFiles())
        notes.sync()
        val n = notes.notes()!!.single()
        notes.change(n, n.copy(pinned = true))
        // Changed on the server meanwhile: the title stays.
        server.change(1, JsonObject(mapOf("title" to JsonPrimitive("Renamed there"))))
        notes.sync()
        assertEquals(listOf(setOf("pinned")), sent.map { it.keys })
        val now = notes.notes()!!.single()
        assertEquals("Renamed there", now.title)
        assertTrue(now.pinned)
        // Into the bin, unpinned at once, as the server does.
        notes.change(now, now.copy(shelf = NoteShelf.Trash))
        assertFalse(notes.notes()!!.single().pinned)
    }

    @Test
    fun wordsAreSentWithWhatTheyWere() = runBlocking {
        val sent = mutableListOf<JsonObject>()
        var old = false
        val server = MemoryNotesServer(listOf(note(1, "Trip")))
        val watching = object : NotesServer by server {
            override suspend fun change(id: Long, patch: JsonObject) {
                if (old && "was" in patch) throw ServerError(422, "invalid_note", "Failed to deserialize: unknown field `was`, expected one of `title`")
                sent += patch
                server.change(id, patch)
            }
        }
        val notes = OfflineNotes(watching, MemoryNotesFiles())
        notes.sync()
        val n = notes.notes()!!.single()
        notes.change(n, n.copy(body = "First", tint = NoteTint.Sage))
        val then = notes.notes()!!.single()
        notes.change(then, then.copy(body = "Second"))
        notes.sync()
        // Each says what it replaced, so the second isn't taken for a clash with the first.
        assertEquals(listOf("""{"body":""}""", """{"body":"First"}"""), sent.map { it["was"].toString() })
        assertFalse("was" in server.notes().single())
        // A server from before that still gets the change.
        old = true
        val now = notes.notes()!!.single()
        notes.change(now, now.copy(title = "Porto"))
        notes.sync()
        assertEquals("""{"title":"Porto"}""", sent.last().toString())
        assertTrue(notes.refused.isEmpty())
    }

    @Test
    fun wordsWrittenOnAPageSayWhatThePageHadNotWhatSyncedInUnderIt() {
        val opened = note(1, "Groceries", "Eggs").copy(body = "A")
        // The phone wrote more while the page was open, and it has synced in here.
        val here = opened.copy(body = "A, and more", items = opened.items + NoteItem("Milk"))
        val page = opened.copy(body = "A!")
        val patch = NotesJson.patch(here, page.changedSince(opened, onto = here), base = opened)
        assertEquals("""{"body":"A!","was":{"body":"A"}}""", patch.toString())
    }

    @Test
    fun linksToEventsMadeOfflineAreSentWithTheirIds() = runBlocking {
        val server = MemoryNotesServer()
        val notes = OfflineNotes(server, MemoryNotesFiles(), eventId = { if (it == -9L) 42L else it })
        notes.create(note(-1, "Trip").copy(events = listOf(-9, 3)))
        notes.sync()
        assertEquals("[42,3]", server.notes().single()["events"].toString())
    }

    @Test
    fun closingTheEditorKeepsWhatSyncedInMeanwhile() {
        val opened = note(1, "Groceries", "Eggs")
        // Nuo added milk while it was open; the user only coloured it.
        val now = opened.copy(items = opened.items + NoteItem("Milk"))
        val closed = opened.copy(tint = NoteTint.Sage)
        val kept = closed.changedSince(opened, onto = now)
        assertEquals(listOf("Eggs", "Milk"), kept.items.map { it.text })
        assertEquals(NoteTint.Sage, kept.tint)
        // Nothing changed: the note as it is now.
        assertEquals(now, opened.changedSince(opened, onto = now))
    }

    @Test
    fun aNoteWaitsForTheEventItLinksToThenGoesWithout() = runBlocking {
        val server = MemoryNotesServer()
        var named = emptyMap<Long, Long>()
        var calendarWaiting = true
        val notes = OfflineNotes(server, MemoryNotesFiles(), eventId = { named[it] ?: it }, eventsWaiting = { calendarWaiting })
        notes.create(note(-1, "Trip").copy(events = listOf(-9, 3)))
        notes.create(note(-2, "After"))
        // The calendar hasn't sent the event yet: the note waits, and what follows it.
        notes.sync()
        assertTrue(notes.heldBack)
        assertEquals(2, notes.waiting)
        assertTrue(server.notes().isEmpty())
        // Sent, the note goes with the server's id for it.
        named = mapOf(-9L to 42L)
        notes.sync()
        assertFalse(notes.heldBack)
        assertEquals("[42,3]", server.notes().first { it.str("title") == "Trip" }["events"].toString())
        // An event the calendar never sent, with nothing more to send: the link is left out.
        notes.create(note(-3, "Lost").copy(events = listOf(-11)))
        calendarWaiting = false
        notes.sync()
        assertEquals("[]", server.notes().first { it.str("title") == "Lost" }["events"].toString())
    }

    @Test
    fun storeShowsKeepsAndSends() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val server = MemoryNotesServer(listOf(note(1, "Groceries", "Eggs", "Milk")))
        val shown = mutableListOf<List<Note>>()
        val store = NotesStore(OfflineNotes(server, MemoryNotesFiles()), scope, onShown = { shown += it }, sendAfterMs = 50)
        suspend fun settle(until: () -> Boolean) { repeat(100) { delay(10); if (withContext(pool) { until() }) return } }
        withContext(pool) { store.open() }
        settle { store.loaded && store.sync == LedgerSync.Synced }
        val lineIds = withContext(pool) {
            assertEquals(1, store.notes.size)
            store.notes.single().items.map { it.id }
        }
        withContext(pool) {
            val id = store.newId()
            assertTrue(id < 0)
            store.save(note(id, "New one"))
            val g = store.notes.single { it.id == 1L }
            store.save(g.copy(items = g.items.map { if (it.text == "Eggs") it.copy(done = true) else it }))
        }
        settle { server.notesNow().size == 2 && store.waiting == 0 && store.sync == LedgerSync.Synced }
        withContext(pool) {
            assertEquals(2, store.notes.size)
            // Lines keep the ids they had, so nothing moves on screen.
            assertEquals(lineIds, store.notes.single { it.id == 1L }.items.map { it.id })
            assertTrue(shown.isNotEmpty())
            store.emptyBin()
            store.delete(1)
        }
        settle { server.notesNow().size == 1 }
        assertEquals(listOf("New one"), server.notesNow().map { it.str("title") })
        withContext(pool) {
            store.reset()
            assertTrue(store.notes.isEmpty())
            assertFalse(store.loaded)
        }
        scope.cancel()
        pool.close()
    }

    @Test
    fun aChangeNotKeptDoesntStayShownWhenWhatIsKeptCantBeRead() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val memory = MemoryNotesFiles()
        var held = true
        val files = object : NotesFiles by memory {
            override suspend fun changes(): NoteChanges? = if (held) throw java.io.IOException("held") else memory.changes()
        }
        val store = NotesStore(OfflineNotes(MemoryNotesServer(), files), scope, sendAfterMs = 60_000)
        withContext(pool) { store.open() }
        val answers = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        val n = note(-1, "Written")
        suspend fun save() = withContext(pool) { store.save(n) { answers.add(it) } }.let { withContext(kotlinx.coroutines.Dispatchers.IO) { answers.poll(5, java.util.concurrent.TimeUnit.SECONDS) } }
        assertEquals(false, save())
        withContext(pool) { assertTrue(store.notes.isEmpty()) }
        // So the same note saved again is a change still to be kept.
        held = false
        assertEquals(true, save())
        assertEquals(1, memory.changes!!.list.size)
        scope.cancel(); pool.close()
    }

    @Test
    fun storeSaysWhyItCouldNotSync() = runBlocking {
        val pool = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + pool)
        val server = MemoryNotesServer().apply { away = true }
        val store = NotesStore(OfflineNotes(server, MemoryNotesFiles(), describe = { "Away." }), scope, describe = { "Away." }, sendAfterMs = 20)
        suspend fun settle(until: () -> Boolean) { repeat(100) { delay(10); if (withContext(pool) { until() }) return } }
        withContext(pool) { store.open() }
        settle { store.sync == LedgerSync.Failed }
        withContext(pool) { store.save(note(store.newId(), "Offline")) }
        settle { store.sync == LedgerSync.Failed && store.syncProblem?.contains("1 change") == true }
        withContext(pool) {
            assertNotNull(store.syncProblem)
            assertEquals(listOf("Offline"), store.notes.map { it.title })
            server.away = false
            store.reconnected()
        }
        settle { store.sync == LedgerSync.Synced }
        assertEquals(1, server.notesNow().size)
        withContext(pool) { assertNull(store.syncProblem) }
        scope.cancel()
        pool.close()
    }

    private fun MemoryNotesServer.notesNow() = runBlocking { notes() }
}
