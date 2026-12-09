package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.alayshoo.nuo.R
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private const val Columns = 4
private val GridGap = 10.dp
private val CardCorner = 24.dp
private val AddTileHeight = 64.dp

/** How close to the top or bottom of the page a dragged widget starts scrolling it. */
private val EdgeTop = 120.dp
private val EdgeBottom = 110.dp

/** The finger being dragged around: which widget, where it started, how far it has gone. */
private class Drag {
    var id by mutableStateOf<String?>(null)
    var start by mutableStateOf(Offset.Zero)
    var offset by mutableStateOf(Offset.Zero)
    /** Where in the widget the finger came down. */
    var touch = Offset.Zero
    /** The widget last swapped with, so hovering over it does not swap back and forth. */
    var lastTarget: String? = null
}

/**
 * Four square columns. Widgets are packed in order, each into the first
 * place it fits, scanning rows top to bottom; a smaller widget later in the
 * list can fill a hole an earlier, bigger one left.
 *
 * In edit mode the widgets wiggle. Dragging one moves it through the list
 * (the rest reflow around it as it goes), the arc in its corner resizes it,
 * the badge removes it, and a tile at the end adds a new one. Dragging near
 * the top or bottom of the page scrolls it.
 */
@Composable
fun <T : GridTile> WidgetGrid(
    widgets: List<T>,
    editing: Boolean,
    onChange: (List<T>) -> Unit,
    onStartEditing: () -> Unit,
    onAdd: () -> Unit,
    /** Tapping a widget, outside editing, opens it. */
    onOpen: (T) -> Unit = {},
    /** Scrolls the page by this many pixels and returns how far it actually went. */
    scrollBy: suspend (Float) -> Float,
    /** The page's top in root coordinates and its height, for scrolling at the edges. */
    viewportTop: () -> Float,
    viewportHeight: Float,
    /** How far the page is zoomed out; drags are in the grid's own, unzoomed pixels. */
    scale: () -> Float = { 1f },
    /** How each card looks: its corners, and the surface under the content. */
    look: CardLook<T> = CardLook(),
    content: @Composable (T) -> Unit,
) {
    val current by rememberUpdatedState(widgets)
    val change by rememberUpdatedState(onChange)
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val drag = remember { Drag() }
    var gridTop by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { gridTop = it.positionInRoot().y },
    ) {
        val gap = with(density) { GridGap.toPx() }
        val cell = (constraints.maxWidth - gap * (Columns - 1)) / Columns
        val step = cell + gap
        val places = pack(widgets)
        val rows = places.maxOfOrNull { (p, w) -> p.second + w.h } ?: 0
        fun rectOf(i: Int): Rect {
            val (c, r) = places[i].first
            val w = widgets[i]
            return Rect(Offset(c * step, r * step), Size(w.w * step - gap, w.h * step - gap))
        }

        // Moves the dragged widget into the place of whichever widget is under the finger.
        fun reorder() {
            val id = drag.id ?: return
            val list = current
            val from = list.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
            val dragged = list[from]
            val centre = drag.start + drag.offset + Offset((dragged.w * step - gap) / 2, (dragged.h * step - gap) / 2)
            val packed = pack(list)
            val over = list.indices.firstOrNull { i ->
                if (i == from) return@firstOrNull false
                val (c, r) = packed[i].first
                Rect(Offset(c * step, r * step), Size(list[i].w * step, list[i].h * step)).contains(centre)
            }
            val bottom = (packed.maxOfOrNull { (p, w) -> p.second + w.h } ?: 0) * step
            val to = when {
                over != null -> over
                centre.y > bottom && from != list.lastIndex -> list.lastIndex
                else -> null
            }
            val target = to?.let { list[it].id }
            if (to != null && target != drag.lastTarget) {
                drag.lastTarget = target
                change(list.toMutableList().apply { add(to, removeAt(from)) })
                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
            } else if (to == null) {
                drag.lastTarget = null
            }
        }

        // While a widget is held near the top or bottom of the page, scroll; the widget stays under the finger.
        LaunchedEffect(drag.id) {
            if (drag.id == null) return@LaunchedEffect
            val top = with(density) { EdgeTop.toPx() }
            val bottomEdge = with(density) { EdgeBottom.toPx() }
            while (true) {
                withFrameNanos { }
                val y = gridTop - viewportTop() + (drag.start.y + drag.offset.y + drag.touch.y) * scale()
                val speed = when {
                    y < top -> -((top - y) / top).coerceIn(0f, 1f) * 22f
                    y > viewportHeight - bottomEdge -> ((y - (viewportHeight - bottomEdge)) / bottomEdge).coerceIn(0f, 1f) * 22f
                    else -> 0f
                }
                if (speed != 0f) {
                    val moved = scrollBy(speed)
                    if (moved != 0f) {
                        drag.offset += Offset(0f, moved / scale())
                        reorder()
                    }
                }
            }
        }

        val addTop = rows * step
        val height = addTop - gap + if (editing) gap + with(density) { AddTileHeight.toPx() } else 0f
        val animatedHeight by animateDpAsState(
            with(density) { height.coerceAtLeast(0f).toDp() },
            MaterialTheme.motionScheme.defaultSpatialSpec(),
            label = "gridHeight",
        )

        Box(Modifier.fillMaxWidth().height(animatedHeight)) {
            widgets.forEachIndexed { i, w ->
                key(w.id) {
                    val rect = rectOf(i)
                    Cell(
                        widget = w,
                        target = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
                        width = rect.width.roundToInt(),
                        height = rect.height.roundToInt(),
                        index = i,
                        editing = editing,
                        drag = drag,
                        step = step,
                        gap = gap,
                        onStartEditing = onStartEditing,
                        onOpen = { onOpen(w) },
                        onDragMoved = ::reorder,
                        onResize = { nw, nh ->
                            val list = current
                            val r = w.sizes
                            val cw = nw.coerceIn(r.minW, r.maxW)
                            val ch = nh.coerceIn(r.minH, r.maxH)
                            val me = list.firstOrNull { it.id == w.id } ?: return@Cell
                            if (cw != me.w || ch != me.h) {
                                @Suppress("UNCHECKED_CAST")
                                change(list.map { if (it.id == w.id) it.resized(cw, ch) as T else it })
                                haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            }
                        },
                        onRemove = { change(current.filterNot { it.id == w.id }) },
                        look = look,
                        content = content,
                    )
                }
            }
            AnimatedVisibility(
                editing,
                enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                modifier = Modifier.offset { IntOffset(0, addTop.roundToInt()) },
            ) {
                AddTile(onAdd)
            }
        }
    }
}

