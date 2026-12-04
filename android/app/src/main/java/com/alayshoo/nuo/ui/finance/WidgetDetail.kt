package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.Bucket
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.Slice
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.moneyDelta
import com.alayshoo.nuo.finance.monthLabel
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.theme.Series
import java.time.LocalDate
import java.time.temporal.IsoFields

/** How many transactions an expanded list shows before it stops. */
private const val ListLimit = 40

/**
 * A widget opened up: the same figure and chart at full size, with the range
 * to change, and what sits behind it listed underneath.
 */
@Composable
fun WidgetDetail(
    widget: Widget,
    ledger: Ledger,
    period: Period,
    onPeriod: (Period) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val data = remember(ledger, period) { Analytics(ledger, period) }
    Box(modifier.fillMaxSize().testTag("detail-${widget.id}")) {
        val range: @Composable () -> Unit = { PeriodToggle(period, onPeriod) }
        Page {
            when (val kind = widget.kind) {
                is WidgetKind.Stat -> metrics(listOf(kind.metric), data, range)
                is WidgetKind.Line -> metrics(kind.metrics, data, range)
                is WidgetKind.Bars -> bars(kind.metrics, data, range)
                is WidgetKind.Stacked -> breakdown(kind.breakdown, data, range, stacked = true)
                is WidgetKind.Ring -> breakdown(kind.breakdown, data, range, stacked = false)
                is WidgetKind.Rows -> rows(kind.list, data, range)
            }
        }
        NuoTopBar(title = ledger.title(widget.kind), onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

// Sections.

/** The range sits under the chart it changes; a list has no chart, so there it leads. */
private fun LazyListScope.metrics(metrics: List<Metric>, data: Analytics, range: @Composable () -> Unit) {
    val ledger = data.ledger
    val single = metrics.singleOrNull()
    item(key = "hero") {
        if (single != null) Hero(single, data) else Legend(metrics.mapIndexed { i, m -> ledger.label(m) to ledger.seriesOf(m, i).color }, wrap = true)
    }
    item(key = "chart") {
        ChartCard {
            val flowsOnly = metrics.all { it is Metric.Flow }
            if (flowsOnly) {
                val flows = metrics.map { data.flow(it as Metric.Flow) }
                GroupedBars(
                    data.buckets.indices.map { b -> flows.map { it[b].value } },
                    metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color },
                    Modifier.fillMaxWidth().height(ChartHeight), guideColor(),
                )
                BucketAxis(data)
            } else {
                LineChart(
                    metrics.map { m -> data.series(m).map { it.value } },
                    metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color },
                    Modifier.fillMaxWidth().height(ChartHeight), guideColor(),
                )
                val points = data.series(metrics.first())
                if (points.isNotEmpty()) DateAxis(monthLabel(points.first().date), monthLabel(points.last().date))
            }
        }
    }
    item(key = "period") { range() }

    if (single == null) {
        item(key = "now-title") { Section("Each line") }
        item(key = "now") {
            Card {
                metrics.forEachIndexed { i, m ->
                    Line(
                        ledger.label(m),
                        subtitle = describe(m, data),
                        trailing = figure(m, data.value(m)),
                        leading = { HueBadge(ledger.seriesOf(m, i).color, 32.dp) },
                    )
                }
            }
        }
        return
    }

    when (single) {
        Metric.NetWorth -> sliceSection("By asset class", data.slices(Breakdown.AssetClass), data)
        is Metric.AssetClassValue, is Metric.InstitutionValue -> {
            val held = data.holdings(single)
            val institutions = ledger.institutions.associateBy { it.id }
            val classes = ledger.assetClasses.associateBy { it.id }
            item(key = "held-title") { Section("Held in") }
            item(key = "held") {
                Card {
                    held.forEach { (p, v) ->
                        val c = classes.getValue(p.assetClassId)
                        Line(
                            p.name,
                            subtitle = listOfNotNull(institutions[p.institutionId]?.name, c.name).joinToString(" · "),
                            trailing = money(v),
                            leading = { HueBadge(c.series.color, 32.dp) },
                        )
                    }
                }
            }
        }
        Metric.Income -> {
            sliceSection("By source", data.slices(Breakdown.IncomeSource), data)
            txSection(data.transactions(Metric.Income), data)
        }
        Metric.Spending -> {
            sliceSection("By category", data.slices(Breakdown.SpendingCategory), data)
            txSection(data.transactions(Metric.Spending), data)
        }
        is Metric.CategorySpending -> {
            val subs = data.subcategorySlices(single.id)
            if (subs.size > 1) sliceSection("By sub-category", subs, data, ledger.seriesOf(single, 0))
            txSection(data.transactions(single), data)
        }
        Metric.Saved, Metric.SavingsRate -> bucketSection(data) { b ->
            val income = data.flow(Metric.Income)[b].value
            val saved = data.flow(Metric.Saved)[b].value
            // A month whose pay has not come in yet has no rate to speak of.
            if (income <= 0) "—" to "No income yet"
            else (if (single == Metric.Saved) money(saved) else percent(saved / income)) to "${money(saved)} kept of ${money(income)}"
        }
    }
}

private fun LazyListScope.bars(metrics: List<Metric.Flow>, data: Analytics, range: @Composable () -> Unit) {
    val ledger = data.ledger
    item(key = "legend") { Legend(metrics.mapIndexed { i, m -> ledger.label(m) to ledger.seriesOf(m, i).color }, wrap = true) }
    item(key = "chart") {
        ChartCard {
            val flows = metrics.map { data.flow(it) }
            GroupedBars(
                data.buckets.indices.map { b -> flows.map { it[b].value } },
                metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color },
                Modifier.fillMaxWidth().height(ChartHeight), guideColor(),
            )
            BucketAxis(data)
        }
    }
    item(key = "period") { range() }
    item(key = "totals-title") { Section("Over the range") }
    item(key = "totals") {
        Card {
            metrics.forEachIndexed { i, m ->
                Line(ledger.label(m), trailing = money(data.total(m)), leading = { HueBadge(ledger.seriesOf(m, i).color, 32.dp) })
            }
        }
    }
    bucketSection(data) { b ->
        val values = metrics.map { data.flow(it)[b].value }
        // Two flows read best as what was left between them; otherwise each is named.
        if (metrics == listOf(Metric.Income, Metric.Spending)) moneyDelta(values[0] - values[1]) to "Income ${money(values[0])} · spending ${money(values[1])}"
        else null to metrics.zip(values).joinToString(" · ") { (m, v) -> "${ledger.label(m)} ${money(v)}" }
    }
}

