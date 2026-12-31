package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.LedgerSync
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.unit.dp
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
import androidx.activity.compose.BackStack
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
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
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.ChatListState
import com.alayshoo.nuo.server.Proposal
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
            demoChats = DemoChats(pace = 0),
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

    /** Picks a view from the menu under the title. */
    private fun DesktopComposeUiTest.look(v: CalendarView) {
        onNodeWithTag("views").performClick()
        onNodeWithTag("view-${v.name}").performClick()
        waitForIdle()
    }

    /** The row over the notes is as far from the top as from the sides, with all in it as tall. */
    @Test fun theNotesRowIsEven() = page { _ ->
        onNodeWithTag("side-Notes").performClick()
        waitForIdle()
        val page = onNodeWithTag("notes").fetchSemanticsNode().boundsInRoot
        val new = onNodeWithTag("new-note").fetchSemanticsNode().boundsInRoot
        assertEquals(page.right - new.right, new.top - page.top, 1f)
        assertEquals(new.height, onNodeWithTag("search").fetchSemanticsNode().boundsInRoot.height, 1f)
        assertEquals(new.height, onNodeWithText("New list").fetchSemanticsNode().boundsInRoot.height, 1f)
        shot("notes-row")
    }

    /** The row over the calendar keeps all of its buttons whole beside a chat, also while the badge says it's syncing. */
    @Test fun aChatLeavesTheCalendarsRowWhole() {
        for (width in listOf(1120, 1264, 1280, 1310, 1500)) chatPage(width = width, height = 760) { s, step ->
            step("chat-beside-calendar-$width")
            s.calendar.sync = LedgerSync.Syncing
            step("chat-beside-calendar-$width-syncing")
            val new = onNodeWithTag("new-event").fetchSemanticsNode().size.width / 2
            // The words need 121 dp; without them it's a circle.
            assertTrue("$width: $new", new == 38 || new >= 121)
            val badge = onNodeWithText("Syncing", substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("$width", badge.left > onNodeWithText("Today").fetchSemanticsNode().boundsInRoot.right)
        }
    }

    /** The calendar's keys wait while the menu of views is open, and Escape closes it. */
    @Test fun theViewMenuTakesTheKeys() = page { _ ->
        onNodeWithTag("views").performClick()
        waitForIdle()
        assertTrue(BackStack.busy)
        assertTrue(BackStack.back())
        waitForIdle()
        onNodeWithTag("view-Month").assertDoesNotExist()
        assertTrue(!BackStack.busy)
    }

    @Test fun calendar() = page {
        shot("calendar-week")
        onNodeWithTag("views").performClick(); shot("calendar-views")
        onNodeWithTag("view-Month").performClick(); shot("calendar-month")
        look(CalendarView.Agenda); shot("calendar-agenda")
        look(CalendarView.ThreeDays); shot("calendar-3days")
        onNodeWithTag("new-event").performClick(); shot("new-event")
    }

    /** With a chat up. Nuo never sits still, so the clock is moved by hand: waiting for it to settle would take forever. */
    private fun chatPage(dark: Boolean = false, width: Int = 1280, height: Int = 820, test: DesktopComposeUiTest.(DeskSession, step: (String?) -> Unit) -> Unit) = page(dark, width, height) { s ->
        mainClock.autoAdvance = false
        val step = { name: String? -> mainClock.advanceTimeBy(1_000); if (name != null) shot(name) }
        onNodeWithTag("side-Chat").performClick()
        step(null)
        onNodeWithTag("chat").assertIsDisplayed()
        test(s, step)
    }

    private fun DesktopComposeUiTest.type(text: String) = onNodeWithTag("chat-text", useUnmergedTree = true).performTextInput(text)

    @Test fun chat() = chatPage { s, step ->
        step("chat-new")
        onNodeWithContentDescription("Your chats").performClick(); step("chat-list")
        onNodeWithTag("chat-1").performClick(); step("chat-open")
        onNodeWithTag("proposal-card").performClick(); step("chat-review")
        onNodeWithText("Approve", substring = true).performClick(); step("chat-approved")
        assertEquals(Proposal.Status.Applied, s.chats.exchanges.last().proposals.single().status)
        onNodeWithContentDescription("Back to the chat").performClick(); step(null)
        // It stays while the page beside it changes.
        onNodeWithTag("side-Notes").performClick(); step("chat-beside-notes")
        type("Add oat milk to the list"); step(null)
        onNodeWithTag("chat-send").performClick(); step("chat-answered")
        assertEquals("Add oat milk to the list", s.chats.exchanges[2].message)
        assertEquals("", s.chats.draft)
    }

    @Test fun chatInTheDark() = chatPage(dark = true) { s, step ->
        s.chats.open(1); step(null)
        onNodeWithTag("conversation").assertIsDisplayed()
        step("chat-dark")
    }

    /** With no room beside the page, it goes over it. */
    @Test fun chatInASmallWindow() = chatPage(width = 900, height = 560) { s, step ->
        s.chats.open(1); step("chat-small")
        onNodeWithTag("conversation").assertIsDisplayed()
        onNodeWithContentDescription("Close the chat").performClick(); step(null)
        onNodeWithTag("chat").assertDoesNotExist()
        // Asked for a page, it goes out of its way.
        onNodeWithTag("side-Chat").performClick(); step(null)
        onNodeWithTag("side-Notes").performClick(); step(null)
        onNodeWithTag("chat").assertDoesNotExist()
    }

    @Test fun aChatBesideADoc() = chatPage { s, step ->
        onNodeWithTag("side-Docs").performClick(); step(null)
        onNodeWithTag("doc-Lisbon in spring").performClick(); step(null)
        s.chats.open(1); step(null); step("doc-chat")
        onNodeWithTag("chat").assertIsDisplayed()
    }

    @Test fun aDocAskedForUnderAChatIsShown() = chatPage(width = 900, height = 560) { _, step ->
        onNodeWithTag("side-Docs").performClick(); step(null)
        // The one that's open already, too.
        repeat(2) {
            onNodeWithTag("side-Chat").performClick(); step(null)
            onNodeWithTag("chat").assertIsDisplayed()
            onNodeWithTag("doc-Lisbon in spring").performClick(); step(null)
            onNodeWithTag("chat").assertDoesNotExist()
        }
    }

    @Test fun aNewDocStartsBesideTheOneOpen() = page { s ->
        onNodeWithTag("side-Docs").performClick(); waitForIdle()
        onNodeWithTag("doc-Press maintenance").performClick(); waitForIdle()
        onNodeWithTag("new-doc").performClick(); waitForIdle()
        onNodeWithTag("doc-title").performTextInput("Next year"); waitForIdle()
        onNodeWithTag("side-Notes").performClick(); waitForIdle()
        assertEquals("Work", s.docs.notes.single { it.name == "Next year" }.folder)
    }

    /** Over the page, a click on nothing in it doesn't reach the calendar beneath. */
    @Test fun aClickOnTheChatStaysThere() = chatPage(width = 900, height = 560) { s, step ->
        listOf(1L, 2L, 3L).forEach { id -> s.chats.delete(id) }
        onNodeWithContentDescription("Your chats").performClick(); step(null)
        for (x in listOf(0.3f, 0.6f)) for (y in listOf(0.4f, 0.7f)) {
            onNodeWithTag("chat").performMouseInput { moveTo(percentOffset(x, y)); press(); release() }
            step(null)
        }
        onNodeWithContentDescription("Close the chat").performClick(); step(null)
        onNodeWithTag("new-event").assertIsDisplayed()
        onNodeWithTag("side-Notes").performClick(); step(null)
        onNodeWithTag("notes").assertIsDisplayed()
    }

    /** What's half written on the page under it is safe from Escape, and back in view when asked for. */
    @Test fun aChatOverAnEventBeingWritten() = page(width = 900, height = 560) { _ ->
        mainClock.autoAdvance = false
        val step = { mainClock.advanceTimeBy(1_000) }
        onNodeWithTag("new-event").performClick(); step()
        val chat = onNodeWithTag("chat")
        onNodeWithTag("side-Chat").performClick(); step()
        chat.assertIsDisplayed()
        BackStack.back(); step()
        chat.assertDoesNotExist()
        assertTrue(BackStack.busy)
        onNodeWithTag("side-Chat").performClick(); step()
        onNodeWithTag("side-Calendar").performClick(); step()
        chat.assertDoesNotExist()
        assertTrue(BackStack.busy)
    }

    /** Scrolled up, it stays there, each time, and after a look at something else. */
    @Test fun aChatStaysWhereItIsScrolledTo() = chatPage(width = 900, height = 560) { s, step ->
        s.chats.open(1); step(null); step(null)
        fun at() = onNodeWithTag("conversation").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() to it.maxValue() }
        fun roll(by: Float) { onNodeWithTag("conversation").performMouseInput { moveTo(center); repeat(5) { scroll(by) } }; repeat(3) { step(null) } }
        val end = at().first
        repeat(2) {
            roll(-1f)
            val up = at().first
            assertTrue("$up of $end", up < end - 10)
            onNodeWithContentDescription("Your chats").performClick(); step(null)
            onNodeWithContentDescription("Back to the chat").performClick(); step(null)
            assertEquals(up, at().first, 1f)
            roll(5f)
            assertEquals(end, at().first, 1f)
        }
    }

    /** What Nuo remembered there is said, and looked into on the phone. */
    @Test fun aChatSaysWhatItRemembered() = chatPage { s, step ->
        s.chats.open(2); step("chat-remembered")
        onNodeWithTag("memory-change", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("on-computers", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun enterSendsAndShiftEnterStartsALine() = chatPage { s, step ->
        type("One")
        onNodeWithTag("chat-text", useUnmergedTree = true).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Enter) } }
        step(null)
        assertEquals("One\n", s.chats.draft)
        type("two"); step(null)
        onNodeWithTag("chat-text", useUnmergedTree = true).performKeyInput { pressKey(Key.Enter) }
        step(null); step(null)
        assertEquals("One\ntwo", s.chats.exchanges.single().message)
        assertEquals("", s.chats.draft)
    }

    @Test fun aSlashListsWhatElseTheBoxDoes() = chatPage { s, step ->
        type("/"); step("chat-commands")
        onNodeWithTag("command-/compact").performClick(); step(null)
        assertEquals("/compact", s.chats.draft)
        onNodeWithTag("chat-send").performClick(); step(null)
        // A new chat: said so, and nothing sent.
        assertEquals("There's nothing to summarize yet: the latest answer always stays as it is.", s.chats.compactProblem)
        assertEquals(emptyList<Any>(), s.chats.exchanges)
    }

    @Test fun aChatIsRenamedAndDeleted() = chatPage { s, step ->
        fun titles() = (s.chats.list as ChatListState.Loaded).chats.map { it.title }
        onNodeWithContentDescription("Your chats").performClick(); step(null)
        onNodeWithContentDescription("Rename or delete Packing for Porto").performClick(); step("chat-menu")
        onNodeWithText("Rename").performClick(); step(null)
        onNodeWithTag("chat-rename", useUnmergedTree = true).performTextReplacement("Porto")
        onNodeWithTag("chat-rename", useUnmergedTree = true).performKeyInput { pressKey(Key.Enter) }
        step(null)
        assertEquals(true, "Porto" in titles())
        onNodeWithContentDescription("Rename or delete Porto").performClick(); step(null)
        onNodeWithText("Delete").performClick(); step(null)
        onNodeWithText("Delete it").performClick(); step(null)
        assertEquals(listOf("A free evening for dinner", "The design review"), titles())
    }

    /** Locked, nothing of a chat stays in the app. */
    @Test fun aChatIsGoneOnceLocked() = page { s ->
        s.chats.open(1)
        s.chats.draft = "Half a thought"
        waitForIdle()
        assertEquals(2, s.chats.exchanges.size)
        s.lock()
        waitUntil { s.chats.openId == null }
        assertEquals(emptyList<Any>(), s.chats.exchanges)
        assertEquals("", s.chats.draft)
        assertEquals(ChatListState.Loading, s.chats.list)
    }

    /** A trackpad's pinch, which comes as the wheel with Ctrl held, zooms the hours about the pointer; the wheel alone scrolls. */
    @Test fun aTrackpadPinchZoomsTheHours() = page {
        // An hour's line, which its label starts 8 dp above.
        fun top(hour: Int) = onNodeWithText("$hour:00").fetchSemanticsNode().positionInRoot.y + 8 * 2
        // Over many hours, as each label is on a whole pixel.
        fun tall() = (top(23) - top(1)) / 22
        for (v in listOf(CalendarView.Day, CalendarView.ThreeDays, CalendarView.Week)) {
            val view = v.label
            look(v)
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
            // A step glides there: never far at once, always onwards, and the hour at the pointer stays put all the way.
            val low = tall()
            val held = under()
            mainClock.autoAdvance = false
            onRoot().performKeyInput { keyDown(Key.CtrlLeft) }
            grid.performMouseInput { moveTo(center); scroll(-3f) }
            onRoot().performKeyInput { keyUp(Key.CtrlLeft) }
            val steps = List(40) { mainClock.advanceTimeByFrame(); assertEquals("$view, frame $it", held, under(), 0.05f); tall() }
            mainClock.autoAdvance = true
            waitForIdle()
            val whole = tall() - low
            assertEquals(view, low * (exp(0.6f) - 1), whole, 1f)
            val moves = (listOf(low) + steps).zipWithNext { a, b -> b - a }
            assertTrue("$view $moves", moves.all { it >= -0.1f && it < whole * 0.35f } && moves.count { it > 0.1f } >= 8)
            pinch(1f, 3)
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

    /** While a zoom is still gliding, a scroll goes as far as it would, and Today lands where it would. */
    @Test fun aZoomOnItsWayLosesNothing() = page {
        fun top(hour: Int) = onNodeWithText("$hour:00").fetchSemanticsNode().positionInRoot.y + 8 * 2
        val grid = onNodeWithTag("grid")
        fun zoom(by: Float) {
            onRoot().performKeyInput { keyDown(Key.CtrlLeft) }
            grid.performMouseInput { moveTo(center); scroll(by) }
            onRoot().performKeyInput { keyUp(Key.CtrlLeft) }
        }
        fun scrolled(frames: Int): Float {
            zoom(-2f)
            waitForIdle()
            val still = top(12)
            zoom(2f)
            waitForIdle()
            mainClock.autoAdvance = false
            zoom(-2f)
            repeat(frames) { mainClock.advanceTimeByFrame() }
            grid.performMouseInput { scroll(3f) }
            mainClock.autoAdvance = true
            waitForIdle()
            val moved = still - top(12)
            grid.performMouseInput { scroll(-3f) }
            zoom(2f)
            waitForIdle()
            return moved
        }
        waitForIdle()
        val was = top(12)
        grid.performMouseInput { moveTo(center); scroll(3f) }
        waitForIdle()
        val whole = was - top(12)
        grid.performMouseInput { scroll(-3f) }
        waitForIdle()
        for (frames in listOf(1, 6)) scrolled(frames).let { assertTrue("$it of $whole after $frames frames", it > whole * 0.9f && it < whole * 1.5f) }

        zoom(-2f)
        waitForIdle()
        onNodeWithText("Today").performClick()
        waitForIdle()
        val lands = top(10)
        for (frames in listOf(0, 4)) {
            zoom(2f)
            waitForIdle()
            mainClock.autoAdvance = false
            zoom(-2f)
            repeat(frames) { mainClock.advanceTimeByFrame() }
            onNodeWithText("Today").performClick()
            mainClock.autoAdvance = true
            waitForIdle()
            assertEquals("after $frames frames", lands, top(10), 1.5f)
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
        look(CalendarView.Month)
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

    /** Where each note on the wall is drawn, by its tag. */
    private fun DesktopComposeUiTest.cards(): Map<String, Offset> =
        onAllNodes(SemanticsMatcher("is a note") { n -> n.config.getOrNull(SemanticsProperties.TestTag)?.matches(Regex("note-\\d+")) == true })
            .fetchSemanticsNodes().associate { it.config[SemanticsProperties.TestTag] to it.positionInRoot }

    /** [act], then frame by frame until it's all still: no card may jump on its way. Returns how many went somewhere else. */
    private fun DesktopComposeUiTest.glides(what: String, act: () -> Unit): Int {
        mainClock.autoAdvance = false
        val frames = mutableListOf(cards())
        act()
        repeat(90) { mainClock.advanceTimeByFrame(); frames += cards() }
        mainClock.autoAdvance = true
        waitForIdle()
        assertEquals("$what: still by then", cards(), frames.last())
        val moved = frames.first().keys.filter { k -> k in frames.last() && (frames.last().getValue(k) - frames.first().getValue(k)).getDistance() > 40 }
        for (k in moved) {
            val way = frames.mapNotNull { it[k] }
            val whole = (way.last() - way.first()).getDistance()
            way.zipWithNext().forEachIndexed { i, (a, b) -> assertTrue("$what: $k jumped at frame $i of $way", (b - a).getDistance() < whole * 0.3f) }
        }
        return moved.size
    }

    /** However the wall is arranged anew, its cards go to their new places rather than being there at once. */
    @Test fun theCardsGlideToTheirPlaces() = page { s ->
        onNodeWithTag("side-Notes").performClick()
        waitForIdle()
        assertTrue(glides("a note opens") { onNodeWithTag("note-1").performClick() } > 2)
        assertTrue(glides("it closes") { onNodeWithContentDescription("Back").performClick() } > 2)
        assertTrue(glides("one is binned") { s.notes.save(s.notes.notes.first { it.id == 1L }.copy(shelf = NoteShelf.Trash)) } > 0)
    }

    @Test fun theCardsGlideAsAChatOpens() = page { _ ->
        onNodeWithTag("side-Notes").performClick()
        mainClock.autoAdvance = false
        mainClock.advanceTimeBy(1_000)
        for (way in listOf("opens", "closes")) {
            val frames = mutableListOf(cards())
            onNodeWithTag("side-Chat").performClick()
            repeat(60) { i -> mainClock.advanceTimeByFrame(); frames += cards(); if (i in listOf(0, 3, 6, 10, 16)) shot("chat-$way-${"%02d".format(i)}") }
            val moved = frames.first().keys.filter { k -> k in frames.last() && (frames.last().getValue(k) - frames.first().getValue(k)).getDistance() > 40 }
            assertTrue("$way: $moved", moved.size > 2)
            for (k in moved) {
                val at = frames.mapNotNull { it[k] }
                val whole = (at.last() - at.first()).getDistance()
                at.zipWithNext().forEach { (a, b) -> assertTrue("$way: $k jumped: $at", (b - a).getDistance() < whole * 0.3f) }
            }
        }
    }

    /** The window's edge dragged in and out: cards keep up with it, and those whose column changes glide there. */
    @Test fun theCardsKeepUpWithTheWindow() {
        val session = demo()
        var width by mutableStateOf(1280.dp)
        runDesktopComposeUiTest(1280 * 2, 820 * 2) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(2f)) { NuoTheme(false) { Box(Modifier.width(width).fillMaxHeight()) { DeskApp(session, Shortcuts(), clock) } } }
            }
            onNodeWithTag("side-Notes").performClick()
            waitForIdle()
            mainClock.autoAdvance = false
            var last = cards()
            var hops = 0
            repeat(2) { round ->
                repeat(60) { i ->
                    val was = onNodeWithTag("note-2").fetchSemanticsNode().size.width
                    width += if (round == 0) (-5).dp else 5.dp
                    mainClock.advanceTimeByFrame()
                    if (onNodeWithTag("note-2").fetchSemanticsNode().size.width.let { kotlin.math.abs(it - was) > 20 }) hops++
                    val now = cards()
                    now.forEach { (k, at) -> last[k]?.let { assertTrue("$round, $i: $k went from $it to $at", (at - it).getDistance() < 330) } }
                    last = now
                    if (round == 0 && i in 20..40 step 2) shot("resizing-$i")
                }
            }
            assertEquals("the columns changed there and back", 2, hops)
        }
    }

    /** Closed, the chat takes no more of what's typed, though it's still on its way out. */
    @Test fun aChatClosingLetsGoOfTheKeyboard() = chatPage { s, step ->
        onNodeWithTag("chat-text", useUnmergedTree = true).performClick(); step(null)
        onNodeWithTag("chat-text", useUnmergedTree = true).assertIsFocused()
        onNodeWithTag("side-Chat").performClick()
        repeat(3) { mainClock.advanceTimeByFrame() }
        onNodeWithTag("chat").assertExists()
        assertEquals(false, onNodeWithTag("chat-text", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Focused])
        step(null)
        onNodeWithTag("chat").assertDoesNotExist()
    }

    /** From one page to the next, there's always something of either to see, and no jump as it starts; the frames land in build/shots/tabs. */
    @Test fun aPageIsNeverBlankOnItsWay() = page { _ ->
        waitForIdle()
        mainClock.autoAdvance = false
        val room = onNodeWithTag("calendar").fetchSemanticsNode().boundsInRoot
        val dir = File(System.getProperty("nuo.shots"), "tabs").apply { mkdirs() }
        val dots = (room.top.toInt() + 8 until room.bottom.toInt() - 8 step 4).flatMap { y -> (room.left.toInt() + 8 until room.right.toInt() - 8 step 4).map { it to y } }
        fun differ(a: Int, b: Int) = (0..16 step 8).any { kotlin.math.abs((a shr it and 0xff) - (b shr it and 0xff)) > 12 }
        var last: List<Int>? = null
        /** How much the last frame changed. */
        var before = 0.0
        // The last ones so soon after each other that the one between is still coming in.
        listOf("Notes" to 24, "Settings" to 24, "Calendar" to 24, "Notes" to 5, "Settings" to 5, "Calendar" to 24).forEachIndexed { n, (to, frames) ->
            // By its shortcut: a click takes a few frames itself.
            keys.withControl.getValue(mapOf("Calendar" to Key.One, "Notes" to Key.Two, "Settings" to Key.Comma).getValue(to) to false)()
            for (f in 0 until frames) {
                mainClock.advanceTimeByFrame()
                val picture = captureToImage().toAwtImage()
                ImageIO.write(picture, "png", File(dir, "$n-$to-%02d.png".format(f)))
                val blank = picture.getRGB(room.left.toInt() + 40, room.top.toInt() + 4)
                val now = dots.map { (x, y) -> picture.getRGB(x, y) }
                val drawn = now.count { differ(it, blank) }
                assertTrue("$n to $to, frame $f: $drawn of ${dots.size}", drawn > dots.size / 100)
                // The page left goes on at most as fast as it was coming in.
                val step = last?.let { l -> now.indices.sumOf { i -> (0..16 step 8).sumOf { kotlin.math.abs((now[i] shr it and 0xff) - (l[i] shr it and 0xff)) } } / 3.0 / dots.size } ?: 0.0
                if (f == 0) assertTrue("$n to $to: $step after $before", step < before * 1.5 + 0.5)
                before = step
                last = now
            }
        }
    }

    /** A day picked in the sidebar is gone to once, not again each time the calendar is come back to. */
    @Test fun theCalendarStaysWhereItWasLeft() = page { _ ->
        fun has(month: String) = onNode(hasText(month) and hasAnyAncestor(hasTestTag("calendar"))).assertIsDisplayed()
        look(CalendarView.Month)
        // The last days shown of the month are in October.
        val days = onAllNodes(hasText("7") and hasAnyAncestor(hasTestTag("mini-month")))
        days[1].performClick(); waitForIdle()
        has("October 2026")
        onAllNodes(hasContentDescription("On") and hasAnyAncestor(hasTestTag("calendar")))[0].performClick(); waitForIdle()
        has("November 2026")
        onNodeWithTag("side-Notes").performClick(); waitForIdle()
        onNodeWithTag("side-Calendar").performClick(); waitForIdle()
        has("November 2026")
        // Picked from another page, it opens there.
        onNodeWithTag("side-Settings").performClick(); waitForIdle()
        onAllNodes(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("mini-month")))[0].performClick(); waitForIdle()
        onAllNodes(hasText("20") and hasAnyAncestor(hasTestTag("mini-month")))[0].performClick(); waitForIdle()
        has("October 2026")
    }
}
