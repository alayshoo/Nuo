package com.alayshoo.nuo.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.MemoryCalendarBackend
import com.alayshoo.nuo.server.MemoryNotesFiles
import com.alayshoo.nuo.server.MemoryNotesServer
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.server.OfflineNotes
import com.alayshoo.nuo.ui.calendar.DemoCalendar
import com.alayshoo.nuo.ui.notes.DemoNotes
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import javax.imageio.ImageIO
import kotlin.math.exp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every page drawn with made-up data, as pictures in build/shots, and clicked through. */
@OptIn(ExperimentalTestApi::class)
class ShotsTest {
    private val zone = ZoneId.of("Europe/Lisbon")
    private val at = LocalDateTime.of(2026, 9, 16, 10, 20)
    private val clock = Clock.fixed(at.atZone(zone).toInstant(), zone)

    private fun demo(): DeskSession {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        return DeskSession(
            Files.createTempDirectory("nuo").toFile(), scope, listOf(object : KeyGuard by NoGuard { override val label = "Windows Hello" }),
            demo = demo(scope, at),
        )
    }

    private fun DesktopComposeUiTest.shot(name: String) {
        waitForIdle()
        val dir = File(System.getProperty("nuo.shots")).apply { mkdirs() }
        ImageIO.write(captureToImage().toAwtImage(), "png", File(dir, "$name.png"))
    }

    /** The window's shortcuts, which a test presses itself where only the window hears them. */
    private val keys = Shortcuts()

