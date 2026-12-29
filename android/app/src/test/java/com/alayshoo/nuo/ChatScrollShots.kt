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
import androidx.compose.ui.test.assert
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
import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.ChatReply
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.Conversation
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.ServerError
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.TurnEvent
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private lateinit var chats: Chats

    /** The demo, with a server's slowness, failures and messages of its own when a test asks for them. */
    private val server = object : ChatBackend by demo {
        var openDelay = 0L
        var fail = false
        var report: Exchange? = null
        var file: com.alayshoo.nuo.server.ChatFile? = null

        override suspend fun conversation(id: Long): Conversation {
            delay(openDelay)
            return demo.conversation(id).let { c -> report?.takeIf { id == 1L }?.let { c.copy(exchanges = c.exchanges + it) } ?: c }
        }

        override suspend fun conversations() = demo.conversations().map { if (it.id == 1L && report != null) it.copy(main = true, unread = 1) else it }

        override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
            if (fail) throw ServerError(500, "internal", null)
            val reply = demo.chatStream(conversationId, message, attachments, dictated, onEvent)
            return file?.let { reply.copy(exchange = reply.exchange.copy(files = listOf(it))) } ?: reply
        }
    }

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

    /** The foot of the icons under the last answer on screen, inside their taller touch targets. */
    private fun end() = compose.onAllNodesWithTag("answer-details").fetchSemanticsNodes().maxOfOrNull { it.positionInRoot.y + it.size.height * 33f / 48 }

    /** Chat 2, 201 turns long: the phone kept the last 30 as they were before the newest was written. */
    private fun turn(i: Int) = Exchange(1_000L + i, "Question $i.", emptyList(), emptyList(), "Answer $i.", Stop.Done, emptyList(), 0.01, null)
    private var gate = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var stored = (1..201).map(::turn)
    /** How often the microphone was started. */
    private var recordings = 0
    private val microphone = object : com.alayshoo.nuo.ui.chat.VoiceInput {
        override val recording = false
        override val levels = emptyList<Float>()
        override val elapsedMs = 0L
        override fun start(): Boolean { recordings++; return true }
        override fun stop(): ByteArray? = null
        override fun cancel() {}
    }

    private fun startKept() {
        shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val slow = object : ChatBackend by demo {
            override suspend fun conversation(id: Long): Conversation {
                gate.await()
                return Conversation(2, "A long one", stored)
            }

            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
                stored = stored + turn(202).copy(message = message)
                throw com.alayshoo.nuo.server.Unreachable(java.net.SocketException("Connection reset"))
            }
        }
        val keeper = object : com.alayshoo.nuo.server.ChatKeeper {
            override suspend fun list() = null
            override suspend fun chat(id: Long?) = Conversation(2, "A long one", (171..200).map(::turn), earlierCostUsd = 1.7) to 1L
            override suspend fun behind() = emptyList<Long>()
            override fun forget(id: Long) {}
        }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val chats = androidx.compose.runtime.remember { Chats(slow, scope, keeper = keeper).also { this.chats = it } }
            androidx.compose.runtime.LaunchedEffect(Unit) { chats.open(2) }
            NuoTheme(dark = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { ChatScreen(chats, ballSeed = 7L, voiceInput = microphone) }
            }
        }
        advance(2_000)
    }

    /** A chat opened on the messages kept on the phone is still at its end once the server's are in. */
    @Test
    fun keptMessagesCatchUpAtTheEnd() {
        startKept()
        assertTrue(top("Answer 200.") != null)
        save("chat-sync-1-syncing")
        // A message waits for the sync in the box, with the arrow dimmed.
        val waiting = androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Not available yet")
        compose.onNodeWithTag("mic").assert(waiting).performClick()
        advance(500)
        assertEquals(0, recordings)
        type("Hello")
        send(); advance(500)
        compose.onNodeWithTag("send").assert(waiting)
        assertNull(chats.pending)
        assertEquals("Hello", chats.draft)
        save("chat-sync-1-waiting")
        gate.complete(Unit)
        advance(1_000)
        compose.onNodeWithTag("send").assert(waiting.not())
        compose.onNodeWithTag("composer").performTextClearance()
        advance(1_000)
        compose.onNodeWithTag("mic").assert(waiting.not()).performClick()
        advance(500)
        assertEquals(1, recordings)
        assertTrue(chats.canSend)
        assertTrue("the newest answer shows", top("Answer 201.") != null)
        save("chat-sync-2-synced")
    }

    /** A message whose answer got lost, found by the sync: it stays where it was, with its answer. */
    @Test
    fun aLostMessageKeepsItsPlaceWhenTheSyncFindsIt() {
        startKept()
        gate.complete(Unit)
        advance(1_000)
        gate = kotlinx.coroutines.CompletableDeferred()
        type("Did it arrive?")
        send(); advance(300)
        assertTrue(chats.pending!!.lost)
        compose.runOnIdle { chats.newChat() }
        advance(300)
        compose.runOnIdle { chats.open(2) }
        advance(1_500)
        assertEquals(30, chats.exchanges.size)
        gate.complete(Unit)
        advance(1_000)
        assertEquals(202, chats.exchanges.size)
        assertNull(chats.pending)
        assertTrue("the message shows", top("Did it arrive?") != null)
        assertTrue("its answer shows", top("Answer 202.") != null)
    }

    /** A reader further up keeps their place as 170 earlier turns come in above. */
    @Test
    fun keptMessagesCatchUpWithoutMovingTheReader() {
        startKept()
        compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = centerY, endY = centerY + 700f, durationMillis = 400) }
        advance(2_000)
        assertNull(top("Answer 200."))
        val (mark, was) = (180..199).firstNotNullOf { i -> top("Question $i.")?.let { "Question $i." to it } }
        gate.complete(Unit)
        advance(1_000)
        assertEquals(201, chats.exchanges.size)
        assertEquals(was, top(mark)!!, 1f)
    }

    private fun start() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val chats = androidx.compose.runtime.remember { Chats(server, scope).also { this.chats = it } }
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
        val before = end()!!
        keyboard = 300
        advance(500)
        assertTrue("Covered by the keyboard", end()!! < composerTop())
        type("One\nTwo\nThree\nFour")
        assertTrue("Covered by the typing box", end()!! < composerTop())
        save("scroll_keyboard")
        compose.onNodeWithTag("composer").performTextClearance()
        keyboard = 0
        advance(1_000)
        assertEquals(before, end()!!, 2f)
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
        assertTrue("Not at the end", end()!! < composerTop())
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

    /** Where [text] is over the next [frames], which must only ever take it up, and by no more than a glide does. */
    private fun glides(text: String, frames: Int = 60): List<Float> {
        val path = List(frames) { advance(16); top(text)!! }
        path.zipWithNext { a, b ->
            assertTrue("Went back from $a to $b: $path", b <= a + 1f)
            assertTrue("Jumped from $a to $b: $path", a - b < 250f)
        }
        return path
    }

    /** A second message, after an answer too short to fill the screen, glides like the first. */
    @Test
    fun sendingAgain() {
        start()
        type(question)
        send()
        advance(5_000)
        val first = top(question)!!
        hold()
        type("And last year?")
        send()
        // The question before goes up and away, never down first.
        repeat(6) { advance(16); assertTrue("Fell to ${top(question)}", top(question)!! <= first + 1f) }
        assertTrue(glides("And last year?").last() < 300f)
        finish()
    }

    /** Scrolled back up, a short answer has the next message right under it, not a screen's worth of nothing. */
    @Test
    fun noGapAboveTheNextMessage() {
        start()
        type(question)
        send()
        advance(5_000)
        type("And last year?")
        send()
        advance(5_000)
        assertTrue(top("And last year?")!! < 300f)
        compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = centerY, endY = centerY + 700f, durationMillis = 400) }
        advance(2_000)
        save("scroll_no_gap")
        val answered = compose.onAllNodesWithTag("answer-details").fetchSemanticsNodes()
            .map { it.positionInRoot.y + it.size.height }.filter { it < top("And last year?")!! + 60f }.max()
        assertTrue("A gap of ${top("And last year?")!! - answered}", top("And last year?")!! - answered < 150f)
    }

    /** Try again leaves the message where it is. */
    @Test
    fun tryingAgain() {
        start()
        server.fail = true
        type(question)
        send()
        advance(2_000)
        val sent = top(question)!!
        assertTrue(sent < 300f)
        server.fail = false
        hold()
        compose.onNodeWithText("Try again").performClick()
        repeat(40) { advance(16); assertEquals(sent, top(question)!!, 1f) }
        finish()
    }

    /** Back in a chat Nuo is still answering in, the question is at the top, not the chat's beginning. */
    @Test
    fun comingBackWhileNuoAnswers() {
        start()
        server.openDelay = 400
        hold()
        type(question)
        send()
        advance(1_500)
        chats.open(20)
        advance(2_000)
        chats.open(1)
        advance(2_000)
        assertTrue("Not at the top: ${top(question)}", top(question)!! in 100f..300f)
        finish()
        assertTrue("Moved as the answer landed: ${top(question)}", top(question)!! in 100f..300f)
    }

    /** The keyboard going away after a message is sent leaves it at the top, all at once or sliding, and so does its return. */
    @Test
    fun keyboardGoingAfterSending() {
        start()
        keyboard = 300
        advance(500)
        hold()
        type(question)
        send()
        advance(1_500)
        val sent = top(question)!!
        assertTrue(sent < 300f)
        fun still() = assertEquals("Keyboard at $keyboard", sent, top(question)!!, 1f)
        repeat(20) { keyboard -= 15; advance(16); still() }
        repeat(20) { keyboard += 15; advance(16); still() }
        keyboard = 0
        repeat(10) { advance(16); still() }
        finish()
        still()
    }

    /** Nuo writing something of its own doesn't move a short answer being read, and goes right under it. */
    @Test
    fun nuoWritesOnItsOwn() {
        start()
        type(question)
        send()
        advance(5_000)
        val sent = top(question)!!
        server.report = Exchange(9_000, "", emptyList(), emptyList(), "The insurance quotes are in.", Stop.Done, emptyList(), 0.001, null, wake = "report")
        chats.refreshList()
        repeat(40) { advance(16); assertEquals(sent, top(question)!!, 1f) }
        assertEquals("The report never arrived", 9_000L, chats.exchanges.last().turnId)
        save("scroll_nuo_writes")
        assertTrue(top("The insurance quotes are in.")!! < composerTop())
        compose.onAllNodesWithTag("jump-to-latest").assertCountEquals(0)
    }

    /** A long dictated message, once its words are in, goes on to its end. */
    @Test
    fun dictatingALongMessage() {
        start()
        hold()
        demo.heard = (1..400).joinToString(" ") { "word$it" }
        chats.sendVoice(ByteArray(100))
        advance(6_000)
        assertTrue("The answer starts out of sight: ${top("Working on it")}", top("Working on it")!! in 300f..composerTop())
        finish()
    }

    /** From many screens up in one long answer, the arrow's way down is at most about a screen. */
    @Test
    fun jumpingDownALongAnswer() {
        start()
        hold()
        type(question)
        send()
        advance(1_000)
        repeat(200) { pieces.trySend("Paragraph $it, with a few words of its own.\n\n") }
        advance(2_000)
        compose.onNodeWithTag("jump-to-latest").performClick()
        advance(48)
        val near = top(question)!!
        advance(1_000)
        assertTrue("Not a long way: $near", near < -2_000f)
        assertTrue("Flew ${near - top(question)!!}", near - top(question)!! <= 2_400f)
        compose.onAllNodesWithTag("jump-to-latest").assertCountEquals(0)
        finish()
    }

    /** A failed message taken back to edit leaves the end of the answer before it in view, however long that is. */
    @Test
    fun editingAFailedMessage() {
        start()
        hold()
        type(question)
        send()
        advance(1_000)
        repeat(60) { pieces.trySend("Paragraph $it, with a few words of its own.\n\n") }
        advance(2_000)
        finish()
        demo.writing = null
        server.fail = true
        type("And last year?")
        send()
        advance(2_000)
        compose.onNodeWithText("Edit message").performClick()
        repeat(40) {
            advance(16)
            if (compose.onAllNodesWithText("Edit message").fetchSemanticsNodes().isEmpty()) {
                val y = end()
                assertTrue("The end is at $y", y != null && y in 200f..2_100f)
            }
        }
        advance(1_000)
        assertTrue("Covered: ${end()}", end()!! < composerTop())
    }

    /** Answering something Nuo wrote on its own glides too. */
    @Test
    fun replyingToNuo() {
        start()
        type(question)
        send()
        advance(5_000)
        val report = "The insurance quotes are in."
        server.report = Exchange(9_000, "", emptyList(), emptyList(), report, Stop.Done, emptyList(), 0.001, null, wake = "report")
        chats.refreshList()
        advance(1_000)
        hold()
        type("Thanks, which is cheapest?")
        var last = top(report)!!
        send()
        repeat(60) {
            advance(16)
            val now = top(report) ?: return@repeat
            assertTrue("Went from $last to $now", now <= last + 1f && last - now < 250f)
            last = now
        }
        advance(1_000)
        assertTrue(top("Thanks, which is cheapest?")!! < 300f)
        finish()
    }

    /** Noise, so that it takes longer than a frame to decode. */
    private fun picture(): com.alayshoo.nuo.server.ChatFile {
        val random = java.util.Random(1)
        val bitmap = Bitmap.createBitmap(IntArray(1600 * 1200) { (0xFF shl 24) or random.nextInt(0xFFFFFF) }, 1600, 1200, Bitmap.Config.ARGB_8888)
        val png = java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        return com.alayshoo.nuo.server.ChatFile(77, "chart.png", "image/png", png.size.toLong(), data = png)
    }

    /** Sent from far up, a message still gets to the top when a picture in the answer before it loads on the way. */
    @Test
    fun sendingFromFarUpPastAPicture() {
        start()
        server.file = picture()
        type(question)
        send()
        fun height() = compose.onAllNodesWithTag("nuo-file").fetchSemanticsNodes().maxOfOrNull { it.size.height } ?: 0
        repeat(150) { if (height() < 500) { Thread.sleep(20); advance(50) } }
        assertTrue("The picture never showed", height() > 500)
        advance(1_000)
        server.file = null
        repeat(4) {
            compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 1_500f, durationMillis = 200) }
            advance(1_500)
        }
        assertNull(top(question))
        hold()
        type("Thanks a lot")
        send()
        repeat(80) { Thread.sleep(16); advance(16) }
        assertTrue("Not at the top: ${top("Thanks a lot")}", (top("Thanks a lot") ?: 9_999f) < 220f)
        finish()
    }

    /** A picture Nuo sent on its own keeps its height as it is answered, or the message would stop short of the top. */
    @Test
    fun replyingToAPicture() {
        fun height() = compose.onAllNodesWithTag("nuo-file").fetchSemanticsNodes().maxByOrNull { it.positionInRoot.y }?.size?.height
        start()
        type(question)
        send()
        advance(5_000)
        val file = picture()
        server.report = Exchange(9_000, "", emptyList(), emptyList(), "The insurance quotes are in.", Stop.Done, listOf(file), 0.001, null, wake = "report")
        chats.refreshList()
        repeat(100) { if ((height() ?: 0) < 500) { Thread.sleep(20); advance(50) } }
        val shown = height()!!
        assertTrue("The picture never showed: $shown", shown > 500)
        hold()
        type("Thanks a lot")
        send()
        repeat(5) { advance(16); assertEquals("The picture changed height", shown, height()) }
        repeat(60) { Thread.sleep(5); advance(16) }
        assertTrue("Not at the top: ${top("Thanks a lot")}", top("Thanks a lot")!! < 300f)
        finish()
    }

    /** A message too long to show whole stays put as the keyboard goes, too. */
    @Test
    fun keyboardGoingAfterALongMessage() {
        start()
        keyboard = 300
        advance(500)
        hold()
        type((1..60).joinToString("\n") { "Line $it of a long message" })
        send()
        advance(1_500)
        val working = top("Working on it")!!
        repeat(20) { keyboard -= 15; advance(16); assertEquals(working, top("Working on it")!!, 1f) }
        repeat(20) { advance(16); assertEquals(working, top("Working on it")!!, 1f) }
        finish()
    }

    /** A last exchange short enough for the keyboard to cover whole still comes up with it. */
    @Test
    fun keyboardOverAShortExchange() {
        start()
        server.report = Exchange(9_000, "Thanks a lot", emptyList(), emptyList(), "You are welcome.", Stop.Done, emptyList(), 0.001, null)
        chats.open(20)
        advance(2_000)
        chats.open(1)
        advance(2_000)
        assertTrue(top("You are welcome.")!! < composerTop())
        keyboard = 300
        advance(500)
        assertTrue("Covered: ${top("You are welcome.")}", (top("You are welcome.") ?: 9_999f) < composerTop())
    }
}
