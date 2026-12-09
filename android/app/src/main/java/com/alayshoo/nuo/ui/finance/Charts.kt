package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/*
 * Hand-drawn charts, after the house rules for data: thin marks, 2 dp lines,
 * 4 dp rounded data ends anchored to the baseline, a 2 dp gap in the card's
 * colour between touching fills, recessive guides, no dual axes.
 */

private val LineWidth = 2.dp
private val BarEnd = 4.dp
private val Gap = 2.dp

/** How far unselected bars fade while one is picked out. */
private const val Recede = 0.3f

/** The point of an [n]-point line nearest to [fraction] of the way along. */
fun nearest(fraction: Float, n: Int): Int = (fraction * (n - 1)).let { kotlin.math.round(it).toInt() }.coerceIn(0, n - 1)

private fun lineX(fraction: Float, w: Float, n: Int): Float = nearest(fraction, n) * w / (n - 1)

/** The bucket of [n] under [fraction] of the way across. */
fun bucketAt(fraction: Float, n: Int): Int = (fraction * n).toInt().coerceIn(0, n - 1)

/** One or more lines over evenly spaced points. A single line gets a faint fill beneath it. */
@Composable
fun LineChart(
    lines: List<List<Double>>,
    colors: List<Color>,
    modifier: Modifier = Modifier,
    guide: Color = Color.Transparent,
    fill: Boolean = lines.size == 1,
    /** Where along the chart (0 to 1) a finger rests: a guide drops there and each line marks its nearest point. */
    selected: Float? = null,
    /** Per line, the points held at a floor rather than their true value: the line runs dotted to and from them. */
    dotted: List<List<Boolean>> = emptyList(),
) {
    Canvas(modifier) {
        val all = lines.flatten()
        if (all.size < 2) return@Canvas
        var lo = all.min()
        var hi = all.max()
        if (hi - lo < 1e-6) { hi += 1; lo -= 1 }
        val pad = (hi - lo) * 0.08
        lo -= pad; hi += pad
        val stroke = LineWidth.toPx()
        // Leave room for the end dot.
        val inset = stroke * 2.5f
        val w = size.width - inset
        val h = size.height - inset * 2
        fun y(v: Double) = inset + h * (1 - ((v - lo) / (hi - lo))).toFloat()
        if (lo < 0 && hi > 0) drawLine(guide, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), 1.dp.toPx())

        val longest = lines.maxOf { it.size }
        if (selected != null && longest >= 2) {
            val x = lineX(selected, w, longest)
            drawLine(guide.copy(alpha = 0.6f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        }
        lines.forEachIndexed { i, values ->
            if (values.size < 2) return@forEachIndexed
            val color = colors[i]
            val dx = w / (values.size - 1)
            val path = Path()
            values.forEachIndexed { j, v -> if (j == 0) path.moveTo(0f, y(v)) else path.lineTo(j * dx, y(v)) }
            val marks = dotted.getOrNull(i)
            // Segments touching a capped point go into their own path, drawn as dots.
            val solid = if (marks?.any { it } == true) Path() else path
            val dots = Path()
            if (solid !== path) {
                for (j in 1 until values.size) {
                    val into = if (marks!!.getOrElse(j - 1) { false } || marks.getOrElse(j) { false }) dots else solid
                    into.moveTo((j - 1) * dx, y(values[j - 1]))
                    into.lineTo(j * dx, y(values[j]))
                }
            }
            if (fill) {
                val area = Path().apply {
                    addPath(path)
                    lineTo(w, size.height); lineTo(0f, size.height); close()
                }
                drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.18f), color.copy(alpha = 0f))))
            }
            drawPath(solid, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            if (!dots.isEmpty) {
                drawPath(dots, color, style = Stroke(stroke, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(0f, stroke * 2.2f))))
            }
            // A capped point's dot is hollow: it marks where the line stops, not the true value.
            fun dot(j: Int, at: Offset) =
                if (marks?.getOrNull(j) == true) drawCircle(color, stroke * 1.6f, at, style = Stroke(stroke))
                else drawCircle(color, stroke * 2, at)
            if (selected == null) {
                dot(values.lastIndex, Offset(w, y(values.last())))
            } else {
                val j = nearest(selected, values.size)
                val at = Offset(j * dx, y(values[j]))
                drawCircle(color.copy(alpha = 0.2f), stroke * 4, at)
                dot(j, at)
            }
        }
    }
}

/**
 * Bars per bucket, side by side for each series. Negative values hang below
 * a baseline; the baseline is the only guide.
 */
@Composable
fun GroupedBars(
    groups: List<List<Double>>,
    colors: List<Color>,
    modifier: Modifier = Modifier,
    guide: Color,
    /** The bucket a finger rests on; the others step back. */
    selected: Int? = null,
) {
    Canvas(modifier) {
        if (groups.isEmpty()) return@Canvas
        val all = groups.flatten()
        val hi = max(all.max(), 0.0)
        val lo = min(all.min(), 0.0)
        val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        val baseline = size.height * (hi / span).toFloat()
        val n = groups.first().size
        val slot = size.width / groups.size
        val gap = Gap.toPx()
        // Each bucket keeps a quarter of its slot as space between buckets.
        val bar = ((slot * 0.75f - gap * (n - 1)) / n).coerceAtLeast(1f)
        groups.forEachIndexed { i, values ->
            val x0 = i * slot + slot * 0.125f
            values.forEachIndexed { j, v ->
                val hgt = (size.height * (kotlin.math.abs(v) / span)).toFloat()
                val x = x0 + j * (bar + gap)
                val c = if (selected == null || selected == i) colors[j] else colors[j].copy(alpha = Recede)
                if (v >= 0) roundedBar(c, x, baseline - hgt, bar, hgt, top = true)
                else roundedBar(c, x, baseline, bar, hgt, top = false)
            }
        }
        drawLine(guide, Offset(0f, baseline), Offset(size.width, baseline), 1.dp.toPx())
    }
}

