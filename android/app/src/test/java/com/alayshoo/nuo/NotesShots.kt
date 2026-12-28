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
        compose.onNodeWithContentDescription("Colour").performClick(); advance(1_000)
        save("light_4_text_note_colours")
        compose.onNodeWithContentDescription("Labels").performClick(); advance(1_000)
        save("light_5_labels")
        compose.onNodeWithContentDescription("Back").performClick(); advance(500)

        compose.onNodeWithContentDescription("New note").performClick(); advance(1_500)
        save("light_6_new_note")
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)

        compose.onAllNodesWithText("Recipes")[0].performClick(); advance(1_000)
        save("light_7_label_filter")
        compose.onAllNodesWithText("All")[0].performClick(); advance(800)

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        save("light_8_menu")
        dark = true; advance(1_500)
        save("dark_8_menu")
        dark = false
        compose.onAllNodesWithText("Bin")[0].performClick(); advance(1_500)
        save("light_9_bin")

        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onAllNodesWithText("Notes")[0].performClick(); advance(1_000)
        compose.onNodeWithTag("notes-search").performTextInput("lisbon"); advance(1_000)
        save("light_10_search")
    }
}
