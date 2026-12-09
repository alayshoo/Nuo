package com.alayshoo.nuo.ui.health

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.health.Daily
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthMetric
import com.alayshoo.nuo.health.HealthRange
import com.alayshoo.nuo.health.Night
import com.alayshoo.nuo.health.SleepStage
import com.alayshoo.nuo.health.figure
import com.alayshoo.nuo.health.formatChange
import com.alayshoo.nuo.health.hoursMinutes
import com.alayshoo.nuo.health.unitAfter
import com.alayshoo.nuo.ui.finance.CardLook
import com.alayshoo.nuo.ui.finance.GridTile
import com.alayshoo.nuo.ui.finance.SizeRange
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.color
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What a health widget draws. */
sealed interface HealthWidgetKind {
    /** One metric's latest figure; with room, its range under it. */
    data class Stat(val metric: HealthMetric) : HealthWidgetKind
    /** One metric over the range, as the chart that suits it. */
    data class Trend(val metric: HealthMetric) : HealthWidgetKind
    /** Last night, stage by stage. */
    data object LastNight : HealthWidgetKind
    /** Systolic over diastolic. */
    data object BloodPressure : HealthWidgetKind
    /** The latest workouts. */
    data object Workouts : HealthWidgetKind
    /** The last four weeks of the cycle. */
    data object Cycle : HealthWidgetKind
}

val HealthWidgetKind.area: HealthArea
    get() = when (this) {
        is HealthWidgetKind.Stat -> metric.area
        is HealthWidgetKind.Trend -> metric.area
        HealthWidgetKind.LastNight -> HealthArea.Sleep
        HealthWidgetKind.BloodPressure -> HealthArea.Heart
        HealthWidgetKind.Workouts -> HealthArea.Activity
        HealthWidgetKind.Cycle -> HealthArea.Cycle
    }

val HealthWidgetKind.title: String
    get() = when (this) {
        is HealthWidgetKind.Stat -> metric.label
        is HealthWidgetKind.Trend -> metric.label
        HealthWidgetKind.LastNight -> "Last night"
        HealthWidgetKind.BloodPressure -> "Blood pressure"
        HealthWidgetKind.Workouts -> "Workouts"
        HealthWidgetKind.Cycle -> "Cycle"
    }

val HealthWidgetKind.sizes: SizeRange
    get() = when (this) {
        is HealthWidgetKind.Stat -> SizeRange(1, 1, maxH = 2)
        is HealthWidgetKind.Trend -> SizeRange(2, 2)
        HealthWidgetKind.LastNight -> SizeRange(2, 2)
        HealthWidgetKind.BloodPressure -> SizeRange(2, 1, maxH = 2)
        HealthWidgetKind.Workouts -> SizeRange(2, 2)
        HealthWidgetKind.Cycle -> SizeRange(4, 1, maxH = 2)
    }

val HealthWidgetKind.defaultSize: Pair<Int, Int>
    get() = when (this) {
        is HealthWidgetKind.Stat -> 2 to 1
        is HealthWidgetKind.Trend, HealthWidgetKind.LastNight -> 4 to 2
        HealthWidgetKind.BloodPressure, HealthWidgetKind.Workouts -> 2 to 2
        HealthWidgetKind.Cycle -> 4 to 1
    }

/** Whether there's anything for this widget to show. */
fun HealthData.has(kind: HealthWidgetKind): Boolean = when (kind) {
    is HealthWidgetKind.Stat -> has(kind.metric)
    is HealthWidgetKind.Trend -> has(kind.metric)
    HealthWidgetKind.LastNight -> nights.isNotEmpty()
    HealthWidgetKind.BloodPressure -> has(HealthMetric.Systolic)
    HealthWidgetKind.Workouts -> workouts.isNotEmpty()
    HealthWidgetKind.Cycle -> cycle.isNotEmpty()
}

data class HealthWidget(override val id: String, val kind: HealthWidgetKind, override val w: Int, override val h: Int) : GridTile {
    override val sizes: SizeRange get() = kind.sizes
    override fun resized(w: Int, h: Int) = copy(w = w, h = h)
}

/**
 * What the Health tab starts with: the everyday things most phones and
 * watches record. Widgets with nothing behind them stay out of sight.
 */
