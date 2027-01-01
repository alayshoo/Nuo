package com.alayshoo.nuo

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.chat.ChatNuo
import com.alayshoo.nuo.ui.chat.ChatNuoBall
import com.alayshoo.nuo.ui.chat.VoiceInput
import com.alayshoo.nuo.ui.nuo.NuoMood
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Nuo stays in sight as a message is sent: it goes from under the last answer to under the new message. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ChatNuoTest {
    @get:Rule
    val compose = createComposeRule()
    private val demo = DemoChats()

    private class Speaking : VoiceInput {
        override var recording by mutableStateOf(false)
        override val levels = List(60) { 0.5f }
        override val elapsedMs = 7_000L
        override fun start(): Boolean { recording = true; return true }
        override fun stop(): ByteArray? { recording = false; return byteArrayOf(1) }
        override fun cancel() { recording = false }
    }

    private fun frame() {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(16)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
    }

    /** Where the one Nuo in the conversation is, which must be whole. */
    private fun nuo(): Float {
        val all = compose.onAllNodes(hasContentDescription("Nuo") and hasAnyAncestor(hasTestTag("conversation"))).fetchSemanticsNodes(false)
        assertEquals(1, all.size)
        assertEquals(all[0].size.height.toFloat(), all[0].boundsInRoot.height, 1f)
        return all[0].positionInRoot.y
    }

    /** Plays [frames]; Nuo is there in each, never far from where it was in the one before. */
    private fun follow(frames: Int) {
        var was = nuo()
        repeat(frames) {
            frame()
            val now = nuo()
            assertTrue("frame $it: $was to $now", abs(now - was) < 200)
            was = now
        }
    }

    private fun open(voice: VoiceInput? = null, dictate: Boolean = false) {
        shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, chats = demo)
        session.saveSettings(mapOf("transcription_model" to "mistralai/voxtral-mini-transcribe-3-0"))
        var asked by mutableStateOf(dictate)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme { NuoShell(session, initial = Destination.Nuo, voiceInput = voice, dictate = asked, onDictateShown = { asked = false }) }
        }
        repeat(250) { frame() }
    }

    @Test fun typed() {
        open()
        repeat(2) {
            demo.hold = CompletableDeferred()
            compose.onNodeWithTag("composer").performTextInput("Only count restaurants")
            repeat(20) { frame() }
            val before = nuo()
            compose.onNodeWithTag("send").performClick()
            follow(60)
            assertTrue(nuo() < before)
            demo.hold!!.complete(Unit)
            repeat(60) { frame() }
        }
    }

    /** Out of sight, at the end of a long answer being read further up, it has nowhere to be seen coming from. */
    @Test fun fromOutOfSightItIsSimplyThere() {
        val nuo = ChatNuo()
        var turn by mutableStateOf("a")
        var place by mutableStateOf(5_000)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag("conversation")) {
                Box(Modifier.offset { IntOffset(0, place) }) { key(turn) { ChatNuoBall(nuo, turn, NuoMood.Idle, 36.dp) } }
            }
        }
        frame()
        turn = "b"; place = 500
        repeat(3) { frame(); assertEquals(500f, nuo(), 1f) }
        // Seen there, it's seen leaving.
        turn = "c"; place = 1_500
        repeat(3) { frame() }
        assertTrue(nuo() < 1_000)
        repeat(40) { frame() }
        assertEquals(1_500f, nuo(), 1f)
    }

    @Test fun dictated() {
        demo.hold = CompletableDeferred()
        demo.transcribing = CompletableDeferred()
        open(Speaking(), dictate = true)
        compose.onNodeWithTag("recording").assertExists()
        compose.onNodeWithTag("send").performClick()
        // While the words are written out, and as Nuo sets to work on them.
        follow(60)
        demo.transcribing!!.complete(Unit)
        follow(60)
    }
}
