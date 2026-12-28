package com.alayshoo.nuo.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalendarActions
import com.alayshoo.nuo.ui.calendar.CalendarsScreen
import com.alayshoo.nuo.ui.calendar.EventForm
import com.alayshoo.nuo.ui.calendar.EventFill
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.IcsImport
import com.alayshoo.nuo.ui.calendar.PhoneCalendars
import com.alayshoo.nuo.ui.calendar.PickedIcs
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/** The calendars page when something finishes late, or the phone turns midway. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class CalendarsPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val cals = listOf(Cal(1, "Personal", EventTint.Pink), Cal(2, "Work", EventTint.Teal))

    /** Holds each creation and import until told to finish. */
    private class Slow(val inner: CalendarActions) : CalendarActions by inner {
        val finish = mutableListOf<() -> Unit>()
        val into = mutableListOf<Long?>()
        override fun create(name: String, tint: EventTint, done: (String?) -> Unit) { finish += { done(null) } }
        override fun import(file: PickedIcs, into: Long?, name: String, tint: EventTint, done: (String?) -> Unit) { this.into += into; finish += { done(null) } }
    }

    private fun slow() = Slow(PhoneCalendars(mutableStateListOf(*cals.toTypedArray()), { 0L }) { it(null) })

    @Test
    fun turningKeepsWhatWasChosenAndTheImportUnderWay() {
        val actions = slow()
        val opened = IcsImport.opened(PickedIcs("invite.ics", "BEGIN:VEVENT\nSUMMARY:Dinner\nEND:VEVENT"))
        var left = 0
        val turn = StateRestorationTester(compose)
        turn.setContent { NuoTheme { CalendarsScreen(cals, actions, 0L, onBack = { left++ }, opened = opened) } }
        compose.runOnIdle { assertEquals(1L, opened.into) }
        compose.onNodeWithText("Work").performClick()
        turn.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(2L, opened.into) }
        compose.onNodeWithText("Import 1 event").performScrollTo().performClick()
        turn.emulateSavedInstanceStateRestore()
        // Still going: it can't be asked for twice.
        compose.onNodeWithText("Importing…").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf<Long?>(2L), actions.into); actions.finish.single()() }
        compose.runOnIdle { assertEquals(1, left) }
    }

    @Test
    fun finishingLateLeavesTheListUp() {
        val actions = slow()
        var left = 0
        compose.setContent { NuoTheme { CalendarsScreen(cals, actions, 0L, onBack = { left++ }) } }
        compose.onNodeWithText("New calendar").performScrollTo().performClick()
        compose.onNodeWithText("Name").assertExists()
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("Trips")
        compose.onNodeWithText("Add calendar").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        compose.runOnIdle { actions.finish.single()() }
        compose.runOnIdle { assertEquals(0, left) }
        compose.onNodeWithText("Calendars").assertExists()
    }

    @Test
    fun aWholeDayWithNoTimesIsOneDayLateInTheEvening() {
        val at = LocalDate.of(2026, 12, 30).atTime(23, 0)
        val form = EventForm(at, ZoneId.of("UTC")).apply { fillIn(EventFill("Holiday", allDay = true)) }
        assertEquals(at.toLocalDate(), form.event(ZoneId.of("UTC")).lastDay)
    }
}