@Composable
private fun <T : GridTile> Cell(
    widget: T,
    target: IntOffset,
    width: Int,
    height: Int,
    index: Int,
    editing: Boolean,
    drag: Drag,
    step: Float,
    gap: Float,
    onStartEditing: () -> Unit,
    onOpen: () -> Unit,
    onDragMoved: () -> Unit,
    onResize: (Int, Int) -> Unit,
    onRemove: () -> Unit,
    look: CardLook<T>,
    content: @Composable (T) -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val spatial = motion.defaultSpatialSpec<IntOffset>()
    val dragged = drag.id == widget.id

    // Where the widget sits; follows the finger while dragged, springs to its place otherwise.
    val position = remember { Animatable(target, IntOffset.VectorConverter) }
    LaunchedEffect(target, dragged) { if (!dragged) position.animateTo(target, spatial) }
    val w by animateIntAsState(width, motion.defaultSpatialSpec(), label = "w")
    val h by animateIntAsState(height, motion.defaultSpatialSpec(), label = "h")
    val lift by animateFloatAsState(if (dragged) 1f else 0f, motion.fastSpatialSpec(), label = "lift")
    // Pressed, the card gives a little, so a tap feels like it lands.
    var pressed by remember { mutableStateOf(false) }
    val press by animateFloatAsState(if (pressed) 1f else 0f, motion.fastSpatialSpec(), label = "press")

    val angle = if (editing) wiggle(index) else 0f
    val latest by rememberUpdatedState(widget)
    val edit by animateFloatAsState(if (editing) 1f else 0f, motion.defaultEffectsSpec(), label = "edit")

    val corner = look.corner
    val shape = RoundedCornerShape(corner)
    Box(
        Modifier
            .offset { if (dragged) (drag.start + drag.offset).round() else position.value }
            .size(with(density) { w.toDp() }, with(density) { h.toDp() })
            .zIndex(if (dragged) 2f else if (position.isRunning) 1f else 0f)
            .graphicsLayer {
                rotationZ = if (editing && !dragged) angle * (if (index % 2 == 0) 1 else -1) else 0f
                val s = 1f + 0.04f * lift - 0.03f * press
                scaleX = s; scaleY = s
            }
            .testTag("widget-${widget.id}")
            .pointerInput(editing) {
                if (!editing) {
                    detectTapGestures(
                        onPress = {
                            pressed = true
                            tryAwaitRelease()
                            pressed = false
                        },
                        onTap = { onOpen() },
                        onLongPress = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onStartEditing()
                        },
                    )
                } else {
                    detectDragGestures(
                        onDragStart = { at ->
                            drag.start = position.value.toOffset()
                            drag.offset = Offset.Zero
                            drag.touch = at
                            drag.lastTarget = null
                            drag.id = widget.id
                            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        },
                        onDrag = { change, delta ->
                            change.consume()
                            drag.offset += delta
                            onDragMoved()
                        },
                        onDragEnd = {
                            scope.launch {
                                position.snapTo((drag.start + drag.offset).round())
                                drag.id = null
                            }
                        },
                        onDragCancel = {
                            scope.launch {
                                position.snapTo((drag.start + drag.offset).round())
                                drag.id = null
                            }
                        },
                    )
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .expands(expandKey(widget), shape)
                .then(look.surface(widget, shape, lift)),
        ) { content(widget) }

        if (edit > 0f) {
            // Remove: a small badge over the top-left corner.
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .offset((-6).dp, (-6).dp)
                    .graphicsLayer { scaleX = edit; scaleY = edit; alpha = edit }
                    .size(26.dp)
                    .shadow(2.dp, CircleShape)
                    .background(colors.onSurface)
                    .clickable(remember { MutableInteractionSource() }, indication = null, enabled = editing, onClick = onRemove)
                    .semantics { contentDescription = "Remove widget" },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.width(11.dp).height(2.dp).background(colors.surface, CircleShape))
            }

            // Resize: an arc that follows the card's bottom-right corner.
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(44.dp)
                    .graphicsLayer { alpha = edit }
                    .semantics { contentDescription = "Resize widget" }
                    .pointerInput(editing) {
                        if (!editing) return@pointerInput
                        var startW = 0f
                        var startH = 0f
                        var acc = Offset.Zero
                        detectDragGestures(
                            onDragStart = {
                                startW = latest.w * step - gap
                                startH = latest.h * step - gap
                                acc = Offset.Zero
                            },
                            onDrag = { change, delta ->
                                change.consume()
                                acc += delta
                                val nw = ((startW + acc.x + gap) / step).roundToInt()
                                val nh = ((startH + acc.y + gap) / step).roundToInt()
                                onResize(nw, nh)
                            },
                        )
                    },
            ) {
                val ink = colors.onSurfaceVariant
                Canvas(Modifier.fillMaxSize()) {
                    // Concentric with the card's corner, 7 dp inside it.
                    val inset = 7.dp.toPx()
                    val r = corner.toPx() - inset
                    val cx = size.width - inset - r
                    val cy = size.height - inset - r
                    drawArc(
                        ink, startAngle = 0f, sweepAngle = 90f, useCenter = false,
                        topLeft = Offset(cx - r, cy - r), size = Size(2 * r, 2 * r),
                        style = Stroke(3.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }
        }
    }
}

