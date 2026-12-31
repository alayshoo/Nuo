package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.Conversation
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.chat.VoiceInput
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Messages that can't go yet, waiting above the typing box. Output: app/build/shots/queue_*.png. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class QueueShots {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }

    private class Speaking : VoiceInput {
        override var recording by mutableStateOf(false)
        override val levels = List(60) { abs(sin(it / 2.3)).toFloat() * (0.35f + 0.6f * abs(sin(it / 9.0)).toFloat()) }
        override val elapsedMs = 7_000L
        override fun start(): Boolean { recording = true; return true }
        override fun stop(): ByteArray? { recording = false; return byteArrayOf(1) }
        override fun cancel() { recording = false }
    }

    private class Slow(val inner: DemoChats, val gate: CompletableDeferred<Unit>) : ChatBackend by inner {
        override suspend fun main(): Conversation? { gate.await(); return inner.main() }
        override suspend fun conversation(id: Long): Conversation { gate.await(); return inner.conversation(id) }
    }

    private fun save(name: String) {
        val b = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "queue_$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    private fun type(text: String) {
        compose.onNodeWithTag("composer").performTextInput(text)
        advance(300)
        compose.onNodeWithTag("send").performClick()
        advance(700)
    }

    private fun walk(dark: Boolean) {
        val theme = if (dark) "dark" else "light"
        shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val gate = CompletableDeferred<Unit>()
        val demo = DemoChats()
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, chats = Slow(demo, gate))
        session.saveSettings(mapOf("transcription_model" to "mistralai/voxtral-mini-transcribe-3-0"))
        val voice = Speaking()
        var dictate by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(session, initial = Destination.Nuo, voiceInput = voice, dictate = dictate, onDictateShown = { dictate = false })
            }
        }
        advance(1_500)
        compose.onNodeWithTag("recording").assertExists()
        save("${theme}_1_recording_before_sync")
        compose.onNodeWithTag("send").performClick()
        advance(700)
        assertEquals(1, session.chats.queuedHere.size)
        save("${theme}_2_waiting_for_sync")

        demo.hold = CompletableDeferred()
        gate.complete(Unit)
        advance(3_000)
        assertTrue(session.chats.queue.isEmpty())
        type("Only count restaurants, not takeaway")
        save("${theme}_3_while_nuo_works")
        type("And compare it with last year")
        type("Thanks!")
        assertEquals(3, compose.onAllNodesWithTag("unqueue").fetchSemanticsNodes().size)
        assertTrue(session.chats.queue.first().going)
        save("${theme}_4_three_waiting")

        // The last one, taken back: in the box, with the cursor.
        compose.onAllNodesWithTag("unqueue")[2].performClick()
        advance(700)
        assertEquals("Thanks!", session.chats.draft)
        compose.onNodeWithTag("composer").assertIsFocused()
        save("${theme}_4b_taken_back")
        compose.onNodeWithTag("send").performClick()
        advance(700)

        val first = demo.hold!!
        demo.hold = CompletableDeferred()
        first.complete(Unit)
        advance(3_000)
        save("${theme}_5_nuo_paused_and_reads_it")
        // From here each answer takes a moment, as the server's do.
        val second = demo.hold!!
        demo.hold = null
        second.complete(Unit)
        advance(12_000)
        assertTrue(session.chats.queue.isEmpty())
        assertEquals(
            listOf("Only count restaurants, not takeaway", "And compare it with last year", "Thanks!"),
            com.alayshoo.nuo.server.Bubbles.split(session.chats.exchanges.last().message, false).map { it.text },
        )
        // The chat followed them down: they are at the top, with its answer.
        val top = compose.onNode(androidx.compose.ui.test.hasText("Only count restaurants, not takeaway"), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        assertTrue("The last message is at $top", top < 400f)
        save("${theme}_6_all_answered")
    }

    @Test fun light() = walk(dark = false)

    @Test fun dark() = walk(dark = true)
}
