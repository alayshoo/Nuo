package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.offset
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.ui.chat.DemoHistory
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.ui.finance.FinanceScreen
import com.alayshoo.nuo.ui.finance.WidgetStore
import com.alayshoo.nuo.ui.finance.FinancePageScreen
import androidx.compose.ui.platform.LocalContext
import com.alayshoo.nuo.ui.theme.NuoPalette
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.launch

/** The brainstorm's sheet has 28 dp bottom corners: M3's extra-large shape. */
private val SheetCorner = 28.dp

// Material motion tokens for fade-through.
private const val FadeOutMs = 90
private const val FadeInMs = 210

/** Finance pages: a longer enter, and a short wait for the closing menu. */
private const val PageSlideMs = 450
private const val PageFadeMs = 220
private const val PageFadeOutMs = 120
private const val PageEnterDelayMs = 100
private val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private val LinearOutSlowIn = CubicBezierEasing(0f, 0f, 0.2f, 1f)
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/** Space between the menu and the app beside it. */
private val MenuGap = 10.dp

/**
 * The whole app: a content sheet with rounded bottom corners above the dock.
 * Opening the menu dims the dock's surface (to pure black in dark mode, so
 * OLED screens switch those pixels off) while the sheet slides right and
 * insets, and the menu comes in from the left edge beside it at the same
 * height. The dock stays where it is. Nuo opens the chat mock-up; the rest
 * are placeholders.
 */
