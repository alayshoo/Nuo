package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoMenu
import kotlin.math.roundToInt

internal val CalendarView.icon: Int
    get() = when (this) {
        CalendarView.Agenda -> R.drawable.ic_cal_agenda
        CalendarView.Day -> R.drawable.ic_cal_day
        CalendarView.ThreeDays -> R.drawable.ic_cal_3day
        CalendarView.Week -> R.drawable.ic_cal_week
        CalendarView.Month -> R.drawable.ic_cal_month
    }

/** The views, in a menu under the calendar's title. */
@Composable
internal fun ViewMenu(open: Boolean, view: CalendarView, onView: (CalendarView) -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    NuoMenu(open, onDismiss, gap = 0.dp) {
        CalendarView.entries.forEach { v ->
            val on = v == view
            Row(
                Modifier
                    .padding(horizontal = 8.dp)
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(CircleShape)
                    .background(if (on) colors.secondaryContainer else Color.Transparent)
                    .selectable(on, role = Role.RadioButton) { onView(v) }
                    .padding(start = 14.dp, end = 48.dp)
                    .testTag("view-${v.name}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(v.icon), null, tint = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(14.dp))
                Text(v.label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1)
            }
        }
    }
}

private val StripInset = 6.dp
private val StripItem = 58.dp
private val StripHeight = 64.dp

/** Between the strip and the dock under it, and the least room to the screen's edges. */
private val StripGap = 10.dp
private val StripMargin = 12.dp

/** How far above and below the strip a finger still picks from it: a fingertip covers what it points at. */
private val StripReach = 56.dp

/**
 * The views over the dock, while and after the Calendar tab is held. A finger
 * that slides on to one and lifts there picks it; lifted without having gone
 * to any, the strip stays for a tap.
 */
internal class ViewStripState {
    var open by mutableStateOf(false)
        private set

    /** The view under the finger. */
    var under by mutableStateOf<CalendarView?>(null)
        private set

    /** The middle of the tab that was held, across the screen. */
    internal var tab by mutableFloatStateOf(0f)

    /** Where the strip's items are on screen, set as it is laid out. */
    internal var left = 0f
    internal var top = 0f
    internal var item = 0f
    internal var height = 0f
    internal var reach = 0f

    fun show(tabX: Float) {
        tab = tabX
        under = null
        open = true
    }

    fun close() {
        open = false
        under = null
    }

    /** The finger is at [at] on screen; true when that is over another view than before. */
    fun drag(at: Offset): Boolean {
        if (!open || item <= 0f) return false
        val i = kotlin.math.floor((at.x - left) / item).toInt()
        val near = at.y > top - reach && at.y < top + height + reach / 4
        val now = if (near) CalendarView.entries.getOrNull(i) else null
        if (now == under) return false
        under = now
        return now != null
    }

    /** The finger lifted: the view it was over, if any, closing the strip. */
    fun release(): CalendarView? = under?.also { close() }
}

/** The strip itself, along the bottom of the page above the dock. Taps anywhere else on the page close it. */
@Composable
internal fun ViewStrip(state: ViewStripState, view: CalendarView?, onView: (CalendarView) -> Unit) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    BackHandler(enabled = state.open) { state.close() }
    if (state.open) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { state.close() } })
    androidx.compose.foundation.layout.BoxWithConstraints(
        Modifier.fillMaxSize().onGloballyPositioned {
            val at = it.positionInRoot()
            with(density) {
                val width = (StripItem * CalendarView.entries.size + StripInset * 2).toPx()
                state.left = at.x + stripX(state.tab - at.x, width, it.size.width.toFloat(), StripMargin.toPx()) + StripInset.toPx()
                state.top = at.y + it.size.height - (StripGap + StripHeight).toPx()
                state.item = StripItem.toPx()
                state.height = StripHeight.toPx()
                state.reach = StripReach.toPx()
            }
        },
    ) {
        val width = with(density) { (StripItem * CalendarView.entries.size + StripInset * 2).toPx() }
        val x = with(density) { stripX(state.tab, width, maxWidth.toPx(), StripMargin.toPx()) }
        AnimatedVisibility(
            state.open,
            modifier = Modifier.align(Alignment.BottomStart).offset { IntOffset(x.roundToInt(), -StripGap.roundToPx()) },
            // Out of the tab it belongs to.
            enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), 0.7f, TransformOrigin((state.tab - x) / width, 1f)),
            exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), 0.8f, TransformOrigin((state.tab - x) / width, 1f)),
        ) {
            Row(
                Modifier
                    .shadow(8.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.18f))
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHigh)
                    .height(StripHeight)
                    .padding(StripInset)
                    .testTag("view-strip"),
            ) {
                // Under a finger, only the view it is on is marked.
                val marked = state.under ?: view
                CalendarView.entries.forEach { v ->
                    val on = v == marked
                    val fill by animateColorAsState(colors.secondaryContainer.copy(alpha = if (on) 1f else 0f), motion.fastEffectsSpec(), label = "fill")
                    val tint by animateColorAsState(if (on) colors.onSecondaryContainer else colors.onSurfaceVariant, motion.fastEffectsSpec(), label = "tint")
                    Column(
                        Modifier
                            .size(StripItem, StripHeight - StripInset * 2)
                            .clip(CircleShape)
                            .background(fill)
                            .selectable(v == view, role = Role.RadioButton) {
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                state.close()
                                onView(v)
                            }
                            .testTag("strip-${v.name}"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                    ) {
                        Icon(painterResource(v.icon), null, tint = tint, modifier = Modifier.size(20.dp))
                        Text(v.label, style = MaterialTheme.typography.labelSmall, color = colors.onSurface, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

/** The strip's left edge: centred over the tab, but kept on the screen. */
private fun stripX(tab: Float, width: Float, screen: Float, margin: Float): Float =
    (tab - width / 2).coerceIn(margin, (screen - width - margin).coerceAtLeast(margin))
