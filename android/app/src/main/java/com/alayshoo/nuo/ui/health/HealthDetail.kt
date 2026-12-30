package com.alayshoo.nuo.ui.health

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.health.Bucket
import com.alayshoo.nuo.health.Daily
import com.alayshoo.nuo.health.HealthArea
import com.alayshoo.nuo.health.HealthData
import com.alayshoo.nuo.health.HealthMetric
import com.alayshoo.nuo.health.HealthPeriod
import com.alayshoo.nuo.health.HealthRange
import com.alayshoo.nuo.health.figure
import com.alayshoo.nuo.health.format
import com.alayshoo.nuo.health.hoursMinutes
import com.alayshoo.nuo.health.unitAfter
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.SlidingToggle
import com.alayshoo.nuo.ui.theme.color
import java.time.format.DateTimeFormatter
import java.util.Locale

private val monthName = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)
private val dayName = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)

/**
 * A widget opened up: its figure, the range as a bigger chart, a few plain
 * numbers about it, and the days (or weeks, or months) underneath.
 */
@Composable
fun HealthDetail(widget: HealthWidget, data: HealthData, initialPeriod: HealthPeriod, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    var period by rememberSaveable { mutableStateOf(initialPeriod) }
    val range = remember(data, period) { HealthRange(data, period) }
    val kind = widget.kind
    Box(modifier.fillMaxSize().testTag("health-detail-${widget.id}")) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = TopBarBottom, bottom = 28.dp),
        ) {
            AreaChip(kind.area)
            Spacer(Modifier.height(12.dp))
            val toggle: @Composable () -> Unit = {
                SlidingToggle(HealthPeriod.entries.map { it.label }, period.ordinal) { period = HealthPeriod.entries[it] }
            }
            when (kind) {
                is HealthWidgetKind.Stat -> metricDetail(kind.metric, range, toggle)
                is HealthWidgetKind.Trend -> metricDetail(kind.metric, range, toggle)
                HealthWidgetKind.LastNight -> sleepDetail(range, toggle)
                HealthWidgetKind.BloodPressure -> pressureDetail(range, toggle)
                HealthWidgetKind.Workouts -> workoutsDetail(range, toggle)
                HealthWidgetKind.Cycle -> cycleDetail(range, toggle)
            }
        }
        NuoTopBar(title = kind.title, onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

/** A soft card on the page, in the area's care style. */
@Composable
private fun Panel(area: HealthArea, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(HealthCardCorner)
    Column(modifier.fillMaxWidth().then(careCard(area, shape, 0f)).padding(18.dp), content = content)
}

@Composable
private fun Stats(area: HealthArea, items: List<Pair<String, String>>) = StatsWith(area, items.map { (l, v) -> Triple(l, v, "") })

/** As [Stats], for a metric: the figure, its unit small after it, or left off where it would crowd the tile. */
@Composable
private fun MetricStats(area: HealthArea, metric: HealthMetric, items: List<Pair<String, Double>>) =
    StatsWith(area, items.map { (l, v) -> Triple(l, metric.figure(v), metric.unitAfter(v).takeIf { it.length <= 4 }.orEmpty()) })

@Composable
private fun StatsWith(area: HealthArea, items: List<Triple<String, String, String>>) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { (label, value, unit) ->
            Panel(area, Modifier.weight(1f)) {
                Quiet(label)
                Spacer(Modifier.height(2.dp))
                Figure(value, unit, FigureSmall)
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 4.dp, top = 22.dp, bottom = 6.dp))
}

@Composable
private fun ListRow(title: String, value: String, note: String? = null, area: HealthArea, fraction: Float? = null) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1)
            if (note != null) Quiet(note)
        }
        if (fraction != null) {
            Box(Modifier.width(72.dp).height(6.dp).clip(CircleShape).background(area.color.copy(alpha = 0.14f))) {
                Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).height(6.dp).clip(CircleShape).background(area.color))
            }
            Spacer(Modifier.width(12.dp))
        }
        Text(value, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
    }
}

private fun bucketLabel(b: Bucket, period: HealthPeriod, today: java.time.LocalDate): String = when (period) {
    HealthPeriod.Week, HealthPeriod.Month -> if (b.start == today || b.start == today.minusDays(1)) dayLabel(b.start, today) else dayName.format(b.start)
    HealthPeriod.HalfYear -> "Week of ${dayLabel(b.start, today)}"
    HealthPeriod.Year -> monthName.format(b.start)
}

