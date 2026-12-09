package com.alayshoo.nuo.ui.health

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.health.Bucket
import com.alayshoo.nuo.health.CycleDay
import com.alayshoo.nuo.health.Night
import com.alayshoo.nuo.health.SleepStage
import com.alayshoo.nuo.ui.theme.color
import java.time.Duration

/*
 * Health's charts: the same house rules as Finance's, drawn a little softer.
 * Bars are whole capsules, lines are gently curved, empty days are a faint
 * dot rather than a gap, and the latest mark is the only one at full strength.
 */

/** Bars from a shared baseline; [values] null where nothing was recorded. */
@Composable
fun SoftBars(values: List<Double?>, color: Color, modifier: Modifier = Modifier, emphasizeLast: Boolean = true) {
    Canvas(modifier) {
        if (values.isEmpty()) return@Canvas
        val hi = values.filterNotNull().maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val slot = size.width / values.size
        val w = (slot * 0.58f).coerceIn(1.5.dp.toPx(), 14.dp.toPx())
        val dot = (w / 2).coerceAtMost(2.dp.toPx())
        values.forEachIndexed { i, v ->
            val cx = slot * i + slot / 2
            if (v == null || v <= 0) {
                drawCircle(color.copy(alpha = 0.2f), dot, Offset(cx, size.height - dot))
            } else {
                val h = (size.height * (v / hi).toFloat()).coerceAtLeast(w)
                val strong = !emphasizeLast || i == values.lastIndex
                drawRoundRect(
                    color.copy(alpha = if (strong) 1f else 0.42f),
                    Offset(cx - w / 2, size.height - h), Size(w, h), CornerRadius(w / 2),
                )
            }
        }
    }
}

/** A curve through the recorded points, skipping empty ones, with a soft wash beneath it. */
@Composable
fun SoftLine(values: List<Double?>, color: Color, modifier: Modifier = Modifier, fill: Boolean = true, surface: Color = Color.Transparent) {
    Canvas(modifier) {
        val points = values.mapIndexedNotNull { i, v -> v?.let { i to it } }
        if (points.isEmpty()) return@Canvas
        var lo = points.minOf { it.second }
        var hi = points.maxOf { it.second }
        if (hi - lo < 1e-6) { hi += 1; lo -= 1 }
        val pad = (hi - lo) * 0.14
        lo -= pad; hi += pad
        val stroke = 2.2.dp.toPx()
        val inset = stroke * 3
        val w = size.width - inset * 2
        val h = size.height - inset * 2
        val n = (values.size - 1).coerceAtLeast(1)
        val at = points.map { (i, v) -> Offset(inset + w * i / n, inset + h * (1 - ((v - lo) / (hi - lo))).toFloat()) }
        if (at.size == 1) {
            drawCircle(color, stroke * 1.6f, at[0])
            return@Canvas
        }
        val path = Path().apply {
            moveTo(at[0].x, at[0].y)
            // Smoothed with control points a third of the way along, kept level at the ends: no overshoot past a peak.
            for (k in 1 until at.size) {
                val p0 = at[k - 1]
                val p1 = at[k]
                val dx = (p1.x - p0.x) / 3
                cubicTo(p0.x + dx, p0.y, p1.x - dx, p1.y, p1.x, p1.y)
            }
        }
        if (fill) {
            val area = Path().apply {
                addPath(path)
                lineTo(at.last().x, size.height); lineTo(at.first().x, size.height); close()
            }
            drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.16f), color.copy(alpha = 0f))))
        }
        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        val end = at.last()
        drawCircle(color.copy(alpha = 0.18f), stroke * 3.2f, end)
        drawCircle(surface, stroke * 2f, end)
        drawCircle(color, stroke * 1.4f, end)
    }
}

/**
 * Each mark's spread as a pale capsule from its low to its high, and its
 * average as a dot on it: heart rate over a day. With [ends], both ends get
 * a dot instead (blood pressure, diastolic to systolic).
 */
