package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.ui.chat.ChatScreen
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Chat mock-up captures for design review. See ScreenshotCaptures for how to pull them. */
@RunWith(AndroidJUnit4::class)
class ChatCaptures {

    @get:Rule
    val compose = createComposeRule()

    private val outDir: File by lazy {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        File(ctx.filesDir, "captures").apply { mkdirs() }
    }

    private fun SemanticsNodeInteraction.save(name: String) {
        val bitmap = captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The ball plus the air above it, cropped from the whole screen (hops leave its bounds). */
    private fun saveBall(name: String) {
        val b = compose.onNodeWithContentDescription("Nuo").fetchSemanticsNode().boundsInRoot
        val screen = compose.onRoot().captureToImage().asAndroidBitmap()
        val pad = b.width * 0.3f
        val left = (b.left - pad).toInt().coerceAtLeast(0)
        val top = (b.bottom - b.width * 2.2f).toInt().coerceAtLeast(0)
        val right = (b.right + pad).toInt().coerceAtMost(screen.width)
        val bottom = (b.bottom + pad * 0.5f).toInt().coerceAtMost(screen.height)
        val crop = Bitmap.createBitmap(screen, left, top, right - left, bottom - top)
        File(outDir, "$name.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The demo conversation open; with [ask], a message on its way that Nuo takes a minute to answer. */
    private fun start(ask: String? = null) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = rememberCoroutineScope()
            val chats = remember { Chats(DemoChats(replyDelayMs = 60_000), scope) }
            LaunchedEffect(Unit) {
                if (ask == null) chats.open(1) else chats.send(ask)
            }
            NuoTheme {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    ChatScreen(chats, ballSeed = 7L)
                }
            }
        }
    }

    private fun advance(ms: Long) = compose.mainClock.advanceTimeBy(ms)

    /** Whole screen at key moments of the live exchange, plus the steps opened. */
    @Test
    fun conversation() {
        start()
        advance(2_000)
        compose.onRoot().save("chat_answered")
        compose.onAllNodesWithText("Thought it through, used 1 tool")[0].performClick()
        advance(1_000)
        compose.onRoot().save("chat_steps_open")
        compose.onAllNodesWithText("Used Python")[0].performClick()
        advance(1_000)
        compose.onRoot().save("chat_step_open")
    }

    /** Nuo at rest, large, beside the brainstorm drawing, to check the pose and eye curvature. */
    @Test
    fun restingPoseVsDesign() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme {
                Row(
                    Modifier.background(MaterialTheme.colorScheme.surface).padding(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(32.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    NuoBall(NuoMood.Idle, size = 160.dp, seed = 7L)
                    Image(painterResource(R.drawable.nuo_mark), null, Modifier.size(160.dp))
                }
            }
        }
        advance(600)
        compose.onRoot().save("rest_vs_design")
    }

    /** The ball while working: frames every 40 ms through a couple of hops. */
    @Test
    fun hopping() {
        start(ask = "How much did I spend this month?")
        advance(1_200)
        repeat(36) { i ->
            saveBall("hop_%02d".format(i))
            advance(40)
        }
    }

    /** The ball idling: one frame every 700 ms for 20 seconds. */
    @Test
    fun idling() {
        start(ask = null)
        advance(8_000)
        repeat(30) { i ->
            saveBall("idle_%02d".format(i))
            advance(700)
        }
    }
}
