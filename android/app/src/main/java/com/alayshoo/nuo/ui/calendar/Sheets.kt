package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The page behind a sheet: dimmed, and a tap on it closes the sheet. [fade] lightens it as the sheet is dragged away. */
@Composable
internal fun Scrim(visible: Boolean, onDismiss: () -> Unit, fade: () -> Float = { 1f }) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.defaultEffectsSpec())) {
        // The status bar dims with the page.
        val shown by transition.animateFloat({ motion.defaultEffectsSpec() }, label = "scrimBand") { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
        com.alayshoo.nuo.ui.components.TintTopBand(Color.Black.copy(alpha = 0.32f * shown * fade()))
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = fade() }
                .background(Color.Black.copy(alpha = 0.32f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
    }
}

/** Sheets rise on a soft spring and settle without bouncing past their place. */
private val SheetIn = spring<IntOffset>(dampingRatio = 0.86f, stiffness = 420f)
private val SheetOut = spring<IntOffset>(dampingRatio = 1f, stiffness = 650f)

/**
 * A sheet rising from the bottom of the page, over a scrim. It follows a
 * finger down, from its handle or anywhere its content isn't scrolling, and
 * goes if let go far enough down or with a flick; otherwise it springs back.
 * With [fraction] it's that share of the page tall, whatever's inside, and
 * its content scrolls. With [behind] another sheet sits on top of it: it
 * steps back, a little smaller.
 */
@Composable
internal fun BottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    tag: String,
    fraction: Float? = null,
    behind: Boolean = false,
    /** The sheet's colour, when it isn't the page's. */
    color: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    // How far the finger has pulled it down, in pixels.
    var drag by remember { mutableFloatStateOf(0f) }
    var height by remember { mutableIntStateOf(1) }
    LaunchedEffect(visible) { if (visible) drag = 0f }
    // The nested-scroll hook below outlives this call, so it reads the latest dismiss.
    val dismiss by rememberUpdatedState(onDismiss)
    // The spring back after a short pull; a new pull stops it rather than fight it.
    val springBack = remember { mutableStateOf<Job?>(null) }
    fun grab() { springBack.value?.cancel(); springBack.value = null }
    fun settle(velocity: Float) {
        grab()
        // Flicked back up, it stays whatever the pull.
        if (velocity > 1800f || (drag > height * 0.28f && velocity > -600f)) dismiss()
        else springBack.value = scope.launch { animate(drag, 0f, initialVelocity = velocity, animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f)) { v, _ -> drag = v } }
    }
    val pull = remember {
        object : NestedScrollConnection {
            // Pushing back up takes the sheet up first, then scrolls.
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < 0f && drag > 0f) {
                    if (source == NestedScrollSource.UserInput) grab()
                    val take = maxOf(available.y, -drag)
                    drag += take
                    return Offset(0f, take)
                }
                return Offset.Zero
            }
            // Pulling down past the top of the content pulls the sheet.
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0f && source == NestedScrollSource.UserInput) {
                    grab()
                    drag += available.y
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }
            override suspend fun onPreFling(available: Velocity): Velocity {
                if (drag > 0f) { settle(available.y); return available }
                return Velocity.Zero
            }
        }
    }
    val back by animateFloatAsState(if (behind) 1f else 0f, spring(dampingRatio = 0.9f, stiffness = 380f), label = "behind")
    BackHandler(enabled = visible && !behind, onBack = onDismiss)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tall = fraction?.let { maxHeight * it }
        Scrim(visible, onDismiss) { 1f - (drag / height).coerceIn(0f, 1f) }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(SheetIn) { it },
            exit = slideOutVertically(SheetOut) { it },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(if (tall != null) Modifier.height(tall) else Modifier.heightIn(max = maxHeight * 0.92f))
                    .onSizeChanged { height = it.height.coerceAtLeast(1) }
                    .graphicsLayer {
                        translationY = drag
                        // Stepping back: a touch smaller, nudged up, its top still showing above the sheet in front.
                        val k = 1f - 0.06f * back
                        scaleX = k; scaleY = k
                        transformOrigin = TransformOrigin(0.5f, 0f)
                        translationY -= 18.dp.toPx() * back
                    }
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(color ?: MaterialTheme.colorScheme.surface)
                    // Dimmed while another sheet is in front.
                    .drawWithContent { drawContent(); if (back > 0.01f) drawRect(Color.Black.copy(alpha = 0.16f * back)) }
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .nestedScroll(pull)
                    .draggable(
                        rememberDraggableState { d -> drag = (drag + d).coerceAtLeast(0f) },
                        Orientation.Vertical,
                        onDragStarted = { grab() },
                        onDragStopped = { v -> settle(v) },
                    )
                    .testTag(tag),
            ) {
                Box(Modifier.fillMaxWidth().height(22.dp).semantics { contentDescription = "Drag down to close" }, contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(36.dp, 4.dp)
                            .clip(CircleShape)
                            .background(if (color != null) Color.Black.copy(alpha = 0.22f) else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                    )
                }
                content()
            }
        }
    }
}