@Composable
private fun ColumnScope.metricDetail(metric: HealthMetric, range: HealthRange, toggle: @Composable () -> Unit) {
    val data = range.data
    val latest = data.latest(metric) ?: return
    Figure(metric.figure(latest.value), metric.unitAfter(latest.value), FigureLarge)
    Quiet(if (metric == HealthMetric.Sleep && latest.date == data.today) "Last night" else dayLabel(latest.date, data.today))
    Spacer(Modifier.height(16.dp))
    toggle()
    Spacer(Modifier.height(14.dp))
    Panel(metric.area) {
        MetricChart(range, metric, Modifier.fillMaxWidth().height(180.dp))
        Spacer(Modifier.height(8.dp))
        AxisLabels(range)
    }
    Spacer(Modifier.height(10.dp))
    val stats = buildList {
        when (metric.daily) {
            Daily.Sum -> {
                range.average(metric)?.let { add("A day" to it) }
                range.total(metric)?.let { add("In ${range.period.label}" to it) }
                range.highest(metric)?.let { add("Best day" to it) }
            }
            else -> {
                range.average(metric)?.let { add("Average" to it) }
                range.lowest(metric)?.let { add("Lowest" to it) }
                range.highest(metric)?.let { add("Highest" to it) }
            }
        }
    }
    if (stats.isNotEmpty()) MetricStats(metric.area, metric, stats)
    val buckets = range.buckets(metric).filter { it.value != null }.asReversed()
    if (buckets.isNotEmpty()) {
        SectionTitle(when (range.period) { HealthPeriod.HalfYear -> "By week"; HealthPeriod.Year -> "By month"; else -> "By day" })
        val top = buckets.maxOf { it.value!! }.takeIf { it > 0 }
        buckets.forEach { b ->
            val spread = if (b.low != null && b.high != null) "${metric.figure(b.low)}–${metric.figure(b.high)}" else null
            val note = when {
                spread != null -> "From $spread"
                range.period != HealthPeriod.Week && range.period != HealthPeriod.Month && metric.daily == Daily.Sum -> "A day on average"
                else -> null
            }
            ListRow(
                bucketLabel(b, range.period, data.today), metric.format(b.value!!), note, metric.area,
                fraction = if (metric.daily == Daily.Sum && top != null) (b.value / top).toFloat() else null,
            )
        }
    }
}

@Composable
private fun ColumnScope.sleepDetail(range: HealthRange, toggle: @Composable () -> Unit) {
    val data = range.data
    val night = data.nights.lastOrNull() ?: return
    Figure(hoursMinutes(night.asleep), "", FigureLarge)
    Quiet("${if (night.date == data.today) "Last night" else dayLabel(night.date, data.today)}, ${clockLabel(night.start)} – ${clockLabel(night.end)}")
    Spacer(Modifier.height(14.dp))
    Panel(HealthArea.Sleep) {
        Hypnogram(night, Modifier.fillMaxWidth().height(150.dp))
        if (night.stages.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            StageLegend(night)
        }
    }
    Spacer(Modifier.height(18.dp))
    toggle()
    Spacer(Modifier.height(14.dp))
    Panel(HealthArea.Sleep) {
        SoftBars(range.buckets(HealthMetric.Sleep).map { it.value }, HealthArea.Sleep.color, Modifier.fillMaxWidth().height(150.dp))
        Spacer(Modifier.height(8.dp))
        AxisLabels(range)
    }
    Spacer(Modifier.height(10.dp))
    val nights = range.nights
    if (nights.isNotEmpty()) {
        val avg = nights.map { it.asleep.seconds }.average()
        Stats(
            HealthArea.Sleep,
            listOf(
                "A night" to hoursMinutes(java.time.Duration.ofSeconds(avg.toLong())),
                "Shortest" to hoursMinutes(nights.minOf { it.asleep }),
                "Longest" to hoursMinutes(nights.maxOf { it.asleep }),
            ),
        )
        SectionTitle("Nights")
        val longest = nights.maxOf { it.asleep.seconds }.toFloat()
        nights.asReversed().take(60).forEach { n ->
            ListRow(
                dayLabel(n.date, data.today).let { if (it == "Today") "Last night" else it },
                hoursMinutes(n.asleep), "${clockLabel(n.start)} – ${clockLabel(n.end)}", HealthArea.Sleep,
                fraction = if (longest > 0f) n.asleep.seconds / longest else 0f,
            )
        }
    }
}

