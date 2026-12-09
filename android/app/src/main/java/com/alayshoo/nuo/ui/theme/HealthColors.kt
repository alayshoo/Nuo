package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.SleepStage

/**
 * Each health area's colour, wherever it shows: sleep purple, heart a
 * magenta-red, activity orange, and so on. Dark steps are lifted for the dark
 * card rather than flipped.
 */
private fun HealthArea.light(): Color = when (this) {
    HealthArea.Activity -> Color(0xFFE8742A)
    HealthArea.Heart -> Color(0xFFD7265B)
    HealthArea.Sleep -> Color(0xFF7B4FE0)
    HealthArea.Body -> Color(0xFF119E8F)
    HealthArea.Vitals -> Color(0xFF2D7FD8)
    HealthArea.Nutrition -> Color(0xFF4E9A2F)
    HealthArea.Cycle -> Color(0xFFE5609F)
    HealthArea.Mind -> Color(0xFFC08A10)
}

private fun HealthArea.dark(): Color = when (this) {
    HealthArea.Activity -> Color(0xFFF28E4E)
    HealthArea.Heart -> Color(0xFFF2567F)
    HealthArea.Sleep -> Color(0xFFA486F6)
    HealthArea.Body -> Color(0xFF38BDAE)
    HealthArea.Vitals -> Color(0xFF6CA6F1)
    HealthArea.Nutrition -> Color(0xFF74BB52)
    HealthArea.Cycle -> Color(0xFFF287BA)
    HealthArea.Mind -> Color(0xFFDDAE3C)
}

/** This area's colour for the current theme. */
val HealthArea.color: Color
    @Composable @ReadOnlyComposable
    get() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) dark() else light()

/** The lifted step, for marks on Nuo's ink whatever the theme. */
val HealthArea.onInk: Color get() = dark()

/** Sleep stages as shades of the sleep purple: deep the darkest, awake a warm pale. */
val SleepStage.color: Color
    @Composable @ReadOnlyComposable
    get() {
        val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
        return when (this) {
            SleepStage.Deep -> if (dark) Color(0xFF7A5BE8) else Color(0xFF4B2DB0)
            SleepStage.Light, SleepStage.Asleep -> if (dark) Color(0xFFA486F6) else Color(0xFF8B66E8)
            SleepStage.Rem -> if (dark) Color(0xFFD0BEFF) else Color(0xFFBBA4F7)
            SleepStage.Awake, SleepStage.OutOfBed -> if (dark) Color(0xFFF2B08C) else Color(0xFFF0A27A)
        }
    }
