package com.alayshoo.nuo

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.CalendarSeal
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.CredentialStore
import com.alayshoo.nuo.server.Credentials
import com.alayshoo.nuo.server.JvmArgon2
import com.alayshoo.nuo.server.MemoryCredentialStore
import com.alayshoo.nuo.server.MemorySealedFile
import com.alayshoo.nuo.server.NeedsAuthentication
import com.alayshoo.nuo.server.Occurrence
import com.alayshoo.nuo.server.Phase
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.connect.ConnectFlow
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.widget.CalendarRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Coming back to an app that locked itself: the shell fading out mustn't use up what the next one needs. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class CalendarUnlockTest {
    @get:Rule
    val compose = createComposeRule()
    private val key = ByteArray(32) { it.toByte() }

    private class Asking(val inner: MemoryCredentialStore) : CredentialStore by inner {
        @Volatile var ask = false
        override fun read(): Credentials { if (ask) throw NeedsAuthentication(); return inner.read() }
    }

    private class Ticking(@Volatile var at: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(z: ZoneId?) = this
        override fun instant() = at
    }

    /** Real work happens on other threads here, so this waits for it as well as moving the clock. */
    private fun pumpUntil(what: String, done: () -> Boolean) {
        repeat(1_000) {
            if (done()) return
            pump(16)
        }
        throw AssertionError("Never happened: $what")
    }

    private fun pump(ms: Int) = repeat(ms / 16) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(16)
        Thread.sleep(2)
    }

    private var request by mutableStateOf<CalendarRequest?>(null)

    private fun relock(dayTurns: Boolean, tap: CalendarRequest?): Session {
        compose.mainClock.autoAdvance = false
        val day = LocalDate.of(2026, 12, 23)
        val clock = Ticking(day.atTime(23, 59, 59, 700_000_000).toInstant(ZoneOffset.UTC))
        val event = CalEvent(0, "Dentist", day.atTime(9, 0), day.atTime(10, 0), calendar = 1)
        val file = MemorySealedFile().apply {
            write(CalendarSeal.seal(key, CalendarSnapshot(listOf(Cal(1, "Personal", EventTint.Pink)), listOf(Occurrence(event, 7, null)), 1_765_000_000_000)))
        }
        val store = Asking(MemoryCredentialStore("http://127.0.0.1:9", Credentials("token", key.copyOf())))
        val finger = CompletableDeferred<Boolean>()
        val session = Session(store, JvmArgon2, CoroutineScope(SupervisorJob() + Dispatchers.Main), calendarFile = file)
        session.authenticate = { finger.await().also { store.ask = false } }
        session.start()
        compose.setContent {
            NuoTheme { ConnectFlow(session) { NuoShell(session, clock = clock, request = request, onRequestShown = { request = null }) } }
        }
        pumpUntil("the kept calendar shows") { session.calendar.events.isNotEmpty() }
        // The unlock screen has faded away by the time the app locks again.
        pump(1_500)

        // Back after a while: the tap arrives, then the app locks itself.
        store.ask = true
        if (dayTurns) clock.at = clock.at.plusSeconds(1)
        request = tap
        session.lockApp()
        pump(1_500)
        assertEquals(Phase.Locked, session.phase)
        assertEquals(0, session.calendar.events.size)
        assertNull(session.calendar.syncProblem)
        assertEquals(tap, request)
        finger.complete(true)
        pumpUntil("unlocked") { session.phase == Phase.Ready }
        return session
    }

    @Test
    fun aNewDayStillOpensOnWhatWasKept() {
        val session = relock(dayTurns = true, tap = null)
        pumpUntil("the kept calendar shows again") { session.calendar.events.isNotEmpty() }
        assertNotNull(session.calendar.asOf)
    }

    @Test
    fun aTapOnTheWidgetWaitsForTheFingerprint() {
        relock(dayTurns = false, tap = CalendarRequest(null, add = true))
        pumpUntil("the tap is answered") { request == null }
        pump(1_500)
        compose.onNodeWithTag("event-title").assertExists()
    }
}
