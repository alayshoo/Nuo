package com.alayshoo.nuo.bench

import android.os.Looper
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.MemoryCalendarBackend
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What the Calendar tab costs on the main thread with 1,000 events, on each
 * frame the menu slides in and for a sync that changes nothing: composing and
 * laying out, not drawing. Only prints, and only with NUO_BENCH (see [ChatStreamBench]).
 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ShellBench {
    @get:Rule
    val compose = createComposeRule()
    private val clock = Clock.fixed(LocalDateTime.of(2026, 12, 15, 10, 20).toInstant(ZoneOffset.UTC), ZoneId.of("Europe/Lisbon"))
    private var all = 0
    private var counting = false
    private val tracer = object : CompositionTracer {
        override fun isTraceInProgress() = counting
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) { all++ }
        override fun traceEventEnd() {}
    }

    @Before
    fun onlyWhenAsked() { assumeTrue(System.getenv("NUO_BENCH") != null); Composer.setTracer(tracer) }

    @After
    fun stop() { counting = false }

    private fun frame() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun calendar() {
        val session = Session.demo(DemoLedger.ledger)
        val store = CalendarStore(
            MemoryCalendarBackend { today, _ ->
                listOf(Cal(1, "Synthetic", EventTint.Teal)) to List(1_000) { i ->
                    val start = today.minusDays(60).plusDays(i * 180L / 1_000).atTime(7 + i * 5 % 14, i % 2 * 30)
                    CalEvent(i + 1L, "Event $i", start, start.plusMinutes(45), allDay = i % 11 == 0, calendar = 1)
                }
            },
            CoroutineScope(Dispatchers.Main),
        )
        // In place of the demo's own, which has only a few events.
        Session::class.java.getDeclaredField("calendar").apply { isAccessible = true }.set(session, store)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Calendar, clock = clock) } }
        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val me = Thread.currentThread().id
        fun List<Double>.said() = sorted().let { "median %.2f (%.2f to %.2f)".format(it[it.size / 2], it.first(), it.last()) }
        /** Runs [act] and the [frames] after it, 6 times to warm up and 11 to measure; [between] puts things back. */
        fun measure(what: String, frames: Int, act: () -> Unit, between: () -> Unit = {}) {
            val ms = ArrayList<Double>(); val kb = ArrayList<Double>()
            repeat(17) { n ->
                all = 0
                val t = System.nanoTime(); val a = mx.getThreadAllocatedBytes(me)
                act(); repeat(frames) { frame() }
                if (n > 5) { ms += (System.nanoTime() - t) / 1e6 / frames; kb += (mx.getThreadAllocatedBytes(me) - a) / 1024.0 / frames }
                between()
            }
            counting = true; all = 0; act(); repeat(frames) { frame() }; counting = false
            println("BENCH $what, per frame over $frames frames: ms ${ms.said()}, KB ${kb.said()}, composables %.1f".format(all.toDouble() / frames))
            between()
        }
        fun menu() = compose.onNodeWithContentDescription("Menu").performClick()
        repeat(120) { frame() }
        println("BENCH ${store.events.size} events shown")
        for (view in listOf("Agenda", "Week", "Month")) {
            menu(); repeat(90) { frame() }
            compose.onNodeWithText(view).performClick(); repeat(90) { frame() }
            measure("$view, menu sliding in", 20, { menu(); }) { repeat(60) { frame() }; menu(); repeat(90) { frame() } }
            measure("$view, sync with nothing new", 4, { session.calendar.reload() }) { repeat(5) { frame() } }
        }
    }
}
