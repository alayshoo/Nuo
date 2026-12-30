package com.alayshoo.nuo.ui.calendar

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/** Scrolled by hand, the agenda stays where it was left: not at the start of a month, nor back on today. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class AgendaPlaceTest {
    @get:Rule
    val compose = createComposeRule()

    private val monday = LocalDate.of(2026, 12, 14)
    /** One a day, before and after, over several months. */
    private val all = (-50L..110L).map { CalEvent(1_000 + it, "Event $it", monday.plusDays(it).atTime(10, 0), monday.plusDays(it).atTime(11, 0)) }

    private var today by mutableStateOf(monday)
    private var events by mutableStateOf(all)
    private var focus = monday

    @androidx.compose.runtime.Composable
    private fun Tab() = NuoTheme(dark = false) {
        CalendarTab(
            view = CalendarView.Agenda, onView = {}, events = events, calendars = emptyList(), onSave = { _, _ -> }, onDelete = {}, onToggle = {},
            onOpenMenu = {}, onFocus = { focus = it }, today = today, now = LocalTime.of(9, 41), home = ZoneOffset.UTC,
        )
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What changed is told to Compose here: with the clock stopped, it isn't always told by
        // itself when many other tests ran before in the same process.
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
    }

    private fun scroll() {
        compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 500f, durationMillis = 600) }
        advance(2_000)
    }

    private fun top(title: String) = compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag("agenda"))).fetchSemanticsNode().positionInRoot.y

    private fun left(): Pair<LocalDate, Float> {
        val day = focus
        assertTrue("$day", day > monday)
        return day to top(titleOn(day.plusDays(2)))
    }

    private fun titleOn(day: LocalDate) = "Event ${java.time.temporal.ChronoUnit.DAYS.between(monday, day)}"

    private fun assertStill(was: Pair<LocalDate, Float>) {
        assertEquals(was.first, focus)
        assertEquals(was.second, top(titleOn(was.first.plusDays(2))), 1f)
    }

    /** As when the days on screen fall out of what's fetched, and are fetched again. */
    @Test
    fun eventsGoneAndBack() {
        compose.mainClock.autoAdvance = false
        compose.setContent { Tab() }
        advance(1_500)
        scroll()
        val was = left()
        events = emptyList()
        advance(1_500)
        compose.onNode(hasText("Nothing planned")).assertExists()
        // Still the day asked for, so it's the days around it that are fetched.
        assertEquals(was.first, focus)
        events = all
        advance(1_500)
        assertStill(was)
    }

    /** As when Android closed the app in the background: it comes back before its events do. */
    @Test
    fun appClosedInTheBackground() {
        compose.mainClock.autoAdvance = false
        val tester = StateRestorationTester(compose)
        var opened = 0
        tester.setContent { remember { events = if (opened++ == 0) all else emptyList() }; Tab() }
        advance(1_500)
        scroll()
        val was = left()
        compose.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        assertEquals(emptyList<CalEvent>(), events)
        advance(1_500)
        events = all
        advance(1_500)
        assertStill(was)
    }

    @Test
    fun appClosedInTheBackgroundUntilAnotherDay() {
        compose.mainClock.autoAdvance = false
        // The day turns while the app is closed, not while it's up.
        var gone by mutableStateOf(monday)
        val tester = StateRestorationTester(compose)
        tester.setContent { val opened = remember { gone }; today = opened; Tab() }
        advance(1_500)
        scroll()
        left()
        gone = monday.plusDays(3)
        compose.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        advance(1_500)
        assertEquals(monday.plusDays(3), focus)
    }

    /** Never scrolled, and up as the day turned: the next time it opens on the new day. */
    @Test
    fun midnightWithTheCalendarUp() {
        compose.mainClock.autoAdvance = false
        val tester = StateRestorationTester(compose)
        tester.setContent { Tab() }
        advance(1_500)
        today = monday.plusDays(1)
        advance(1_500)
        compose.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        advance(1_500)
        assertEquals(monday.plusDays(1), focus)
    }

    /** The form stays by its event's day, so what it changes is fetched. */
    @Test
    fun aFormOpenUntilAnotherDay() {
        compose.mainClock.autoAdvance = false
        val tester = StateRestorationTester(compose)
        var gone by mutableStateOf(monday)
        tester.setContent { val opened = remember { gone }; today = opened; Tab() }
        advance(1_500)
        scroll()
        val was = left()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("New event")).performTouchInput { down(center); up() }
        advance(1_500)
        compose.onNodeWithTag("event-title").assertExists()
        gone = monday.plusDays(3)
        compose.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        advance(1_500)
        compose.onNodeWithTag("event-title").assertExists()
        assertEquals(was.first, focus)
    }

    /** The menu left open is open on coming back, not away with its catch-all still over the page. */
    @Test
    fun theMenuLeftOpen() {
        val clock = Clock.fixed(monday.atTime(9, 41).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        compose.mainClock.autoAdvance = false
        val tester = StateRestorationTester(compose)
        tester.setContent { NuoTheme(dark = false) { NuoShell(remember { Session.demo(DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock) } }
        advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasContentDescription("Menu")).performTouchInput { down(center); up() }
        advance(1_500)
        fun x() = compose.onNode(hasText("3 days")).fetchSemanticsNode().positionInRoot.x
        val was = x()
        assertTrue("$was", was >= 0)
        compose.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        compose.mainClock.autoAdvance = false
        advance(1_500)
        assertEquals(was, x(), 1f)
    }

    @Test
    fun anotherTabAndBack() {
        val clock = Clock.fixed(monday.atTime(9, 41).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                NuoShell(
                    remember { Session.demo(DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock,
                )
            }
        }
        advance(1_500)
        scroll()
        val was = top("Yoga")
        val labels = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for (tab in listOf(Destination.Notes, Destination.Calendar)) {
            compose.onNode(androidx.compose.ui.test.hasContentDescription(labels.getString(tab.label)) and androidx.compose.ui.test.hasClickAction()).performTouchInput { down(center); up() }
            advance(2_000)
        }
        assertEquals(was, top("Yoga"), 1f)
    }
}
