package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.AiModel
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Provider
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.chat.VoiceInput
import com.alayshoo.nuo.ui.settings.SettingsRoute
import com.alayshoo.nuo.ui.settings.SettingsScreen
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Dictation, screen by screen: the microphone in the typing box, recording
 * with its waveform, the message being written out, its words arriving, the
 * answer, and the dictation model in Settings.
 * Run: ./gradlew :app:testDebugUnitTest --tests '*VoiceShots*'
 * Output: app/build/shots/voice_*.png.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class VoiceShots {

    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
    private val demoChats = DemoChats()

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "voice_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    }

    /** A microphone that hears what the test says: a voice rising and falling, one bar every 50 ms. */
    private class ScriptedVoice : VoiceInput {
        override var recording by mutableStateOf(false)
        override var levels: List<Float> by mutableStateOf(emptyList())
        override var elapsedMs by mutableLongStateOf(0L)
        var started = 0

        override fun start(): Boolean {
            started++
            recording = true
            levels = emptyList()
            elapsedMs = 0
            return true
        }

        override fun stop(): ByteArray? {
            recording = false
            return byteArrayOf(82, 73, 70, 70)
        }

        override fun cancel() {
            recording = false
            levels = emptyList()
        }

        private var t = 0

        /** [bars] more twentieths of a second of speech: words of a few syllables, louder and softer, with pauses. */
        fun speak(bars: Int) {
            repeat(bars) {
                val word = t / 11
                val inWord = t % 11
                // Words differ in length and loudness; the tail of each is a pause.
                val length = 6 + (word * 7) % 4
                val loud = 0.45f + 0.5f * (((word * 53) % 10) / 9f)
                val v = if (inWord >= length) 0.03f + 0.03f * ((t * 13) % 3)
                else {
                    val syllable = abs(sin(inWord / 2.6 * PI)).toFloat()
                    val envelope = sin((inWord + 0.5) / length * PI).toFloat()
                    (0.12f + 0.88f * syllable * envelope) * loud
                }
                levels = (levels + v.coerceIn(0f, 1f)).takeLast(VoiceInput.MaxLevels)
                t++
            }
            elapsedMs += bars * 50L
        }
    }

    private fun session(): Session = Session.demo(
        com.alayshoo.nuo.finance.DemoLedger.ledger,
        models = listOf(AiModel("anthropic/claude-sonnet-5.5", "Claude Sonnet 5.5", Provider.of("anthropic/claude-sonnet-5.5"), 3.0, 15.0, 200_000, true, 0)),
        chats = demoChats,
        speechModels = listOf(
            AiModel("openai/whisper-large-v3-turbo", "Whisper Large V3 Turbo", Provider.of("openai/whisper-large-v3-turbo"), null, null, 0, false, 3, perMinute = 0.0002),
            AiModel("mistralai/voxtral-mini-transcribe-3-0", "Voxtral Mini Transcribe 3.0", Provider.of("mistralai/voxtral-mini-transcribe-3-0"), null, null, 0, false, 2, perMinute = 0.0035),
            AiModel("elevenlabs/scribe-v2", "Scribe v2", Provider.of("elevenlabs/scribe-v2", "ElevenLabs: Scribe v2"), null, null, 0, false, 1, perMinute = 0.0037),
            AiModel("deepgram/nova-3", "Nova 3", Provider.of("deepgram/nova-3", "Deepgram: Nova 3"), null, null, 0, false, 0, perMinute = 0.0043),
        ),
    )

    @Test
    fun dictation() {
        org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val voice = ScriptedVoice()
        var dark by mutableStateOf(false)
        val session = session()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets, voiceInput = voice)
            }
        }
        // No dictation model yet: the microphone says where to pick one, and doesn't listen.
        advance(2_000)
        compose.onNodeWithTag("mic").performClick()
        advance(400)
        assertEquals(0, voice.started)
        save("light_no_model")
        session.saveSettings(mapOf("transcription_model" to "mistralai/voxtral-mini-transcribe-3-0"))
        advance(500)
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_000)
            save("${theme}_idle")

            // Tap the microphone: the box turns into the recorder.
            compose.onNodeWithTag("mic").performClick()
            advance(400)
            assertTrue(voice.recording)
            save("${theme}_recording_start")
            repeat(8) { voice.speak(18); advance(120) }
            save("${theme}_recording")

            // Sent: the message shows at once, being written out; Nuo hasn't been asked yet.
            demoChats.transcribing = kotlinx.coroutines.CompletableDeferred()
            demoChats.hold = kotlinx.coroutines.CompletableDeferred()
            compose.onNodeWithContentDescription("Send recording").performClick()
            advance(700)
            compose.onNodeWithTag("voice-message").assertExists()
            save("${theme}_transcribing")
            // Nothing to copy until the words are back.
            val holdable = androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
            compose.onNodeWithTag("voice-message").assert(!holdable)

            // The words arrive and write themselves in, then Nuo gets to work.
            demoChats.transcribing!!.complete(Unit)
            advance(500)
            save("${theme}_revealing")
            // Still growing line by line, not swapped for the finished message at once.
            fun height() = compose.onNodeWithTag("voice-message").fetchSemanticsNode().size.height
            val revealing = height()
            advance(1_500)
            assertTrue("the words should write themselves in", revealing < height())
            save("${theme}_working")
            demoChats.hold!!.complete(Unit)
            advance(3_000)
            save("${theme}_answered")
            compose.onAllNodesWithText(demoChats.heard).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }

            // Held, a dictated message is copied like a typed one.
            compose.onNode(androidx.compose.ui.test.hasTestTag("voice-message") and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText(demoChats.heard)), useUnmergedTree = true)
                .performTouchInput { longClick() }
            advance(800)
            compose.onNodeWithTag("copy-message").performClick()
            advance(500)
            val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
                .getSystemService(android.content.ClipboardManager::class.java)
            org.junit.Assert.assertEquals(demoChats.heard, clipboard.primaryClip?.getItemAt(0)?.text?.toString())

            // A recording thrown away sends nothing.
            compose.onNodeWithTag("mic").performClick()
            advance(400)
            voice.speak(30)
            advance(300)
            compose.onNodeWithTag("voice-cancel").performClick()
            advance(600)
            assertEquals(false, voice.recording)

            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
        }
    }

    @Test
    fun settings() {
        compose.mainClock.autoAdvance = false
        val session = session()
        session.saveSettings(mapOf("chat_model" to "anthropic/claude-sonnet-5.5"))
        var route by mutableStateOf(SettingsRoute.Root)
        compose.setContent {
            NuoTheme(dark = false) { androidx.compose.runtime.key(route) { SettingsScreen(session, onBack = {}, initial = route) } }
        }
        advance(2_000)
        save("settings_off")
        route = SettingsRoute.DictationModel
        advance(2_000)
        save("picker")
        compose.onAllNodesWithText("Voxtral Mini Transcribe 3.0")[0].performClick()
        advance(2_000)
        assertEquals("mistralai/voxtral-mini-transcribe-3-0", session.settings?.transcriptionModel)
        route = SettingsRoute.Root
        advance(2_000)
        save("settings_on")
    }
}