@Composable
private fun ColumnScope.pressureDetail(range: HealthRange, toggle: @Composable () -> Unit) {
    val data = range.data
    val sys = data.latest(HealthMetric.Systolic) ?: return
    val dia = data.on(HealthMetric.Diastolic, sys.date)
    Figure("${HealthMetric.Systolic.figure(sys.value)}/${dia?.let { HealthMetric.Diastolic.figure(it.value) } ?: "–"}", "mmHg", FigureLarge)
    Quiet(dayLabel(sys.date, data.today))
    Spacer(Modifier.height(16.dp))
    toggle()
    Spacer(Modifier.height(14.dp))
    val s = range.buckets(HealthMetric.Systolic)
    val d = range.buckets(HealthMetric.Diastolic)
    Panel(HealthArea.Heart) {
        RangeBars(s.zip(d) { a, b -> a.copy(low = b.value, high = a.value, value = null) }, HealthArea.Heart.color, Modifier.fillMaxWidth().height(180.dp), ends = true)
        Spacer(Modifier.height(8.dp))
        AxisLabels(range)
    }
    Spacer(Modifier.height(10.dp))
    val avgS = range.average(HealthMetric.Systolic)
    val avgD = range.average(HealthMetric.Diastolic)
    if (avgS != null) Stats(HealthArea.Heart, listOf("Average" to "${HealthMetric.Systolic.figure(avgS)}/${avgD?.let { HealthMetric.Diastolic.figure(it) } ?: "–"}"))
    val rows = s.zip(d).filter { it.first.value != null }.asReversed()
    if (rows.isNotEmpty()) {
        SectionTitle("Readings")
        rows.forEach { (a, b) ->
            ListRow(bucketLabel(a, range.period, data.today), "${HealthMetric.Systolic.figure(a.value!!)}/${b.value?.let { HealthMetric.Diastolic.figure(it) } ?: "–"} mmHg", area = HealthArea.Heart)
        }
    }
}

@Composable
private fun ColumnScope.workoutsDetail(range: HealthRange, toggle: @Composable () -> Unit) {
    val data = range.data
    toggle()
    Spacer(Modifier.height(14.dp))
    val list = range.workouts
    val total = list.fold(java.time.Duration.ZERO) { a, w -> a + w.length }
    Stats(HealthArea.Activity, listOf("Workouts" to "${list.size}", "Time" to hoursMinutes(total)))
    if (data.has(HealthMetric.Exercise)) {
        Spacer(Modifier.height(10.dp))
        Panel(HealthArea.Activity) {
            Quiet("Minutes of exercise")
            Spacer(Modifier.height(8.dp))
            SoftBars(range.buckets(HealthMetric.Exercise).map { it.value }, HealthArea.Activity.color, Modifier.fillMaxWidth().height(120.dp))
            Spacer(Modifier.height(8.dp))
            AxisLabels(range)
        }
    }
    if (list.isNotEmpty()) {
        SectionTitle("Sessions")
        val longest = list.maxOf { it.length.seconds }.toFloat()
        list.asReversed().forEach { w ->
            ListRow(w.title ?: w.type, hoursMinutes(w.length), "${dayLabel(w.date, data.today)}, ${clockLabel(w.start)}", HealthArea.Activity, fraction = w.length.seconds / longest)
        }
    }
}

@Composable
private fun ColumnScope.cycleDetail(range: HealthRange, toggle: @Composable () -> Unit) {
    val data = range.data
    lastPeriodStart(data)?.let { start ->
        Figure("Day ${java.time.temporal.ChronoUnit.DAYS.between(start, data.today) + 1}", "", FigureLarge)
        Quiet("Last period started ${dayLabel(start, data.today)}")
        Spacer(Modifier.height(16.dp))
    }
    toggle()
    Spacer(Modifier.height(14.dp))
    val byDay = data.cycle.associateBy { it.date }
    // Four weeks a row, newest at the bottom, so a cycle reads down the page.
    Panel(HealthArea.Cycle) {
        val days = generateSequence(range.start) { it.plusDays(1) }.takeWhile { !it.isAfter(range.end) }.toList()
        days.chunked(28).forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Quiet(dayLabel(row.first(), data.today), Modifier.width(56.dp))
                CycleDots(row, byDay, HealthArea.Cycle.color, Modifier.weight(1f).height(12.dp), slots = 28)
            }
            Spacer(Modifier.height(6.dp))
        }
    }
    // Each run of period days, newest first.
    val periods = mutableListOf<Pair<java.time.LocalDate, Int>>()
    range.cycle.filter { it.period }.map { it.date }.sorted().forEach { d ->
        val last = periods.lastOrNull()
        if (last != null && !d.isAfter(last.first.plusDays(last.second.toLong() + 1))) periods[periods.lastIndex] = last.first to (java.time.temporal.ChronoUnit.DAYS.between(last.first, d).toInt() + 1)
        else periods += d to 1
    }
    if (periods.isNotEmpty()) {
        SectionTitle("Periods")
        periods.asReversed().forEach { (start, days) ->
            ListRow(dayLabel(start, data.today), "$days day${if (days == 1) "" else "s"}", area = HealthArea.Cycle)
        }
    }
}