/** A gentle wiggle, each widget slightly out of step with its neighbours. */
@Composable
private fun wiggle(index: Int): Float {
    val transition = rememberInfiniteTransition(label = "wiggle")
    val angle by transition.animateFloat(
        initialValue = -0.55f, targetValue = 0.55f,
        animationSpec = infiniteRepeatable(tween(150 + (index % 3) * 18, easing = LinearEasing), RepeatMode.Reverse),
        label = "angle",
    )
    return angle
}

/** At the end of the grid in edit mode: a dashed-feeling outline that opens the widget picker. */
@Composable
private fun AddTile(onAdd: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .height(AddTileHeight)
            .border(1.5.dp, colors.onSurfaceVariant.copy(alpha = 0.45f), RoundedCornerShape(CardCorner))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onAdd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
    ) {
        Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Add widget", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
    }
}

/** Anything the grid can hold: a place in the four columns, a size it may take, and a way to take it. */
interface GridTile {
    val id: String
    val w: Int
    val h: Int
    val sizes: SizeRange
    fun resized(w: Int, h: Int): GridTile
}

/**
 * How the grid's cards look. Finance's are plain raised cards; Health's are
 * a touch softer. [surface] is drawn under the content, given how lifted the
 * card is (0 at rest, 1 while dragged).
 */
class CardLook<T>(
    val corner: androidx.compose.ui.unit.Dp = CardCorner,
    val surface: @Composable (T, androidx.compose.ui.graphics.Shape, Float) -> Modifier = { _, shape, lift -> raisedCard(shape, lift) },
)

/** Finance's card: a soft shadow that deepens as it's lifted, on the raised surface. */
@Composable
internal fun raisedCard(shape: androidx.compose.ui.graphics.Shape, lift: Float): Modifier = Modifier
    .shadow(
        (3 + 9 * lift).dp, shape,
        ambientColor = Color.Black.copy(alpha = 0.06f + 0.06f * lift),
        spotColor = Color.Black.copy(alpha = 0.10f + 0.10f * lift),
    )
    .background(MaterialTheme.colorScheme.surfaceContainerHigh)

private fun IntOffset.toOffset() = Offset(x.toFloat(), y.toFloat())
private fun Offset.round() = IntOffset(x.roundToInt(), y.roundToInt())

/** First-fit packing: (column, row) for each widget, in order. */
internal fun <T : GridTile> pack(widgets: List<T>): List<Pair<Pair<Int, Int>, T>> {
    val taken = mutableSetOf<Pair<Int, Int>>()
    fun fits(c: Int, r: Int, w: Int, h: Int) = (0 until w).all { dx -> (0 until h).all { dy -> (c + dx to r + dy) !in taken } }
    return widgets.map { w ->
        val width = w.w.coerceIn(1, Columns)
        val (col, row) = generateSequence(0) { it + 1 }
            .firstNotNullOf { r -> (0..Columns - width).firstOrNull { c -> fits(c, r, width, w.h) }?.let { it to r } }
        for (dx in 0 until width) for (dy in 0 until w.h) taken += col + dx to row + dy
        (col to row) to w
    }
}
