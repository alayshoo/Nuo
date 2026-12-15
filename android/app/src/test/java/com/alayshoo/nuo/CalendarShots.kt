package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import java.time.Clock
import java.time.LocalDateTime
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
        compose.mainClock.advanceTimeBy(ms)
    }

    /** A Tuesday morning in December. */
    private val clock = Clock.fixed(LocalDateTime.of(2026, 12, 15, 10, 20).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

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
                advance(1_000)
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
            view("Week")
            save("${theme}_5_week")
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
        compose.onNodeWithText("Done").performClick()
        advance(1_500)

        // Adding one: the empty form, then a title, a date and a time, and the result in the views.
        compose.onNodeWithContentDescription("New event").performClick()
        advance(1_500)
        save("light_8_add_empty")
        compose.onNodeWithTag("event-title").performTextInput("Coffee with Ana")
        compose.onAllNodes(hasText("Tue, 15 Dec") and hasAnyAncestor(hasTestTag("add-event")))[0].performClick()
        advance(1_000)
        save("light_9_add_date")
        compose.onNode(hasText("17") and hasAnyAncestor(hasTestTag("date-picker")), useUnmergedTree = true).performClick()
        advance(500)
        compose.onAllNodes(hasText("Thu, 17 Dec") and hasAnyAncestor(hasTestTag("add-event")))[0].performClick()
        advance(800)
        compose.onAllNodes(hasText("11:00") and hasAnyAncestor(hasTestTag("add-event")))[0].performClick()
        advance(1_000)
        compose.onNode(hasText("11:30") and hasAnyAncestor(hasTestTag("time-picker")), useUnmergedTree = true).performClick()
        advance(500)
        compose.onNodeWithContentDescription("Sage").performClick()
        advance(500)
        save("light_10_add_filled")
        compose.onNodeWithText("Save").performClick()
        advance(1_500)
        save("light_11_added_agenda")
        view("3 days")
        save("light_12_added_three_days")

        // A tap on an empty hour starts an event there.
        compose.onNodeWithTag("grid").performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.5f, height * 0.75f)) }
        advance(1_500)
        save("light_13_tap_to_add")
    }
}
