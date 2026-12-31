package com.alayshoo.nuo.ui.notes

import androidx.compose.animation.core.spring
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridItemInfo
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridLayoutInfo
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** How stiff the spring is that the wall settles on. What moves along with the wall takes [wallSpring], to arrive with it. */
private const val Stiffness = 500f
internal fun <T> wallSpring(threshold: T? = null) = spring(dampingRatio = 1f, stiffness = Stiffness, visibilityThreshold = threshold)

/** The wall's width changing by more than this at once is a jump to be smoothed over; by less, it's an edge being dragged, to be kept up with. */
private val Leap = 64.dp
internal val CardCorner = 20.dp
private const val FadeSeconds = 0.18f

/**
 * Moves a wall of notes from one arrangement to the next. The grid itself
 * always lays its cards out where they belong at once; each is then drawn
 * where it was, as large as it was, and springs from there to its place, while
 * what it said at its old width dissolves into what it says at the new one.
 * New cards fade in, and ones gone fade where they were.
 *
 * What's kept for each card is only how far it still is from its place. So a
 * window's edge being dragged is followed exactly, at every frame, even while
 * cards are on their way to another column: they head for wherever their
 * place is by then.
 */
@Stable
internal class WallMotion(val state: LazyStaggeredGridState, private val scope: CoroutineScope, private val graphics: GraphicsContext) {
    /** One thing on the wall: a card, or the name of a section. */
    class Piece {
        /** How far it is from its place, and from its size there. */
        var x by mutableFloatStateOf(0f)
        var y by mutableFloatStateOf(0f)
        var w by mutableFloatStateOf(0f)
        var h by mutableFloatStateOf(0f)
        /** How fast each of those changes, a second. */
        private val speed = FloatArray(4)
        var alpha by mutableFloatStateOf(1f)
        /** How much what it said before still shows. */
        var past by mutableFloatStateOf(0f)
        var said: GraphicsLayer? = null
        var saidBefore: GraphicsLayer? = null
        var color = Color.Unspecified
        var edge = Color.Transparent

        val still get() = x == 0f && y == 0f && w == 0f && h == 0f && alpha == 1f && past == 0f

        fun step(seconds: Float) {
            x = spring(0, x, seconds); y = spring(1, y, seconds); w = spring(2, w, seconds); h = spring(3, h, seconds)
            alpha = (alpha + seconds / FadeSeconds).coerceAtMost(1f)
            past = (past - seconds / FadeSeconds).coerceAtLeast(0f)
        }

        /** In its place at once. */
        fun rest() { x = 0f; y = 0f; w = 0f; h = 0f; alpha = 1f; past = 0f; speed.fill(0f) }

        /** Where a critically damped spring has [from] after so long: worked out exactly, so a slow frame doesn't throw it off. */
        private fun spring(i: Int, from: Float, seconds: Float): Float {
            if (from == 0f && speed[i] == 0f) return 0f
            val pull = sqrt(Stiffness)
            val c = speed[i] + pull * from
            val fade = exp(-pull * seconds)
            val to = (from + c * seconds) * fade
            speed[i] = (speed[i] - pull * c * seconds) * fade
            if (abs(to) < 0.25f && abs(speed[i]) < 8f) { speed[i] = 0f; return 0f }
            return to
        }
    }

    /** A card gone from the wall, fading where it last was. */
    private class Gone(val at: Rect, val piece: Piece) { var alpha by mutableFloatStateOf(1f) }

    private val pieces = mutableMapOf<Any, Piece>()
    private val gone = mutableStateListOf<Gone>()
    private var shown: Any? = null
    private var wide = 0f
    private var moving: Job? = null

    fun piece(key: Any): Piece = pieces.getOrPut(key) { Piece() }

