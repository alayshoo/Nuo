package com.alayshoo.nuo

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.core.graphics.drawable.toBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.Conversation
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.chat.VoiceInput
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.xmlpull.v1.XmlPullParser
import java.io.File

/** The Dictate shortcut: what it starts, and that the app then listens at once, in the main chat. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class DictateShortcutTest {
    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private class FakeVoice : VoiceInput {
        override var recording by mutableStateOf(false)
        override val levels = emptyList<Float>()
        override val elapsedMs = 0L
        var started = 0
        override fun start(): Boolean { started++; recording = true; return true }
        override fun stop(): ByteArray? { recording = false; return byteArrayOf(1) }
        override fun cancel() { recording = false }
    }

    /** The main chat comes when the test says. */
    private class Slow(val inner: DemoChats, val gate: CompletableDeferred<Unit>) : ChatBackend by inner {
        override suspend fun main(): Conversation? { gate.await(); return inner.main() }
        // Once the list has named it, the main chat is asked for by its id.
        override suspend fun conversation(id: Long): Conversation { if (id != 1L) gate.await(); return inner.conversation(id) }
    }

    private val voice = FakeVoice()
    private var dictate by mutableStateOf(false)

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    private fun show(chats: ChatBackend, initial: Destination): Session {
        shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, chats = chats)
        session.saveSettings(mapOf("transcription_model" to "mistralai/voxtral-mini-transcribe-3-0"))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                NuoShell(session, initial = initial, voiceInput = voice, dictate = dictate, onDictateShown = { dictate = false })
            }
        }
        return session
    }

    @Test
    fun theShortcutOpensTheAppListening() {
        val info = app.packageManager.getActivityInfo(android.content.ComponentName(app, MainActivity::class.java), PackageManager.GET_META_DATA)
        val xml = app.resources.getXml(info.metaData.getInt("android.app.shortcuts"))
        val ns = "http://schemas.android.com/apk/res/android"
        var target: String? = null
        var icon = 0
        while (xml.next() != XmlPullParser.END_DOCUMENT) {
            if (xml.eventType != XmlPullParser.START_TAG) continue
            if (xml.name == "shortcut") icon = xml.getAttributeResourceValue(ns, "icon", 0)
            if (xml.name == "intent") {
                assertEquals(app.packageName, xml.getAttributeValue(ns, "targetPackage"))
                target = xml.getAttributeValue(ns, "targetClass")
            }
        }
        assertEquals(DictateActivity::class.java.name, target)
        val out = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
        File(out, "dictate_icon.png").outputStream().use { app.getDrawable(icon)!!.toBitmap(432, 432).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }

        val c = Robolectric.buildActivity(DictateActivity::class.java, Intent(Intent.ACTION_VIEW)).create()
        assertTrue(c.get().isFinishing)
        val started = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, started.component?.className)
        assertTrue(DictateActivity.asked(started))
        // It must not close a Nuo already open.
        assertEquals(0, started.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertFalse(DictateActivity.asked(Intent(Intent.ACTION_MAIN)))
        // Answered once, and only what this process asked for: another app can open Nuo, not start it recording.
        assertFalse(DictateActivity.asked(started))
        DictateActivity.intent(app)
        assertFalse(DictateActivity.asked(Intent().putExtra("com.alayshoo.nuo.DICTATE", true)))
        assertFalse(DictateActivity.asked(Intent().putExtra("com.alayshoo.nuo.DICTATE", "guess")))
    }

    @Test
    fun fromAnotherTabAndChatItListensInTheMainOne() {
        val session = show(DemoChats(), Destination.Calendar)
        advance(2_000)
        val main = session.chats.mainId
        session.chats.open(1)
        advance(1_000)
        assertEquals(0, voice.started)
        dictate = true
        advance(2_000)
        assertEquals(main, session.chats.openId)
        assertEquals(1, voice.started)
        assertFalse(dictate)
        compose.onNodeWithTag("recording").assertExists()
        val out = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
        File(out, "dictate_listening.png").outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }

        // Cancelled, it doesn't start again by itself; used again, it does.
        voice.cancel()
        advance(2_000)
        assertEquals(1, voice.started)
        dictate = true
        advance(2_000)
        assertEquals(2, voice.started)
    }

    @Test
    fun itListensBeforeTheChatIsSyncedAndSendsOnceItIs() {
        val gate = CompletableDeferred<Unit>()
        val demo = DemoChats()
        val session = show(Slow(demo, gate), Destination.Nuo)
        dictate = true
        advance(1_000)
        assertEquals(1, voice.started)
        compose.onNodeWithTag("send").performClick()
        advance(500)
        assertEquals(1, session.chats.queuedHere.size)
        gate.complete(Unit)
        advance(6_000)
        assertTrue(session.chats.queue.isEmpty())
        assertEquals(demo.heard, session.chats.exchanges.last().message)
        assertTrue(session.chats.onMain)
    }
}