@Composable
fun RangeBars(buckets: List<Bucket>, color: Color, modifier: Modifier = Modifier, ends: Boolean = false) {
    Canvas(modifier) {
        val all = buckets.flatMap { listOfNotNull(it.low, it.high, it.value) }
        if (all.isEmpty()) return@Canvas
        var lo = all.min()
        var hi = all.max()
        if (hi - lo < 1e-6) { hi += 1; lo -= 1 }
        val pad = (hi - lo) * 0.06
        lo -= pad; hi += pad
        val slot = size.width / buckets.size
        val w = (slot * 0.5f).coerceIn(2.dp.toPx(), 10.dp.toPx())
        fun y(v: Double) = size.height * (1 - ((v - lo) / (hi - lo))).toFloat()
        buckets.forEachIndexed { i, b ->
            val cx = slot * i + slot / 2
            val last = i == buckets.lastIndex
            if (b.low != null && b.high != null) {
                val top = y(b.high)
                val bottom = y(b.low)
                val hgt = (bottom - top).coerceAtLeast(w)
                drawRoundRect(
                    color.copy(alpha = if (last) 0.45f else 0.26f),
                    Offset(cx - w / 2, (top + bottom) / 2 - hgt / 2), Size(w, hgt), CornerRadius(w / 2),
                )
                if (ends) {
                    drawCircle(color.copy(alpha = if (last) 1f else 0.7f), w / 2, Offset(cx, top))
                    drawCircle(color.copy(alpha = if (last) 1f else 0.7f), w / 2, Offset(cx, bottom))
                }
            }
            if (!ends && b.value != null) drawCircle(color.copy(alpha = if (last) 1f else 0.75f), w / 2 * 0.9f, Offset(cx, y(b.value)))
            // A day with nothing gets a faint dot at the foot, except where readings are occasional anyway (blood pressure).
            if (!ends && b.value == null && b.low == null) drawCircle(color.copy(alpha = 0.2f), 2.dp.toPx(), Offset(cx, size.height - 2.dp.toPx()))
        }
    }
}

/** Stages through the night, deepest at the bottom, the way sleep trackers draw them. */
@Composable
fun Hypnogram(night: Night, modifier: Modifier = Modifier, rows: Boolean = true) {
    val colors = SleepStage.entries.associateWith { it.color }
    Canvas(modifier) {
        val total = Duration.between(night.start, night.end).toMillis().toFloat().coerceAtLeast(1f)
        // Awake on top, then REM, light, deep.
        val order = listOf(SleepStage.Awake, SleepStage.Rem, SleepStage.Light, SleepStage.Deep)
        fun row(s: SleepStage) = when (s) {
            SleepStage.Awake, SleepStage.OutOfBed -> 0
            SleepStage.Rem -> 1
            SleepStage.Light, SleepStage.Asleep -> 2
            SleepStage.Deep -> 3
        }
        val n = if (rows) order.size else 1
        val rowH = size.height / n
        val bar = (rowH * 0.62f).coerceAtMost(14.dp.toPx())
        val spans = night.stages.ifEmpty { listOf(com.alayshoo.nuo.health.SleepSpan(night.start, night.end, SleepStage.Asleep)) }
        fun x(t: java.time.Instant) = size.width * Duration.between(night.start, t).toMillis() / total
        var previous: Pair<Float, Float>? = null
        spans.forEach { s ->
            val r = if (rows) row(s.stage) else 0
            val cy = rowH * r + rowH / 2
            val x0 = x(s.start)
            val x1 = x(s.end).coerceAtLeast(x0 + 1.dp.toPx())
            // A hairline where one stage hands over to the next.
            previous?.let { (px, py) ->
                if (py != cy) drawLine(colors.getValue(s.stage).copy(alpha = 0.3f), Offset(x0, py), Offset(x0, cy), 1.dp.toPx())
            }
            drawRoundRect(colors.getValue(s.stage), Offset(x0, cy - bar / 2), Size(x1 - x0, bar), CornerRadius(bar / 2.5f))
            previous = x1 to cy
        }
    }
}

/** A row of days: a filled dot on a period day, a ring on a positive ovulation test, a faint dot otherwise. */
@Composable
fun CycleDots(days: List<java.time.LocalDate>, cycle: Map<java.time.LocalDate, CycleDay>, color: Color, modifier: Modifier = Modifier, slots: Int = days.size) {
    Canvas(modifier) {
        if (days.isEmpty()) return@Canvas
        val slot = size.width / slots.coerceAtLeast(days.size)
        val r = (slot * 0.36f).coerceAtMost(size.height / 2)
        days.forEachIndexed { i, d ->
            val c = Offset(slot * i + slot / 2, size.height / 2)
            val day = cycle[d]
            when {
                day?.period == true -> drawCircle(color.copy(alpha = when (day.flow) { 1 -> 0.55f; 2 -> 0.8f; else -> 1f }), r, c)
                day?.spotting == true -> drawCircle(color.copy(alpha = 0.6f), r * 0.45f, c)
                day?.ovulation == true -> drawCircle(color, r * 0.8f, c, style = Stroke(1.6.dp.toPx()))
                else -> drawCircle(color.copy(alpha = 0.16f), r * 0.4f, c)
            }
        }
    }
}