private fun LazyListScope.breakdown(b: Breakdown, data: Analytics, range: @Composable () -> Unit, stacked: Boolean) {
    val colors = @Composable { s: Slice -> s.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant }
    val slices = data.slices(b)
    val total = slices.sumOf { it.value }
    item(key = "chart") {
        ChartCard {
            if (stacked) {
                val stack = data.stack(b)
                Legend(stack.layers.map { it.label to (it.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant) }, wrap = true)
                Spacer(Modifier.height(14.dp))
                StackedBars(stack.layers.map { it.values }, stack.layers.map { it.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant }, Modifier.fillMaxWidth().height(ChartHeight), guideColor())
                BucketAxis(data)
            } else {
                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Donut(slices.map { it.value }, slices.map { colors(it) }, Modifier.size(200.dp), thickness = 0.16f)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (b.isFlow) "In total" else "Assets today", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        Text(money(total), style = Hero.copy(fontSize = Hero.fontSize * 0.8f), color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
    item(key = "period") { range() }
    sliceSection("The parts", slices, data)
}

private fun LazyListScope.rows(list: TxList, data: Analytics, range: @Composable () -> Unit) {
    item(key = "period") { range() }
    val txs = if (list == TxList.Largest) data.largestExpenses(ListLimit) else data.latest(ListLimit)
    item(key = "intro") {
        Intro(
            if (list == TxList.Largest) "Your biggest one-off expenses ${sinceLabel(data.period)}. Rent, bills and other repeats are left out."
            else "Your most recent spending and income.",
        )
    }
    item(key = "txs") { Card { txs.forEach { TxLine(it, data.ledger) } } }
}

// Pieces.

private val ChartHeight = 220.dp

private val Breakdown.isFlow get() = this == Breakdown.SpendingCategory || this == Breakdown.IncomeSource

@Composable
private fun guideColor() = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)

/** One metric's figure, large, with how it moved. */
@Composable
private fun Hero(metric: Metric, data: Analytics) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(horizontal = 4.dp)) {
        Text(figure(metric, data.value(metric)), style = Hero, color = colors.onSurface)
        Spacer(Modifier.height(4.dp))
        Text(describe(metric, data), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
    }
}

private fun figure(metric: Metric, v: Double) = if (metric is Metric.Ratio) percent(v) else money(v)

/** "+€17,818 · 21% over the last year", "In total, this year", "€9,800 kept of €32,400". */
private fun describe(metric: Metric, data: Analytics): String = when (metric) {
    is Metric.Balance -> {
        val change = data.change(metric) ?: 0.0
        val start = data.value(metric) - change
        "${moneyDelta(change)}${if (start > 0) " · " + percent(change / start) else ""} ${sinceLabel(data.period)}"
    }
    is Metric.Flow -> "In total, ${sinceLabel(data.period)}"
    Metric.SavingsRate -> "${money(data.total(Metric.Saved))} kept of ${money(data.total(Metric.Income))}"
}

@Composable
private fun ChartCard(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 14.dp),
    ) { content() }
}

