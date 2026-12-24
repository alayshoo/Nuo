package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.ui.finance.Donut
import com.alayshoo.nuo.ui.finance.GroupedBars
import com.alayshoo.nuo.ui.finance.LineChart
import com.alayshoo.nuo.ui.finance.Readout
import com.alayshoo.nuo.ui.finance.Reading
import com.alayshoo.nuo.ui.finance.StackedBars
import com.alayshoo.nuo.ui.finance.bucketAt
import com.alayshoo.nuo.ui.finance.nearest
import com.alayshoo.nuo.ui.finance.scrub
import com.alayshoo.nuo.ui.theme.Series
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/*
 * Nuo's charts in the chat, drawn with the same hand as the Finance and
 * Health cards: the readout above, thin marks, the theme's series hues.
 */

private val CardShape = RoundedCornerShape(24.dp)

/** A chart Nuo drew, as a card in its answer. */
@Composable
internal fun ChartCard(chart: NuoChart, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(colors.surfaceContainer)
            .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 14.dp)
            .chartSemantics(chart)
            .testTag("chart-${chart.kind.name.lowercase()}-${chart.number}"),
    ) {
        if (chart.title.isNotEmpty()) {
            Text(
                chart.title, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
        }
        when (chart.kind) {
            NuoChart.Kind.Line, NuoChart.Kind.Bars, NuoChart.Kind.Stacked -> SeriesChart(chart)
            NuoChart.Kind.Donut -> DonutChart(chart)
            NuoChart.Kind.Ranked -> RankedChart(chart)
        }
        if (chart.note != null) {
            Spacer(Modifier.height(12.dp))
            Text(chart.note, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
}

/** Each series' hue: the one Nuo named, else the next in the house order. */
@Composable
private fun seriesColors(chart: NuoChart): List<Color> = chart.series.mapIndexed { i, s -> (s.color ?: Series.entries[i % Series.entries.size]).color }

/** Line, grouped bars or stacked bars over labelled points, read with a finger. */
@Composable
private fun SeriesChart(chart: NuoChart) {
    val colors = MaterialTheme.colorScheme
    val hues = seriesColors(chart)
    val n = chart.labels.size
    var picked by remember(chart) { mutableStateOf<Int?>(null) }
    var hidden by remember(chart) { mutableStateOf(emptySet<Int>()) }
    val shown = chart.series.indices.filter { it !in hidden }
    // At rest the readout shows the latest point that has a value.
    val latest = (n - 1 downTo 0).firstOrNull { b -> chart.series.any { it.values[b] != null } } ?: (n - 1)
    val at = picked ?: latest
    val stacked = chart.kind == NuoChart.Kind.Stacked
    val total = if (stacked) shown.sumOf { chart.series[it].values[at] ?: 0.0 } else null
    val head = chart.labels[at].ifEmpty { "Point ${at + 1}" } + (total?.let { "  ·  " + chartValue(it, chart.unit) } ?: "")
    val readings = chart.series.mapIndexed { i, s ->
        Reading(
            label = s.name.ifEmpty { "Series ${i + 1}" },
            color = hues[i],
            value = s.values[at]?.let { chartValue(it, chart.unit) } ?: "–",
            shown = i !in hidden,
            onToggle = if (chart.series.size > 1) {
                { hidden = if (i in hidden) hidden - i else if (shown.size > 1) hidden + i else hidden }
            } else null,
            onSolo = if (chart.series.size > 1) {
                { hidden = if (shown == listOf(i)) emptySet() else chart.series.indices.toSet() - i }
            } else null,
        )
    }
    val widest = chart.series.map { s -> s.values.filterNotNull().map { chartValue(it, chart.unit) }.maxByOrNull { it.length } ?: "–" }
    Readout(head, readings, widest)
    Spacer(Modifier.height(14.dp))
    val guide = colors.outlineVariant
    val pick: (Int?) -> Unit = { picked = it }
    val chartModifier = Modifier.fillMaxWidth().height(150.dp).testTag("chart-plot")
    when (chart.kind) {
        NuoChart.Kind.Line -> {
            val lines = shown.map { filled(chart.series[it].values) }
            LineChart(
                lines = lines.map { it.first },
                colors = shown.map { hues[it] },
                modifier = chartModifier.scrub(
                    onPick = pick,
                    hit = { o, s -> nearest(o.x / s.width, n) },
                    slide = { o, s -> nearest(o.x / s.width, n) },
                ),
                guide = guide,
                selected = picked?.let { if (n > 1) it.toFloat() / (n - 1) else 0f },
                dotted = lines.map { it.second },
            )
        }
        NuoChart.Kind.Bars -> GroupedBars(
            groups = (0 until n).map { b -> shown.map { chart.series[it].values[b] ?: 0.0 } },
            colors = shown.map { hues[it] },
            modifier = chartModifier.scrub(pick, { o, s -> bucketAt(o.x / s.width, n) }, { o, s -> bucketAt(o.x / s.width, n) }),
            guide = guide,
            selected = picked,
        )
        else -> StackedBars(
            layers = shown.map { i -> chart.series[i].values.map { it ?: 0.0 } },
            colors = shown.map { hues[it] },
            modifier = chartModifier.scrub(pick, { o, s -> bucketAt(o.x / s.width, n) }, { o, s -> bucketAt(o.x / s.width, n) }),
            guide = guide,
            selected = picked,
        )
    }
    Spacer(Modifier.height(6.dp))
    AxisLabels(chart.labels, centred = chart.kind != NuoChart.Kind.Line)
}

/**
 * A line's values with its gaps filled, straight across from the points on
 * either side, and which were filled: those run dotted.
 */
internal fun filled(values: List<Double?>): Pair<List<Double>, List<Boolean>> {
    val known = values.indices.filter { values[it] != null }
    if (known.isEmpty()) return values.map { 0.0 } to values.map { true }
    val out = values.indices.map { i ->
        values[i] ?: run {
            val before = known.lastOrNull { it < i }
            val after = known.firstOrNull { it > i }
            when {
                before == null -> values[after!!]!!
                after == null -> values[before]!!
                else -> values[before]!! + (values[after]!! - values[before]!!) * (i - before) / (after - before)
            }
        }
    }
    return out to values.map { it == null }
}

/** The labels under the chart: each under its bar when they fit, else the first, middle and last. */
@Composable
private fun AxisLabels(labels: List<String>, centred: Boolean) {
    val style = MaterialTheme.typography.labelSmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (centred && labels.size <= 8) {
        Row(Modifier.fillMaxWidth()) {
            labels.forEach { Text(it, style = style, color = color, maxLines = 1, overflow = TextOverflow.Clip, textAlign = TextAlign.Center, modifier = Modifier.weight(1f)) }
        }
        return
    }
    Box(Modifier.fillMaxWidth()) {
        Text(labels.first(), style = style, color = color, maxLines = 1, modifier = Modifier.align(Alignment.CenterStart))
        if (labels.size >= 5) Text(labels[labels.size / 2], style = style, color = color, maxLines = 1, modifier = Modifier.align(Alignment.Center))
        if (labels.size >= 2) Text(labels.last(), style = style, color = color, maxLines = 1, modifier = Modifier.align(Alignment.CenterEnd))
    }
}

/** Parts of a whole: the ring with its total inside, and each part's value and share beside it. */
@Composable
private fun DonutChart(chart: NuoChart) {
    val colors = MaterialTheme.colorScheme
    val parts = chart.parts.filter { it.second > 0 }
    val hues = parts.indices.map { Series.entries[it % Series.entries.size].color }
    val total = parts.sumOf { it.second }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(contentAlignment = Alignment.Center) {
            Donut(parts.map { it.second }, hues, Modifier.size(116.dp), thickness = 0.16f)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(chartValue(total, chart.unit, short = true), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                Text("in all", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            parts.forEachIndexed { i, (label, v) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(hues[i]))
                    Spacer(Modifier.width(8.dp))
                    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Text(chartValue(v, chart.unit), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                    Text(
                        share(v / total), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                        textAlign = TextAlign.End, modifier = Modifier.width(38.dp),
                    )
                }
            }
        }
    }
}

/** A ranking: each label and value on a line, a bar beneath measured against the largest. */
@Composable
private fun RankedChart(chart: NuoChart) {
    val colors = MaterialTheme.colorScheme
    val parts = chart.parts.sortedByDescending { it.second }
    val hue = (chart.series.first().color ?: Series.Teal).color
    val top = parts.maxOfOrNull { abs(it.second) }?.takeIf { it > 0 } ?: 1.0
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        parts.forEach { (label, v) ->
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    Text(chartValue(v, chart.unit), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                }
                Spacer(Modifier.height(4.dp))
                Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(colors.surfaceContainerHighest)) {
                    Box(Modifier.fillMaxWidth((abs(v) / top).toFloat().coerceIn(0.02f, 1f)).height(8.dp).clip(CircleShape).background(hue))
                }
            }
        }
    }
}

