package com.alayshoo.nuo.ui.health

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.health.DayValue
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthMetric
import com.alayshoo.nuo.health.HealthPeriod
import com.alayshoo.nuo.health.HealthRange
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.time.LocalDate
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The Sleep figure shows the latest night there is: it's only "last night" when it was. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class SleepCaptionTest {
    @get:Rule
    val compose = createComposeRule()

    private val today = LocalDate.of(2026, 12, 9)
    private val widget = HealthWidget("s", HealthWidgetKind.Stat(HealthMetric.Sleep), 2, 1)
    private fun slept(on: LocalDate) = HealthData(today, mapOf(HealthMetric.Sleep to listOf(DayValue(on, 7.5))))

    private fun card(on: LocalDate) = compose.setContent { NuoTheme { HealthWidgetBody(widget, HealthRange(slept(on), HealthPeriod.Month)) } }

    @Test
    fun lastNightIsCalledThat() {
        card(today)
        compose.onNodeWithText("Last night").assertExists()
    }

    @Test
    fun anOlderNightSaysWhichOnTheCard() {
        card(today.minusDays(6))
        compose.onNodeWithText("Last night").assertDoesNotExist()
        compose.onNodeWithText("3 Dec").assertExists()
    }

    @Test
    fun andOnItsPage() {
        compose.setContent { NuoTheme { HealthDetail(widget, slept(today.minusDays(6)), HealthPeriod.Week, onBack = {}) } }
        compose.onNodeWithText("Last night").assertDoesNotExist()
        // Under the figure, and in the list of days.
        compose.onAllNodesWithText("3 Dec").assertCountEquals(2)
    }
}
