package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.LongNote
import com.alayshoo.nuo.server.LongNotesStore
import com.alayshoo.nuo.server.MemoryLongNotesFiles
import com.alayshoo.nuo.server.MemoryLongNotesServer
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.OfflineLongNotes
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A shared note and its file, changed from both sides. */
class SharedFolderTest {
    private val dir = Files.createTempDirectory("shared").toFile()
    private val root = File(dir, "Nuo notes")
    private val store = LongNotesStore(OfflineLongNotes(MemoryLongNotesServer(), MemoryLongNotesFiles()), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)).apply { open() }
    private var state: JsonObject? = null
    private fun folder() = SharedFolder(root, store, CoroutineScope(Dispatchers.Unconfined), { state }, { state = it })
    private var shared = folder()

    private fun look(times: Int = 1) = runBlocking { repeat(times) { shared.pass() } }
    private fun add(name: String, body: String, folder: String = "", files: List<NoteFile> = emptyList()): String =
        LongNote.newKey().also { store.save(LongNote(it, name, folder, body, files), null) }
    private fun note(key: String) = store.notes.single { it.key == key }
    private fun edit(key: String, what: (LongNote) -> LongNote) = store.save(what(note(key)))
    private fun share(key: String) = runBlocking { shared.share(key) }
    private fun files() = root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toSortedSet().toList()
    private fun picture(text: String) = runBlocking { store.addFile(text.toByteArray())!! }

    @Test fun nothingIsPutThereUntilANoteIsShared() {
        root.mkdirs(); File(root, "mine.md").writeText("mine")
        add("Plan", "one"); look(3)
        assertEquals(1, store.notes.size); assertEquals(listOf("mine.md"), files())
    }

    @Test fun aChangeOnEitherSideReachesTheOther() {
        val k = add("Plan: a?", "one", "Work/Ideas"); share(k)
        val f = File(root, "Work/Ideas/Plan- a-.md")
        assertEquals("one", f.readText()); assertEquals(f, shared.paths[k])
        edit(k) { it.copy(body = "two") }; look()
        assertEquals("two", f.readText())
        f.writeText("three"); look()
        assertEquals("three", note(k).body); assertEquals("Plan: a?", note(k).name)
        // It goes on after a restart, with what changed meanwhile.
        shared = folder(); f.writeText("\uFEFFfour\r\nlines"); look()
        assertEquals("four\nlines", note(k).body)
        edit(k) { it.copy(body = "five\nlines") }; look()
        assertEquals("its own line breaks stay", "five\r\nlines", f.readText())
        look(3)
        assertEquals(1, store.notes.size)
    }

    @Test fun changedOnBothSidesBothAreKept() {
        val k = add("Plan", "one"); share(k)
        edit(k) { it.copy(body = "from nuo") }; File(root, "Plan.md").writeText("from the file"); look()
        assertEquals("from nuo", note(k).body); assertEquals("from nuo", File(root, "Plan.md").readText())
        assertEquals("from the file", store.notes.single { it.name == "Plan (other version)" }.body)
        assertNotNull(shared.notice)
    }

    @Test fun picturesStandBesideTheNoteAndMoveWithIt() {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        val k = add("Cats", "![](attachments/cat.png)", "A", listOf(cat)); share(k)
        assertEquals(listOf("A/Cats.md", "A/attachments/cat.png"), files())
        edit(k) { it.copy(folder = "B", name = "My cats") }; look()
        assertEquals(listOf("B/My cats.md", "B/attachments/cat.png"), files())
        assertFalse(File(root, "A").exists())
        // Drawn on in another app.
        File(root, "B/attachments/cat.png").writeText("a better cat"); look()
        assertEquals("a better cat", runBlocking { store.file(note(k).files.single().hash)!!.decodeToString() })
        // One added there, and one no longer shown.
        File(root, "B/dog.png").writeText("dog"); File(root, "B/My cats.md").writeText("![](dog.png) ![](../../secret.png)"); File(dir, "secret.png").writeText("secret"); look()
        assertEquals(listOf("dog.png"), note(k).files.map { it.name })
        assertEquals(listOf("B/My cats.md", "B/dog.png"), files())
    }

    @Test fun aFileDeletedLeavesTheNoteAndOneMovedTakesItAlong() {
        val a = add("A", "text of a"); val b = add("B", "text of b"); share(a); share(b)
        File(root, "A.md").delete(); look()
        assertTrue("away for a moment isn't deleted", a in shared.paths); look()
        assertNull(shared.paths[a]); assertEquals("text of a", note(a).body)
        File(root, "Sub").mkdirs(); File(root, "B.md").renameTo(File(root, "Sub/New name.md")); look(3)
        assertEquals("Sub" to "New name", note(b).let { it.folder to it.name })
        assertEquals(2, store.notes.size)
        // The whole folder away, as on a drive taken out: nothing is thought deleted.
        root.renameTo(File(dir, "away")); look(3)
        assertNotNull(shared.problem); assertNotNull(shared.paths[b])
        File(dir, "away").renameTo(root); look()
        assertNull(shared.problem)
    }

    @Test fun stoppingBinningAndRemovingTakeOnlyTheFile() {
        val a = add("A", "a"); val b = add("B", "b"); val c = add("C", "c"); listOf(a, b, c).forEach(::share)
        runBlocking { shared.unshare(a) }
        assertEquals(listOf("B.md", "C.md"), files()); assertEquals("a", note(a).body)
        edit(b) { it.copy(trashed = true) }; look()
        assertEquals(listOf("C.md"), files())
        File(root, "mine.txt").writeText("not Nuo's")
        runBlocking { shared.clear() }
        assertEquals(listOf("mine.txt"), files())
    }

    @Test fun aNewFileBecomesASharedNote() {
        val k = add("A", "a"); share(k)
        File(root, "Trips").mkdirs(); File(root, "Trips/Porto.md").writeText("# Porto"); File(root, ".obsidian").mkdirs(); File(root, ".obsidian/x.md").writeText("no")
        File(root, "binary.md").writeBytes(byteArrayOf(-1, -2, 0)); look(3)
        val n = store.notes.single { it.name == "Porto" }
        assertEquals("Trips" to "# Porto", n.folder to n.body); assertNotNull(shared.paths[n.key]); assertEquals(2, store.notes.size)
        assertEquals("what isn't text is left alone", 3, File(root, "binary.md").length().toInt())
        // Paired again, the files left there are the same notes.
        state = null; shared = folder(); share(k)
        look(3)
        assertEquals(2, store.notes.size); assertNotNull(shared.paths[n.key])
    }

    @Test fun namesAreOnesWindowsTakes() {
        for ((name, safe) in listOf("CON" to "_CON", "nul.txt" to "_nul.txt", "a/b\\c" to "a-b-c", "end. ." to "end", "..." to "Untitled", ".hidden" to "hidden")) assertEquals(safe, NoteFiles.safe(name))
        val a = add("Plan", "one"); val b = add("plan", "two"); share(a); share(b)
        assertEquals(listOf("Plan.md", "plan (2).md"), files())
    }

    @Test fun exportingWritesPlainFilesAndChangesNoneThere() = runBlocking {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        add("Cats", "![](attachments/cat.png)", "A", listOf(cat, NoteFile("unused.png", cat.hash))); add("Plain", "words", "A/B"); add("Lost", "![](x.png)", "", listOf(NoteFile("x.png", "0".repeat(64))))
        val out = File(dir, "out").apply { mkdirs() }
        val all = NoteFiles.export(store.notes, out, "Nuo notes", store::file)
        fun under(f: File) = f.walk().filter { it.isFile }.map { it.relativeTo(f).invariantSeparatorsPath }.sorted().toList()
        assertEquals(listOf("A/B/Plain.md", "A/Cats.md", "A/attachments/cat.png", "Lost.md"), under(all.to)); assertEquals(listOf("Lost: x.png"), all.missing)
        assertEquals("Nuo notes (2)", NoteFiles.export(store.notes, out, "Nuo notes", store::file).to.name)
        val plain = store.notes.single { it.name == "Plain" }
        assertEquals(listOf("Plain.md", "Plain (2).md"), List(2) { NoteFiles.export(listOf(plain), out, "Plain", store::file).to.name })
        assertEquals(listOf("Cats.md", "attachments/cat.png"), under(NoteFiles.export(store.notes.filter { it.name == "Cats" }, out, "Cats", store::file).to))
    }
}
