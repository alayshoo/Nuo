package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/**
 * Lets a finger read a place on a chart, for as long as it stays down.
 * [hit] says what lies under a point (null: nothing, such as the empty
 * space above the bars); [slide] what lies under it while sliding sideways,
 * where only the across matters.
 *
 * Touching picks at once and sliding sideways moves the pick; lifting the
 * finger lets go, back to the whole chart. A mostly vertical move is left
 * to the page, so it still scrolls, and lets go too.
 */
@Composable
fun Modifier.scrub(
    onPick: (Int?) -> Unit,
    hit: (Offset, Size) -> Int?,
    slide: (Offset, Size) -> Int,
): Modifier {
    // The gesture outlives recompositions, so it reads the latest callbacks: after the range
    // changes they write to the new chart's state and measure against its points.
    val pick by rememberUpdatedState(onPick)
    val hitNow by rememberUpdatedState(hit)
    val slideNow by rememberUpdatedState(slide)
    return pointerInput(Unit) { scrubGestures({ pick(it) }, { o, s -> hitNow(o, s) }, { o, s -> slideNow(o, s) }) }
}

private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.scrubGestures(
    onPick: (Int?) -> Unit,
    hit: (Offset, Size) -> Int?,
    slide: (Offset, Size) -> Int,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val box = Size(size.width.toFloat(), size.height.toFloat())
        onPick(hit(down.position, box))
        var sideways = false
        var moved = Offset.Zero
        val slop = viewConfiguration.touchSlop
        try {
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (!change.pressed) {
                    change.consume()
                    return@awaitEachGesture
                }
                if (!sideways) {
                    moved += change.positionChange()
                    if (abs(moved.y) > slop && abs(moved.y) > abs(moved.x)) return@awaitEachGesture
                    if (abs(moved.x) > slop) sideways = true
                }
                if (sideways) {
                    change.consume()
                    onPick(slide(change.position, box))
                }
            }
        } finally {
            onPick(null)
        }
    }
}

/**
 * One series in a readout: its colour, its name, and its value at the pick.
 * With [onToggle], tapping it hides or shows the series and [onSolo], a long
 * press, shows it alone; [shown] says whether it is on the chart.
 */
data class Reading(
    val label: String,
    val color: Color,
    val value: String?,
    val shown: Boolean = true,
    val onToggle: (() -> Unit)? = null,
    val onSolo: (() -> Unit)? = null,
)

/**
 * Above a chart: a title (a total, or the picked date) with [action] at its
 * end, then each series' name and, where there is one, its value. It is as
 * tall as its fullest state from the start (every value at its widest, from
 * [widest]), so the chart below never moves as a finger lands or slides.
 */
@Composable
fun Readout(
    title: String,
    readings: List<Reading>,
    widest: List<String>? = null,
    action: @Composable () -> Unit = {},
) {
    Box(Modifier.fillMaxWidth()) {
        if (widest != null) {
            // Takes the room the fullest state needs, every value at its widest, unseen.
            ReadoutBody(title, readings.mapIndexed { i, r -> r.copy(value = widest[i], shown = true) }, Modifier.alpha(0f), interactive = false)
        }
        ReadoutBody(title, readings, Modifier, interactive = true)
        // Over the title's end rather than beside it, so it adds no height of its own.
        Box(Modifier.align(Alignment.TopEnd)) { action() }
    }
}

/** The total, or the picked date and its total: the readout's headline. */
private val ReadoutTitle = androidx.compose.ui.text.TextStyle(
    fontFamily = com.alayshoo.nuo.ui.theme.Poppins, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 24.sp,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReadoutBody(title: String, readings: List<Reading>, modifier: Modifier, interactive: Boolean) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    Column(modifier) {
        // Leaves the end free for the action.
        Text(title, style = ReadoutTitle, color = colors.onSurface, maxLines = 1, modifier = Modifier.padding(end = 28.dp))
        Spacer(Modifier.size(4.dp))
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
                                .then(
                                    if (interactive) Modifier.combinedClickable(
                                        onClick = r.onToggle,
                                        onLongClick = r.onSolo?.let { solo ->
                                            {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                solo()
                                            }
                                        },
                                    ) else Modifier,
                                )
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