@Composable
fun NuoShell(
    modifier: Modifier = Modifier,
    initial: Destination = Destination.Home,
    initialMenuOpen: Boolean = false,
) {
    var current by rememberSaveable { mutableStateOf(initial) }
    var selectedChat by rememberSaveable { mutableIntStateOf(DemoHistory.CURRENT) }
    val context = LocalContext.current
    val widgetStore = remember { WidgetStore(context) }
    var widgets by remember { mutableStateOf(widgetStore.load()) }
    var editingWidgets by rememberSaveable { mutableStateOf(false) }
    var financePage by rememberSaveable { mutableStateOf<FinancePage?>(null) }
    val menu = remember { Animatable(if (initialMenuOpen) 1f else 0f) }
    var menuOpen by rememberSaveable { mutableStateOf(initialMenuOpen) }
    val scope = rememberCoroutineScope()
    val openSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val closeSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val focus = LocalFocusManager.current
    fun setMenu(open: Boolean, velocity: Float = 0f) {
        // Closing also ends any search, so the keyboard goes with the menu.
        if (!open) focus.clearFocus()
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

    // The dock surface dims as the menu opens: to pure black in dark mode, to a warm sand in light.
    val base = MaterialTheme.colorScheme.surfaceDim
    val dimmed = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color.Black else NuoPalette.DockDimmed
    val progress = { menu.value.coerceIn(0f, 1f) }

    // With the keyboard up the dock steps aside and the sheet runs down to the keyboard.
    val keyboardUp = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    Column(
        modifier
            .fillMaxSize()
            .drawBehind { drawRect(lerp(base, dimmed, progress())) }
            .imePadding(),
    ) {
        // The area above the dock: the sheet, and the menu beside it when open.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val density = LocalDensity.current
            val menuWidth = min(maxWidth * 0.8f, 340.dp)
            val travelPx = with(density) { (menuWidth + MenuGap).toPx() }
            // Open, the sheet insets from the top until it clears the status bar.
            val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val openScale = 1f - (statusBar + MenuGap) / maxHeight
            val cornerPx = with(density) { SheetCorner.toPx() }
            val statusBarPx = with(density) { statusBar.toPx() }

            val drag = rememberDraggableState { delta ->
                scope.launch { menu.snapTo((menu.value + delta / travelPx).coerceIn(0f, 1f)) }
            }
            val dragModifier = Modifier.draggable(
                state = drag,
                orientation = Orientation.Horizontal,
                enabled = menuOpen,
                onDragStopped = { velocity ->
                    val v = velocity / travelPx
                    setMenu(if (abs(v) > 1.5f) v > 0 else menu.value > 0.5f, v)
                },
            )

            // The sheet slides right and shrinks towards its bottom edge, which stays on the dock.
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val f = menu.value
                        val scale = 1f - (1f - openScale) * f
                        scaleX = scale
                        scaleY = scale
                        transformOrigin = TransformOrigin(0f, 1f)
                        translationX = f * travelPx
                        // Radii are in unscaled pixels; divide so they land at their nominal size.
                        val top = cornerPx * progress() / scale
                        val bottom = cornerPx / scale
                        shape = RoundedCornerShape(
                            topStart = CornerSize(top), topEnd = CornerSize(top),
                            bottomEnd = CornerSize(bottom), bottomStart = CornerSize(bottom),
                        )
                        clip = true
                    }
                    .background(MaterialTheme.colorScheme.surface)
                    // The status-bar inset fades out as the menu opens: inset, the sheet sits
                    // below the status bar already, so keeping it would leave an empty band on top.
                    .layout { measurable, constraints ->
                        val inset = (statusBarPx * (1f - progress())).roundToInt()
                        val placeable = measurable.measure(constraints.offset(vertical = -inset))
                        layout(placeable.width, placeable.height + inset) { placeable.place(0, inset) }
                    },
            ) {
                DestinationContent(current, onOpenMenu = { setMenu(true) }) {
                    // The Finance pages replace its home in the sheet; back returns to it.
                    AnimatedContent(
                        targetState = financePage,
                        // Material's shared axis on x: going into a page slides in from the right,
                        // back slides out to it. Opened from the menu, the page starts a beat later and
                        // runs longer, so the motion plays as the sheet comes back into view rather than
                        // finishing while it is still beside the menu.
                        transitionSpec = {
                            val forward = targetState != null
                            val delay = if (forward) PageEnterDelayMs else 0
                            val dir = if (forward) 1 else -1
                            // The fade starts with the slide (not after the old page has gone), or
                            // the new page would only show up once its movement was nearly over.
                            (fadeIn(tween(PageFadeMs, delayMillis = delay + 40, easing = LinearOutSlowIn)) +
                                slideInHorizontally(tween(PageSlideMs, delayMillis = delay, easing = Emphasized)) { dir * it / 4 })
                                .togetherWith(
                                    fadeOut(tween(PageFadeOutMs, delayMillis = delay, easing = EmphasizedAccelerate)) +
                                        slideOutHorizontally(tween(PageSlideMs, delayMillis = delay, easing = Emphasized)) { -dir * it / 4 },
                                )
                        },
                        label = "financePage",
                    ) { page ->
                        if (page == null) {
                            FinanceScreen(
                                onOpenMenu = { setMenu(true) },
                                widgets = widgets,
                                onWidgets = { widgets = it; widgetStore.save(it) },
                                editing = editingWidgets,
                                onEditing = { editingWidgets = it },
                            )
                        } else {
                            FinancePageScreen(page, DemoLedger.ledger, onBack = { financePage = null })
                        }
                    }
                }
                if (menuOpen) {
                    // Tapping or dragging the sheet beside the menu closes it.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .then(dragModifier)
                            .pointerInput(Unit) { detectTapGestures { setMenu(false) } },
                    )
                }
            }

            // The menu: on the left edge, as tall as the inset sheet and level with it.
            if (menu.value > 0f || menuOpen) {
                val drawerModifier = Modifier
                    .align(Alignment.BottomStart)
                    .width(menuWidth)
                    .fillMaxHeight(openScale)
                    // Moves with the sheet; held at the left edge if the spring overshoots.
                    .graphicsLayer { translationX = ((menu.value - 1f) * travelPx).coerceAtMost(0f) }
                    .then(dragModifier)
                if (current == Destination.Finance) {
                    FinanceDrawer(
                        records = DemoLedger.ledger.records,
                        current = financePage,
                        onPage = { financePage = it; editingWidgets = false; setMenu(false) },
                        modifier = drawerModifier,
                    )
                } else {
                    ChatDrawer(
                        chats = DemoHistory.chats,
                        selected = selectedChat,
                        onSelect = { selectedChat = it; setMenu(false) },
                        onNewChat = { setMenu(false) },
                        onSettings = {},
                        modifier = drawerModifier,
                    )
                }
            }
        }
        // The dock stays put; picking a tab also closes the menu.
        if (!keyboardUp) {
            Dock(
                selected = current,
                onSelect = { current = it; editingWidgets = false; if (menuOpen) setMenu(false) },
                onLongPress = {
                    // Holding Finance opens it, ready to arrange.
                    if (it == Destination.Finance) {
                        current = it
                        financePage = null
                        if (menuOpen) setMenu(false)
                        editingWidgets = true
                    }
                },
                modifier = Modifier.navigationBarsPadding(),
            )
        }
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
private fun DestinationContent(current: Destination, onOpenMenu: () -> Unit, finance: @Composable () -> Unit) {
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
            Destination.Finance -> finance()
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
