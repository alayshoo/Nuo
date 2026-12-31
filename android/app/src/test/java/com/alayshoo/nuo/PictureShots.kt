package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A photo in the chat, tapped to fill the screen, zoomed and closed. Output: app/build/shots/picture_*.png. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class PictureShots {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
    private val demo = DemoChats()
    private val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, chats = demo)

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        Thread.sleep(2) // The picture is decoded on another thread.
    }

    private fun viewer(): Bitmap = compose.onNode(isDialog()).captureToImage().asAndroidBitmap()

    private fun save(name: String): Bitmap = viewer().also { b ->
        File(outDir, "picture_$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shown() = compose.onAllNodesWithTag("picture-viewer").fetchSemanticsNodes().isNotEmpty()

    private fun start() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme { NuoShell(session, initial = Destination.Nuo) } }
        advance(2_000)
    }

    @Test
    fun aSentPhotoOpensZoomsAndCloses() {
        start()
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Payslip and a pharmacy receipt")[0].performClick()
        advance(3_000)
        repeat(8) {
            if (compose.onAllNodesWithContentDescription("receipt.jpg").fetchSemanticsNodes().isNotEmpty()) return@repeat
            compose.onNodeWithTag("conversation").performTouchInput { swipeDown() }
            advance(1_200)
        }
        compose.onNodeWithContentDescription("receipt.jpg").performClick()
        advance(1_500)
        assertTrue(shown())
        val whole = save("whole")
        // Black above and below the picture, which is as wide as the screen.
        assertEquals(0xFF000000.toInt(), whole.getPixel(whole.width / 2, whole.height - 20))

        compose.onNodeWithTag("picture-zoom").performTouchInput { doubleClick(center) }
        advance(1_500)
        val close = save("double_tapped")
        assertFalse(close.getPixel(close.width / 2, close.height - 20) == 0xFF000000.toInt())
        // The bar goes with a tap, and comes back with another.
        compose.onNodeWithTag("picture-zoom").performTouchInput { click(center) }
        advance(1_000)
        assertTrue(compose.onAllNodesWithTag("picture-close").fetchSemanticsNodes().isEmpty())
        // Still zoomed in.
        val bare = save("no_bar")
        assertFalse(bare.getPixel(bare.width / 2, bare.height - 20) == 0xFF000000.toInt())
        compose.onNodeWithTag("picture-zoom").performTouchInput { click(center) }
        advance(1_000)
        compose.onNodeWithTag("picture-zoom").performTouchInput { doubleClick(center) }
        advance(1_500)
        assertEquals(0xFF000000.toInt(), viewer().let { it.getPixel(it.width / 2, it.height - 20) })

        compose.onNodeWithTag("picture-zoom").performTouchInput {
            pinch(center - Offset(60f, 60f), center - Offset(360f, 360f), center + Offset(60f, 60f), center + Offset(360f, 360f))
        }
        advance(1_000)
        val pinched = save("pinched")
        assertFalse(pinched.getPixel(pinched.width / 2, pinched.height - 20) == 0xFF000000.toInt())

        compose.onNodeWithTag("picture-close").performClick()
        advance(1_000)
        assertFalse(shown())
        assertNull(session.chats.viewing)
    }

    @Test
    fun aPhotoWaitingInTheBoxOpensAndGoesWithTheLock() {
        start()
        session.chats.attach(demo.picked())
        advance(1_000)
        compose.onNodeWithContentDescription("receipt.jpg").performClick()
        advance(1_500)
        assertTrue(shown())
        assertNotNull(session.chats.viewing)
        // Locked: nothing of it stays on screen.
        session.chats.reset()
        advance(1_000)
        assertFalse(shown())
    }
}