val DefaultHealthWidgets = listOf(
    HealthWidget("h-night", HealthWidgetKind.LastNight, 4, 2),
    HealthWidget("h-steps", HealthWidgetKind.Stat(HealthMetric.Steps), 2, 1),
    HealthWidget("h-resting", HealthWidgetKind.Stat(HealthMetric.RestingHeartRate), 2, 1),
    HealthWidget("h-heart", HealthWidgetKind.Trend(HealthMetric.HeartRate), 4, 2),
    HealthWidget("h-active", HealthWidgetKind.Trend(HealthMetric.Steps), 4, 2),
    HealthWidget("h-weight", HealthWidgetKind.Stat(HealthMetric.Weight), 2, 2),
    HealthWidget("h-hrv", HealthWidgetKind.Stat(HealthMetric.Hrv), 2, 1),
    HealthWidget("h-oxygen", HealthWidgetKind.Stat(HealthMetric.Oxygen), 2, 1),
    HealthWidget("h-workouts", HealthWidgetKind.Workouts, 2, 2),
    HealthWidget("h-pressure", HealthWidgetKind.BloodPressure, 2, 2),
    HealthWidget("h-water", HealthWidgetKind.Stat(HealthMetric.Water), 2, 1),
    HealthWidget("h-energy", HealthWidgetKind.Stat(HealthMetric.ActiveEnergy), 2, 1),
    HealthWidget("h-cycle", HealthWidgetKind.Cycle, 4, 1),
)

/** Keeps the Health arrangement between launches, one `id|w|h|kind` line per widget, like Finance's. */
class HealthWidgetStore(context: Context, private val defaults: List<HealthWidget> = DefaultHealthWidgets) {
    private val prefs = context.getSharedPreferences("health", Context.MODE_PRIVATE)

    fun load(): List<HealthWidget> =
        prefs.getString(KEY, null)?.lines()?.mapNotNull(::decode)?.takeIf { it.isNotEmpty() } ?: defaults

    fun save(widgets: List<HealthWidget>) {
        prefs.edit().putString(KEY, widgets.joinToString("\n", transform = ::encode)).apply()
    }

    companion object {
        private const val KEY = "widgets.v1"

        fun encode(w: HealthWidget): String = "${w.id}|${w.w}|${w.h}|" + when (val k = w.kind) {
            is HealthWidgetKind.Stat -> "stat:${k.metric.key}"
            is HealthWidgetKind.Trend -> "trend:${k.metric.key}"
            HealthWidgetKind.LastNight -> "night"
            HealthWidgetKind.BloodPressure -> "pressure"
            HealthWidgetKind.Workouts -> "workouts"
            HealthWidgetKind.Cycle -> "cycle"
        }

        fun decode(line: String): HealthWidget? = runCatching {
            val (id, w, h, kind) = line.split("|", limit = 4)
            val arg = kind.substringAfter(":", "")
            val k = when (kind.substringBefore(":")) {
                "stat" -> HealthWidgetKind.Stat(HealthMetric.of(arg) ?: return null)
                "trend" -> HealthWidgetKind.Trend(HealthMetric.of(arg) ?: return null)
                "night" -> HealthWidgetKind.LastNight
                "pressure" -> HealthWidgetKind.BloodPressure
                "workouts" -> HealthWidgetKind.Workouts
                "cycle" -> HealthWidgetKind.Cycle
                else -> return null
            }
            HealthWidget(id, k, w.toInt(), h.toInt())
        }.getOrNull()
    }
}

/** Health's cards: a touch rounder than Finance's, their shadow faintly in the area's colour, a wash of it at the top. */
val HealthCardCorner = 28.dp

internal val HealthLook = CardLook<HealthWidget>(
    corner = HealthCardCorner,
    surface = { w, shape, lift -> careCard(w.kind.area, shape, lift) },
)

@Composable
internal fun careCard(area: HealthArea, shape: androidx.compose.ui.graphics.Shape, lift: Float): Modifier {
    val tint = area.color
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    return Modifier
        .shadow(
            (2 + 9 * lift).dp, shape,
            ambientColor = Color.Black.copy(alpha = 0.05f + 0.05f * lift),
            spotColor = tint.copy(alpha = 0.16f + 0.12f * lift),
        )
        .background(base)
        .drawBehind {
            drawRect(Brush.verticalGradient(0f to tint.copy(alpha = 0.075f), 0.65f to tint.copy(alpha = 0f)))
        }
}

internal val FigureLarge = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp)
internal val FigureSmall = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp)

private val dayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val clock = DateTimeFormatter.ofPattern("H:mm", Locale.UK)

/** "Today", "Yesterday", "3 Dec". */
fun dayLabel(d: LocalDate, today: LocalDate): String = when (d) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> dayMonth.format(d)
}

fun clockLabel(t: java.time.Instant): String = clock.format(t.atZone(ZoneId.systemDefault()))

