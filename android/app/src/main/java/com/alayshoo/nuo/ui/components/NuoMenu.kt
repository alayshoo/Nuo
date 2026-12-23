package com.alayshoo.nuo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/** Room around the card, inside the popup's own window, for its shadow to fade out in. */
private val ShadowRoom = 20.dp

/** How close the card may come to the top and bottom of the screen, clear of the system's bars. */
private val ScreenMargin = 48.dp

/**
 * A small menu that opens beside whatever it is placed in: below it, or
 * above when there is no room. It lines up with the start of its anchor, or
 * with its end when [alignEnd]. Fill it with DropdownMenuItems.
 *
 * Not Material's DropdownMenu: that window is exactly as big as the card,
 * so a shadow soft enough for Nuo's cards is cut off at its edges.
 */
@Composable
fun NuoMenu(
    open: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
    gap: Dp = 4.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shown = remember { MutableTransitionState(false) }
    shown.targetState = open
    // Kept until it has faded out.
    if (!shown.currentState && !shown.targetState) return
    val motion = MaterialTheme.motionScheme
    val density = LocalDensity.current
    val position = remember(density, alignEnd, gap) {
        with(density) { BesideAnchor(alignEnd, gap.roundToPx(), ShadowRoom.roundToPx(), ScreenMargin.roundToPx()) }
    }
    Popup(position, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        AnimatedVisibility(
            shown,
            enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), 0.8f, position.origin),
            exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), 0.8f, position.origin),
        ) {
            val shape = RoundedCornerShape(20.dp)
            Column(
                modifier
                    .padding(ShadowRoom)
                    .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.16f))
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(vertical = 8.dp)
                    .width(IntrinsicSize.Max),
                content = content,
            )
        }
    }
}

/** Places the card, not the window around it, whose [room] on every side only holds the shadow. */
internal class BesideAnchor(
    private val alignEnd: Boolean,
    private val gap: Int,
    private val room: Int,
    private val margin: Int,
) : PopupPositionProvider {
    /** The corner nearest the anchor, which the menu grows out of. */
    var origin by mutableStateOf(TransformOrigin(if (alignEnd) 1f else 0f, 0f))
        private set

    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val width = popupContentSize.width - room * 2
        val height = popupContentSize.height - room * 2
        val right = alignEnd == (layoutDirection == LayoutDirection.Ltr)
        val x = (if (right) anchorBounds.right - width else anchorBounds.left).coerceIn(0, (windowSize.width - width).coerceAtLeast(0))
        val below = anchorBounds.bottom + gap
        val above = anchorBounds.top - gap - height
        val lowest = (windowSize.height - margin - height).coerceAtLeast(0)
        val y = when {
            below <= lowest -> below
            above >= margin -> above
            // Taller than the screen, as a long message can be: over its end.
            else -> lowest
        }
        origin = TransformOrigin(if (right) 1f else 0f, if (y == above) 1f else 0f)
        return IntOffset(x - room, y - room)
    }
}
