package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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

/**
 * Design-review screenshots rendered on the JVM (no emulator), in seconds.
 * Run: ./gradlew :app:testDebugUnitTest --tests '*Shots*'
 * Output: app/build/shots/. Not assertions.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class Shots {

    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) = compose.mainClock.advanceTimeBy(ms)

    /** The menu opening over the chat, fully open, and searching, in both themes. */
    @Test
    fun menu() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(initial = Destination.Nuo) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(9_000)
            save("${theme}_chat")
            compose.onNodeWithContentDescription("Menu").performClick()
            var t = 0L
            for (at in listOf(48L, 96, 160, 240, 400, 1_000)) {
                advance(at - t)
                t = at
                save("menu_${theme}_%04d".format(at))
            }
            compose.onNodeWithText("Search chats").performClick()
            advance(1_000)
            save("menu_${theme}_search")
            compose.onAllNodesWithText("Holiday savings plan")[0].performClick()
            advance(1_000)
        }
    }
}
