package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Calendar tab's shell on made-up events. Run: ./gradlew :app:testDebugUnitTest --tests '*CalendarShots*' */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class CalendarShots {
    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "calendar").apply { mkdirs() }

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
    }

    /** A Tuesday morning in December, in Lisbon. */
    private val clock = Clock.fixed(LocalDateTime.of(2026, 12, 15, 10, 20).toInstant(ZoneOffset.UTC), ZoneId.of("Europe/Lisbon"))

    private fun inForm(text: String, i: Int = 0) = compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("add-event")))[i].performScrollTo()

    /** A button by its words, not a card that happens to say the same ("Done" on a ticked task). */
    private fun button(text: String) = compose.onNode(hasText(text) and androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))

    private fun view(label: String) {
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onNodeWithText(label).performClick()
        advance(1_500)
    }

    @Test
    fun calendar() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock)
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            view("Agenda")
            save("${theme}_1_agenda")
            if (theme == "light") {
                compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 200f, durationMillis = 600) }
                advance(1_500)
                save("light_1b_agenda_later")
                compose.onNodeWithContentDescription("Go to today").performClick()
                advance(180)
                save("light_1c0_agenda_gliding_to_today")
                advance(2_000)
                save("light_1c_agenda_back_to_today")
                // Ticking a task off right in the list.
                compose.onAllNodesWithContentDescription("Mark as done")[0].performClick()
                advance(1_000)
                save("light_1d_task_ticked")
                compose.onNodeWithContentDescription("Menu").performClick()
                advance(1_500)
                save("light_2_menu")
                compose.onNodeWithContentDescription("Menu").performClick()
                advance(1_500)
            }
            view("Day")
            save("${theme}_3_day")
            view("3 days")
            save("${theme}_4_three_days")
            if (theme == "light") {
                // Slid a day on, slowly: it settles on the next day rather than three on.
                compose.onNodeWithTag("grid").performTouchInput {
                    down(center)
                    repeat(12) { moveBy(androidx.compose.ui.geometry.Offset(-width / 3f / 12f, 0f), delayMillis = 60) }
                    up()
                }
                advance(1_500)
                save("light_4b_three_days_one_on")
                compose.onNodeWithContentDescription("Go to today").performClick()
                advance(2_000)
            }
            view("Week")
            save("${theme}_5_week")
            if (theme == "light") {
                // Two fingers apart, up and down: the hours stretch.
                compose.onNodeWithTag("grid").performTouchInput {
                    pinch(center + androidx.compose.ui.geometry.Offset(0f, -60f), center + androidx.compose.ui.geometry.Offset(0f, -260f), center + androidx.compose.ui.geometry.Offset(0f, 60f), center + androidx.compose.ui.geometry.Offset(0f, 260f), durationMillis = 400)
                }
                advance(1_500)
                save("light_5b_week_zoomed")
                // Mid-swipe: the days move, the hours stay.
                compose.onNodeWithTag("grid").performTouchInput { down(center); moveBy(androidx.compose.ui.geometry.Offset(-width * 0.2f, 0f)); moveBy(androidx.compose.ui.geometry.Offset(-width * 0.2f, 0f)) }
                advance(300)
                save("light_5c_week_swiping")
                compose.onNodeWithTag("grid").performTouchInput { up() }
                advance(1_500)
                compose.onNodeWithContentDescription("Go to today").performClick()
                advance(2_000)
            }
            view("Month")
            save("${theme}_6_month")
        }
        dark = false
        advance(1_000)
        compose.onNodeWithTag("month").performTouchInput { swipeLeft() }
        advance(1_500)
        save("light_6b_next_month")
        compose.onNodeWithContentDescription("Go to today").performClick()
        advance(1_000)

        // Opening an event from the agenda.
        view("Agenda")
        compose.onNodeWithText("Lunch with Marta").performClick()
        advance(1_500)
        save("light_7_event")
        // Pulled down by its handle, it follows the finger; let go, it goes.
        compose.onNodeWithContentDescription("Drag down to close").performTouchInput { down(center); moveBy(androidx.compose.ui.geometry.Offset(0f, 120f)); moveBy(androidx.compose.ui.geometry.Offset(0f, 120f)) }
        advance(200)
        save("light_7b_event_dragging")
        compose.onNodeWithContentDescription("Drag down to close").performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, 200f)); up() }
        advance(1_500)
        save("light_7c_event_closed")

        // Adding one: the empty form, then every field, the system's pickers included, and the result in the views.
        compose.onNodeWithContentDescription("New event").performClick()
        advance(1_500)
        save("light_8_add_empty")
        compose.onNodeWithTag("event-title").performTextInput("Coffee with Ana")
        inForm("Tuesday, 15 December 2026").performClick()
        advance(1_500)
        save("light_9_date_picker")
        compose.onNodeWithContentDescription("Thursday, 17 December 2026").performClick()
        advance(1_500)
        save("light_9a_date_picked")
        button("Done").performClick()
        advance(1_000)
        // The end's picker shows the start, joined to the end picked.
        inForm("Thursday, 17 December 2026", 1).performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("Saturday, 19 December 2026").performClick()
        advance(1_500)
        save("light_9a2_end_picker")
        button("Cancel").performClick()
        advance(1_000)
        inForm("11:00").performClick()
        advance(1_500)
        save("light_9b_time_picker")
        // Three o'clock on the inner ring is 15; then the dial turns to minutes by itself, and half past is at the bottom.
        compose.onNodeWithTag("dial", useUnmergedTree = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f + width * 0.25f, height / 2f)) }
        advance(1_500)
        save("light_9c_time_minutes")
        compose.onNodeWithTag("dial", useUnmergedTree = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(width / 2f, height * 0.9f)) }
        advance(1_500)
        save("light_9d_time_picked")
        button("Done").performClick()
        advance(1_000)
        inForm("Lisbon (GMT)").performClick()
        advance(1_000)
        save("light_9e_zones")
        compose.onNodeWithTag("zone-search").performTextInput("tok")
        advance(1_000)
        save("light_9f_zone_search")
        compose.onNodeWithText("Tokyo").performClick()
        advance(1_000)
        compose.onNodeWithContentDescription("Sage").performClick()
        advance(1_000)
        // Repeat opens a sheet stacked on the form; Custom goes further in.
        inForm("Does not repeat").performClick()
        advance(1_500)
        save("light_9g_repeat_stacked")
        compose.onNodeWithText("Custom").performClick()
        advance(1_500)
        compose.onNodeWithText("Th").performClick()
        compose.onNodeWithText("After 10 times").performClick()
        advance(1_500)
        save("light_9g2_custom_repeat")
        compose.onNodeWithText("Set repeat").performClick()
        advance(1_500)
        inForm("Add a notification").performClick()
        advance(1_000)
        save("light_9h_notifications")
        compose.onNodeWithText("1 day before").performClick()
        advance(1_000)
        inForm("Add a notification").performClick()
        advance(1_000)
        compose.onNodeWithText("Custom").performClick()
        advance(1_000)
        compose.onNodeWithContentDescription("More").performClick()
        advance(1_000)
        save("light_9i_custom_notification")
        compose.onNodeWithText("Add notification").performClick()
        advance(1_000)
        compose.onNodeWithTag("event-notes").performTextInput("Bring the photos from Porto.")
        advance(500)
        save("light_10_add_filled")
        compose.onNodeWithText("Save").performClick()
        advance(1_500)
        save("light_11_added_agenda")
        compose.onNodeWithText("Coffee with Ana").performClick()
        advance(1_500)
        save("light_11b_added_event")
        // Edit opens the form filled in; saving changes it in place.
        compose.onNodeWithContentDescription("Edit").performClick()
        advance(1_500)
        save("light_11c_editing")
        compose.onNodeWithTag("event-title").performTextReplacement("Coffee with Ana and Rui")
        button("Save").performClick()
        advance(1_500)
        save("light_11d_edited")
        // An all-day event given times again starts at 9.
        compose.onNodeWithText("Electricity bill due").performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("Edit").performClick()
        advance(1_500)
        compose.onNode(androidx.compose.ui.test.isToggleable() and hasAnyAncestor(hasTestTag("add-event"))).performClick()
        advance(1_500)
        save("light_11e_all_day_off")
        // Deleting lives at the foot of the form, and asks once more.
        inForm("Delete event").performClick()
        advance(1_000)
        save("light_11f_delete_asks")
        compose.onNodeWithContentDescription("Close").performClick()
        advance(1_500)
        // A task: the switch at the top, a title, and it's due at one time.
        compose.onNodeWithContentDescription("New event").performClick()
        advance(1_500)
        compose.onNodeWithText("Task").performClick()
        advance(1_000)
        compose.onNodeWithTag("event-title").performTextInput("Call the plumber")
        advance(500)
        save("light_14_add_task")
        compose.onNodeWithText("Save").performClick()
        advance(1_500)
        save("light_15_task_added")
        view("3 days")
        save("light_12_added_three_days")
        // A task on the grid opens its sheet, where it's ticked.
        compose.onAllNodesWithText("Call the plumber")[0].performClick()
        advance(1_500)
        save("light_15b_task_sheet")
        button("Mark as done").performClick()
        advance(1_000)
        save("light_15c_task_sheet_done")
        compose.onNodeWithContentDescription("Drag down to close").performTouchInput { swipeDown() }
        advance(1_500)

        // A tap on an empty hour starts an event there.
        compose.onNodeWithTag("grid").performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.5f, height * 0.75f)) }
        advance(1_500)
        save("light_13_tap_to_add")
    }

    /** How the calendar stands against the server's: syncing, synced, out of reach, and a change that wasn't saved. */
    @Test
    fun sync() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        val calendar = session.calendar
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Calendar, clock = clock) } }
        advance(2_000)
        calendar.sync = com.alayshoo.nuo.server.LedgerSync.Syncing
        advance(1_500)
        compose.onNodeWithContentDescription("Syncing with your server").assertExists()
        save("light_30_syncing")
        calendar.sync = com.alayshoo.nuo.server.LedgerSync.Synced
        advance(2_000)
        save("light_31_synced")
        calendar.sync = com.alayshoo.nuo.server.LedgerSync.Failed
        calendar.syncProblem = "Couldn't reach the server. Check the address, and that Tailscale is on."
        calendar.asOf = java.time.LocalDate.now().atTime(8, 42).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        advance(1_500)
        save("light_32_failed")
        compose.onNodeWithTag("sync").performClick()
        advance(1_500)
        compose.onNodeWithText("Couldn't sync").assertExists()
        save("light_33_problem")
        compose.onNodeWithText("Close").performClick()
        advance(1_000)
        calendar.unsaved = "Couldn't reach the server. Check the address, and that Tailscale is on."
        advance(1_500)
        save("light_34_not_saved")
        dark = true
        advance(1_000)
        save("dark_34_not_saved")
        compose.onNodeWithText("Close").performClick()
        advance(1_500)
        compose.onNodeWithText("That change wasn't saved").assertDoesNotExist()
        save("dark_32_failed")
    }

    /** A tap on the Home Screen widget: a day, then the button for a new event, from another tab. */
    @Test
    fun fromTheWidget() {
        compose.mainClock.autoAdvance = false
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Finance, clock = clock, request = request, onRequestShown = { request = null }) } }
        advance(2_000)
        request = com.alayshoo.nuo.widget.CalendarRequest(java.time.LocalDate.of(2026, 12, 18), add = false)
        advance(2_500)
        org.junit.Assert.assertNull(request)
        compose.onNodeWithText("Train to Porto").assertExists()
        save("light_40_widget_day")
        request = com.alayshoo.nuo.widget.CalendarRequest(null, add = true)
        advance(2_500)
        compose.onNodeWithTag("event-title").assertExists()
        save("light_41_widget_add")
    }

    /** Another app's "Add to calendar": the form filled in, and a second one waiting for it to close. */
    @Test
    fun fromAnotherApp() {
        compose.mainClock.autoAdvance = false
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Finance, clock = clock, request = request, onRequestShown = { request = null }) } }
        advance(2_000)
        val day = java.time.LocalDate.of(2026, 12, 18)
        fun ask(title: String) = com.alayshoo.nuo.widget.CalendarRequest(
            day, add = true,
            com.alayshoo.nuo.ui.calendar.EventFill(title, day.atTime(19, 30), day.atTime(21, 45), place = "Cinema Ideal", notes = "Row F, seats 7 and 8"),
        )
        request = ask("Film night")
        advance(2_500)
        org.junit.Assert.assertNull(request)
        compose.onNodeWithText("Film night").assertExists()
        compose.onNodeWithText("Cinema Ideal").assertExists()
        compose.onNodeWithText("19:30").assertExists()
        compose.onNodeWithText("21:45").assertExists()
        save("light_42_from_another_app")
        request = ask("Second film")
        advance(2_500)
        compose.onNodeWithText("Film night").assertExists()
        compose.onNodeWithText("Second film").assertDoesNotExist()
        compose.onNodeWithText("Save").performClick()
        advance(2_500)
        org.junit.Assert.assertNull(request)
        compose.onNodeWithText("Second film").assertExists()
        org.junit.Assert.assertEquals(1, session.calendar.events.count { it.title == "Film night" && it.start == day.atTime(19, 30) && it.end == day.atTime(21, 45) })
    }

    /** An invitation's .ics file opened from another app, imported; then one that can't be read. */
    @Test
    fun anIcsFileFromAnotherApp() {
        compose.mainClock.autoAdvance = false
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Finance, clock = clock, request = request, onRequestShown = { request = null }) } }
        advance(2_000)
        val uri = android.net.Uri.parse("content://mail/invite")
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val ics = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nSUMMARY;LANGUAGE=en:Dinner\\, then a\r\n  film\r\nDTSTART:20261218T193000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        org.robolectric.Shadows.shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ics.byteInputStream() }
        fun until(what: String) {
            repeat(200) {
                advance(50); Thread.sleep(5)
                if (compose.onAllNodes(hasText(what, substring = true)).fetchSemanticsNodes().isNotEmpty()) { advance(1_500); return }
            }
            throw AssertionError("Never shown: $what")
        }
        val before = session.calendar.calendars.size
        request = com.alayshoo.nuo.widget.CalendarRequest(null, add = false, file = uri)
        until("Dinner, then a film")
        org.junit.Assert.assertNull(request)
        save("light_43_ics_from_another_app")
        compose.onNodeWithText("Import 1 event").performScrollTo().performClick()
        advance(2_500)
        // Into a calendar already there rather than a new one, and back to the Calendar tab.
        org.junit.Assert.assertEquals(before, session.calendar.calendars.size)
        compose.onNodeWithText("Import a file").assertDoesNotExist()
        request = com.alayshoo.nuo.widget.CalendarRequest(null, add = false, file = android.net.Uri.EMPTY)
        until("couldn't read that file")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithText("Import a file").assertDoesNotExist()
    }

    /** The widget's setting, at the foot of the calendars page. */
    @Test
    fun widgetSetting() {
        var dark by mutableStateOf(false)
        var hides by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val now = clock.millis()
        val list = com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(now)
        val actions = com.alayshoo.nuo.ui.calendar.PhoneCalendars(androidx.compose.runtime.mutableStateListOf(*list.toTypedArray()), { now }) { it(null) }
        compose.setContent {
            NuoTheme(dark = dark) { com.alayshoo.nuo.ui.calendar.CalendarsScreen(list, actions, now, onBack = {}, widgetHides = hides, onWidgetHides = { hides = it }) }
        }
        advance(1_000)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("Hide titles").performScrollTo()
        compose.mainClock.autoAdvance = false
        advance(1_000)
        save("light_50_widget_setting")
        compose.onNodeWithText("Hide titles").performClick()
        advance(1_000)
        org.junit.Assert.assertTrue(hides)
        dark = true
        advance(1_000)
        save("dark_50_widget_setting_on")
    }

    /** The calendars page and its ways to add one, on stand-ins that answer at once. */
    @Test
    fun calendars() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val now = clock.millis()
        val list = androidx.compose.runtime.mutableStateListOf(*com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(now).toTypedArray())
        val ics = (1..12).joinToString("\n") { "BEGIN:VEVENT\nSUMMARY:Match $it\nEND:VEVENT" }
        val actions = com.alayshoo.nuo.ui.calendar.PhoneCalendars(list, { now }) { it(com.alayshoo.nuo.ui.calendar.PickedIcs("Climbing_club_2027.ics", ics)) }
        var open by mutableStateOf(true)
        compose.setContent {
            NuoTheme(dark = dark) {
                if (open) com.alayshoo.nuo.ui.calendar.CalendarsScreen(list, actions, now, onBack = { open = false })
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_000)
            save("${theme}_20_calendars")
        }
        dark = false
        compose.onNodeWithText("New calendar").performClick()
        advance(1_000)
        compose.onNodeWithTag("calendar-name").performTextInput("Family")
        advance(500)
        save("light_21_new_calendar")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_000)
        compose.onNodeWithText("Add a calendar link").performClick()
        advance(1_000)
        compose.onNodeWithTag("calendar-url").performTextInput("webcal://p109-caldav.icloud.com/published/2/MTk2NjQ")
        advance(500)
        save("light_22_add_link")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_000)
        compose.onNodeWithText("Import an .ics file").performClick()
        advance(1_000)
        save("light_23_import_empty")
        compose.onNodeWithText("Choose a file").performClick()
        advance(1_000)
        save("light_24_import_picked")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_000)
        compose.onNodeWithText("Benfica fixtures").performClick()
        advance(1_000)
        save("light_25_link_calendar")
        compose.onNodeWithText("Remove calendar").performScrollTo().performClick()
        advance(800)
        save("light_25b_remove_asks")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_000)
        compose.onNodeWithText("Personal").performClick()
        advance(1_000)
        save("light_26_own_calendar")
    }

    /** An imported calendar merged into Personal, from the calendars page. */
    @Test
    fun merge() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val now = clock.millis()
        val list = androidx.compose.runtime.mutableStateListOf(*com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(now).toTypedArray())
        list.add(2, com.alayshoo.nuo.ui.calendar.Cal(90, "Climbing club", com.alayshoo.nuo.ui.calendar.EventTint.Lavender, count = 12))
        val actions = com.alayshoo.nuo.ui.calendar.PhoneCalendars(list, { now }) { it(null) }
        compose.setContent { NuoTheme(dark = dark) { com.alayshoo.nuo.ui.calendar.CalendarsScreen(list, actions, now, onBack = {}) } }
        advance(1_000)
        save("light_30_merge_before")
        compose.onNodeWithText("Climbing club").performClick()
        advance(1_000)
        save("light_31_merge_from_calendar")
        compose.onNodeWithText("Merge into another calendar").performScrollTo().performClick()
        advance(1_000)
        save("light_32_merge_choose")
        compose.onNodeWithText("Personal").performClick()
        advance(500)
        for (theme in listOf("dark", "light")) {
            dark = theme == "dark"
            advance(1_000)
            save("${theme}_33_merge_chosen")
        }
        compose.onNodeWithText("Merge into Personal").performScrollTo().performClick()
        advance(1_000)
        compose.onNodeWithText("Climbing club").assertDoesNotExist()
        compose.onNodeWithText("33 events").assertExists()
        save("light_34_merge_after")
        // A link's calendar says what is lost.
        compose.onNodeWithText("Proton").performClick()
        advance(1_000)
        compose.onNodeWithText("Merge into another calendar").performScrollTo().performClick()
        advance(1_000)
        save("light_35_merge_link")
    }

    /** A link's event opens without the pencil, and the menu lists every calendar with a way to manage them. */
    @Test
    fun readOnly() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                NuoShell(remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock)
            }
        }
        advance(1_500)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("light_27_menu_calendars")
        compose.onNodeWithText("Manage calendars").performClick()
        advance(1_500)
        save("light_27b_manage_from_menu")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 400f, durationMillis = 600) }
        advance(1_500)
        compose.onAllNodesWithText("Train to Porto")[0].performClick()
        advance(1_500)
        save("light_28_link_event")
    }

    /** Countries picked from the calendars page, and their holidays in the views, joined where countries share one. */
    @Test
    fun holidays() {
        var dark by mutableStateOf(false)
        val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Calendar, clock = clock) } }
        advance(1_500)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onNodeWithText("Manage calendars").performClick()
        advance(1_500)
        save("light_60_none_yet")
        compose.onNodeWithTag("holidays-row").performScrollTo().performClick()
        advance(1_500)
        save("light_61_countries")
        for (c in listOf("Portugal", "Spain", "Germany")) {
            compose.onNodeWithTag("country-search").performTextReplacement(c.lowercase())
            advance(500)
            compose.onNodeWithText(c).performClick()
            advance(1_000)
        }
        save("light_62_search")
        org.junit.Assert.assertEquals(setOf("PT", "ES", "DE"), session.calendar.calendars.mapNotNull { it.holidaysOf }.toSet())
        // Ticked off, a country goes; on again, it's back.
        compose.onNodeWithText("Germany").performClick()
        advance(1_000)
        org.junit.Assert.assertEquals(setOf("PT", "ES"), session.calendar.calendars.mapNotNull { it.holidaysOf }.toSet())
        compose.onNodeWithText("Germany").performClick()
        advance(1_000)
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        save("light_63_calendars")
        compose.onNodeWithTag("holidays-row").performScrollTo().performClick()
        advance(1_500)
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_000)
            save("${theme}_64_picked")
        }
        dark = false
        repeat(2) { compose.onNodeWithContentDescription("Back").performClick(); advance(1_500) }
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("light_65_menu")
        compose.onNodeWithText("Month").performClick()
        advance(1_500)
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_000)
            save("${theme}_66_month")
        }
        dark = false
        view("Agenda")
        repeat(2) { compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 400f, durationMillis = 600) }; advance(1_500) }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_000)
            save("${theme}_67_agenda")
        }
        dark = false
        advance(1_000)
        // One card for the three countries.
        compose.onAllNodesWithText("Christmas Day").fetchSemanticsNodes().let { org.junit.Assert.assertEquals(1, it.size) }
        compose.onNodeWithText("Christmas Day").performClick()
        advance(1_500)
        save("light_68_holiday")
    }

    /** The calendars come a while after a country is saved, as from a server: its tick holds meanwhile, and isn't tapped again. */
    @Test
    fun aCountrysTickHoldsUntilTheCalendarsHaveIt() {
        compose.mainClock.autoAdvance = false
        val list = androidx.compose.runtime.mutableStateListOf<com.alayshoo.nuo.ui.calendar.Cal>()
        var adds = 0
        var fail = false
        val actions = object : com.alayshoo.nuo.ui.calendar.CalendarActions by com.alayshoo.nuo.ui.calendar.PhoneCalendars(list, { 0L }, { it(null) }) {
            override fun subscribe(url: String, name: String, tint: com.alayshoo.nuo.ui.calendar.EventTint, done: (String?) -> Unit) { adds++; done(if (fail) "No." else null) }
            override fun remove(id: Long, done: (String?) -> Unit) = done(null)
        }
        compose.setContent { NuoTheme(dark = false) { com.alayshoo.nuo.ui.calendar.CalendarsScreen(list, actions, 0L, onBack = {}) } }
        advance(1_000)
        compose.onNodeWithTag("holidays-row").performScrollTo().performClick()
        advance(1_000)
        compose.onNodeWithTag("country-search").performTextReplacement("portugal")
        advance(500)
        val row = compose.onNode(hasText("Portugal") and androidx.compose.ui.test.isToggleable())
        fun ticked(on: Boolean) = row.assert(if (on) androidx.compose.ui.test.isOn() else androidx.compose.ui.test.isOff())
        row.performClick(); advance(500)
        ticked(true)
        row.performClick(); advance(500)
        ticked(true)
        org.junit.Assert.assertEquals(1, adds)
        val portugal = com.alayshoo.nuo.ui.calendar.Cal(9, "Holidays in Portugal", com.alayshoo.nuo.ui.calendar.EventTint.Holiday, com.alayshoo.nuo.ui.calendar.Cal.Kind.Link, "holidays:PT")
        list += portugal
        advance(500)
        ticked(true)
        row.performClick(); advance(500)
        ticked(false)
        list -= portugal
        advance(500)
        ticked(false)
        // Refused, it goes back at once, and can be tried again.
        fail = true
        row.performClick(); advance(500)
        ticked(false)
        compose.onNodeWithText("No.").assertExists()
        row.performClick(); advance(500)
        org.junit.Assert.assertEquals(3, adds)
    }

    /** Saving a changed event leaves the agenda where it was, also when the event moved to another day. */
    @Test
    fun agendaKeepsItsPlace() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                NuoShell(remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock)
            }
        }
        advance(1_500)
        compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 500f, durationMillis = 600) }
        advance(1_500)
        fun top(title: String) = compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag("agenda"))).fetchSemanticsNode().positionInRoot.y
        fun edit(title: String, change: () -> Unit) {
            compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag("agenda"))).performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Edit").performClick()
            advance(1_500)
            change()
            advance(500)
            button("Save").performClick()
            advance(2_500)
        }
        val before = top("Yoga")
        edit("Yoga") { compose.onNodeWithTag("event-title").performTextReplacement("Pilates") }
        org.junit.Assert.assertEquals(before, top("Pilates"), 1f)

        // To the 18th, further down: what was above it hasn't moved.
        val above = top("Sprint planning")
        edit("Pilates") {
            inForm("Thursday, 17 December 2026").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Friday, 18 December 2026").performClick()
            advance(1_500)
            button("Done").performClick()
            advance(1_000)
        }
        org.junit.Assert.assertEquals(above, top("Sprint planning"), 1f)
    }

    /** Opened from the widget before the events are in, each view is on the day asked for once they come. */
    @Test
    fun opensOnTheDayBeforeEventsCome() {
        val today = java.time.LocalDate.now(clock)
        val all = com.alayshoo.nuo.ui.calendar.DemoCalendar.events(today)
        val views = com.alayshoo.nuo.ui.calendar.CalendarView.entries
        var view by mutableStateOf(views[0])
        var events by mutableStateOf(all)
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        var focus = today
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                com.alayshoo.nuo.ui.calendar.CalendarTab(
                    view = view, onView = { view = it }, events = events, calendars = emptyList(), onSave = { _, _ -> }, onDelete = {}, onToggle = {},
                    onOpenMenu = {}, onFocus = { focus = it }, today = today, now = java.time.LocalTime.of(9, 41), home = ZoneOffset.UTC,
                    request = request, onRequestShown = { request = null },
                )
            }
        }
        for (v in views) for (day in listOf(null, today.plusDays(1), today.plusDays(3))) {
            view = v
            events = emptyList()
            advance(1_500)
            request = com.alayshoo.nuo.widget.CalendarRequest(day, add = false)
            advance(1_500)
            events = all
            advance(1_500)
            org.junit.Assert.assertEquals("$v, $day", day ?: today, focus)
        }

        // A finger on the list while it's too short to move doesn't let go of the day.
        view = com.alayshoo.nuo.ui.calendar.CalendarView.Agenda
        events = emptyList()
        advance(1_500)
        request = com.alayshoo.nuo.widget.CalendarRequest(null, add = false)
        advance(1_500)
        compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.7f, endY = top + 500f, durationMillis = 300) }
        advance(1_500)
        events = all
        advance(1_500)
        org.junit.Assert.assertEquals(today, focus)

        // Today's button while the list is still empty holds today too.
        view = com.alayshoo.nuo.ui.calendar.CalendarView.Agenda
        events = emptyList()
        advance(1_500)
        compose.onNodeWithContentDescription("Go to today").performClick()
        advance(2_000)
        events = all
        advance(1_500)
        org.junit.Assert.assertEquals(today, focus)
        // Scrolled by hand, it's let go: events coming in don't pull it back.
        compose.onNodeWithTag("agenda").performTouchInput { swipeUp(startY = bottom * 0.85f, endY = top + 500f, durationMillis = 600) }
        advance(1_500)
        val at = focus
        org.junit.Assert.assertTrue("$at", at > today)
        events = all.filter { it.title != "Friends' dinner" }
        advance(1_500)
        org.junit.Assert.assertEquals(at, focus)
    }

    /** Saving in the week keeps its hours where they were, and slides only to a day that isn't on screen. */
    @Test
    fun weekKeepsItsHours() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                NuoShell(remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Calendar, clock = clock)
            }
        }
        advance(1_500)
        view("Week")
        fun card() = compose.onNode(hasText("Sprint planning") and hasAnyAncestor(hasTestTag("grid")))
        fun place() = card().fetchSemanticsNode().positionInRoot
        val opened = place()
        compose.onNodeWithTag("grid").performTouchInput { swipeUp(startY = bottom * 0.7f, endY = bottom * 0.6f, durationMillis = 600) }
        advance(1_500)
        val before = place()
        org.junit.Assert.assertTrue(before.y < opened.y - 20f)
        fun move(from: String, to: String) {
            card().performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Edit").performClick()
            advance(1_500)
            inForm(from).performClick()
            advance(1_500)
            compose.onNodeWithContentDescription(to).performClick()
            advance(1_500)
            button("Done").performClick()
            advance(1_000)
            button("Save").performClick()
            advance(3_000)
        }
        move("Thursday, 17 December 2026", "Wednesday, 16 December 2026")
        org.junit.Assert.assertEquals(before.y, place().y, 1f)
        org.junit.Assert.assertTrue(place().x < before.x)
        // To the week after: it slides there, at the same hours (the all-day strip may be another height).
        move("Wednesday, 16 December 2026", "Wednesday, 23 December 2026")
        card().fetchSemanticsNode()
        org.junit.Assert.assertTrue(place().y < opened.y - 20f)
        org.junit.Assert.assertTrue(place().x in 0f..1080f)
    }

    /** A new event is shown where it landed, also on the day the agenda was opened on. */
    @Test
    fun newEventIsShown() {
        val today = java.time.LocalDate.now(clock)
        var events by mutableStateOf(com.alayshoo.nuo.ui.calendar.DemoCalendar.events(today))
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        var focus = today
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                com.alayshoo.nuo.ui.calendar.CalendarTab(
                    view = com.alayshoo.nuo.ui.calendar.CalendarView.Agenda, onView = {}, events = events,
                    calendars = com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(0), onSave = { e, _ -> events = events + e.copy(id = 999) }, onDelete = {}, onToggle = {},
                    onOpenMenu = {}, onFocus = { focus = it }, today = today, now = java.time.LocalTime.of(9, 41), home = ZoneOffset.UTC,
                    request = request, onRequestShown = { request = null },
                )
            }
        }
        advance(1_500)
        compose.onNodeWithContentDescription("New event").performClick()
        advance(1_500)
        compose.onNodeWithTag("event-title").performTextInput("Coffee with Ana")
        // The form stays open over a list that has moved on.
        compose.onNodeWithTag("agenda").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollToIndex) { it(14) }
        advance(1_500)
        org.junit.Assert.assertTrue("$focus", focus > today)
        button("Save").performClick()
        advance(2_500)
        org.junit.Assert.assertEquals(today, focus)
    }

    /** Renaming an event that began before the days on screen keeps the grids on them; a move to later days slides to the first. */
    @Test
    fun gridsKeepTheirDays() {
        val today = java.time.LocalDate.now(clock)
        val trip = com.alayshoo.nuo.ui.calendar.CalEvent(900, "Road trip", today.minusDays(10).atStartOfDay(), today.plusDays(8).atStartOfDay(), allDay = true)
        val views = com.alayshoo.nuo.ui.calendar.CalendarView.entries.filter { it.days > 0 }
        var view by mutableStateOf(views[0])
        var events by mutableStateOf(listOf(trip))
        var focus = today
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                com.alayshoo.nuo.ui.calendar.CalendarTab(
                    view = view, onView = { view = it }, events = events, calendars = com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(0),
                    onSave = { e, _ -> events = events.map { if (it.id == e.id) e else it } }, onDelete = {}, onToggle = {},
                    onOpenMenu = {}, onFocus = { focus = it }, today = today, now = java.time.LocalTime.of(9, 41), home = ZoneOffset.UTC,
                )
            }
        }
        fun edit(title: String, change: () -> Unit) {
            val bars = compose.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("grid")))
            val i = bars.fetchSemanticsNodes().indexOfFirst { it.positionInRoot.x in 0f..1000f }
            bars[i].performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Edit").performClick()
            advance(1_500)
            change()
            advance(500)
            button("Save").performClick()
            advance(3_000)
        }
        for (v in views) {
            view = v
            events = listOf(trip)
            advance(1_500)
            edit("Road trip") { compose.onNodeWithTag("event-title").performTextReplacement("Long trip") }
            compose.onAllNodesWithText("Long trip")[0].fetchSemanticsNode()
            org.junit.Assert.assertEquals("$v", today, focus)
        }

        // The week slid to is on the event's day, not its Monday.
        events = listOf(trip.copy(title = "Errand", start = today.plusDays(2).atStartOfDay(), end = today.plusDays(2).atStartOfDay()))
        advance(1_500)
        edit("Errand") {
            inForm("Thursday, 17 December 2026").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Wednesday, 23 December 2026").performClick()
            advance(1_500)
            button("Done").performClick()
            advance(1_000)
        }
        org.junit.Assert.assertEquals(today.plusDays(8), focus)
    }

    /** After the Today button every view is on today, whatever day it was opened on or an event was saved on. */
    @Test
    fun todayIsTheDayAfterItsButton() {
        val today = java.time.LocalDate.now(clock)
        val thursday = today.plusDays(2)
        val views = com.alayshoo.nuo.ui.calendar.CalendarView.entries
        var view by mutableStateOf(views[0])
        var events by mutableStateOf(com.alayshoo.nuo.ui.calendar.DemoCalendar.events(today))
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        var focus = today
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                com.alayshoo.nuo.ui.calendar.CalendarTab(
                    view = view, onView = { view = it }, events = events, calendars = com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(0),
                    onSave = { e, _ -> events = events.map { if (it.id == e.id) e else it } }, onDelete = {}, onToggle = {},
                    onOpenMenu = {}, onFocus = { focus = it }, today = today, now = java.time.LocalTime.of(9, 41), home = ZoneOffset.UTC,
                    request = request, onRequestShown = { request = null },
                )
            }
        }
        fun tapToday() {
            compose.onNodeWithContentDescription("Go to today").performClick()
            advance(3_000)
        }
        for (v in views) for (swiped in listOf(false, true)) {
            view = v
            request = com.alayshoo.nuo.widget.CalendarRequest(thursday, add = false)
            advance(2_000)
            org.junit.Assert.assertEquals("$v", thursday, focus)
            if (swiped && v != com.alayshoo.nuo.ui.calendar.CalendarView.Agenda) {
                compose.onNodeWithTag(if (v.days > 0) "grid" else "month").performTouchInput { swipeLeft() }
                advance(2_000)
                org.junit.Assert.assertNotEquals("$v", thursday, focus)
            }
            tapToday()
            org.junit.Assert.assertEquals("$v, swiped $swiped", today, focus)
        }

        // An event saved in the week, or in three days, then Today, then the day.
        for (v in listOf(com.alayshoo.nuo.ui.calendar.CalendarView.Week, com.alayshoo.nuo.ui.calendar.CalendarView.ThreeDays)) {
            view = v
            advance(2_000)
            compose.onNode(hasText("Sprint planning") and hasAnyAncestor(hasTestTag("grid"))).performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Edit").performClick()
            advance(1_500)
            button("Save").performClick()
            advance(2_000)
            org.junit.Assert.assertEquals("$v", thursday, focus)
            tapToday()
            view = com.alayshoo.nuo.ui.calendar.CalendarView.Day
            advance(2_000)
            org.junit.Assert.assertEquals("$v", today, focus)
        }

        // Nothing planned after today: the agenda can't bring it to the top, but is on it all the same.
        events = (1L..12L).map { com.alayshoo.nuo.ui.calendar.CalEvent(500 + it, "Past $it", today.minusDays(it * 2).atTime(10, 0), today.minusDays(it * 2).atTime(11, 0)) }
        view = com.alayshoo.nuo.ui.calendar.CalendarView.Agenda
        advance(2_000)
        org.junit.Assert.assertEquals(today, focus)
        // Scrolled by hand, it's on what is in view again.
        compose.onNodeWithTag("agenda").performTouchInput { swipeDown(startY = top + 500f, endY = bottom * 0.85f, durationMillis = 600) }
        advance(1_500)
        org.junit.Assert.assertTrue("$focus", focus < today)
        tapToday()
        view = com.alayshoo.nuo.ui.calendar.CalendarView.Day
        advance(2_000)
        org.junit.Assert.assertEquals(today, focus)
    }

    /** Back after two nights away, a tap on the widget opens on the day it is now. */
    @Test
    fun widgetAfterANightAway() {
        var at = clock.instant()
        val moving = object : Clock() {
            override fun getZone() = clock.zone
            override fun withZone(z: ZoneId) = this
            override fun instant() = at
        }
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)
            override val lifecycle get() = registry
        }
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        var request by mutableStateOf<com.alayshoo.nuo.widget.CalendarRequest?>(null)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                NuoTheme(dark = false) {
                    NuoShell(
                        remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Calendar,
                        clock = moving, request = request, onRequestShown = { request = null },
                    )
                }
            }
        }
        advance(1_500)
        fun top(title: String) = compose.onNode(hasText(title) and hasAnyAncestor(hasTestTag("agenda"))).fetchSemanticsNode().positionInRoot.y
        // All-day, so the first card on today's row.
        val opened = top("Water the plants")
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED
        at = at.plusSeconds(2 * 86_400)
        request = com.alayshoo.nuo.widget.CalendarRequest(null, add = false)
        owner.registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        advance(3_000)
        org.junit.Assert.assertEquals(opened, top("Sprint planning"), 60f)
    }

    /** A proposal from Nuo to change the calendar: its card in the chat, and the review beside it. */
    @Test
    fun proposal() {
        fun j(v: String?): kotlinx.serialization.json.JsonElement = v?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull
        fun ev(title: String, start: String, end: String, calendar: String = "Personal", place: String? = null, repeat: String? = null, kind: String = "event", allDay: Boolean = false, reminders: String? = null, colour: String? = null) = mapOf(
            "title" to j(title), "calendar" to j(calendar), "colour" to j(colour), "kind" to j(kind), "all_day" to kotlinx.serialization.json.JsonPrimitive(allDay),
            "start" to j(start), "end" to j(end), "zone" to j(null), "place" to j(place), "notes" to j(null), "repeat" to j(repeat), "reminders" to j(reminders),
        )
        val op = com.alayshoo.nuo.server.ProposedChange.Op.entries
        val p = com.alayshoo.nuo.server.Proposal(
            7, 1, 1, "Your climbing sessions and the dentist moved", com.alayshoo.nuo.server.Proposal.Status.Pending, null, null, 0, null,
            com.alayshoo.nuo.server.ProposalView(
                2, 1, 1, emptyList(), emptyList(),
                listOf(
                    com.alayshoo.nuo.server.ProposedChange(op[0], "event", null, null, ev("Climbing", "2027-01-05T19:00", "2027-01-05T21:00", place = "Bloco", repeat = "every week on Tue, Thu", reminders = "1 hour before"), emptyList()),
                    com.alayshoo.nuo.server.ProposedChange(op[0], "event", null, null, ev("Renew passport", "2027-01-08T10:00", "2027-01-08T10:00", kind = "task"), emptyList()),
                    com.alayshoo.nuo.server.ProposedChange(
                        com.alayshoo.nuo.server.ProposedChange.Op.Update, "event", 12,
                        ev("Dentist", "2026-12-17T09:00", "2026-12-17T10:00", place = "Clínica Sousa"),
                        ev("Dentist", "2026-12-18T15:30", "2026-12-18T16:30", place = "Clínica Sousa", colour = "teal"),
                        listOf("colour", "end", "start"),
                    ),
                    com.alayshoo.nuo.server.ProposedChange(com.alayshoo.nuo.server.ProposedChange.Op.Delete, "event", 14, ev("Book club", "2026-12-16", "2026-12-16", calendar = "Work", allDay = true), null, emptyList()),
                ),
            ),
            domain = "calendar",
        )
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                val chats = remember { com.alayshoo.nuo.server.Chats(com.alayshoo.nuo.server.DemoChats(), scope) }
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(androidx.compose.material3.MaterialTheme.colorScheme.surface)) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(16.dp)) {
                        com.alayshoo.nuo.ui.chat.ProposalCard(p) {}
                    }
                    // A single event, changed without asking: a small chip, its kind of change in words.
                    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(horizontal = 16.dp), androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                        p.view.changes.drop(1).forEach { c ->
                            com.alayshoo.nuo.ui.chat.ProposalChip(
                                p.copy(
                                    summary = (c.row.getValue("title") as kotlinx.serialization.json.JsonPrimitive).content, status = com.alayshoo.nuo.server.Proposal.Status.Applied, auto = true,
                                    view = p.view.copy(changes = listOf(c)),
                                ),
                            ) {}
                        }
                    }
                    com.alayshoo.nuo.ui.chat.ProposalReview(p, chats, null, onClose = {})
                }
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_500)
            save("${theme}_30_proposal")
        }
        for (words in listOf("Task added", "Event updated", "Event removed")) {
            compose.onNodeWithText(words, substring = true).assertExists()
        }
    }

    /** Nuo's changes to notes: one applied with a chip, and several waiting on a card. */
    @Test
    fun notesProposal() {
        fun j(v: String?): kotlinx.serialization.json.JsonElement = v?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull
        fun note(title: String?, text: String? = null, list: String? = null, colour: String? = null, pinned: Boolean = false, where: String = "Notes", linked: String? = null) = mapOf(
            "title" to j(title), "text" to j(text), "list" to j(list), "colour" to j(colour), "pinned" to kotlinx.serialization.json.JsonPrimitive(pinned), "where" to j(where), "linked" to j(linked),
        )
        val task = mapOf(
            "title" to j("Prepare the Q4 review"), "calendar" to j("Work"), "colour" to j(null), "kind" to j("task"), "all_day" to kotlinx.serialization.json.JsonPrimitive(true),
            "start" to j("2026-12-18"), "end" to j("2026-12-18"), "zone" to j(null), "place" to j(null), "notes" to j(null), "repeat" to j(null), "reminders" to j(null),
        )
        val Create = com.alayshoo.nuo.server.ProposedChange.Op.Create
        val Update = com.alayshoo.nuo.server.ProposedChange.Op.Update
        val Delete = com.alayshoo.nuo.server.ProposedChange.Op.Delete
        fun ch(op: com.alayshoo.nuo.server.ProposedChange.Op, entity: String, before: Map<String, kotlinx.serialization.json.JsonElement>?, after: Map<String, kotlinx.serialization.json.JsonElement>?, changed: List<String> = emptyList(), linked: Boolean = false) =
            com.alayshoo.nuo.server.ProposedChange(op, entity, 3, before, after, changed, linked)
        val withTask = listOf(
            ch(Create, "note", null, note("Before the review", list = "Numbers for Q4\nHiring plan\nRoadmap slides", colour = "sage", linked = "Prepare the Q4 review")),
            ch(Create, "event", null, task + ("title" to j("Prepare the Q4 review")), linked = true),
        )
        val ticked = ch(
            Update, "note",
            note("Groceries", list = "Eggs\nOat milk\nBread", pinned = true),
            note("Groceries", list = "✓ Eggs\nOat milk\nBread\nCoffee", pinned = true),
            listOf("list"),
        )
        val binned = ch(Delete, "note", note("Old wifi password", text = "garden-42"), null)
        val linked = ch(Update, "note", note("Porto trip", text = "Bridge at sunset"), note("Porto trip", text = "Bridge at sunset", linked = "Porto weekend"), listOf("linked"))
        fun prop(summary: String, changes: List<com.alayshoo.nuo.server.ProposedChange>, applied: Boolean) = com.alayshoo.nuo.server.Proposal(
            8, 1, 1, summary, if (applied) com.alayshoo.nuo.server.Proposal.Status.Applied else com.alayshoo.nuo.server.Proposal.Status.Pending, null, null, 0, null,
            com.alayshoo.nuo.server.ProposalView(2, 1, 1, emptyList(), emptyList(), changes),
            domain = "calendar", auto = applied,
        )
        val bulk = prop("Tidied your notes for the trip", withTask + listOf(ticked, linked, binned), applied = false)
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                val chats = remember { com.alayshoo.nuo.server.Chats(com.alayshoo.nuo.server.DemoChats(), scope) }
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(androidx.compose.material3.MaterialTheme.colorScheme.surface)) {
                    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(16.dp), androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                        com.alayshoo.nuo.ui.chat.ProposalChip(prop("Review prep, with a task on Friday", withTask, applied = true)) {}
                        com.alayshoo.nuo.ui.chat.ProposalChip(prop("Ticked off eggs, added coffee", listOf(ticked), applied = true)) {}
                        com.alayshoo.nuo.ui.chat.ProposalChip(prop("Old wifi password", listOf(binned), applied = true)) {}
                    }
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(horizontal = 16.dp)) {
                        com.alayshoo.nuo.ui.chat.ProposalCard(bulk) {}
                    }
                    com.alayshoo.nuo.ui.chat.ProposalReview(bulk, chats, null, onClose = {})
                }
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_500)
            save("${theme}_31_notes_proposal")
        }
        for (words in listOf("Note added, with a task", "Note updated", "Note moved to the bin")) {
            compose.onNodeWithText(words, substring = true).assertExists()
        }
    }
}
