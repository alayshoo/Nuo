package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.MemoryDocsFiles
import com.alayshoo.nuo.server.MemoryDocsServer
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.OfflineDocs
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
    private val root = File(dir, "Nuo docs")
    private val store = DocsStore(OfflineDocs(MemoryDocsServer(), MemoryDocsFiles()), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)).apply { open() }
    private var state: JsonObject? = null
    private fun folder() = SharedFolder(root, store, CoroutineScope(Dispatchers.Unconfined), { state }, { state = it })
    private var shared = folder()

    private fun look(times: Int = 1) = runBlocking { repeat(times) { shared.pass() } }
    private fun add(name: String, body: String, folder: String = "", files: List<NoteFile> = emptyList()): String =
        Doc.newKey().also { store.save(Doc(it, name, folder, body, files), null) }
    private fun note(key: String) = store.notes.single { it.key == key }
    private fun edit(key: String, what: (Doc) -> Doc) = store.save(what(note(key)))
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
        // One added there, and one not shown for now, which stays the doc's until it's changed in Nuo without it.
        File(root, "B/dog.png").writeText("dog"); File(root, "B/My cats.md").writeText("![](dog.png) ![](../../secret.png)"); File(dir, "secret.png").writeText("secret"); look()
        assertEquals(listOf("attachments/cat.png", "dog.png"), note(k).files.map { it.name })
        assertEquals(listOf("B/My cats.md", "B/attachments/cat.png", "B/dog.png"), files())
        edit(k) { it.copy(files = it.files.drop(1)) }; look()
        assertEquals(listOf("B/My cats.md", "B/dog.png"), files())
        // What was there before Nuo is never deleted by it, but moves with its doc.
        edit(k) { it.copy(folder = "C") }; look()
        assertEquals(listOf("C/My cats.md", "C/dog.png"), files())
    }

    @Test fun aPictureCutAndPastedInAnotherAppIsKept() {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        val k = add("Cats", "![](attachments/cat.png)", "", listOf(cat)); share(k)
        val f = File(root, "Cats.md")
        f.writeText("words"); look(3)
        assertEquals(listOf("Cats.md", "attachments/cat.png"), files())
        f.writeText("words ![](attachments/cat.png)"); look(2)
        assertEquals(listOf(cat), note(k).files)
        f.writeText("```\n![](attachments/cat.png)"); look(2)
        assertEquals(listOf(cat), note(k).files)
    }

    @Test fun aPictureOfTheUsersOwnIsNeverDeleted() {
        val k = add("Trip", "words"); share(k)
        File(root, "holiday.jpg").writeText("holiday"); File(root, "Trip.md").writeText("![](holiday.jpg)"); look(2)
        shared = folder()
        edit(k) { it.copy(body = "words", files = emptyList()) }; look(2)
        assertEquals(listOf("Trip.md", "holiday.jpg"), files())
        // Nor once it has moved along with its doc.
        File(root, "Trip.md").writeText("![](holiday.jpg)"); look(2)
        edit(k) { it.copy(folder = "B") }; look()
        assertEquals(listOf("B/Trip.md", "B/holiday.jpg"), files())
        runBlocking { shared.unshare(k) }
        assertEquals(listOf("B/holiday.jpg"), files())
    }

    @Test fun aPictureOfTwoDocsGoesWithTheLast() {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        val a = add("A", "![](attachments/cat.png)", "", listOf(cat)); val b = add("B", "![](attachments/cat.png)", "", listOf(cat)); share(a); share(b)
        runBlocking { shared.unshare(a) }; assertEquals(listOf("B.md", "attachments/cat.png"), files())
        runBlocking { shared.unshare(b) }; assertEquals(emptyList<String>(), files())
    }

    @Test fun aPictureUnlinkedAndDeletedThereDoesNotComeBack() {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        val k = add("Cats", "![](attachments/cat.png)", "", listOf(cat)); share(k)
        File(root, "Cats.md").writeText("words"); File(root, "attachments/cat.png").delete(); look(3)
        assertEquals(listOf("Cats.md"), files()); assertEquals(listOf(cat), note(k).files)
        File(root, "Cats.md").writeText("words ![](attachments/cat.png)"); look(2)
        assertEquals(listOf("Cats.md", "attachments/cat.png"), files())
    }

    @Test fun aPictureChangedHereAndElsewhereIsNotWrittenOver() {
        val k = add("Cats", "![](cat.png)", "", listOf(NoteFile("cat.png", picture("cat")))); share(k)
        File(root, "cat.png").writeText("drawn on here"); edit(k) { it.copy(files = listOf(NoteFile("cat.png", picture("drawn on there")))) }; look(3)
        assertEquals("drawn on here", File(root, "cat.png").readText())
    }

    @Test fun aSharedFolderWhoseOnlyDocIsBinnedIsStillShared() {
        val k = add("A", "a", "Work"); shareFolder("Work")
        edit(k) { it.copy(trashed = true) }; look(2); assertEquals(emptyList<String>(), files())
        edit(k) { it.copy(trashed = false) }; look(2); assertEquals(listOf("Work/A.md"), files())
    }

    @Test fun aPictureThatComesAfterItsLinkIsTaken() {
        val k = add("Trip", "words"); share(k)
        File(root, "Trip.md").writeText("![](late.jpg)"); look(2)
        assertEquals(emptyList<NoteFile>(), note(k).files)
        File(root, "late.jpg").writeText("late"); look()
        assertEquals(listOf("late.jpg"), note(k).files.map { it.name })
    }

    @Test fun anAttachedMarkdownFileIsNotAnotherDoc() {
        val k = add("Plan", "[more](attachments/more.md)", "", listOf(NoteFile("attachments/more.md", picture("more")))); share(k); look(4)
        assertEquals(1, store.notes.size); assertEquals(listOf("Plan.md", "attachments/more.md"), files())
    }

    /** One that can't be read when the app opens isn't one that was deleted. */
    @Test fun docsThatCannotBeReadLeaveTheFolderAlone() {
        val server = MemoryDocsServer(); val kept = MemoryDocsFiles()
        val broken = object : com.alayshoo.nuo.server.DocsFiles by kept { var fails = false; override suspend fun notes() = if (fails) throw java.io.IOException("held") else kept.notes() }
        fun opened() = DocsStore(OfflineDocs(server, broken), CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)).apply { open() }
        val first = opened(); val k = Doc.newKey(); first.save(Doc(k, "A", "Work", "a"), null)
        val one = SharedFolder(root, first, CoroutineScope(Dispatchers.Unconfined), { state }, { state = it })
        runBlocking { one.shareFolder("Work") }
        assertEquals(listOf("Work/A.md"), files())
        broken.fails = true; server.away = true
        val again = opened(); val two = SharedFolder(root, again, CoroutineScope(Dispatchers.Unconfined), { state }, { state = it })
        runBlocking { repeat(3) { two.pass() } }
        assertFalse(again.loaded); assertEquals(listOf("Work/A.md"), files())
        broken.fails = false; server.away = false; again.reload(); runBlocking { repeat(2) { two.pass() } }
        assertTrue(two.covers("Work")); assertNotNull(two.paths[k])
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

    private fun shareFolder(f: String) = runBlocking { shared.shareFolder(f) }
    private fun rename(from: String, to: String) = runBlocking {
        shared.renaming(from, to) { store.saveAll(store.notes.filter { it.folder == from || it.folder.startsWith("$from/") }.map { it.copy(folder = to + it.folder.removePrefix(from)) }) }
    }

    @Test fun theFoldersAreTheAppsOwn() {
        val a = add("A", "a", "Work/House/Roof"); val b = add("B", "b", "Work"); share(a); share(b)
        assertEquals(listOf("Work/B.md", "Work/House/Roof/A.md"), files())
        // Moved, it leaves no empty folder behind.
        edit(a) { it.copy(folder = "Travel") }; look()
        assertEquals(listOf("Travel/A.md", "Work/B.md"), files())
        assertFalse(File(root, "Work/House").exists())
    }

    @Test fun aSharedFolderSharesWhatIsPutInItAndNoMoreThanThat() {
        val a = add("A", "a", "Work"); add("B", "b", "Work/House"); add("Mine", "m", "Private"); add("Loose", "l", "Workshop")
        shareFolder("Work")
        assertEquals(listOf("Work/A.md", "Work/House/B.md"), files())
        val c = add("C", "c", "Work/New"); look()
        assertTrue(File(root, "Work/New/C.md").exists())
        // Out of it, its file goes; back in it, it's there again. The same for the bin.
        edit(c) { it.copy(folder = "Private") }; look()
        assertNull(shared.paths[c]); assertFalse(File(root, "Private").exists()); assertNotNull(shared.notice); assertEquals("c", note(c).body)
        edit(c) { it.copy(folder = "Work") }; look(); assertTrue(File(root, "Work/C.md").exists())
        edit(c) { it.copy(trashed = true) }; look(); assertFalse(File(root, "Work/C.md").exists())
        edit(c) { it.copy(trashed = false) }; look(); assertTrue(File(root, "Work/C.md").exists())
        // Still so after a restart.
        shared = folder(); add("D", "d", "Work"); look()
        assertTrue(shared.covers("Work/House")); assertTrue(File(root, "Work/D.md").exists())
        // One left out stays out, whether by asking or by deleting its file.
        runBlocking { shared.unshare(a) }; look(3); assertFalse(File(root, "Work/A.md").exists())
        File(root, "Work/D.md").delete(); look(4); assertFalse(File(root, "Work/D.md").exists())
        assertEquals(listOf("Work/C.md", "Work/House/B.md"), files())
        share(a); assertTrue(File(root, "Work/A.md").exists())
    }

    @Test fun aFolderInASharedOneCanBeLeftOut() {
        val a = add("A", "a", "Work"); add("B", "b", "Work/House"); share(a)
        shareFolder("Work"); runBlocking { shared.unshareFolder("Work/House") }
        add("C", "c", "Work/House"); look(2)
        assertEquals(listOf("Work/A.md"), files())
        assertTrue(shared.covers("Work")); assertFalse(shared.covers("Work/House"))
        runBlocking { shared.unshareFolder("Work") }; look()
        assertEquals(emptyList<String>(), files()); assertEquals(3, store.notes.size); assertNull(shared.notice)
        add("D", "d", "Work"); look(); assertEquals(emptyList<String>(), files())
    }

    @Test fun aSharedFolderRenamedOrMovedStaysShared() {
        add("A", "a", "Work/House"); shareFolder("Work/House")
        rename("Work", "Old/Work"); look()
        assertEquals(listOf("Old/Work/House/A.md"), files()); assertFalse(File(root, "Work").exists())
        add("B", "b", "Old/Work/House"); look()
        assertTrue(File(root, "Old/Work/House/B.md").exists())
        // Into one that isn't shared: what was there already still isn't.
        add("Secret", "s", "Private"); rename("Old/Work/House", "Private"); look(2)
        assertEquals(listOf("Private/A.md", "Private/B.md"), files())
        assertFalse(shared.covers("Private"))
    }

    @Test fun aFileMovedOutOfASharedFolderIsNotDeleted() {
        val a = add("A", "text of a", "Work"); shareFolder("Work")
        File(root, "Else").mkdirs(); File(root, "Work/A.md").renameTo(File(root, "Else/A.md")); look(4)
        assertEquals("Else", note(a).folder); assertEquals(listOf("Else/A.md"), files()); assertNotNull(shared.paths[a])
        // What another app wrote in one on its way out is kept first.
        val b = add("B", "b", "Else/Deep"); shareFolder("Else/Deep")
        File(root, "Else/Deep/B.md").writeText("b, changed there"); edit(b) { it.copy(folder = "Private") }; look(3)
        assertEquals("b, changed there", note(b).body); assertEquals(listOf("Else/A.md"), files())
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
        // Cut short, never through an emoji: half of one is in no file's name.
        assertEquals("a".repeat(119), NoteFiles.safe("a".repeat(119) + "\uD83D\uDE00")); assertEquals("\uD83D\uDE00".repeat(60), NoteFiles.safe("\uD83D\uDE00".repeat(70)))
        val a = add("Plan", "one"); val b = add("plan", "two"); share(a); share(b)
        assertEquals(listOf("Plan.md", "plan (2).md"), files())
    }

    @Test fun exportingWritesPlainFilesAndChangesNoneThere() = runBlocking {
        val cat = NoteFile("attachments/cat.png", picture("cat"))
        add("Cats", "![](attachments/cat.png)", "A", listOf(cat, NoteFile("unused.png", cat.hash))); add("Plain", "words", "A/B"); add("Lost", "![](x.png)", "", listOf(NoteFile("x.png", "0".repeat(64))))
        val out = File(dir, "out").apply { mkdirs() }
        val all = NoteFiles.export(store.notes, out, "Nuo docs", store::file)
        fun under(f: File) = f.walk().filter { it.isFile }.map { it.relativeTo(f).invariantSeparatorsPath }.sorted().toList()
        assertEquals(listOf("A/B/Plain.md", "A/Cats.md", "A/attachments/cat.png", "Lost.md"), under(all.to)); assertEquals(listOf("Lost: x.png"), all.missing)
        assertEquals("Nuo docs (2)", NoteFiles.export(store.notes, out, "Nuo docs", store::file).to.name)
        val plain = store.notes.single { it.name == "Plain" }
        assertEquals(listOf("Plain.md", "Plain (2).md"), List(2) { NoteFiles.export(listOf(plain), out, "Plain", store::file).to.name })
        assertEquals(listOf("Cats.md", "attachments/cat.png"), under(NoteFiles.export(store.notes.filter { it.name == "Cats" }, out, "Cats", store::file).to))
    }
}
