package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.MemoryLongNotesFiles
import com.alayshoo.nuo.server.MemoryLongNotesServer
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.OfflineLongNotes
import com.alayshoo.nuo.server.SealedLongNotes
import com.alayshoo.nuo.server.Unreachable
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Long notes kept here and synced: nothing written is lost, whatever happens between two devices and a server. */
class LongNotesTest {
    private val server = MemoryLongNotesServer()

    private inner class Device(val files: MemoryLongNotesFiles = MemoryLongNotesFiles()) {
        var notes = OfflineLongNotes(server, files)
        fun all() = runBlocking { notes.notes().orEmpty() }
        fun texts() = all().also { l -> assertEquals("each once", l.size, l.map { it.name }.toSet().size) }.associate { it.name to it.body }
        fun one(name: String) = all().single { it.name == name }
        fun write(name: String, body: String, folder: String = "") = runBlocking { notes.save(LongNote(LongNote.newKey(), name, folder, body), null) }
        fun edit(name: String, body: String) = one(name).let { runBlocking { notes.save(it.copy(body = body), it) } }
        fun sync() = runBlocking { notes.sync() }
        fun away() = assertTrue(runCatching { sync() }.exceptionOrNull() is Unreachable)
        fun again() { notes = OfflineLongNotes(server, files) }
    }

    private fun there() = server.docs.values.associate { it.note.name to it.note.body }

    @Test fun aNoteGoesFromOneDeviceToTheOther() {
        val a = Device(); val b = Device()
        a.write("Plan", "one", "Work")
        a.edit("Plan", "two")
        a.sync(); b.sync()
        assertEquals("Work", b.one("Plan").folder)
        assertEquals("two", b.one("Plan").body)
        assertEquals(0, a.notes.waiting)
        val at = server.rev
        a.sync()
        assertEquals("nothing is sent again", at, server.rev)
        b.edit("Plan", "three"); b.sync(); a.sync()
        assertEquals("three", a.one("Plan").body)
        runBlocking { a.notes.delete(a.one("Plan").key) }
        a.sync(); b.sync()
        assertTrue(b.all().isEmpty())
    }

    @Test fun whatIsWrittenAwayFromTheServerIsKeptAndSentOnce() {
        val a = Device()
        server.away = true
        a.write("Plan", "one"); a.away(); a.again()
        assertEquals(mapOf("Plan" to "one"), a.texts())
        server.away = false; server.deaf = true
        // Made there, but the answer never came.
        a.away()
        a.edit("Plan", "one and two"); a.away()
        server.deaf = false
        a.sync()
        assertEquals(mapOf("Plan" to "one and two"), there())
        // Its answer lost and then changed on another device too: both are kept.
        val b = Device(); val c = Device()
        b.write("List", "eggs"); server.deaf = true; b.away(); server.deaf = false
        c.sync(); c.edit("List", "eggs, milk"); c.sync()
        b.edit("List", "eggs, bread"); b.sync()
        assertEquals(mapOf("Plan" to "one and two", "List" to "eggs, bread", "List (other version)" to "eggs, milk"), b.texts())
    }

    @Test fun textChangedOnBothIsKeptTwice() {
        val a = Device(); val b = Device()
        a.write("Plan", "start"); a.sync(); b.sync()
        a.edit("Plan", "from a"); b.edit("Plan", "from b")
        a.sync(); b.sync(); a.sync()
        val both = mapOf("Plan" to "from b", "Plan (other version)" to "from a")
        assertEquals(both, a.texts())
        assertEquals(both, b.texts())
    }

    /** What syncs in under a page being written on isn't written over: the page says what it started from. */
    @Test fun aPageOpenWhileItsNoteChangesKeepsBoth() {
        val a = Device(); val b = Device()
        a.write("Plan", "start"); a.sync(); b.sync()
        val page = a.one("Plan")
        b.edit("Plan", "from b"); b.sync(); a.sync()
        runBlocking { a.notes.save(page.copy(body = "from the page"), page) }
        assertEquals(mapOf("Plan" to "from the page", "Plan (other version)" to "from b"), a.texts())
        // Only moved, it has nothing to say about the text.
        val now = a.one("Plan")
        b.sync(); b.edit("Plan", "again from b"); a.sync(); b.sync(); a.sync()
        runBlocking { a.notes.save(now.copy(folder = "Work"), now) }
        assertEquals("Work", a.one("Plan").folder)
        assertEquals("again from b", a.one("Plan").body)
    }