private val symbols = DecimalFormatSymbols(Locale.UK)
private val plain = DecimalFormat("#,##0.##", symbols)
private val oneDecimal = DecimalFormat("#,##0.#", symbols)
private val whole = DecimalFormat("#,##0", symbols)

private val CurrencyCode = Regex("[A-Z]{3}")

/** A unit that is a currency: three capitals the phone knows as one (EUR, not BPM). */
private fun isCurrency(unit: String) =
    CurrencyCode.matches(unit) && runCatching { java.util.Currency.getInstance(unit) }.isSuccess

/**
 * A value in its unit: "€2,140", "€12.40", "18.5%", "7.2 h", "1,204".
 * [short] rounds large amounts for a tight spot: "€14.8k".
 */
internal fun chartValue(v: Double, unit: String?, short: Boolean = false): String {
    if (unit != null && isCurrency(unit)) {
        if (short && abs(v) >= 10_000) return com.alayshoo.nuo.finance.moneyShort(v, unit)
        return money(v, withCents = abs(v) < 100 && v != Math.floor(v), currency = unit)
    }
    val sign = if (v < 0) "−" else ""
    val a = abs(v)
    val number = sign + when {
        short && a >= 1_000_000 -> oneDecimal.format(a / 1_000_000) + "M"
        short && a >= 10_000 -> whole.format(a / 1_000) + "k"
        else -> plain.format(a)
    }
    return when (unit) {
        null, "" -> number
        "%" -> "$number%"
        else -> "$number $unit"
    }
}

