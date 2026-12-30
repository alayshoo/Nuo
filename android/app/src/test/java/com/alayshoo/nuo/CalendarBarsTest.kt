package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.CalendarTab
import com.alayshoo.nuo.ui.calendar.CalendarView
import com.alayshoo.nuo.ui.calendar.DemoCalendar
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What lasts several days is one bar across them, in every view of the calendar with days side by side. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class CalendarBarsTest {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "around").apply { mkdirs() }

    private val today = LocalDate.of(2026, 12, 16)
    private var id = 0L
    private fun day(from: LocalDate, to: LocalDate, title: String, tint: EventTint) = CalEvent(++id, title, from.atStartOfDay(), to.atStartOfDay(), allDay = true, tint = tint)
    private fun at(day: Int, hour: Int, title: String, tint: EventTint, hours: Long = 1): CalEvent {
        val s = LocalDateTime.of(2026, 12, day, hour, 0)
        return CalEvent(++id, title, s, s.plusHours(hours), tint = tint)
    }

    private val events = listOf(
        day(LocalDate.of(2026, 12, 17), LocalDate.of(2026, 12, 22), "Porto trip", EventTint.Sky),
        day(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 17), "Design sprint", EventTint.Lavender),
        day(LocalDate.of(2026, 12, 29), LocalDate.of(2027, 1, 3), "Family visiting", EventTint.Sage),
        day(LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 25), "Christmas Day", EventTint.Holiday),
        // A night out, past midnight: two days, though it has times.
        at(11, 22, "Concert", EventTint.Coral, hours = 4),
        at(16, 9, "Gym", EventTint.Teal), at(16, 12, "Lunch with Marta", EventTint.Pink), at(16, 15, "Design review", EventTint.Amber),
        at(17, 18, "Dentist", EventTint.Coral), at(18, 9, "Call Ana", EventTint.Teal), at(18, 11, "Museum", EventTint.Pink),
        at(18, 13, "Lunch", EventTint.Amber), at(18, 16, "Port tasting", EventTint.Coral), at(18, 20, "Dinner", EventTint.Teal), at(18, 22, "Fado", EventTint.Pink),
        at(3, 9, "Gym", EventTint.Teal), at(8, 10, "Standup", EventTint.Amber), at(30, 12, "Lunch", EventTint.Pink),
    )

    @Test
    fun aTripIsOneBarInEveryView() {
        var view by mutableStateOf(CalendarView.Month)
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    CalendarTab(view, { view = it }, events, DemoCalendar.calendars(0L), { _, _ -> }, {}, {}, {}, today = today, now = LocalTime.of(10, 20), home = java.time.ZoneId.of("Europe/Lisbon"))
                }
            }
        }
        fun settle() { androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); compose.mainClock.advanceTimeBy(1_500) }
        fun save(name: String) {
            settle()
            val b = compose.onRoot().captureToImage().asAndroidBitmap()
            File(outDir, "bars_$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        save("month")
        // Six days over two weeks: a bar in each, not a chip a day.
        compose.onAllNodesWithTag("bar-1", useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodesWithTag("bar-2", useUnmergedTree = true).assertCountEquals(1)
        dark = true; save("month_dark"); dark = false
        for (v in listOf(CalendarView.Week, CalendarView.ThreeDays, CalendarView.Day)) { view = v; save(v.name.lowercase()) }
        // A bar isn't in the way of its day: a tap on it opens that day.
        view = CalendarView.Month; settle()
        compose.onNode(hasContentDescription("Porto trip") and androidx.compose.ui.test.hasText("20")).performClick()
        settle()
        assertEquals(CalendarView.Day, view)
    }
}
