package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Stopping Nuo as it answers, and finding a chat by what was said in it. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class StopAndSearchTest {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "around").apply { mkdirs() }

    private fun save(name: String) {
        val b = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    /** The middle of a button, across the screen. */
    private fun x(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.center.x

    private fun start(demo: DemoChats, dark: Boolean = false): Session {
        val session = Session.demo(DemoLedger.ledger, chats = demo)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo) } }
        advance(2_000)
        return session
    }

    private fun stopping(dark: Boolean) {
        val theme = if (dark) "dark" else "light"
        val demo = DemoChats()
        val session = start(demo, dark)
        compose.onNodeWithTag("stop").assertDoesNotExist()
        val end = x("mic")
        demo.hold = CompletableDeferred()
        compose.onNodeWithTag("composer").performTextInput("How much did I save this year?"); advance(300)
        compose.onNodeWithTag("send").performClick(); advance(1_500)
        compose.onNodeWithTag("stop").assertIsDisplayed()
        // The microphone has moved over for it, to its left.
        compose.onNodeWithTag("mic").assertIsDisplayed()
        assertTrue(x("mic") < x("stop"))
        assertEquals(end, x("stop"), 2f)
        save("stop_1_answering_$theme")
        compose.onNodeWithTag("composer").performTextInput("Only since March"); advance(700)
        // Something to send: the same button is the arrow, until it's gone again.
        compose.onNodeWithTag("send").assertIsDisplayed()
        assertEquals(end, x("send"), 2f)
        compose.onNodeWithTag("stop").assertDoesNotExist()
        compose.onNodeWithTag("mic").assertDoesNotExist()
        save("stop_2_typing_$theme")
        compose.onNodeWithTag("composer").performTextClearance(); advance(700)
        compose.onNodeWithTag("stop").performClick(); advance(2_000)
        save("stop_3_stopped_$theme")
        compose.onNodeWithTag("stop").assertDoesNotExist()
        // What it had written stays, and so does what is typed.
        val last = session.chats.exchanges.last()
        assertEquals("In the demo there is no model behind me,", last.reply)
        assertEquals(end, x("mic"), 2f)
        compose.onNodeWithText("You stopped Nuo here.").assertIsDisplayed()
    }

    @Test fun stoppingNuo() = stopping(dark = false)

    @Test fun stoppingNuoAtNight() = stopping(dark = true)

    /** Sending while Nuo answers, a second tap on the arrow lands on what is now the stop button: Nuo goes on. */
    @Test
    fun aDoubleTapOnSendDoesNotStopNuo() {
        val demo = DemoChats()
        val session = start(demo)
        demo.hold = CompletableDeferred()
        compose.onNodeWithTag("composer").performTextInput("How much did I save this year?"); advance(300)
        compose.onNodeWithTag("send").performClick(); advance(1_500)
        compose.onNodeWithTag("composer").performTextInput("Only since March"); advance(700)
        compose.onNodeWithTag("send").performClick(); advance(100)
        compose.onNodeWithTag("stop").performClick(); advance(100)
        assertTrue(!session.chats.stoppingHere && session.chats.exchanges.none { it.stop == com.alayshoo.nuo.server.Stop.Stopped })
        advance(500)
        compose.onNodeWithTag("stop").assertIsDisplayed()
    }

    @Test
    fun aChatIsFoundByWhatWasSaid() {
        val session = start(DemoChats())
        compose.onNodeWithContentDescription("Menu").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Clear search").assertDoesNotExist()
        // In no title, but said in a chat.
        compose.onNode(hasSetTextAction() and hasText("Search chats")).performTextInput("groceries"); advance(1_500)
        save("chat_search_light")
        compose.onNodeWithText("In messages").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear search").performClick(); advance(1_000)
        compose.onNodeWithText("In messages").assertDoesNotExist()
        compose.onNode(hasSetTextAction() and hasText("Search chats")).performTextInput("zzzz"); advance(1_500)
        compose.onNodeWithText("Nothing matches \u201czzzz\u201d").assertIsDisplayed()
        save("chat_search_none")
    }

    /** Opened from a search, a long chat shows the message it was found by, not its end. */
    @Test
    fun aFoundMessageIsWhereItsChatOpens() {
        val demo = DemoChats()
        val session = start(demo)
        val long = kotlinx.coroutines.runBlocking { demo.main()!! }
        val first = long.exchanges.first { it.message.isNotEmpty() }
        assertTrue(long.exchanges.size > 2)
        compose.runOnUiThread { session.chats.openAt(long.id, first.turnId) }
        advance(2_500)
        assertEquals(null, session.chats.goTo)
        save("chat_opened_at_message")
        compose.onNodeWithText(first.message).assertIsDisplayed()
    }
}
