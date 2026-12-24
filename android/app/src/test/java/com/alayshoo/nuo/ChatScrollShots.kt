package com.alayshoo.nuo

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * How the conversation moves: what the person does moves it once, smoothly,
 * and nothing else does. The positions are checked frame by frame, and a few
 * moments kept as pictures.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ChatScrollShots {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
    private val demo = DemoChats()
    private var keyboard by mutableStateOf(0)

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeBy(ms)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }
    private fun save(name: String) {
        val b = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun top(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().maxOfOrNull { it.positionInRoot.y }

    private fun start() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val chats = androidx.compose.runtime.remember { Chats(demo, scope) }
            androidx.compose.runtime.LaunchedEffect(Unit) { chats.open(1) }
            NuoTheme(dark = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(bottom = keyboard.dp)) { ChatScreen(chats, ballSeed = 7L) }
            }
        }
        advance(2_000)
    }

    private val question = "What's my savings rate this year?"
    private val answer = "So far this year you kept 18% of what came in: 41,200 in, 33,800 out, 7,400 kept. " +
        "That is up from 12% over the same months last year, mostly because rent stopped rising in March " +
        "and eating out fell by about a third.\n\n" +
        "The best month was June, at 31%, when the bonus came in and nothing large went out. The weakest " +
        "was August, at 2%, with the holiday and the car's service in the same few weeks.\n\n" +
        "If you keep to the pace of the last three months, you'd end the year near 20%, which would cover " +
        "the emergency fund goal by November."

    private fun type(text: String) {
        compose.onNodeWithTag("composer").performTextInput(text)
        advance(1_000)
    }

    private fun send() = compose.onNodeWithTag("send").performClick()

    private fun composerTop() = compose.onNodeWithTag("composer").fetchSemanticsNode().positionInRoot.y

    /** Nuo at work on a message until [finish]; what it writes meanwhile goes through [pieces]. */
    private var pieces = Channel<String>(Channel.UNLIMITED)
    private fun hold() {
        pieces = Channel(Channel.UNLIMITED)
        demo.writing = pieces
        demo.hold = CompletableDeferred()
    }
    private fun write(text: String) = text.split(" ").chunked(4).forEach { pieces.trySend(it.joinToString(" ") + " "); advance(80) }
    private fun finish() {
        pieces.close()
        demo.hold?.complete(Unit)
        advance(2_000)
    }

    /** A message just sent glides to the top, one way and without a jump, and its answer fills the space below it. */
    @Test
    fun sending() {
        start()
        hold()
        type("$question\nAnd last year?\nCompare them month by month.")
        send()
        val path = List(60) { advance(16); top(question)!! }
        path.zipWithNext { a, b ->
            assertTrue("Went back from $a to $b: $path", b <= a + 1f)
            assertTrue("Jumped from $a to $b: $path", a - b < 250f)
        }
        val sent = path.last()
        assertTrue("Not at the top: $sent", sent < 300f)

        write(answer.take(200))
        assertEquals("Moved as the answer came in", sent, top(question)!!, 1f)
        save("scroll_answering")
        // Another message has to wait, and says so.
        type("Thanks")
        send()
        advance(500)
        compose.onNodeWithText("Nuo is still answering. You can send this once it's done.").assertExists()
        save("scroll_busy")
        finish()
        compose.onAllNodesWithText("Used 1 tool").assertCountEquals(1)
        compose.onAllNodesWithText("Nuo is still answering. You can send this once it's done.").assertCountEquals(0)
        assertEquals("Moved as the answer landed", sent, top(question)!!, 1f)
    }

    /** From far up the conversation, a message sent still ends at the top. */
    @Test
    fun sendingFromFarUp() {
        start()
        hold()
        repeat(4) {
            compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 1_500f, durationMillis = 200) }
            advance(1_500)
        }
        type(question)
        send()
        advance(1_500)
        assertTrue("Not at the top: ${top(question)}", top(question)!! < 300f)
        finish()
    }

    /** A message longer than the screen shows its end, with room under it for the answer. */
    @Test
    fun sendingALongMessage() {
        start()
        hold()
        type((1..60).joinToString("\n") { "Line $it of a long message" } )
        send()
        advance(1_500)
        val working = top("Working on it")!!
        assertTrue("The answer starts out of sight: $working", working in 300f..1_300f)
        save("scroll_long_message")
        finish()
    }

    /** With the end in view, the keyboard and a growing typing box push it up; it comes back as they go. */
    @Test
    fun keyboardOverTheEnd() {
        start()
        val end = "claude-sonnet-5.5 · \$0.006"
        val before = top(end)!!
        keyboard = 300
        advance(500)
        assertTrue("Covered by the keyboard", top(end)!! < composerTop())
        type("One\nTwo\nThree\nFour")
        assertTrue("Covered by the typing box", top(end)!! < composerTop())
        save("scroll_keyboard")
        compose.onNodeWithTag("composer").performTextClearance()
        keyboard = 0
        advance(1_000)
        assertEquals(before, top(end)!!, 2f)
    }

    /** Reading further up, neither the keyboard nor typing moves anything; the arrow goes back down. */
    @Test
    fun readingFurtherUp() {
        start()
        compose.onAllNodesWithTag("jump-to-latest").assertCountEquals(0)
        compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 1_100f, durationMillis = 300) }
        advance(2_000)
        val line = "And eating out, month by month"
        val before = top(line)!!
        keyboard = 300
        advance(500)
        type("H")
        assertEquals(before, top(line)!!, 1f)
        save("scroll_further_up")
        compose.onNodeWithTag("jump-to-latest").performClick()
        advance(1_500)
        assertTrue("Not at the end", top("claude-sonnet-5.5 · \$0.006")!! < composerTop())
        compose.onAllNodesWithTag("jump-to-latest").assertCountEquals(0)
    }

    /** The empty edge of the typing box, above its line of text, starts typing too. */
    @Test
    fun tappingBesideTheText() {
        start()
        val field = compose.onNodeWithTag("composer")
        field.assertIsNotFocused()
        val box = field.fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput { click(Offset(box.center.x, box.top - 15f)) }
        advance(300)
        field.assertIsFocused()
    }
}
