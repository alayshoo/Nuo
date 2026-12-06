package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Captures images for design review; not assertions.
 * Saved in the app's private files (debug builds only), under captures/.
 * Pull with: adb exec-out run-as com.alayshoo.nuo tar c files/captures | tar x
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotCaptures {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val outDir: File by lazy {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        File(ctx.filesDir, "captures").apply { mkdirs() }
    }

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The whole app in both themes: Home, then the chat with the steps and one step open. */
    @Test
    fun themes() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger), defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithContentDescription("Home").performClick()
            compose.mainClock.advanceTimeBy(1_000)
            save("${theme}_home")
            compose.onNodeWithContentDescription("Nuo").performClick()
            compose.mainClock.advanceTimeBy(9_000)
            compose.onAllNodesWithText("Reasoned, used 2 tools")[0].performClick()
            compose.mainClock.advanceTimeBy(600)
            compose.onAllNodesWithText("Used ledger.search")[0].performClick()
            compose.mainClock.advanceTimeBy(1_000)
            save("${theme}_chat")
        }
    }

    /** The menu opening over the chat, frame by frame, then fully open, in both themes. */
    @Test
    fun menu() {
        var dark by mutableStateOf(false)
        // Edge to edge like the real app, so the sheet has a status bar to clear.
        compose.runOnUiThread { compose.activity.enableEdgeToEdge() }
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger), initial = com.alayshoo.nuo.ui.shell.Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            compose.mainClock.advanceTimeBy(9_000)
            compose.onNodeWithContentDescription("Menu").performClick()
            var t = 0L
            for (at in listOf(96L, 200, 1_000)) {
                compose.mainClock.advanceTimeBy(at - t)
                t = at
                save("menu_${theme}_%04d".format(at))
            }
            // Tapping search fades settings and new chat away; the bar takes their place.
            compose.onNodeWithText("Search chats").performClick()
            compose.mainClock.advanceTimeBy(1_000)
            save("menu_${theme}_search")
            // Back ends the search, then closes the menu.
            repeat(2) {
                compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.mainClock.advanceTimeBy(1_000)
            }
        }
    }

    /**
     * Home -> Health with the animation clock paused, frame by frame, so the
     * springs can be judged regardless of how fast the device is.
     */
    @Test
    fun switchingTabs() {
        compose.setContent { NuoTheme { NuoShell(com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger), defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription("Health").performClick()
        var t = 0L
        for (at in listOf(0L, 32, 64, 96, 128, 160, 224, 320, 480, 800)) {
            compose.mainClock.advanceTimeBy(at - t)
            t = at
            save("switch_%03d".format(at))
        }
    }

    @Test
    fun icons() {
        compose.setContent { IconSheet() }
        save("icons")
    }
}

private val IconSize: Dp = 96.dp

/** The launcher icon under common launcher masks, the themed icon, and the splash. */
@Composable
private fun IconSheet() {
    NuoTheme {
        Column(
            Modifier.fillMaxWidth().background(NuoPalette.Canvas).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Caption("Launcher icon: circle, squircle, rounded square")
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                LauncherIcon(CircleShape)
                LauncherIcon(RoundedCornerShape(30))
                LauncherIcon(RoundedCornerShape(16))
            }
            Caption("Themed icon (Android 13+), two wallpapers")
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                ThemedIcon(bg = Color(0xFFD8E6E3), fg = Color(0xFF1E4D47))
                ThemedIcon(bg = Color(0xFF2B3533), fg = Color(0xFFB4CCC7))
            }
        }
    }
}

@Composable
private fun Caption(text: String) =
    Text(text, style = MaterialTheme.typography.labelLarge, color = NuoPalette.IconActive)

/** An adaptive icon shows the middle 72 of its 108 dp layers. */
@Composable
private fun LauncherIcon(shape: Shape) {
    Box(Modifier.size(IconSize).clip(shape).background(NuoPalette.Pink), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.requiredSize(IconSize * 1.5f))
    }
}

@Composable
private fun ThemedIcon(bg: Color, fg: Color) {
    Box(Modifier.size(IconSize).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Image(
            painterResource(R.drawable.ic_launcher_monochrome), null,
            Modifier.requiredSize(IconSize * 1.5f),
            colorFilter = ColorFilter.tint(fg),
        )
    }
}