@Composable
private fun DateAxis(start: String, end: String) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(start, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        Text(end, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BucketAxis(data: Analytics) {
    val b = data.buckets
    if (b.isNotEmpty()) DateAxis(bucketLabel(b.first(), data.period.bucket), bucketLabel(b.last(), data.period.bucket))
}

private fun bucketLabel(d: LocalDate, b: Bucket) = when (b) {
    Bucket.Week -> "w/c ${shortDate(d)}"
    Bucket.Month -> monthLabel(d)
    Bucket.Quarter -> "Q${d.get(IsoFields.QUARTER_OF_YEAR)} ${d.year}"
}

/** Parts of a whole, each with its value and share. */
private fun LazyListScope.sliceSection(title: String, slices: List<Slice>, data: Analytics, hue: Series? = null) {
    if (slices.isEmpty()) return
    val total = slices.sumOf { it.value }
    item(key = "slices-title") { Section(title) }
    item(key = "slices") {
        Card {
            slices.forEach { s ->
                Line(
                    s.label,
                    trailing = money(s.value),
                    trailingSub = if (total > 0) percent(s.value / total) else null,
                    leading = { HueBadge(s.series?.color ?: hue?.color ?: MaterialTheme.colorScheme.onSurfaceVariant, 32.dp) },
                )
            }
        }
    }
}

/** Each bucket in range, newest first: a figure and a line under it. */
private fun LazyListScope.bucketSection(data: Analytics, row: (Int) -> Pair<String?, String?>) {
    val bucket = data.period.bucket
    item(key = "buckets-title") {
        Section(when (bucket) { Bucket.Week -> "Week by week"; Bucket.Month -> "Month by month"; Bucket.Quarter -> "Quarter by quarter" })
    }
    item(key = "buckets") {
        Card {
            data.buckets.indices.reversed().forEach { i ->
                val (main, sub) = row(i)
                Line(bucketLabel(data.buckets[i], bucket), subtitle = sub, trailing = main, leading = null)
            }
        }
    }
}

private fun LazyListScope.txSection(txs: List<Transaction>, data: Analytics) {
    if (txs.isEmpty()) return
    item(key = "tx-title") {
        Section(if (txs.size > ListLimit) "Latest $ListLimit of ${txs.size} transactions" else "Transactions")
    }
    item(key = "tx") { Card { txs.take(ListLimit).forEach { TxLine(it, data.ledger) } } }
}

/** A transaction as on the Transactions page. */
@Composable
internal fun TxLine(t: Transaction, ledger: Ledger) {
    val top = ledger.topCategory(t.categoryId)
    Line(
        title = t.description,
        subtitle = listOfNotNull(categoryPath(top, ledger.category(t.categoryId)) ?: t.kind.label, shortDate(t.date)).joinToString(" · "),
        trailing = (if (t.amount.signum() > 0) "+" else "") + money(t.amount.toDouble(), withCents = true),
        leading = {
            if (top != null) HueBadge(top.series.color, 32.dp)
            else IconBadge(if (t.amount.signum() > 0) R.drawable.ic_arrow_down else R.drawable.ic_arrow_up, 32.dp)
        },
    )
}
