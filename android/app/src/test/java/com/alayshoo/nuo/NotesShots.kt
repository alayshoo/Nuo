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
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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

        compose.onNodeWithTag("note-1").performClick(); advance(1_500)
        save("light_3_list_note")
        dark = true; advance(1_500)
        save("dark_3_list_note")
        dark = false; advance(1_000)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithTag("note-3").performClick(); advance(1_500)
        save("light_4_linked_note")
        compose.onNodeWithContentDescription("Colour").performClick(); advance(1_500)
        save("light_5_colour_tray")
        compose.onNodeWithContentDescription("Lavender").performClick(); advance(1_500)
        save("light_5b_colour_picked")
        compose.onNodeWithContentDescription("Link to the calendar").performClick(); advance(1_500)
        save("light_6_link_tray")
        compose.onNodeWithContentDescription("Move to bin").performClick(); advance(1_500)
        save("light_7_delete_tray")
        dark = true; advance(1_500)
        save("dark_7_delete_tray")
        dark = false; advance(1_000)
        compose.onAllNodesWithText("Cancel")[0].performClick(); advance(1_500)

        // From the note to the calendar: the event opens there, with the note linked.
        compose.onNodeWithTag("linked-19").performClick(); advance(3_000)
        save("light_8_calendar_event_notes")
        compose.onAllNodesWithText("Add another note")[0].performClick(); advance(1_500)
        save("light_9_calendar_pick_note")
        // And back: a new note for the event, opened in Notes.
        compose.onAllNodesWithText("New note")[0].performClick(); advance(3_000)
        save("light_10_note_from_event")
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        save("light_11_new_note")
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        save("light_12_menu")
        dark = true; advance(1_500)
        save("dark_12_menu")
        dark = false
        compose.onAllNodesWithText("Bin")[0].performClick(); advance(1_500)
        save("light_13_bin")

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onAllNodesWithText("Notes")[0].performClick(); advance(1_000)
        compose.onNodeWithTag("notes-search").performTextInput("porto"); advance(1_000)
        save("light_14_search")
    }
}
