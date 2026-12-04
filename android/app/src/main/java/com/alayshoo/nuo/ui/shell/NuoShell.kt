package com.alayshoo.nuo.ui.shell

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.min
import androidx.core.view.WindowCompat
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.ui.chat.DemoHistory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.launch

/** The brainstorm's sheet has 28 dp bottom corners: M3's extra-large shape. */
private val SheetShape = RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)

// Material motion tokens for fade-through.
private const val FadeOutMs = 90
private const val FadeInMs = 210
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/** How far the app shrinks while the menu is open. */
private const val AppScale = 0.9f

/** Space between the menu and the shrunken app. */
private val MenuGap = 12.dp

/**
 * The whole app. Opening the menu shrinks the app onto pure black (whatever
 * the theme, so OLED screens switch those pixels off), its corners matching
 * the screen's, while the menu swoops in from the left edge.
 */
@Composable
fun NuoShell(
    modifier: Modifier = Modifier,
    initial: Destination = Destination.Home,
    initialMenuOpen: Boolean = false,
) {
    var current by rememberSaveable { mutableStateOf(initial) }
    var selectedChat by rememberSaveable { mutableIntStateOf(DemoHistory.CURRENT) }
    val menu = remember { Animatable(if (initialMenuOpen) 1f else 0f) }
    var menuOpen by rememberSaveable { mutableStateOf(initialMenuOpen) }
    val scope = rememberCoroutineScope()
    val openSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val closeSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    fun setMenu(open: Boolean, velocity: Float = 0f) {
        menuOpen = open
        scope.launch { menu.animateTo(if (open) 1f else 0f, if (open) openSpec else closeSpec, velocity) }
    }

    // Back from any other tab returns home before leaving the app.
    BackHandler(enabled = current != Destination.Home && !menuOpen) { current = Destination.Home }

    // Predictive back: the menu leans towards closed as the gesture runs.
    PredictiveBackHandler(enabled = menuOpen) { progress ->
        try {
            progress.collect { event -> menu.snapTo(1f - event.progress * 0.25f) }
            setMenu(false)
        } catch (e: CancellationException) {
            setMenu(true)
            throw e
        }
    }

    // Over black the system bar icons must be light, whatever the theme.
    val dark = isSystemInDarkTheme()
    val view = LocalView.current
    val barsOverBlack = menu.value > 0.5f
    if (!view.isInEditMode) {
        SideEffect {
            (view.context as? Activity)?.window?.let { window ->
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !dark && !barsOverBlack
                    isAppearanceLightNavigationBars = !dark && !barsOverBlack
                }
            }
        }
    }

    val corner = displayCornerRadius()
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black)) {
        val density = LocalDensity.current
        val menuWidth = min(maxWidth * 0.8f, 360.dp)
        val menuWidthPx = with(density) { menuWidth.toPx() }
        val gapPx = with(density) { MenuGap.toPx() }
        val drag = rememberDraggableState { delta ->
            scope.launch { menu.snapTo((menu.value + delta / menuWidthPx).coerceIn(0f, 1f)) }
        }
        val dragModifier = Modifier.draggable(
            state = drag,
            orientation = Orientation.Horizontal,
            enabled = menuOpen,
            onDragStopped = { velocity ->
                val v = velocity / menuWidthPx
                setMenu(if (abs(v) > 1.5f) v > 0 else menu.value > 0.5f, v)
            },
        )

        // The app, shrinking and sliding right so its left edge clears the menu.
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val f = menu.value
                    val scale = 1f - (1f - AppScale) * f
                    scaleX = scale
                    scaleY = scale
                    translationX = f * (menuWidthPx + gapPx - size.width * (1f - AppScale) / 2f)
                    // Clip radius is in unscaled pixels; divide so it lands on the screen's own.
                    shape = RoundedCornerShape(corner / scale)
                    clip = f > 0f
                },
        ) {
            AppFrame(current, { current = it }, onOpenMenu = { setMenu(true) })
            if (menuOpen) {
                // Tapping or dragging the shrunken app closes the menu.
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(dragModifier)
                        .pointerInput(Unit) { detectTapGestures { setMenu(false) } },
                )
            }
        }

        // The menu: attached to the left edge, as tall as the shrunken app,
        // with the screen's corner radius on its free (right) side.
        val inset = maxHeight * (1f - AppScale) / 2f
        val bars = WindowInsets.systemBars.asPaddingValues()
        if (menu.value > 0f || menuOpen) {
            ChatDrawer(
                chats = DemoHistory.chats,
                selected = selectedChat,
                onSelect = { selectedChat = it; setMenu(false) },
                onNewChat = { setMenu(false) },
                onSettings = {},
                shape = RoundedCornerShape(topEnd = corner, bottomEnd = corner),
                modifier = Modifier
                    .padding(
                        top = max(inset, bars.calculateTopPadding()),
                        bottom = max(inset, bars.calculateBottomPadding()),
                    )
                    .width(menuWidth)
                    .fillMaxHeight()
                    .graphicsLayer { translationX = -(1f - menu.value.coerceAtMost(1f)) * (menuWidthPx + gapPx) }
                    .then(dragModifier),
            )
        }
    }
}

/**
 * The app frame: a light content sheet with rounded bottom corners, resting on
 * the darker dock surface. Nuo opens the chat mock-up; the rest are placeholders.
 */
@Composable
private fun AppFrame(current: Destination, onSelect: (Destination) -> Unit, onOpenMenu: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(SheetShape)
                .background(MaterialTheme.colorScheme.surface)
                .statusBarsPadding(),
        ) {
            DestinationContent(current, onOpenMenu)
        }
        Dock(
            selected = current,
            onSelect = onSelect,
            modifier = Modifier.navigationBarsPadding(),
        )
    }
}

/**
 * Switching tabs uses Material's fade-through pattern for peer destinations,
 * with its published timings: the old page fades out over 90 ms, then the new
 * one fades in over 210 ms while settling from 92% scale. The two never
 * overlap, so there is no double image. One deviation: the scale is anchored
 * top-start rather than centre, so the page title does not drift.
 */
@Composable
private fun DestinationContent(current: Destination, onOpenMenu: () -> Unit) {
    AnimatedContent(
        targetState = current,
        transitionSpec = {
            (fadeIn(tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate)) +
                scaleIn(
                    tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate),
                    initialScale = 0.92f,
                    transformOrigin = TransformOrigin(0f, 0f),
                ))
                .togetherWith(fadeOut(tween(FadeOutMs, easing = EmphasizedAccelerate)))
        },
        label = "destination",
    ) { destination ->
        when (destination) {
            Destination.Nuo -> ChatScreen(onOpenMenu = onOpenMenu)
            else -> Placeholder(destination)
        }
    }
}

@Composable
private fun Placeholder(destination: Destination) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp)) {
        Text(
            text = stringResource(destination.label),
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}