    @Test fun aNoteDeletedThereButChangedHereComesBack() {
        val a = Device(); val b = Device()
        a.write("Plan", "start"); a.sync(); b.sync()
        a.edit("Plan", "more")
        runBlocking { b.notes.delete(b.one("Plan").key) }; b.sync()
        a.sync(); b.sync()
        assertEquals(mapOf("Plan" to "more"), b.texts())
        assertEquals(mapOf("Plan" to "more"), there())
    }

    @Test fun aServerSetUpAgainOrRestoredIsGivenWhatItLost() {
        val a = Device(); val b = Device()
        a.write("Old", "old"); a.sync()
        val backup = server.docs.values.map { MemoryLongNotesServer.Doc(it.id, it.key, it.note, it.rev) }
        val rev = server.rev
        a.edit("Old", "newer"); a.write("New", "new"); a.sync(); b.sync()
        // Restored from before both changes.
        server.docs.clear(); backup.forEach { server.docs[it.id] = it }; server.rev = rev
        a.sync(); b.sync(); a.sync()
        val all = mutableMapOf("Old" to "newer", "New" to "new")
        assertEquals(all, there()); assertEquals(2, server.docs.size); assertEquals(all, a.texts()); assertEquals(all, b.texts())
        b.edit("New", "changed away")
        // Set up from nothing: both devices have them all, and they're made once.
        server.docs.clear(); server.rev = 0; server.epoch = "epoch-two-0123456789"
        a.sync(); b.sync(); a.sync()
        all["New"] = "changed away"
        assertEquals(all, there()); assertEquals(2, server.docs.size); assertEquals(all, a.texts()); assertEquals(all, b.texts())
    }

    @Test fun picturesGoWithTheirNoteAndAreFetchedWhenAskedFor() {
        val a = Device(); val b = Device()
        val cat = ByteArray(5_000) { it.toByte() }
        runBlocking {
            val hash = a.notes.addFile(cat)
            a.notes.save(LongNote(LongNote.newKey(), "Cats", body = "![](attachments/cat.png)", files = listOf(NoteFile("attachments/cat.png", hash))), null)
            a.sync(); b.sync()
            assertTrue(b.files.files.isEmpty())
            assertArrayEquals(cat, b.notes.file(b.one("Cats").files.single().hash))
            server.away = true
            assertArrayEquals("kept once fetched", cat, b.notes.file(hash))
            // One that no note has any more goes the next time it opens.
            server.away = false
            b.notes.delete(b.one("Cats").key); b.sync(); b.again(); b.all()
            assertTrue(b.files.files.isEmpty())
        }
    }

    @Test fun onTheDiskNothingCanBeReadWithoutTheKey() = runBlocking {
        val dir = Files.createTempDirectory("long").toFile()
        val key = ByteArray(32) { 7 }
        fun open(k: ByteArray) = OfflineLongNotes(server, SealedLongNotes(File(dir, "n"), ::DiskFile) { it(k) })
        val picture = "a picture of a cat".toByteArray()
        open(key).run {
            val hash = addFile(picture)
            save(LongNote(LongNote.newKey(), "Secret plan", "Hidden", "the words", listOf(NoteFile("cat.png", hash))), null)
            sync()
        }
        val written = dir.walk().filter { it.isFile }.toList()
        assertEquals(3, written.size)
        val hash = com.alayshoo.nuo.server.sha256(picture)
        for (f in written) {
            val text = f.readBytes().toString(Charsets.ISO_8859_1) + f.name
            for (word in listOf("Secret", "Hidden", "words", "picture", hash)) assertFalse("$word in ${f.name}", word in text)
        }
        open(key).run {
            assertEquals("the words", notes()!!.single().body)
            server.away = true
            assertArrayEquals(picture, file(hash))
            server.away = false
        }
        // A damaged one is fetched again.
        File(dir, "n/notes").listFiles()!!.single().writeBytes(ByteArray(50))
        open(key).run { sync(); assertEquals("the words", notes()!!.single().body) }
        assertNull("another key opens nothing", open(ByteArray(32)).notes())
        SealedLongNotes(File(dir, "n"), ::DiskFile) { it(key) }.clear()
        assertTrue(dir.walk().none { it.isFile })
    }
}
