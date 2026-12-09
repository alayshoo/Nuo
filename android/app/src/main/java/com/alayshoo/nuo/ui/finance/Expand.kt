package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale

/** The shared-transition scope the Finance views live in, when there is one. */
val LocalSharedTransition = staticCompositionLocalOf<SharedTransitionScope?> { null }

/** The view's own enter and exit, which a shared card follows. */
val LocalViewAnimation = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }

/** How long a widget takes to open into its page, and to close back. */
const val ExpandMs = 450

/** Material's standard curve: an unhurried start and a long, soft landing. */
private val ExpandEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Marks a widget card and its expanded page as one surface, so opening a
 * widget grows its card into the page and closing shrinks the page back
 * into the card: Material's container transform. Both sides are laid out at
 * their own size and scaled to the moving bounds, fitted to its width, so
 * nothing reflows mid-flight; the card's content fades out early and the
 * page's fades in as it lands. Without a shared scope this does nothing.
 */
@Composable
fun Modifier.expands(key: String, shape: Shape): Modifier {
    val shared = LocalSharedTransition.current ?: return this
    val view = LocalViewAnimation.current ?: return this
    return with(shared) {
        this@expands.sharedBounds(
            rememberSharedContentState(key),
            view,
            enter = fadeIn(tween(ExpandMs / 2, delayMillis = ExpandMs / 6)),
            exit = fadeOut(tween(ExpandMs / 4)),
            boundsTransform = { _, _ -> tween(ExpandMs, easing = ExpandEasing) },
            resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(ContentScale.FillWidth, Alignment.TopCenter),
            clipInOverlayDuringTransition = OverlayClip(shape),
        )
    }
}

/** The key a widget and its page share. */
fun expandKey(widget: GridTile) = "widget-${widget.id}"
