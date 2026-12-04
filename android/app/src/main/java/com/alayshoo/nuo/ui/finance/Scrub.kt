package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.background
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * Lets a finger pick a place along a chart. Touching selects at once; sliding
 * sideways moves the selection, while a mostly vertical move is left to the
 * page so it still scrolls. The pick stays after the finger lifts, so the
 * values can be read without holding on; [onSelect] gets how far along the
 * chart (0 to 1) it is.
 */
fun Modifier.scrub(onSelect: (Float) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        fun along(x: Float) = (x / size.width).coerceIn(0f, 1f)
        onSelect(along(down.position.x))
        var sideways = false
        var moved = Offset.Zero
        val slop = viewConfiguration.touchSlop
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            if (!sideways) {
                moved += change.positionChange()
                if (abs(moved.y) > slop && abs(moved.y) > abs(moved.x)) break
                if (abs(moved.x) > slop) sideways = true
            }
            if (sideways) {
                change.consume()
                onSelect(along(change.position.x))
            }
        }
    }
}

/**
 * One series in a readout: its colour, its name, and its value at the pick.
 * With [onToggle], tapping it hides or shows the series; [shown] says which.
 */
data class Reading(
    val label: String,
    val color: Color,
    val value: String?,
    val shown: Boolean = true,
    val onToggle: (() -> Unit)? = null,
)

/**
 * Above a chart: with nothing picked, a hint and the series' names; with a
 * pick, its date and each series' value there. It keeps its height either
 * way, so the chart does not jump as a finger lands.
 */
@Composable
fun Readout(title: String?, readings: List<Reading>, hint: String = "Touch the chart to see its values") {
    val colors = MaterialTheme.colorScheme
    Column {
        Text(
            title ?: hint,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = if (title != null) FontWeight.SemiBold else FontWeight.Normal),
            color = if (title != null) colors.onSurface else colors.onSurfaceVariant,
        )
        Spacer(Modifier.size(6.dp))
        val toggles = readings.any { it.onToggle != null }
        FlowRow(
            Modifier.offset(x = if (toggles) (-8).dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(if (toggles) 2.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (toggles) 0.dp else 4.dp),
        ) {
            readings.forEach { r ->
                Row(
                    Modifier
                        .then(
                            // Toggles get a pill to land a thumb on; a hidden series keeps a ring for a dot.
                            if (r.onToggle != null) Modifier
                                .clip(CircleShape)
                                .clickable(onClick = r.onToggle)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                            else Modifier,
                        )
                        .alpha(if (r.shown) 1f else 0.5f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(10.dp).clip(CircleShape)
                            .then(if (r.shown) Modifier.background(r.color) else Modifier.border(1.5.dp, r.color, CircleShape)),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        r.label, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer,
                        textDecoration = if (r.shown) null else TextDecoration.LineThrough,
                    )
                    if (r.value != null && r.shown) {
                        Spacer(Modifier.width(6.dp))
                        Text(r.value, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                    }
                }
            }
        }
    }
}