/** A part's share of the whole: "34%", "4.5%". */
private fun share(f: Double): String {
    val p = f * 100
    return (if (p < 10) oneDecimal.format(p) else whole.format(p)) + "%"
}

/** What a screen reader says for a chart: its title and kind, then its points. */
internal fun chartDescription(chart: NuoChart): String {
    val kind = when (chart.kind) {
        NuoChart.Kind.Line -> "Line chart"
        NuoChart.Kind.Bars -> "Bar chart"
        NuoChart.Kind.Stacked -> "Stacked bar chart"
        NuoChart.Kind.Donut -> "Donut chart"
        NuoChart.Kind.Ranked -> "Ranked chart"
    }
    val body = chart.series.joinToString("; ") { s ->
        val name = s.name.ifEmpty { null }
        val points = chart.labels.zip(s.values).filter { it.second != null }.joinToString(", ") { (l, v) -> "$l ${chartValue(v!!, chart.unit)}" }
        listOfNotNull(name, points).joinToString(": ")
    }
    return listOf(kind, chart.title.ifEmpty { null }, body).filterNotNull().joinToString(". ")
}

/** Gives a chart card its spoken description. */
internal fun Modifier.chartSemantics(chart: NuoChart): Modifier = semantics { contentDescription = chartDescription(chart) }
