package com.alayshoo.nuo.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp

/**
 * Sizes taken from the brainstorm (PDF points x 0.86):
 * at rest, items sit 52 dp apart; the selected item opens up to make room
 * for a 72 x 36 dp pill, nudging its neighbours outwards.
 */
private object DockSpec {
    val Height = 64.dp
    val RestSlot = 52.dp
    val SelectedSlot = 78.dp
    val PillWidth = 72.dp
    val PillHeight = 36.dp
    /** The pill starts as a circle behind the icon and stretches into a pill. */
    val PillStartWidth = 36.dp
    const val PressedScale = 0.86f
}

@Composable
fun Dock(
    selected: Destination,
    /** A tab tapped, the open one included: that goes back to its first page. */
    onSelect: (Destination) -> Unit,
    modifier: Modifier = Modifier,
    /** Holding an item, whose middle is [Float] across the screen; Finance uses it to start arranging its widgets. */
    onLongPress: (Destination, Float) -> Unit = { _, _ -> },
    /** The finger holding an item moved on, to a place on screen, or (null) lifted. */
    onHeldMove: (Destination, Offset?) -> Unit = { _, _ -> },
) {
    val haptics = LocalHapticFeedback.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(DockSpec.Height),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxHeight().selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Destination.entries.forEach { destination ->
                DockItem(
                    destination = destination,
                    selected = destination == selected,
                    onClick = {
                        if (destination != selected) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(destination)
                    },
                    onLongClick = { x ->
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onLongPress(destination, x)
                    },
                    onHeldMove = { onHeldMove(destination, it) },
                )
            }
        }
    }
}

@Composable
private fun DockItem(
    destination: Destination,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (Float) -> Unit,
    onHeldMove: (Offset?) -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    // Spatial values use the fast spatial spring (small component, may overshoot);
    // colour and opacity use the fast effects spring (never overshoots).
    val slot by animateDpAsState(
        targetValue = if (selected) DockSpec.SelectedSlot else DockSpec.RestSlot,
        animationSpec = motion.fastSpatialSpec(),
        label = "slot",
    )
    val pillGrowth by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = motion.fastSpatialSpec(),
        label = "pillGrowth",
    )
    val pillAlpha by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = motion.fastEffectsSpec(),
        label = "pillAlpha",
    )
    val tint by animateColorAsState(
        targetValue = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        animationSpec = motion.fastEffectsSpec(),
        label = "tint",
    )
    val iconScale by animateFloatAsState(
        targetValue = if (pressed) DockSpec.PressedScale else 1f,
        animationSpec = motion.fastSpatialSpec(),
        label = "iconScale",
    )

    val label = stringResource(destination.label)
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // Held long enough: from then on the finger's moves are followed, wherever it goes.
    val held = remember { booleanArrayOf(false) }
    val moved by rememberUpdatedState(onHeldMove)
    Box(
        modifier = Modifier
            .width(slot)
            .fillMaxHeight()
            .onGloballyPositioned { place = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    // A watcher only, ahead of the click below: it takes nothing from it.
                    val finger = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).id
                    held[0] = false
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == finger } ?: break
                        if (held[0]) moved(if (change.pressed) place?.takeIf { it.isAttached }?.localToRoot(change.position) else null)
                        if (!change.pressed) break
                    }
                    held[0] = false
                }
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
                onLongClickLabel = if (destination == Destination.Calendar) "Change view" else null,
                onLongClick = {
                    held[0] = true
                    onLongClick(place?.takeIf { it.isAttached }?.boundsInRoot()?.center?.x ?: 0f)
                },
            )
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .graphicsLayer { alpha = pillAlpha }
                .size(width = pillWidth(pillGrowth), height = DockSpec.PillHeight)
                .clip(CircleShape)
                .background(colors.secondaryContainer),
        )
        Icon(
            painter = painterResource(destination.icon),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.graphicsLayer {
                scaleX = iconScale
                scaleY = iconScale
            },
        )
    }
}

/** Never narrower than the starting circle, even when the spring undershoots. */
private fun pillWidth(growth: Float): Dp =
    lerp(DockSpec.PillStartWidth, DockSpec.PillWidth, growth).coerceAtLeast(DockSpec.PillStartWidth)