    /** The grid went from [before] to [after]; [showing] is what's on it, in order. In pixels, [width] is how wide its content is now (whole, so that rounding doesn't read as a change), [start] where that starts, and [leap] what [Leap] is. */
    fun settle(before: LazyStaggeredGridLayoutInfo, after: LazyStaggeredGridLayoutInfo, showing: Any, width: Float, start: Float, leap: Float) {
        val other = shown != showing
        val grew = width - wide
        shown = showing
        wide = width
        if (before === after || before.visibleItemsInfo.isEmpty()) return
        val was = before.visibleItemsInfo.associateBy { it.key }
        val now = after.visibleItemsInfo.associateBy { it.key }
        val kept = now.values.mapNotNull { n -> was[n.key]?.let { it to n } }
        val rolled = kept.firstOrNull()?.let { (b, a) -> b.offset.y - a.offset.y } ?: 0
        // Only scrolled, or made taller: everything went the same way, and nothing else changed.
        val same = !other && grew == 0f && kept.all { (b, a) -> b.size == a.size && b.offset.x == a.offset.x && b.offset.y - a.offset.y == rolled }
        val animate = !same && scope.coroutineContext[MotionDurationScale]?.scaleFactor != 0f
        for (b in was.values) if (b.key !in now) {
            val p = pieces.remove(b.key) ?: continue
            if (animate && p.said != null) gone += Gone(p.drawnAt(b, start, before.beforeContentPadding), p).also { it.alpha = p.alpha } else release(p)
            // Out of view with the focus on it, a card stays up, drawn by this one: left partway, it would come back there.
            p.rest()
        }
        if (!animate) return
        for (n in now.values) if (n.key !in was) pieces[n.key]?.alpha = 0f
        for ((b, a) in kept) {
            val p = pieces[a.key] ?: continue
            val dw = b.size.width - a.size.width
            // As many columns as before, each a little wider or narrower: the edge being dragged, which the cards keep up with.
            val stretched = grew != 0f && abs(grew) <= leap && abs(dw) <= abs(grew) + 1 && dw * grew <= 0
            if (!(stretched && a.lane == b.lane)) p.x += b.offset.x - a.offset.x
            if (!stretched && dw != 0) { p.w += dw; dissolve(p) }
            p.y += b.offset.y - a.offset.y
            p.h += b.size.height - a.size.height
        }
        if (moving?.isActive != true) moving = scope.launch { run() }
    }

    private fun Piece.drawnAt(b: LazyStaggeredGridItemInfo, start: Float, top: Int) =
        Rect(Offset(b.offset.x + start + x, b.offset.y + top + y), Size((b.size.width + w).coerceAtLeast(0f), (b.size.height + h).coerceAtLeast(0f)))

    /** What it says now is about to be laid out anew: the way it was drawn stays, to fade. */
    private fun dissolve(p: Piece) {
        p.saidBefore?.let(graphics::releaseGraphicsLayer)
        p.saidBefore = p.said
        p.said = null
        p.past = if (p.saidBefore == null) 0f else 1f
    }

    private suspend fun run() {
        val pace = scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        var last = 0L
        while (gone.isNotEmpty() || pieces.values.any { !it.still }) withFrameNanos { at ->
            val seconds = (if (last == 0L) 0.008f else (at - last) / 1e9f) / pace
            last = at
            for (p in pieces.values) if (!p.still) {
                p.step(seconds)
                if (p.past == 0f) { p.saidBefore?.let(graphics::releaseGraphicsLayer); p.saidBefore = null }
            }
            gone.forEach { it.alpha -= seconds / FadeSeconds }
            gone.filter { it.alpha <= 0f }.forEach { gone -= it; release(it.piece) }
        }
    }

    private fun release(p: Piece) {
        p.said?.let(graphics::releaseGraphicsLayer); p.saidBefore?.let(graphics::releaseGraphicsLayer)
        p.said = null; p.saidBefore = null
    }

    fun release() {
        moving?.cancel()
        pieces.values.forEach(::release); gone.forEach { release(it.piece) }
        pieces.clear(); gone.clear()
    }