/** The area's colour in a small capsule, then the title: every card starts like this. */
@Composable
internal fun AreaTitle(area: HealthArea, title: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(width = 10.dp, height = 6.dp).clip(CircleShape).background(area.color))
        Spacer(Modifier.width(7.dp))
        Text(
            title, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        if (trailing != null) Text(trailing, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
    }
}

/** The figure with its unit set smaller and quieter after it. */
@Composable
internal fun Figure(text: String, unit: String, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Text(
        buildAnnotatedString {
            append(text)
            if (unit.isNotEmpty()) withStyle(SpanStyle(fontSize = style.fontSize * 0.6f, fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant)) {
                append(if (unit == "%" || unit == "°C") unit else " $unit")
            }
        },
        style = style, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Clip, modifier = modifier,
    )
}

@Composable
internal fun Quiet(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
}

/** The value a figure shows for this metric: last night for sleep, otherwise the latest day. */
internal fun headline(data: HealthData, metric: HealthMetric) = data.latest(metric)

/** What the range adds under a figure: the average day, or how far it moved. */
internal fun rangeNote(range: HealthRange, metric: HealthMetric): String? = when (metric.daily) {
    Daily.Last -> range.change(metric)?.let { "${metric.formatChange(it)} in ${range.period.label}" }
    Daily.Sum, Daily.Mean -> range.average(metric)?.let { "${range.period.label} avg ${metric.figure(it)}" }
}

/** The chart that suits the metric: bars for what adds up, the day's spread for heart rate, a curve otherwise. */
@Composable
internal fun MetricChart(range: HealthRange, metric: HealthMetric, modifier: Modifier = Modifier) {
    val color = metric.area.color
    val buckets = range.buckets(metric)
    when {
        metric == HealthMetric.HeartRate && buckets.any { it.low != null } -> RangeBars(buckets, color, modifier)
        metric.daily == Daily.Sum -> SoftBars(buckets.map { it.value }, color, modifier)
        else -> SoftLine(buckets.map { it.value }, color, modifier, surface = MaterialTheme.colorScheme.surfaceContainerHigh)
    }
}