    private fun page(dark: Boolean = false, width: Int = 1280, height: Int = 820, session: DeskSession = demo(), test: DesktopComposeUiTest.(DeskSession) -> Unit) =
        runDesktopComposeUiTest(width * 2, height * 2) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f)) { NuoTheme(dark) { DeskApp(session, keys, clock) } }
            }
            test(session)
        }

    @Test fun calendar() = page {
        shot("calendar-week")
        onNodeWithText("Month").performClick(); shot("calendar-month")
        onNodeWithText("Agenda").performClick(); shot("calendar-agenda")
        onNodeWithText("3 days").performClick(); shot("calendar-3days")
        onNodeWithTag("new-event").performClick(); shot("new-event")
    }

    /** A trackpad's pinch, which comes as the wheel with Ctrl held, zooms the hours about the pointer; the wheel alone scrolls. */
    @Test fun aTrackpadPinchZoomsTheHours() = page {
        // An hour's line, which its label starts 8 dp above.
        fun top(hour: Int) = onNodeWithText("$hour:00").fetchSemanticsNode().positionInRoot.y + 8 * 2
        // Over many hours, as each label is on a whole pixel.
        fun tall() = (top(23) - top(1)) / 22
        for (view in listOf("Day", "3 days", "Week")) {
            onNodeWithText(view).performClick()
            waitForIdle()
            val grid = onNodeWithTag("grid")
            val y = grid.fetchSemanticsNode().let { it.positionInRoot.y + it.size.height / 2f }
            // The hour at the pointer, and a fraction of it.
            fun under() = 10 + (y - top(10)) / tall()
            fun pinch(by: Float, times: Int) {
                onRoot().performKeyInput { keyDown(Key.CtrlLeft) }
                // Several come between one frame and the next.
                grid.performMouseInput { moveTo(center); repeat(times) { scroll(by) } }
                onRoot().performKeyInput { keyUp(Key.CtrlLeft) }
                waitForIdle()
            }
            val was = tall()
            val at = under()
            pinch(-0.1f, 20)
            assertEquals(view, was * exp(0.4f), tall(), 4f)
            assertEquals(view, at, under(), 0.05f)
            if (view == "Week") shot("calendar-week-zoomed")
            pinch(0.1f, 20)
            assertEquals(view, was, tall(), 4f)
            assertEquals(view, at, under(), 0.05f)
            val before = top(10)
            grid.performMouseInput { moveTo(center); scroll(1f) }
            waitForIdle()
            assertEquals(view, was, tall(), 4f)
            assertTrue(view, top(10) < before)
            pinch(-1f, 30)
            assertEquals(view, 160f * 2, tall(), 4f)
            pinch(1f, 30)
            assertEquals(view, 28f * 2, tall(), 4f)
            // At the end of the day too, where the hours have to grow before they can scroll on.
            pinch(-1f, 3)
            grid.performMouseInput { moveTo(center); scroll(100f) }
            waitForIdle()
            val late = under()
            pinch(-1f, 1)
            assertEquals(view, late, under(), 0.05f)
            pinch(-0.1f, 20)
            assertEquals(view, late, under(), 0.05f)
            // And while the wheel's scroll is still gliding: it carries on, but the zoom isn't lost.
            grid.performMouseInput { scroll(-100f) }
            waitForIdle()
            val early = under()
            mainClock.autoAdvance = false
            grid.performMouseInput { scroll(0.1f) }
            mainClock.advanceTimeByFrame()
            pinch(-1f, 1)
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals(view, early, under(), 0.3f)
        }
    }

    @Test fun eventOpened() = page {
        onAllNodesWithText("Design review", substring = true).onFirst().performClick()
        onNodeWithTag("event").assertIsDisplayed()
        shot("event")
    }

    @Test fun notes() = page {
        onNodeWithTag("side-Notes").performClick(); shot("notes")
        onNodeWithTag("note-1").performClick(); shot("note-list-open")
    }

    @Test fun aNewNoteIsKept() = page { s ->
        onNodeWithTag("side-Notes").performClick()
        val had = s.notes.notes.size
        onNodeWithTag("new-note").performClick()
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).performTextInput("Porto")
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-body")), useUnmergedTree = true).performTextInput("Book the train by Friday")
        // Leaving for the calendar keeps it.
        onNodeWithTag("side-Calendar").performClick()
        waitForIdle()
        assertEquals(had + 1, s.notes.notes.size)
        val n = s.notes.notes.first { it.title == "Porto" }
        assertEquals("Book the train by Friday", n.body)
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-${n.id}").performClick()
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-body")), useUnmergedTree = true).performTextInput("Seats together. ")
        // And so does stopping, with it still open.
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(true, s.notes.notes.single { it.id == n.id }.body.contains("Seats together."))
        shot("note-open")
    }

    /** A note's parcel: added from its link page, which pins it, and stopped, which puts that back. */
    @Test fun aParcelIsTrackedAndStopped() = page { s ->
        fun note() = s.notes.notes.single { it.id == 8L }
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-8").performClick()
        onNodeWithContentDescription("Link").performClick(); shot("link-calendar")
        onNodeWithContentDescription("Search calendar").performClick()
        waitForIdle()
        onNodeWithTag("month-wheel").assertDoesNotExist()
        onNodeWithTag("link-search").assertIsFocused(); shot("link-search")
        onNodeWithText("Parcel").performClick(); shot("link-parcel")
        onNodeWithTag("parcel-number").performTextInput("RR 123 456 785 PT")
        mainClock.advanceTimeBy(2_000)
        shot("link-parcel-found")
        onNodeWithText("Track parcel").performClick()
        waitForIdle()
        assertEquals("RR123456785PT", note().parcel?.number)
        assertEquals(true, note().pinned)
        onNodeWithTag("linked-parcel").performClick(); shot("note-parcel")
        // The parcel, and its pin, aren't the page's to undo.
        onNodeWithContentDescription("Undo").assertIsNotEnabled()
        // What's typed after is kept beside it, the pin too.
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).performTextInput("Shoes")
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals("Shoes", note().title)
        assertEquals(true, note().pinned)
        assertEquals("RR123456785PT", note().parcel?.number)
        onNodeWithText("Stop tracking").performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(null, note().parcel)
        assertEquals(false, note().pinned)
    }

    /** Kept a moment after it's made, a pin can still be undone. */
    @Test fun aKeptPinIsUndone() = page { s ->
        fun note() = s.notes.notes.single { it.id == 8L }
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-8").performClick()
        onNodeWithContentDescription("Pin").performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(true, note().pinned)
        onNodeWithContentDescription("Undo").performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals(false, note().pinned)
    }

    /** Reworded and pinned elsewhere at once, an open note shows both. */
    @Test fun anOpenNoteFollowsWordsAndPin() = page { s ->
        fun note() = s.notes.notes.single { it.id == 8L }
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-8").performClick()
        waitForIdle()
        s.notes.save(note().copy(title = "From the phone", pinned = true))
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).assertTextContains("From the phone")
        onNodeWithContentDescription("Unpin").performClick()
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        assertEquals("From the phone" to false, note().title to note().pinned)
    }

    /** Binned at once, without a question, so there's a way back beside it. */
    @Test fun aBinnedNoteComesBack() = page { s ->
        onNodeWithTag("side-Notes").performClick()
        val was = s.notes.notes.first { it.id == 1L }
        onNodeWithTag("note-1").performClick()
        onNodeWithContentDescription("Move to bin").performClick()
        waitUntil { s.notes.notes.first { it.id == 1L }.shelf == NoteShelf.Trash }
        onNodeWithTag("note-moved").assertIsDisplayed()
        shot("note-binned")
        onNodeWithText("Undo").performClick()
        waitForIdle()
        // When it last changed is the store's to say.
        assertEquals(was, s.notes.notes.first { it.id == 1L }.copy(edited = was.edited))
        onNodeWithTag("note-moved").assertDoesNotExist()
    }

    /** Opened from the bin and written in, then undone: it's back with those words, and its page, which thought it binned, closed. */
    @Test fun undoneWhileOpenFromTheBin() = page { s ->
        fun note() = s.notes.notes.first { it.id == 1L }
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-1").performClick()
        onNodeWithContentDescription("Move to bin").performClick()
        waitUntil { note().shelf == NoteShelf.Trash }
        mainClock.autoAdvance = false
        onNodeWithText("Bin").performClick(); mainClock.advanceTimeBy(500)
        onNodeWithTag("note-1").performClick(); mainClock.advanceTimeBy(500)
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).performTextInput("More ")
        mainClock.advanceTimeBy(100)
        onNodeWithText("Undo").performClick()
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals(NoteShelf.Notes, note().shelf)
        assertEquals(true, "More " in note().title)
        onNodeWithTag("note-editor").assertDoesNotExist()
    }

    /** Enter starts the next line; one left blank goes as the page closes, however it does. */
    @Test fun aBlankLastLineIsntKept() = page { s ->
        fun list(title: String) = s.notes.notes.single { it.title == title }.items.map { it.text }
        fun write(title: String) {
            onNodeWithText("New list").performClick()
            onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).performTextInput(title)
            val lines = onAllNodes(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-editor")), useUnmergedTree = true)
            lines[1].performTextInput("Milk")
            lines[1].performImeAction()
            waitForIdle()
            lines[2].assertExists()
        }
        onNodeWithTag("side-Notes").performClick()
        write("By Back")
        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        assertEquals(listOf("Milk"), list("By Back"))
        write("By another")
        onNodeWithTag("note-1").performClick()
        waitForIdle()
        assertEquals(listOf("Milk"), list("By another"))
    }

    /** An event in a wide month opens; the space around it opens the day. */
    @Test fun aMonthsEventOpens() = page {
        onNodeWithText("Month").performClick()
        onAllNodesWithText("Book club").onFirst().performClick()
        onNodeWithTag("event").assertIsDisplayed()
    }

    @Test fun settings() = page { onNodeWithTag("side-Settings").performClick(); shot("settings") }

    @Test fun dark() = page(dark = true) {
        shot("dark-calendar")
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-12").performClick()
        onNodeWithTag("linked-parcel").performClick(); shot("dark-notes")
    }

    @Test fun narrow() = page(width = 900, height = 560) {
        shot("small-calendar")
        onNodeWithTag("side-Notes").performClick()
        onNodeWithTag("note-1").performClick(); shot("small-notes")
    }

    @Test fun pairing() = page(session = DeskSession(Files.createTempDirectory("nuo").toFile(), CoroutineScope(Dispatchers.Unconfined), listOf(NoGuard))) { shot("pair") }

    /** What the store won't take stays on the page, there to be made shorter. */
    @Test fun aNoteTooLongToKeepStaysOpen() {
        lateinit var session: DeskSession
        page(session = demo().also { session = it }) {
            onNodeWithText("Notes").performClick()
            onNodeWithTag("new-note").performClick()
            waitForIdle()
            onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-body")), useUnmergedTree = true).performTextInput("x".repeat(20_001))
            mainClock.advanceTimeBy(2_000)
            waitForIdle()
            onNodeWithText("That change wasn't saved").assertIsDisplayed()
            onNodeWithTag("note-editor").assertExists()
            assertEquals(0, session.notes.notes.count { it.body.startsWith("xxx") })
        }
    }

    /** Changed elsewhere, a note open with nothing of its own typed shows it. */
    @Test fun aNoteLeftOpenShowsWhatChangedElsewhere() {
        lateinit var session: DeskSession
        page(session = demo().also { session = it }) {
            onNodeWithText("Notes").performClick()
            waitForIdle()
            val n = session.notes.notes.first { it.body.isNotBlank() && it.title.isNotBlank() && !it.isList && it.shelf == com.alayshoo.nuo.ui.notes.NoteShelf.Notes }
            onAllNodesWithText(n.title).onFirst().performClick()
            waitForIdle()
            session.notes.save(n.copy(body = "Written on the phone"))
            waitForIdle()
            onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-body")), useUnmergedTree = true).assertTextContains("Written on the phone")
        }
    }

    @Test fun anEventBeingFilledInIsntLeftByAClickElsewhere() = page {
        onNodeWithTag("new-event").performClick()
        waitForIdle()
        onNodeWithTag("side-Notes").performClick()
        waitForIdle()
        onNodeWithText("Save or close the event first.").assertIsDisplayed()
        onNodeWithTag("notes").assertDoesNotExist()
    }

    /** A note opening or closing beside the wall moves its cards once, not at every frame on the way. */
    @Test fun theWallIsLaidOutOnceAsANoteOpens() = page {
        onNodeWithTag("side-Notes").performClick()
        waitForIdle()
        fun wall() = onNodeWithTag("notes-wall").fetchSemanticsNode().size.width to onNodeWithTag("note-2").fetchSemanticsNode().size
        /** Each way the wall was laid out in the second after [act]. */
        fun after(act: () -> Unit): List<Any> {
            val seen = mutableListOf<Any>(wall())
            act()
            repeat(60) { mainClock.advanceTimeByFrame(); wall().let { if (it != seen.last()) seen += it } }
            return seen
        }
        mainClock.autoAdvance = false
        val opened = after { onNodeWithTag("note-1").performClick() }
        assertEquals("$opened", 2, opened.size)
        val other = after { onNodeWithTag("note-2").performClick() }
        assertEquals("$other", 1, other.size)
        val closed = after { onNodeWithContentDescription("Back").performClick() }
        assertEquals(opened.reversed(), closed)
    }

    /** Partway through opening and closing. */
    @Test fun aNoteOnItsWay() = page {
        onNodeWithTag("side-Notes").performClick()
        waitForIdle()
        mainClock.autoAdvance = false
        onNodeWithTag("note-1").performClick(); mainClock.advanceTimeBy(112); shot("note-opening")
        mainClock.advanceTimeBy(1_000)
        onNodeWithContentDescription("Back").performClick(); mainClock.advanceTimeBy(96); shot("note-closing")
    }

    private fun DesktopComposeUiTest.long(title: String) {
        onNodeWithTag("side-Docs").performClick(); waitForIdle()
        onNodeWithTag("doc-$title").performClick(); waitForIdle()
        // Its picture is made ready off the main thread.
        Thread.sleep(400); waitForIdle()
    }

    private fun DesktopComposeUiTest.press(key: Key, tag: String = "doc-editor", shift: Boolean = false) =
        onNodeWithTag(tag).performKeyInput { keyDown(Key.CtrlLeft); if (shift) keyDown(Key.ShiftLeft); pressKey(key); if (shift) keyUp(Key.ShiftLeft); keyUp(Key.CtrlLeft) }

    @Test fun docs() = page { s ->
        onNodeWithTag("side-Docs").performClick(); shot("doc-empty")
        long("Douro weekend"); shot("doc-write")
        // In the first paragraph, whose marks show; and then in the table.
        onNodeWithTag("doc-editor").performMouseInput { click(androidx.compose.ui.geometry.Offset(600f, 20f)) }; waitForIdle(); shot("doc-write-in")
        // Clicked into, the page stays where it was.
        onNodeWithTag("doc-title").assertIsDisplayed()
        assertTrue(onNodeWithTag("doc-title").getUnclippedBoundsInRoot().top > 0.dp)
        onNodeWithText("Read").performClick(); Thread.sleep(300); shot("doc-read")
        onNodeWithText("Write").performClick()
        long("Press maintenance"); shot("doc-write-lists")
        onNodeWithText("Read").performClick(); shot("doc-read-lists")
        onNodeWithTag("doc-Quotes for the new cutter").performClick(); shot("doc-read-table")
        onNodeWithText("Write").performClick(); waitForIdle(); shot("doc-write-table")
        onNodeWithTag("doc-editor").performMouseInput { click(androidx.compose.ui.geometry.Offset(60f, 80f)) }; waitForIdle(); shot("doc-write-table-in")
        onNodeWithTag("doc-search").performTextInput("river"); shot("doc-search")
        onNodeWithTag("found-Douro weekend").performClick()
        onNodeWithContentDescription("Clear search").performClick()
        onNodeWithContentDescription("More").performClick(); shot("doc-menu")
        onNodeWithText("Move to a folder").performClick(); waitForIdle(); shot("doc-move")
        onNodeWithTag("folder-field").performTextInput("Travel/Portugal"); onNodeWithTag("small-act").performClick(); waitForIdle()
        assertEquals("Travel/Portugal", s.docs.notes.single { it.name == "Douro weekend" }.folder)
        onNodeWithTag("side-Bin").performClick(); shot("doc-bin")
        onNodeWithText("Put back").performClick(); waitForIdle()
        assertTrue(s.docs.notes.none { it.trashed })
    }

    @Test fun aDocIsWrittenKeptAndUndone() = page { s ->
        fun note(name: String) = s.docs.notes.single { it.name == name }
        onNodeWithTag("side-Docs").performClick()
        onNodeWithTag("new-doc").performClick(); waitForIdle()
        onNodeWithTag("doc-title").performTextInput("Ideas")
        onNodeWithTag("doc-title").performKeyInput { pressKey(Key.Enter) }; waitForIdle()
        onNodeWithTag("doc-editor").assertIsFocused()
        onNodeWithTag("doc-editor").performTextInput("- one"); onNodeWithTag("doc-editor").performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("doc-editor").performTextInput("two")
        mainClock.advanceTimeBy(1_500); waitForIdle()
        assertEquals("- one\n- two", note("Ideas").body)
        press(Key.Z); press(Key.Z); waitForIdle(); mainClock.advanceTimeBy(1_500); waitForIdle()
        assertEquals("- one", note("Ideas").body)
        press(Key.Y); press(Key.Z, shift = true); waitForIdle()
        // Leaving keeps it at once.
        onNodeWithTag("side-Calendar").performClick(); waitForIdle()
        assertEquals("- one\n- two", note("Ideas").body)
        // One with no name takes its first words.
        onNodeWithTag("side-Docs").performClick()
        onNodeWithTag("new-doc").performClick(); waitForIdle()
        onNodeWithTag("doc-editor").performTextInput("## Only *words*")
        onNodeWithTag("doc-Ideas").performClick(); waitForIdle()
        assertEquals("## Only *words*", note("Only words").body)
        // One with nothing in it never was.
        val before = s.docs.notes.size
        onNodeWithTag("new-doc").performClick(); waitForIdle()
        onNodeWithTag("doc-Ideas").performClick(); waitForIdle()
        assertEquals(before, s.docs.notes.size)
    }

    @Test fun findingInADoc() = page {
        long("Douro weekend")
        onNodeWithTag("doc-editor").performClick()
        // The window hands Ctrl F to the page, which a test has no window for: see Main.
        keys.onPage.getValue(Key.F to false)(); waitForIdle()
        onNodeWithTag("find").assertIsFocused()
        onNodeWithTag("find").performTextInput("the"); waitForIdle(); mainClock.advanceTimeBy(1_000)
        onNodeWithTag("find").performKeyInput { pressKey(Key.Enter) }; waitForIdle(); mainClock.advanceTimeBy(1_000)
        shot("doc-find")
    }

    @Test fun aDocIsSharedWithTheComputer() = page { s ->
        long("Douro weekend")
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Share on this computer").performClick(); waitForIdle(); shot("doc-share")
        onNodeWithTag("small-act").performClick()
        waitUntil(timeoutMillis = 5_000) { s.shared.paths.isNotEmpty() && s.shared.paths.values.all { it.exists() } }
        shot("doc-shared")
        assertTrue(s.shared.paths.values.single().readText().startsWith("Two nights"))
        assertTrue(File(s.shared.root, "Travel/attachments/hills.png").exists())
        onNodeWithTag("side-Settings").performClick(); shot("settings-shared")
    }

    private fun DesktopComposeUiTest.rightClick(tag: String) { onNodeWithTag(tag).performMouseInput { rightClick(androidx.compose.ui.geometry.Offset(60f, 16f)) }; waitForIdle(); mainClock.advanceTimeBy(500) }

    @Test fun aFolderIsRightClicked() = page { s ->
        fun folderOf(name: String) = s.docs.notes.single { it.name == name }.folder
        onNodeWithTag("side-Docs").performClick()
        rightClick("folder-Work"); shot("folder-menu")
        onNodeWithText("Share on this computer").performClick(); waitForIdle(); shot("folder-share")
        onNodeWithTag("small-act").performClick()
        waitUntil(timeoutMillis = 5_000) { s.shared.paths.size == 3 && s.shared.paths.values.all { it.exists() } }
        waitForIdle(); shot("folder-shared")
        assertTrue(java.io.File(s.shared.root, "Work/Suppliers/Paper stock.md").exists())
        rightClick("folder-Work/Suppliers"); onNodeWithText("Rename").performClick(); waitForIdle(); shot("folder-rename")
        onNodeWithTag("folder-field").performTextReplacement("Vendors"); onNodeWithTag("small-act").performClick(); waitForIdle()
        assertEquals("Work/Vendors", folderOf("Paper stock"))
        waitUntil(timeoutMillis = 10_000) { mainClock.advanceTimeBy(500); java.io.File(s.shared.root, "Work/Vendors/Paper stock.md").exists() && !java.io.File(s.shared.root, "Work/Suppliers").exists() }
        rightClick("folder-Work/Vendors"); onNodeWithText("Move to a folder").performClick(); waitForIdle()
        onNodeWithTag("folder-field").performTextReplacement("Travel"); onNodeWithTag("small-act").performClick(); waitForIdle()
        assertEquals("Travel/Vendors", folderOf("Paper stock"))
        rightClick("doc-Reading list"); shot("doc-row-menu")
        onNodeWithText("Rename").performClick(); waitForIdle()
        onNodeWithTag("folder-field").performTextReplacement("Books"); onNodeWithTag("small-act").performClick(); waitForIdle()
        assertTrue(s.docs.notes.any { it.name == "Books" })
        rightClick("folder-Travel"); onNodeWithText("Move to the bin").performClick(); waitForIdle()
        assertTrue(s.docs.notes.filter { it.folder.startsWith("Travel") }.all { it.trashed })
        rightClick("folder-Work"); onNodeWithText("Stop sharing here").performClick()
        waitUntil(timeoutMillis = 5_000) { s.shared.paths.isEmpty() }
    }

    /** Presses on [doc] and holds it over [to], from the middle of one to the middle of the other. */
    private fun DesktopComposeUiTest.carry(doc: String, to: String) {
        val by = onNodeWithTag(to).fetchSemanticsNode().boundsInRoot.center - onNodeWithTag(doc).fetchSemanticsNode().boundsInRoot.center
        onNodeWithTag(doc).performMouseInput { moveTo(center); press(); moveBy(by * 0.5f); moveBy(by * 0.5f) }
        waitForIdle()
    }

    private fun DesktopComposeUiTest.letGo() { onNodeWithTag("sidebar").performMouseInput { release() }; waitForIdle() }

    @Test fun aFolderIsDraggedIntoAnother() = page { s ->
        fun folderOf(name: String) = s.docs.notes.single { it.name == name }.folder
        onNodeWithTag("side-Docs").performClick(); waitForIdle()
        carry("folder-Work/Suppliers", "folder-Travel"); shot("folder-drag"); letGo()
        assertEquals("Travel/Suppliers", folderOf("Paper stock")); assertEquals("Work", folderOf("Press maintenance"))
        // Not into itself, nor into what's in it.
        carry("folder-Travel", "doc-Paper stock"); letGo()
        assertEquals("Travel/Suppliers", folderOf("Paper stock"))
        carry("folder-Travel/Suppliers", "folders"); letGo()
        assertEquals("Suppliers", folderOf("Paper stock"))
        // Where there's one by its name, it asks first.
        s.docs.save(com.alayshoo.nuo.server.Doc(com.alayshoo.nuo.server.Doc.newKey(), "Other", "Work/Suppliers", "x"), null); waitForIdle()
        carry("folder-Suppliers", "doc-Press maintenance"); letGo(); shot("folder-join")
        assertEquals("Suppliers", folderOf("Paper stock"))
        onNodeWithTag("small-act").performClick(); waitForIdle()
        assertEquals("Work/Suppliers", folderOf("Paper stock"))
        // A click still folds it.
        onNodeWithTag("folder-Work").performClick(); waitForIdle()
        onNodeWithTag("doc-Press maintenance").assertDoesNotExist()
    }

    @Test fun aDocIsDraggedToAnotherFolder() = page { s ->
        fun folderOf(name: String) = s.docs.notes.single { it.name == name }.folder
        long("Lisbon in spring")
        carry("doc-Douro weekend", "folder-Work/Suppliers"); shot("doc-drag"); letGo()
        assertEquals("Work/Suppliers", folderOf("Douro weekend"))
        onNodeWithTag("carried").assertDoesNotExist()
        onNodeWithTag("doc-title").assertTextContains("Lisbon in spring")
        // On a doc is in its folder, also for the one that's open; on the heading is in none.
        carry("doc-Lisbon in spring", "doc-Press maintenance"); letGo()
        assertEquals("Work", folderOf("Lisbon in spring"))
        carry("doc-Lisbon in spring", "folders"); letGo()
        assertEquals("", folderOf("Lisbon in spring"))
        // Let go elsewhere, it stays.
        carry("doc-Paper stock", "side-Settings"); letGo()
        assertEquals("Work/Suppliers", folderOf("Paper stock"))
        // A closed folder opens under it.
        onNodeWithTag("folder-Work/Suppliers").performClick(); waitForIdle()
        onNodeWithTag("doc-Paper stock").assertDoesNotExist()
        carry("doc-Reading list", "folder-Work/Suppliers"); mainClock.advanceTimeBy(1_000); waitForIdle()
        onNodeWithTag("doc-Paper stock").assertExists(); letGo()
        assertEquals("Work/Suppliers", folderOf("Reading list"))
        // A click that shakes is a click.
        onNodeWithTag("doc-Paper stock").performMouseInput { moveTo(center); press(); moveBy(androidx.compose.ui.geometry.Offset(2f, 2f)); release() }; waitForIdle()
        onNodeWithTag("doc-title").assertTextContains("Paper stock")
        assertEquals("Work/Suppliers", folderOf("Paper stock"))
    }

    @Test fun docsInTheDark() = page(dark = true) {
        long("Douro weekend"); shot("doc-write-dark")
        onNodeWithText("Read").performClick(); Thread.sleep(300); shot("doc-read-dark")
    }

    @Test fun docsInASmallWindow() = page(width = 900, height = 560) { long("Douro weekend"); shot("doc-small") }
}