/** Layers stacked per bucket, a 2 dp gap between them; only the top of each stack is rounded. */
@Composable
fun StackedBars(
    layers: List<List<Double>>,
    colors: List<Color>,
    modifier: Modifier = Modifier,
    guide: Color,
    /** The bucket a finger rests on; the others step back. */
    selected: Int? = null,
) {
    Canvas(modifier) {
        if (layers.isEmpty() || layers.first().isEmpty()) return@Canvas
        val buckets = layers.first().size
        val totals = (0 until buckets).map { b -> layers.sumOf { it[b].coerceAtLeast(0.0) } }
        val hi = totals.max().takeIf { it > 0 } ?: 1.0
        val slot = size.width / buckets
        val bar = (slot * if (buckets > 24) 0.7f else 0.62f).coerceAtLeast(1f)
        val gap = Gap.toPx()
        for (b in 0 until buckets) {
            val x = b * slot + (slot - bar) / 2
            var y = size.height
            val present = layers.indices.filter { layers[it][b] > 0 }
            present.forEachIndexed { k, l ->
                val hgt = (size.height * (layers[l][b] / hi)).toFloat()
                val drawn = (hgt - if (k > 0) gap else 0f).coerceAtLeast(0f)
                y -= hgt
                val c = if (selected == null || selected == b) colors[l] else colors[l].copy(alpha = Recede)
                roundedBar(c, x, y, bar, drawn, top = k == present.lastIndex, radius = if (k == present.lastIndex) BarEnd.toPx() else 0f)
            }
        }
        drawLine(guide, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
    }
}

/** A ring split into parts, with a 2 dp gap between them, clockwise from twelve o'clock. */
@Composable
fun Donut(
    values: List<Double>,
    colors: List<Color>,
    modifier: Modifier = Modifier,
    thickness: Float = 0.2f,
) {
    Canvas(modifier) {
        val total = values.sum().takeIf { it > 0 } ?: return@Canvas
        val d = min(size.width, size.height)
        val stroke = d * thickness
        val r = (d - stroke) / 2
        val topLeft = Offset((size.width - 2 * r) / 2, (size.height - 2 * r) / 2)
        // The gap is measured along the ring's centre line.
        val gapDeg = Math.toDegrees((Gap.toPx() / r).toDouble()).toFloat()
        var angle = -90f
        values.forEachIndexed { i, v ->
            val sweep = (360f * (v / total)).toFloat()
            val drawn = (sweep - gapDeg).coerceAtLeast(0.5f)
            drawArc(colors[i], angle + gapDeg / 2, drawn, useCenter = false, topLeft = topLeft, size = Size(2 * r, 2 * r), style = Stroke(stroke))
            angle += sweep
        }
    }
}

private fun DrawScope.roundedBar(color: Color, x: Float, y: Float, w: Float, h: Float, top: Boolean, radius: Float = BarEnd.toPx()) {
    if (h <= 0f) return
    val r = min(radius, min(w / 2, h))
    val c = CornerRadius(r)
    val rr = if (top) RoundRect(x, y, x + w, y + h, topLeftCornerRadius = c, topRightCornerRadius = c)
    else RoundRect(x, y, x + w, y + h, bottomLeftCornerRadius = c, bottomRightCornerRadius = c)
    drawPath(Path().apply { addRoundRect(rr) }, color)
}


/**
 * One thick bar split into parts, left to right, like the commit bar: the
 * bar's own ends fully round, the joins only a little, with a gap between.
 * Parts too thin to see are left out.
 */
@Composable
fun SplitBar(values: List<Double>, colors: List<Color>, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val total = values.sum().takeIf { it > 0 } ?: return@Canvas
        val h = size.height
        val w = size.width
        val split = 3.dp.toPx()
        val outer = h / 2
        val inner = min(6.dp.toPx(), h / 4)
        val shown = values.indices.filter { values[it] / total * w >= 2f }
        var x = 0f
        shown.forEachIndexed { n, i ->
            val first = n == 0
            val last = n == shown.lastIndex
            val width = (values[i] / total * w).toFloat()
            val l = x + if (first) 0f else split / 2
            val r = (x + width - if (last) 0f else split / 2).coerceAtMost(w)
            x += width
            if (r - l < 1f) return@forEachIndexed
            val cl = CornerRadius(min(if (first) outer else inner, (r - l) / 2))
            val cr = CornerRadius(min(if (last) outer else inner, (r - l) / 2))
            drawPath(
                Path().apply { addRoundRect(RoundRect(l, 0f, r, h, topLeftCornerRadius = cl, topRightCornerRadius = cr, bottomRightCornerRadius = cr, bottomLeftCornerRadius = cl)) },
                colors[i],
            )
        }
    }
}
