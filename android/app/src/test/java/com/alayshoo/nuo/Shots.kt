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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.chat.DemoHistory
import com.alayshoo.nuo.ui.shell.ChatDrawer
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.GroupLabel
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

    /** The typing box at rest, with one line, and past its six-line cap; a wide table, at rest and panned. */
    @Test
    fun chat() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(initial = Destination.Nuo) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(9_000)
            save("chat_${theme}_table")
            compose.onNodeWithTag("table").performTouchInput { swipeLeft(startX = right * 0.9f, endX = left, durationMillis = 400) }
            advance(1_500)
            save("chat_${theme}_table_panned")
            compose.onNodeWithTag("composer").performTextInput("How did I sleep last night?")
            advance(800)
            save("chat_${theme}_typing")
            compose.onNodeWithTag("composer").performTextReplacement(
                "Can you compare my sleep this month with last month, and tell me whether the late nights " +
                    "line up with the days I spent more on takeaways? I have a feeling they do, especially " +
                    "on weekends, but I would like to see it in numbers. Also check whether my resting heart " +
                    "rate goes up after those nights, and if it does, by how much on average. And then suggest " +
                    "one small change I could try next week.",
            )
            advance(800)
            save("chat_${theme}_typing_long")
            compose.onNodeWithTag("composer").performTextReplacement("")
            advance(800)
        }
    }

    /** The menu with each candidate style for its group labels, light and dark. */
    @Test
    fun groupLabels() {
        var dark by mutableStateOf(false)
        var option by mutableStateOf(GroupLabel.Current)
        compose.setContent {
            NuoTheme(dark = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceDim)) {
                    ChatDrawer(
                        chats = DemoHistory.chats, selected = DemoHistory.CURRENT,
                        onSelect = {}, onNewChat = {}, onSettings = {},
                        groupLabel = option,
                        modifier = Modifier.width(340.dp).fillMaxHeight(0.72f),
                    )
                }
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            for (o in GroupLabel.entries) {
                option = o
                compose.waitForIdle()
                save("labels_${theme}_${o.ordinal}_${o.name}")
            }
        }
    }
}
