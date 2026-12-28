package com.alayshoo.nuo

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class RelockTest {
    private var locks = 0
    private var now = 1_000L
    private val relock = Relock(CoroutineScope(SupervisorJob() + Dispatchers.Main), { now }) { locks++ }
    private fun pass(ms: Long) { now += ms; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }

    @Test
    fun itLocksInTheBackground() {
        relock.away()
        pass(Relock.AfterMs - 1_000)
        assertEquals(0, locks)
        pass(2_000)
        assertEquals(1, locks)
    }

    @Test
    fun backInTimeItStaysOpen() {
        relock.away()
        pass(60_000)
        relock.back()
        pass(Relock.AfterMs * 2)
        assertEquals(0, locks)
    }

    @Test
    fun heldUpWhileAsleepItLocksOnTheWayBack() {
        relock.away()
        // The phone slept: time went by, but no timer ran.
        now += Relock.AfterMs + 1_000
        relock.back()
        assertEquals(1, locks)
    }
}
