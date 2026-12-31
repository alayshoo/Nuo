package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Notes tab shell on demo notes. Run: ./gradlew :app:testDebugUnitTest --tests '*NotesShots*' */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class NotesShots {
    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "notes").apply { mkdirs() }

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
    }

    /** The docs: found from the menu, read with their pictures, and written, a paragraph showing its marks only while the caret is in it. */
    @Test
    fun docs() {
        var dark by mutableStateOf(false)
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        fun doc(name: String) = session.docs.notes.first { it.name == name }
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Notes) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        save("docs_1_menu")
        compose.onNodeWithText("Docs").performClick(); advance(1_500)
        save("docs_2_list")
        compose.onNodeWithTag("doc-Douro weekend").performClick(); advance(1_000)
        // Its picture is made ready off the main thread.
        repeat(20) { Thread.sleep(50); advance(50) }
        compose.onNodeWithTag("note-picture").assertExists()
        save("docs_3_read")
        compose.onNodeWithContentDescription("Write").performClick(); advance(1_000)
        repeat(10) { Thread.sleep(50); advance(50) }
        save("docs_4_write")
        compose.onNodeWithTag("doc-editor").performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, 30f)) }; advance(1_000)
        save("docs_5_write_in")
        dark = true; advance(1_500)
        save("docs_5_write_in_dark")
        dark = false; advance(1_500)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_000)
        compose.onNodeWithTag("doc-page").assertDoesNotExist()

        // A box ticked with a finger, in the text.
        compose.onNodeWithTag("notes-search").performTextInput("rollers"); advance(500)
        compose.onNodeWithTag("doc-Press maintenance").performClick(); advance(1_000)
        compose.onNodeWithContentDescription("Write").performClick(); advance(1_000)
        save("docs_6_write_lists")
        val before = doc("Press maintenance").body
        val at = before.indexOf("- [ ] Check")
        val r = (compose.onNodeWithTag("doc-editor").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!).let { get -> mutableListOf<androidx.compose.ui.text.TextLayoutResult>().also { get(it) }.first() }.getCursorRect(at)
        compose.onNodeWithTag("doc-editor").performTouchInput { click(androidx.compose.ui.geometry.Offset(r.left + 9.dp.toPx(), r.center.y)) }; advance(2_000)
        assertEquals(before.replace("- [ ] Check", "- [x] Check"), doc("Press maintenance").body)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_000)
        compose.onNodeWithTag("notes-search").performTextReplacement(""); advance(500)

        // A new one, written with the row over the keyboard.
        compose.onNodeWithContentDescription("New doc").performClick(); advance(1_000)
        compose.onNodeWithTag("doc-title").performTextInput("Packing")
        compose.onNodeWithTag("doc-title").performImeAction(); advance(500)
        compose.onNodeWithTag("doc-editor").assertIsFocused()
        compose.onNodeWithContentDescription("Tasks").performClick(); advance(200)
        compose.onNodeWithTag("doc-editor").performTextInput("Charger"); advance(200)
        compose.onNodeWithTag("doc-editor").performTextInput("\n"); advance(200)
        compose.onNodeWithTag("doc-editor").performTextInput("Rain "); advance(200)
        compose.onNodeWithContentDescription("Bold").performClick(); advance(200)
        compose.onNodeWithTag("doc-editor").performTextInput("coat"); advance(1_500)
        save("docs_7_new")
        assertEquals("- [ ] Charger\n- [ ] Rain **coat**", doc("Packing").body)
        compose.onNodeWithContentDescription("Undo").performClick(); advance(1_500)
        assertEquals("- [ ] Charger\n- [ ] Rain ****", doc("Packing").body)
        compose.onNodeWithContentDescription("Redo").performClick(); advance(500)

        compose.onNodeWithContentDescription("More").performClick(); advance(1_000)
        compose.onNodeWithText("Move to a folder").performClick(); advance(1_000)
        save("docs_8_move")
        compose.onNodeWithTag("folder-field").performTextReplacement("Travel")
        compose.onNodeWithTag("small-act").performClick(); advance(1_000)
        assertEquals("Travel", doc("Packing").folder)
        compose.onNodeWithContentDescription("More").performClick(); advance(1_000)
        compose.onNodeWithText("Move to the bin").performClick(); advance(1_500)
        assertTrue(doc("Packing").trashed)
        compose.onNodeWithTag("doc-page").assertDoesNotExist()
        compose.onNodeWithTag("doc-list").performTouchInput { swipeUp() }; advance(1_500)
        compose.onNodeWithTag("docs-bin").performClick(); advance(1_000)
        save("docs_9_bin")
        compose.onAllNodesWithText("Put back")[0].performClick(); advance(1_000)
        assertEquals(1, session.docs.notes.count { it.trashed })
    }

    @Test
    fun notes() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Notes)
            }
        }
        advance(2_000)
        save("light_1_grid")
        dark = true; advance(1_500)
        save("dark_1_grid")
        dark = false; advance(1_500)

        // The cards go to their new places, rather than being there at once.
        // It's only drawn here when it's saved, and a card leaves as it was last drawn: so once more, in the light.
        save("light_1_grid")
        compose.onNodeWithContentDescription("Show as a list").performClick(); advance(110)
        save("light_2a_to_list")
        advance(1_000)
        save("light_2_list")
        compose.onNodeWithContentDescription("Show as a grid").performClick(); advance(1_000)

        // A note rises as an event does, over the dimmed wall.
        compose.onNodeWithTag("note-1").performClick(); advance(110)
        save("light_3a_opening")
        advance(1_500)
        save("light_3_list_note")
        dark = true; advance(1_500)
        save("dark_3_list_note")
        dark = false; advance(1_000)
        // Ticking plays out in place, then the line moves down to the ticked ones.
        compose.onNodeWithContentDescription("Tick Eggs").performClick(); advance(140)
        save("light_3b_ticking")
        advance(1_500)
        save("light_3c_ticked")
        compose.onNodeWithContentDescription("Undo").performClick(); advance(1_000)
        save("light_3d_undone")
        // A list with ticked lines asks what becomes of them as it turns into a note.
        compose.onNodeWithContentDescription("Make it a note").performClick(); advance(1_500)
        save("light_3e_ticked_modal")
        dark = true; advance(1_500)
        save("dark_3e_ticked_modal")
        dark = false; advance(1_000)
        compose.onAllNodesWithText("Keep them")[0].performClick(); advance(1_500)
        save("light_3f_kept_as_note")
        compose.onNodeWithContentDescription("Undo").performClick(); advance(1_000)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithTag("note-3").performClick(); advance(1_500)
        save("light_4_linked_note")
        compose.onNodeWithContentDescription("Colour").performClick(); advance(1_500)
        save("light_5_colour_tray")
        compose.onNodeWithContentDescription("Lavender").performClick(); advance(1_500)
        save("light_5b_colour_picked")
        // A tap on the note closes the tray.
        compose.onNodeWithTag("tray-outside").performClick(); advance(1_500)
        save("light_5c_tray_closed")
        dark = true; advance(1_500)
        save("dark_5c_tray_closed")
        dark = false; advance(1_000)
        compose.onNodeWithContentDescription("Move to bin").performClick(); advance(1_500)
        save("light_6_binned")
        dark = true; advance(500)
        save("dark_6_binned")
        dark = false; advance(500)
        compose.onAllNodesWithText("Undo")[0].performClick(); advance(1_500)
        save("light_6b_binned_undone")
        compose.onNodeWithTag("note-3").performClick(); advance(1_500)

        // The link page from a note: the calendar by month.
        compose.onNodeWithContentDescription("Link").performClick(); advance(2_000)
        save("light_7_link_calendar")
        dark = true; advance(1_500)
        save("dark_7_link_calendar")
        dark = false; advance(1_000)
        compose.onNodeWithTag("pick-event-11").performClick(); advance(1_000)
        save("light_8_link_picked")
        // The wheel: a flick along it settles on a later month, then a tap brings December back.
        compose.onNodeWithTag("month-wheel").performTouchInput {
            down(center); moveBy(androidx.compose.ui.geometry.Offset(-60f, 0f)); moveBy(androidx.compose.ui.geometry.Offset(-60f, 0f))
        }; advance(200)
        save("light_8a_wheel_moving")
        compose.onNodeWithTag("month-wheel").performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(-40f, 0f)); up() }; advance(2_500)
        save("light_8b_wheel_moved")
        compose.onNodeWithContentDescription("December 2026").performClick(); advance(2_500)
        // A new one from the page: the calendar's own form, named after the note.
        compose.onAllNodesWithText("New event or task")[0].performClick(); advance(2_000)
        save("light_9_link_new_form")
        compose.onAllNodesWithText("Save")[0].performClick(); advance(2_000)
        save("light_10_link_new_saved")
        // The link page's back, over the note's own.
        compose.onAllNodesWithContentDescription("Back").let { it[it.fetchSemanticsNodes().size - 1] }.performClick(); advance(1_500)
        save("light_11_note_more_links")

        // From the note to the calendar: the event opens there, with its chain button.
        compose.onNodeWithTag("linked-19").performClick(); advance(3_000)
        save("light_12_calendar_event")
        dark = true; advance(1_500)
        save("dark_12_calendar_event")
        dark = false; advance(1_000)
        compose.onNodeWithContentDescription("Link").performClick(); advance(2_000)
        save("light_13_link_notes")
        compose.onNodeWithTag("pick-note-1").performClick(); advance(1_000)
        save("light_14_link_note_picked")
        // And a new note for the event, opened in Notes.
        compose.onAllNodesWithText("New note")[0].performClick(); advance(3_000)
        save("light_15_note_from_event")
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        save("light_16_new_note")
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        save("light_17_menu")
        dark = true; advance(1_500)
        save("dark_17_menu")
        dark = false
        compose.onAllNodesWithText("Bin")[0].performClick(); advance(1_500)
        save("light_18_bin")

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onAllNodesWithText("Notes")[0].performClick(); advance(1_000)
        compose.onNodeWithTag("notes-search").performTextInput("porto"); advance(1_000)
        save("light_19_search")
    }

    /** A title is one line: Enter goes on to the note, and pasted line breaks become spaces. */
    @Test
    fun aTitleHasNoLineBreaks() {
        val at = java.time.LocalDateTime.of(2027, 3, 1, 9, 0)
        var shown = com.alayshoo.nuo.ui.notes.Note(1, "Porto", body = "Bridge", edited = at)
        compose.setContent {
            NuoTheme {
                com.alayshoo.nuo.ui.notes.NoteEditor(
                    note = shown, now = at, events = emptyList(), onOpenEvent = {}, onLink = {}, onUnlink = {},
                    onClose = {}, onDelete = {}, onChange = { shown = it },
                )
            }
        }
        fun field(tag: String) = compose.onNode(
            androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(tag)),
            useUnmergedTree = true,
        )
        field("note-title").performTextReplacement("Porto\nin spring\r\n\r\nwith Ana")
        compose.waitForIdle()
        org.junit.Assert.assertEquals("Porto in spring with Ana", shown.title)
        // The on-screen keyboard's action key.
        field("note-title").requestFocus()
        field("note-title").performImeAction()
        field("note-body").assertIsFocused()
        // A keyboard's own Enter.
        field("note-title").requestFocus()
        field("note-title").performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        field("note-body").assertIsFocused()
        org.junit.Assert.assertEquals("Porto in spring with Ana", shown.title)
        // The text itself still takes them.
        field("note-body").performTextReplacement("Bridge\nSunset")
        compose.waitForIdle()
        org.junit.Assert.assertEquals("Bridge\nSunset", shown.body)
    }

    /** In a list, Enter in the title goes on to the first line. */
    @Test
    fun enterInAListsTitleGoesToItsFirstLine() {
        val at = java.time.LocalDateTime.of(2027, 3, 1, 9, 0)
        lateinit var input: androidx.compose.ui.input.InputModeManager
        compose.setContent {
            input = androidx.compose.ui.platform.LocalInputModeManager.current
            NuoTheme {
                com.alayshoo.nuo.ui.notes.NoteEditor(
                    note = com.alayshoo.nuo.ui.notes.Note(1, "Groceries", items = listOf(com.alayshoo.nuo.ui.notes.NoteItem("Eggs")), edited = at),
                    now = at, events = emptyList(), onOpenEvent = {}, onLink = {}, onUnlink = {}, onClose = {}, onDelete = {},
                )
            }
        }
        val title = compose.onNode(
            androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-title")),
            useUnmergedTree = true,
        )
        title.requestFocus()
        title.performImeAction()
        val eggs = compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasText("Eggs"), useUnmergedTree = true)
        eggs.assertIsFocused()
        // The same from a keyboard, where the tick box can be focused too.
        compose.runOnIdle { org.junit.Assert.assertTrue(input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard)) }
        title.requestFocus()
        title.performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
        eggs.assertIsFocused()
    }

    /** A note open here when the widget asks for another: what was typed is kept, and so is what synced in meanwhile. */
    @Test
    fun anOpenNoteIsKeptWhenTheWidgetAsksForAnother() {
        val at = java.time.LocalDateTime.of(2027, 3, 1, 9, 0)
        var notes by mutableStateOf(listOf(
            com.alayshoo.nuo.ui.notes.Note(1, "Groceries", items = listOf(com.alayshoo.nuo.ui.notes.NoteItem("Eggs")), edited = at),
            com.alayshoo.nuo.ui.notes.Note(2, "Porto", body = "Bridge at sunset", edited = at),
        ))
        var request by mutableStateOf<Long?>(null)
        var onTab by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme {
                if (onTab) com.alayshoo.nuo.ui.notes.NotesTab(
                    notes = notes, view = com.alayshoo.nuo.ui.notes.NotesView.All, onView = {},
                    onSave = { n, _ -> notes = notes.map { if (it.id == n.id) n else it } },
                    onDelete = {}, onEmptyBin = {}, onOpenMenu = {}, now = at,
                    openRequest = request, onOpenRequestShown = { request = null },
                )
            }
        }
        advance(1_000)
        compose.onNodeWithTag("note-1").performClick(); advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-title")), useUnmergedTree = true).performTextReplacement("Groceries for Sunday"); advance(500)
        // Asked for again, as from the widget, while it's open: what's typed stays on the page.
        request = 1L; advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasText("Groceries for Sunday") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-title")), useUnmergedTree = true).assertExists()
        // Nuo adds a line, synced in while it's open.
        notes = notes.map { if (it.id == 1L) it.copy(items = it.items + com.alayshoo.nuo.ui.notes.NoteItem("Milk")) else it }
        advance(500)
        // A tap on the widget, for the other note.
        request = 2L; advance(1_500)
        val kept = notes.single { it.id == 1L }
        org.junit.Assert.assertEquals("Groceries for Sunday", kept.title)
        org.junit.Assert.assertEquals(listOf("Eggs", "Milk"), kept.items.map { it.text })
        compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-body")), useUnmergedTree = true).performTextReplacement("Bridge at sunset, then dinner")
        advance(500)
        // The tab left with the other note open: it's kept, and only it.
        onTab = false; advance(1_000)
        org.junit.Assert.assertEquals("Bridge at sunset, then dinner", notes.single { it.id == 2L }.body)
        org.junit.Assert.assertEquals("Porto", notes.single { it.id == 2L }.title)
        org.junit.Assert.assertEquals(kept, notes.single { it.id == 1L })
    }

    /** Writing a new note when the widget's + is tapped: it's kept once, and a fresh one opens. */
    @Test
    fun aNewNoteIsKeptOnceWhenTheWidgetAsksForAnother() {
        val at = java.time.LocalDateTime.of(2027, 3, 1, 9, 0)
        var notes by mutableStateOf(listOf<com.alayshoo.nuo.ui.notes.Note>())
        var request by mutableStateOf<Long?>(null)
        var onTab by mutableStateOf(true)
        var ids = 0L
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme {
                if (onTab) com.alayshoo.nuo.ui.notes.NotesTab(
                    notes = notes, view = com.alayshoo.nuo.ui.notes.NotesView.All, onView = {},
                    onSave = { n, _ -> notes = if (notes.any { it.id == n.id }) notes.map { if (it.id == n.id) n else it } else notes + n },
                    onDelete = {}, onEmptyBin = {}, onOpenMenu = {}, now = at,
                    openRequest = request, onOpenRequestShown = { request = null },
                    newId = { --ids },
                )
            }
        }
        advance(1_000)
        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-body")), useUnmergedTree = true).performTextReplacement("Call the plumber")
        advance(500)
        request = com.alayshoo.nuo.ui.notes.NewNoteRequest; advance(1_500)
        org.junit.Assert.assertEquals(listOf("Call the plumber"), notes.map { it.body })
        // The new one opens empty, and left empty it isn't kept.
        onTab = false; advance(1_000)
        org.junit.Assert.assertEquals(listOf("Call the plumber"), notes.map { it.body })
    }

    /** The app sent to the background with a note being written: it's kept, and stays open. */
    @Test
    fun aNoteBeingWrittenIsKeptWhenTheAppGoesToTheBackground() {
        val at = java.time.LocalDateTime.of(2027, 3, 1, 9, 0)
        var notes by mutableStateOf(listOf<com.alayshoo.nuo.ui.notes.Note>())
        var onTab by mutableStateOf(true)
        var ids = 0L
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
        }
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        compose.mainClock.autoAdvance = false
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                NuoTheme {
                    if (onTab) com.alayshoo.nuo.ui.notes.NotesTab(
                        notes = notes, view = com.alayshoo.nuo.ui.notes.NotesView.All, onView = {},
                        onSave = { n, _ -> notes = if (notes.any { it.id == n.id }) notes.map { if (it.id == n.id) n else it } else notes + n },
                        onDelete = {}, onEmptyBin = {}, onOpenMenu = {}, now = at,
                        newId = { --ids },
                    )
                }
            }
        }
        val body = androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("note-body"))
        advance(1_000)
        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        compose.onNode(body, useUnmergedTree = true).performTextReplacement("Call the plumber")
        advance(500)
        compose.runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED }
        advance(1_000)
        org.junit.Assert.assertEquals(listOf("Call the plumber"), notes.map { it.body })
        // Still open, now as the note kept: more typed is kept to it, not as another.
        compose.runOnIdle { owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED }
        advance(500)
        compose.onNode(body, useUnmergedTree = true).performTextReplacement("Call the plumber about the sink")
        advance(500)
        onTab = false; advance(1_000)
        org.junit.Assert.assertEquals(listOf("Call the plumber about the sink"), notes.map { it.body })
    }
}
