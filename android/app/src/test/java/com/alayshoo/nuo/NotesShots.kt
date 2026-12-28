package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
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
        compose.mainClock.advanceTimeBy(ms)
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

        compose.onNodeWithContentDescription("Show as a list").performClick(); advance(1_000)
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
        save("light_6_delete_tray")
        dark = true; advance(1_500)
        save("dark_6_delete_tray")
        dark = false; advance(1_000)
        compose.onAllNodesWithText("Cancel")[0].performClick(); advance(1_500)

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
}
