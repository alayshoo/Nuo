package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.shell.CalendarDrawer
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

/** Getting around the app: the dock always gets you to its tab, everything can be reached, and nothing goes for good on one tap. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class WayAroundTest {
    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "around").apply { mkdirs() }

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

    private fun start(at: Destination) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) { NuoShell(remember { Session.demo(DemoLedger.ledger) }, initial = at) }
        }
        advance(2_000)
    }

    /** A tab on the dock, which shares its name with titles and menu rows. */
    private fun dock(name: String) = compose.onNode(hasContentDescription(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))

    private fun count(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().size

    @Test
    fun aTabPickedFromSettingsShows() {
        start(Destination.Nuo)
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Settings").performClick(); advance(1_500)
        compose.onNodeWithText("Chat model").assertIsDisplayed()
        dock("Notes").performClick(); advance(1_500)
        save("tab_from_settings")
        assertEquals("Settings still cover the tab", 0, count("Chat model"))
    }

    @Test
    fun theOpenTabTappedAgainClosesWhatCoversIt() {
        start(Destination.Finance)
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onNodeWithText("Goals").performClick(); advance(1_500)
        assertEquals(0, compose.onAllNodesWithTag("net-worth").fetchSemanticsNodes().size)
        dock("Finance").performClick(); advance(1_500)
        compose.onNodeWithTag("net-worth").assertIsDisplayed()
    }

    @Test
    fun manyCalendarsLeaveManageInReach() {
        var managed = 0
        compose.setContent {
            NuoTheme(dark = false) {
                CalendarDrawer(
                    CalendarView.Agenda, {}, (1L..14L).map { Cal(it, "Calendar $it", EventTint.Pink) },
                    onToggle = {}, onManage = { managed++ },
                )
            }
        }
        compose.onNodeWithText("Manage calendars").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, managed)
    }

    @Test
    fun emptyingTheBinAsksFirst() {
        start(Destination.Notes)
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onAllNodesWithText("Bin")[0].performClick(); advance(1_500)
        assertTrue(count("Draft") > 0)
        compose.onNodeWithText("Empty bin").performClick(); advance(1_500)
        save("bin_asks")
        assertTrue("The bin emptied on one tap", count("Draft") > 0)
        compose.onNodeWithText("Tap again to empty").performClick(); advance(1_500)
        assertEquals(0, count("Draft"))
    }

    /** Put away or binned in one tap, a note comes back as it was: pinned, and in its place. */
    @Test
    fun aNotePutAwayCanBeUndone() {
        start(Destination.Notes)
        for ((button, said) in listOf("Archive" to "Archived", "Move to bin" to "Moved to bin")) {
            compose.onNodeWithTag("note-1").performClick(); advance(1_500)
            compose.onNodeWithContentDescription(button).performClick(); advance(1_500)
            compose.onNodeWithTag("note-1").assertDoesNotExist()
            compose.onNodeWithText(said).assertIsDisplayed()
            save("undo_${button.lowercase().replace(' ', '_')}")
            compose.onNodeWithText("Undo").performClick(); advance(1_500)
            compose.onNodeWithTag("note-1").assertIsDisplayed()
            compose.onNodeWithTag("note-moved").assertDoesNotExist()
            // Still pinned.
            compose.onNodeWithTag("note-1").performClick(); advance(1_500)
            compose.onNodeWithContentDescription("Unpin").assertExists()
            compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)
        }
        // Left alone, the offer goes after a few seconds and the note stays where it went.
        compose.onNodeWithTag("note-1").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Move to bin").performClick(); advance(12_000)
        compose.onNodeWithTag("note-moved").assertDoesNotExist()
        compose.onNodeWithTag("note-1").assertDoesNotExist()
        // From the bin it goes for good, so there it still asks.
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onAllNodesWithText("Bin")[0].performClick(); advance(1_500)
        compose.onNodeWithTag("note-1").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Delete for good").performClick(); advance(1_500)
        compose.onNodeWithText("Delete this note for good? It can't be brought back.").assertIsDisplayed()
    }

    @Test
    fun aListIsWrittenWithoutLeavingTheKeyboard() {
        start(Destination.Notes)
        compose.onNodeWithContentDescription("New list").performClick(); advance(1_500)
        compose.onNode(isFocused() and hasSetTextAction()).performTextInput("Bread")
        // Next straight after a word, before the page has caught up with it.
        compose.onNode(isFocused() and hasSetTextAction()).performImeAction(); advance(1_000)
        compose.onNode(isFocused() and hasSetTextAction()).performTextInput("Butter"); advance(300)
        save("list_typed")
        compose.onNodeWithTag("item-Bread", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("item-Butter", useUnmergedTree = true).assertExists()
        // A line started and never written isn't kept.
        compose.onNode(isFocused() and hasSetTextAction()).performImeAction(); advance(1_000)
        compose.onNodeWithTag("item-", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)
        compose.onAllNodesWithText("Butter")[0].performClick(); advance(1_500)
        compose.onNodeWithTag("item-Butter", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("item-", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun aNewNoteIsReadyToType() {
        start(Destination.Notes)
        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        save("new_note")
        compose.onNode(isFocused() and hasSetTextAction()).performTextInput("Hello"); advance(300)
        assertTrue(compose.onAllNodes(hasText("Hello")).fetchSemanticsNodes().isNotEmpty())
    }

    /** As with the keyboard up, or a small phone on its side. */
    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h480dp-420dpi")
    fun suggestionsCanBeReachedOnAShortScreen() {
        start(Destination.Nuo)
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("New chat").performClick(); advance(1_500)
        save("short_welcome")
        val last = compose.onNodeWithText("What could I cut back on?")
        // Scrolled by hand: it counts as in view while it's only under the typing box.
        compose.onNodeWithText("What would you like to know?").performTouchInput { swipeUp(startY = bottom, endY = bottom - 600f, durationMillis = 300) }
        advance(1_000)
        save("short_welcome_scrolled")
        val box = compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot
        assertTrue("Under the typing box", last.fetchSemanticsNode().boundsInRoot.bottom <= box.top)
    }
}