/** The inside of one health card. */
@Composable
fun HealthWidgetBody(widget: HealthWidget, range: HealthRange, modifier: Modifier = Modifier) {
    val data = range.data
    val kind = widget.kind
    val small = widget.w == 1
    Column(modifier.fillMaxSize().padding(if (small) 12.dp else 16.dp)) {
        if (!data.has(kind)) {
            AreaTitle(kind.area, kind.title)
            Spacer(Modifier.weight(1f))
            Quiet("Nothing from Health Connect yet")
            return@Column
        }
        when (kind) {
            is HealthWidgetKind.Stat -> StatBody(widget, kind.metric, range)
            is HealthWidgetKind.Trend -> {
                AreaTitle(kind.area, kind.metric.label, trailing = rangeNote(range, kind.metric))
                Spacer(Modifier.height(4.dp))
                val latest = headline(data, kind.metric)!!
                Figure(kind.metric.figure(latest.value), kind.metric.unitAfter(latest.value), FigureSmall)
                Spacer(Modifier.height(10.dp))
                MetricChart(range, kind.metric, Modifier.fillMaxWidth().weight(1f))
                Spacer(Modifier.height(6.dp))
                AxisLabels(range)
            }
            HealthWidgetKind.LastNight -> NightBody(widget, data.nights.last(), data.today)
            HealthWidgetKind.BloodPressure -> PressureBody(widget, range)
            HealthWidgetKind.Workouts -> WorkoutsBody(widget, range)
            HealthWidgetKind.Cycle -> CycleBody(widget, data)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.StatBody(widget: HealthWidget, metric: HealthMetric, range: HealthRange) {
    val data = range.data
    val latest = headline(data, metric)!!
    val small = widget.w == 1
    val caption = if (metric == HealthMetric.Sleep) "Last night" else dayLabel(latest.date, data.today)
    // One row high there's room for the title and the figure only: when it was goes beside the title.
    AreaTitle(metric.area, metric.label, trailing = if (widget.h == 1 && !small) caption else null)
    if (widget.h == 1) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(4.dp))
    Figure(metric.figure(latest.value), if (small) "" else metric.unitAfter(latest.value), if (small) FigureSmall else FigureLarge)
    if (widget.h == 1) {
        if (small) Quiet(metric.unitAfter(latest.value).ifEmpty { caption })
    } else {
        Quiet(caption)
        Spacer(Modifier.height(10.dp))
        MetricChart(range, metric, Modifier.fillMaxWidth().weight(1f))
        if (!small) {
            Spacer(Modifier.height(6.dp))
            rangeNote(range, metric)?.let { Quiet(it) }
        }
    }
}

/** The first and last day of the range under a chart. */
@Composable
internal fun AxisLabels(range: HealthRange) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Quiet(dayMonth.format(range.start))
        Quiet(dayLabel(range.end, range.end))
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.NightBody(widget: HealthWidget, night: Night, today: LocalDate) {
    AreaTitle(HealthArea.Sleep, "Sleep", trailing = if (night.date == today) "Last night" else dayLabel(night.date, today))
    Spacer(Modifier.height(4.dp))
    Row(verticalAlignment = Alignment.Bottom) {
        Figure(hoursMinutes(night.asleep), "", FigureLarge)
        Spacer(Modifier.width(10.dp))
        Quiet("${clockLabel(night.start)} – ${clockLabel(night.end)}", Modifier.padding(bottom = 4.dp))
    }
    Spacer(Modifier.height(10.dp))
    Hypnogram(night, Modifier.fillMaxWidth().weight(1f), rows = widget.h > 1)
    if (widget.w >= 4 && night.stages.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        StageLegend(night)
    }
}

@Composable
internal fun StageLegend(night: Night) {
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(SleepStage.Deep, SleepStage.Light, SleepStage.Rem, SleepStage.Awake).forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(s.color))
                Spacer(Modifier.width(5.dp))
                Quiet("${s.label} ${hoursMinutes(night.time(s))}")
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.PressureBody(widget: HealthWidget, range: HealthRange) {
    val data = range.data
    val sys = data.latest(HealthMetric.Systolic)!!
    val dia = data.on(HealthMetric.Diastolic, sys.date)
    AreaTitle(HealthArea.Heart, "Blood pressure")
    if (widget.h == 1) Spacer(Modifier.weight(1f)) else Spacer(Modifier.height(4.dp))
    Figure("${HealthMetric.Systolic.figure(sys.value)}/${dia?.let { HealthMetric.Diastolic.figure(it.value) } ?: "–"}", "mmHg", if (widget.w == 1) FigureSmall else FigureLarge)
    Quiet(dayLabel(sys.date, data.today))
    if (widget.h > 1) {
        Spacer(Modifier.height(10.dp))
        val s = range.buckets(HealthMetric.Systolic)
        val d = range.buckets(HealthMetric.Diastolic)
        val spans = s.zip(d) { a, b -> a.copy(low = b.value, high = a.value, value = null) }
        RangeBars(spans, HealthArea.Heart.color, Modifier.fillMaxWidth().weight(1f), ends = true)
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.WorkoutsBody(widget: HealthWidget, range: HealthRange) {
    val data = range.data
    val colors = MaterialTheme.colorScheme
    val inRange = range.workouts
    AreaTitle(HealthArea.Activity, "Workouts", trailing = "${inRange.size} in ${range.period.label}")
    Spacer(Modifier.height(8.dp))
    val rows = (widget.h * 2).coerceAtLeast(2)
    data.workouts.takeLast(rows).asReversed().forEach { w ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(HealthArea.Activity.color))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(w.title ?: w.type, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Quiet(dayLabel(w.date, data.today))
            }
            Spacer(Modifier.width(8.dp))
            Text(hoursMinutes(w.length), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CycleBody(widget: HealthWidget, data: HealthData) {
    val days = (27 downTo 0).map { data.today.minusDays(it.toLong()) }
    val byDay = data.cycle.associateBy { it.date }
    val lastStart = lastPeriodStart(data)
    AreaTitle(HealthArea.Cycle, "Cycle", trailing = lastStart?.let { "Day ${java.time.temporal.ChronoUnit.DAYS.between(it, data.today) + 1}" })
    Spacer(Modifier.weight(1f))
    CycleDots(days, byDay, HealthArea.Cycle.color, Modifier.fillMaxWidth().height(14.dp))
    Spacer(Modifier.height(6.dp))
    if (widget.h > 1 || lastStart != null) Quiet(lastStart?.let { "Last period started ${dayLabel(it, data.today)}" } ?: "Last four weeks")
}

/** The first day of the latest run of period days. */
internal fun lastPeriodStart(data: HealthData): LocalDate? {
    val period = data.cycle.filter { it.period }.map { it.date }.sorted()
    if (period.isEmpty()) return null
    var start = period.last()
    for (d in period.asReversed().drop(1)) if (d == start.minusDays(1) || d == start.minusDays(2)) start = d else break
    return start
}