    /** Draws a card and keeps how it was drawn, for when it changes. */
    fun ContentDrawScope.drawPiece(p: Piece) {
        val said = p.said?.takeIf { !it.isReleased } ?: graphics.createGraphicsLayer().also { p.said = it }
        said.record { this@drawPiece.drawContent() }
        drawCard(p, Size((size.width + p.w).coerceAtLeast(0f), (size.height + p.h).coerceAtLeast(0f)), p.past)
    }

    private fun DrawScope.drawCard(p: Piece, size: Size, past: Float) {
        val words: DrawScope.() -> Unit = {
            p.saidBefore?.let { if (past > 0f && !it.isReleased) { it.alpha = past; drawLayer(it) } }
            p.said?.let { if (!it.isReleased) { it.alpha = 1f - past; drawLayer(it) } }
        }
        if (!p.color.isSpecified) return words()
        val round = CornerRadius(CardCorner.toPx())
        drawRoundRect(p.color, size = size, cornerRadius = round)
        clipPath(Path().apply { addRoundRect(RoundRect(Rect(Offset.Zero, size), round)) }) { words() }
        if (p.edge.alpha > 0f) {
            val line = 2.dp.toPx()
            drawRoundRect(
                p.edge, Offset(line / 2, line / 2), Size((size.width - line).coerceAtLeast(0f), (size.height - line).coerceAtLeast(0f)),
                CornerRadius(round.x - line / 2), Stroke(line),
            )
        }
    }

    /** The cards gone, under the ones that take their places. */
    fun DrawScope.drawGone() {
        if (gone.isEmpty()) return
        clipRect {
            gone.forEach { g ->
                val alpha = g.alpha.coerceIn(0f, 1f)
                val p = g.piece
                translate(g.at.left, g.at.top) {
                    if (p.color.isSpecified) drawRoundRect(p.color, size = g.at.size, cornerRadius = CornerRadius(CardCorner.toPx()), alpha = alpha)
                    p.said?.let { if (!it.isReleased) { it.alpha = alpha; drawLayer(it) } }
                }
            }
        }
    }
}

@Composable
internal fun rememberWallMotion(): WallMotion {
    val state = rememberLazyStaggeredGridState()
    val scope = rememberCoroutineScope()
    val graphics = LocalGraphicsContext.current
    val wall = remember(state, scope, graphics) { WallMotion(state, scope, graphics) }
    DisposableEffect(wall) { onDispose { wall.release() } }
    return wall
}

/**
 * The grid of a wall of notes, whose cards are each [onWall]. [showing] is what's on it, in order; [start] and [end] are its
 * content's padding at the sides. Room taken from the wall at once goes from its end padding, not its width: cards on their
 * way out of there are cut off at the grid's own edge.
 */
internal fun Modifier.wall(wall: WallMotion, showing: Any, start: Dp, end: Dp): Modifier = this
    .drawWithContent { with(wall) { drawGone() }; drawContent() }
    .layout { grid, constraints ->
        // Read apart: this looks at how the grid was laid out, and mustn't have it laid out again for that.
        val before = Snapshot.withoutReadObservation { wall.state.layoutInfo }
        val placeable = grid.measure(constraints)
        if (!isLookingAhead) Snapshot.withoutReadObservation { wall.settle(before, wall.state.layoutInfo, showing, (placeable.width - (start + end).toPx()).roundToInt().toFloat(), start.toPx(), Leap.toPx()) }
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

/** Something on the wall, under the [key] the grid has it by. A card has a [color], and an [edge] while it's the one open. */
internal fun Modifier.onWall(wall: WallMotion, key: Any, color: Color = Color.Unspecified, edge: Color = Color.Transparent): Modifier = this
    .graphicsLayer {
        val p = wall.piece(key)
        translationX = p.x; translationY = p.y; alpha = p.alpha
    }
    .drawWithContent {
        val p = wall.piece(key)
        p.color = color; p.edge = edge
        with(wall) { drawPiece(p) }
    }
