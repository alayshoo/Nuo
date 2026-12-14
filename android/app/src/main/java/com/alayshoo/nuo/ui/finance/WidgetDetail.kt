package com.alayshoo.nuo.ui.finance

import com.alayshoo.nuo.finance.committed

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import com.alayshoo.nuo.ui.components.NuoIconButton
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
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
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.finance.Money
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.moneyDelta
import com.alayshoo.nuo.finance.monthLabel
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.finance.savingsRate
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
    /** The dashboard's range, which the page starts from; changing it here leaves the dashboard alone. */
    initialPeriod: Period,
    onBack: () -> Unit,
    /** The widget changed here, such as set to last month. */
    onChange: (Widget) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    // A transaction opened from the list, to edit it.
    var form by rememberSaveable { mutableStateOf<String?>(null) }
    // A goal opened from the committed widget's list, shown here over it.
    var openedGoal by rememberSaveable { mutableStateOf<Long?>(null) }
    val opened = openedGoal?.let { ledger.goal(it) }
    BackHandler(onBack = { if (editing) editing = false else if (opened != null) openedGoal = null else onBack() })
    var period by rememberSaveable { mutableStateOf(initialPeriod) }
    val data = remember(ledger, period) { Analytics(ledger, period) }
    // A goal deleted from here leaves nothing to show: back to where it was opened from.
    val goalGone = (widget.kind as? WidgetKind.Goal)?.let { ledger.goal(it.id) == null } == true
    androidx.compose.runtime.LaunchedEffect(goalGone) { if (goalGone) onBack() }
    Box(modifier.fillMaxSize().testTag("detail-${widget.id}")) {
        val range: @Composable () -> Unit = { PeriodToggle(period, { period = it }) }
        androidx.compose.runtime.CompositionLocalProvider(
            LocalOpenTransaction provides { t -> form = Form.Tx(t.id).code },
            LocalOpenGoal provides { id -> openedGoal = id },
        ) { Page {
            if (opened != null) goalDetail(opened, ledger, onForm = { c -> form = c })
            else when (val kind = widget.kind) {
                is WidgetKind.Stat -> metrics(listOf(kind.metric), data, range)
                is WidgetKind.Line -> metrics(kind.metrics, data, range)
                is WidgetKind.Bars -> bars(kind.metrics, data, range)
                is WidgetKind.Stacked -> breakdown(kind.breakdown, data, range, stacked = true)
                is WidgetKind.Ring -> breakdown(kind.breakdown, data, range, stacked = false)
                is WidgetKind.Rows -> rows(kind.list, data, range)
                is WidgetKind.Goal -> ledger.goal(kind.id)?.let { goalDetail(it, ledger, onForm = { c -> form = c }) }
                is WidgetKind.Committed -> committed(data, kind.ring)
            }
        } }
        NuoTopBar(
            title = opened?.name ?: ledger.title(widget.kind), onOpenMenu = { if (opened != null) openedGoal = null else onBack() }, icon = R.drawable.ic_back, iconDescription = "Back",
            actions = {
                // Widgets with something to set have a pencil: for now, what they show on the dashboard.
                if (widget.kind.canUseLastMonth) NuoIconButton(R.drawable.ic_edit, "Edit widget", onClick = { editing = true })
                ((widget.kind as? WidgetKind.Goal)?.id ?: opened?.id)?.let { id -> NuoIconButton(R.drawable.ic_edit, "Edit goal", onClick = { form = Form.Goal(id).code }) }
            },
        )
        EditPopover(editing, onDismiss = { editing = false }) {
            DashboardChoice(widget, ledger, initialPeriod) { onChange(it); editing = false }
        }
        HoldingForm(form, ledger, onCode = { form = it })
    }
}

// Sections.

/** The range sits under the chart it changes; a list has no chart, so there it leads. */
/** [held]: list what a balance is made of; off where the page lists that itself. */
internal fun LazyListScope.metrics(metrics: List<Metric>, data: Analytics, range: @Composable () -> Unit, held: Boolean = true) {
    val ledger = data.ledger
    val single = metrics.singleOrNull()
    if (single != null) item(key = "hero") { Hero(single, data) }
    item(key = "chart") {
        if (metrics.all { it is Metric.Flow }) {
            BarsCard(data, metrics.map { ledger.label(it) }, metrics.map { m -> data.flow(m as Metric.Flow).map { it.value } }, metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color }, stacked = false)
        } else {
            LinesCard(data, metrics)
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
        is Metric.ProductValue -> {}
        is Metric.AssetClassValue, is Metric.InstitutionValue -> if (held) {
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
            val rate = savingsRate(income, saved)
            when {
                single == Metric.Saved -> money(saved) to (if (income > 0) "${money(saved)} kept of ${money(income)}" else "No income")
                // A month whose pay has not come in yet has no rate to speak of.
                income <= 0 -> "—" to "No income yet"
                rate.capped -> "(${percent(rate.value)})" to "Capped, ${money(-saved)} more out than the ${money(income)} in"
                else -> percent(rate.value) to "${money(saved)} kept of ${money(income)}"
            }
        }
    }
}

private fun LazyListScope.bars(metrics: List<Metric.Flow>, data: Analytics, range: @Composable () -> Unit) {
    val ledger = data.ledger
    item(key = "chart") {
        BarsCard(data, metrics.map { ledger.label(it) }, metrics.map { m -> data.flow(m).map { it.value } }, metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color }, stacked = false)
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
        if (stacked) {
            val stack = data.stack(b)
            BarsCard(
                data, stack.layers.map { it.label }, stack.layers.map { it.values },
                stack.layers.map { it.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant }, stacked = true,
            )
        } else ChartCard {
            run {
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

/** What goals hold of the net worth today, goal by goal, and what's free. */
private fun LazyListScope.committed(data: Analytics, ring: Boolean) {
    val c = data.committed()
    item(key = "chart") {
        val colors = MaterialTheme.colorScheme
        ChartCard {
            if (ring) {
                Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                    val shown = c.slices.filter { it.value > 0 }
                    Donut(shown.map { it.value }, shown.map { committedColor(it) }, Modifier.size(200.dp), thickness = 0.16f)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Held for goals", style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
                        Text(money(c.held), style = Hero.copy(fontSize = Hero.fontSize * 0.8f), color = colors.onSurface)
                        Text("${percent(c.share)} of net worth", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text("Held for goals", style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
                    Text(money(c.held), style = Hero.copy(fontSize = Hero.fontSize * 0.8f), color = colors.onSurface)
                    Text("${percent(c.share)} of ${money(c.netWorth)} net worth", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    SplitBar(c.slices.map { it.value }, c.slices.map { committedColor(it) }, Modifier.fillMaxWidth().height(28.dp))
                    Spacer(Modifier.height(12.dp))
                    Legend(c.slices.filter { it.value > 0 }.map { it.label to committedColor(it) }, wrap = true)
                }
            }
        }
    }
    item(key = "note") {
        Text(
            if (c.goals.isEmpty()) "No goal holds anything yet. Add accounts to a goal to set money aside for it."
            else "${money(c.free)} of your net worth is free to put towards a goal. An account promised past what it holds counts only for what it holds.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        )
    }
    // Each goal as its vial, filled to how far along it is, as everywhere else it shows.
    item(key = "slices-title") { Section("Goals") }
    item(key = "slices") {
        val total = c.slices.sumOf { it.value }
        val openGoal = LocalOpenGoal.current
        Card {
            c.slices.forEach { s ->
                val goal = s.key.removePrefix("goal-").toLongOrNull()?.let { data.ledger.goal(it) }
                Line(
                    s.label,
                    trailing = money(s.value),
                    trailingSub = if (total > 0) percent(s.value / total) else null,
                    leading = {
                        if (goal != null) Vial(goal.progress, goal.series.color, Modifier.size(32.dp))
                        else HueBadge(MaterialTheme.colorScheme.onSurfaceVariant, 32.dp)
                    },
                    onClick = if (goal != null && openGoal != null) ({ openGoal(goal.id) }) else null,
                    onClickLabel = "Open",
                )
            }
        }
    }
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
        val noIncome = metric == Metric.SavingsRate && data.total(Metric.Income) <= 0
        val capped = metric == Metric.SavingsRate && data.rate.capped && !noIncome
        Text(
            when {
                noIncome -> "—"
                // In parentheses: held at −100%, not the true figure.
                capped -> "(${figure(metric, data.value(metric), data.currency(metric))})"
                else -> figure(metric, data.value(metric), data.currency(metric))
            },
            style = Hero, color = colors.onSurface,
        )
        Spacer(Modifier.height(4.dp))
        Text(describe(metric, data), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
    }
}

/** A share as a percentage; money in [currency], which for one product's value is its own. */
private fun figure(metric: Metric, v: Double, currency: String = Money.main) = if (metric is Metric.Ratio) percent(v) else money(v, currency = currency)

/** "+€17,818 · 21% over the last year", "In total, this year", "€9,800 kept of €32,400". */
private fun describe(metric: Metric, data: Analytics): String = when (metric) {
    is Metric.Balance -> {
        val change = data.change(metric) ?: 0.0
        val start = data.value(metric) - change
        "${moneyDelta(change, data.currency(metric))}${if (start > 0) " · " + percent(change / start) else ""} ${sinceLabel(data.period)}"
    }
    is Metric.Flow -> "In total, ${sinceLabel(data.period)}"
    Metric.SavingsRate ->
        if (data.total(Metric.Income) <= 0) "No income came in ${sinceLabel(data.period)}"
        else if (data.rate.capped) "Capped at −100%, only ${money(data.total(Metric.Income))} came in"
        else "${money(data.total(Metric.Saved))} kept of ${money(data.total(Metric.Income))}"
}

/** How close to a bar a touch must land to pick it; above that it is empty space. */
private val Reach = 20.dp

/**
 * Lines over the range. A finger on the chart drops a guide and reads every
 * line's value on that date above it, until the finger lifts.
 */
@Composable
private fun LinesCard(data: Analytics, metrics: List<Metric>) {
    val ledger = data.ledger
    val series = remember(data, metrics) { metrics.map { data.series(it) } }
    // Dates come from the longest line: one may be empty, or shorter, in a range it barely reaches.
    val first = series.maxByOrNull { it.size }.orEmpty()
    if (first.isEmpty()) {
        ChartCard {
            Text(
                "Nothing to chart in this range",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp),
            )
        }
        return
    }
    var picked by remember(data) { mutableStateOf<Int?>(null) }
    val f = picked?.let { if (first.size > 1) it.toFloat() / (first.size - 1) else 0f }
    // Day by day there are hundreds of points: a tick per week (or month, on long lines) feels like detents, not a buzz.
    Tick(picked?.let { i -> first.getOrNull(i)?.date?.let { d -> if (first.size > 120) d.year * 12 + d.monthValue else d.toEpochDay() / 7 } } ?: picked?.toLong())
    ChartCard {
        // With nothing picked, the latest values; a pick reads its date instead.
        val at = f ?: 1f
        Readout(
            longDate(first[picked ?: first.lastIndex].date),
            metrics.mapIndexed { i, m ->
                Reading(ledger.label(m), ledger.seriesOf(m, i).color, series[i].takeIf { it.isNotEmpty() }?.let { s -> s[nearest(at, s.size)].let { p -> figure(m, p.value, data.currency(m)).let { v -> if (p.capped) "($v)" else v } } })
            },
            widest = metrics.mapIndexed { i, m -> series[i].map { p -> figure(m, p.value, data.currency(m)).let { if (p.capped) "($it)" else it } }.maxByOrNull { it.length } ?: "" },
        )
        Spacer(Modifier.height(16.dp))
        val along = { o: Offset, size: Size -> nearest((o.x / size.width).coerceIn(0f, 1f), first.size) }
        LineChart(
            series.map { s -> s.map { it.value } },
            metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color },
            Modifier.fillMaxWidth().height(ChartHeight).testTag("chart")
                .scrub(onPick = { picked = it }, hit = along, slide = along),
            guideColor(),
            selected = f,
            dotted = series.map { s -> s.map { it.capped } },
        )
        if (first.isNotEmpty()) DateAxis(monthLabel(first.first().date), monthLabel(first.last().date))
    }
}

/**
 * Bars per bucket, grouped or stacked. A finger on a bar picks its bucket and
 * reads its values above, until the finger lifts; the empty space above the
 * bars picks nothing. Stacked, tapping a name hides that layer and
 * the rest rescale, for when one part dwarfs the others; holding a name shows
 * it alone, and a revert button brings everything back.
 */
@Composable
private fun BarsCard(data: Analytics, names: List<String>, values: List<List<Double>>, colors: List<Color>, stacked: Boolean) {
    var picked by remember(data) { mutableStateOf<Int?>(null) }
    val hidden = remember(names) { mutableStateListOf<Int>() }
    val shown = names.indices.filter { it !in hidden }
    val buckets = data.buckets
    val reach = with(LocalDensity.current) { Reach.toPx() }
    Tick(picked)
    ChartCard {
        // With nothing picked: stacked, the total of what is shown; grouped, each series' total over the range.
        val total = shown.sumOf { values[it].sum() }
        Readout(
            when {
                picked != null -> bucketLabel(buckets[picked!!], data.period.bucket) + if (stacked && shown.size > 1) " · ${money(shown.sumOf { values[it][picked!!] })}" else ""
                stacked -> "Total · ${money(total)}"
                else -> "Over the range"
            },
            names.indices.map { i ->
                Reading(
                    names[i], colors[i], picked?.let { money(values[i][it]) } ?: if (stacked) null else money(values[i].sum()),
                    shown = i !in hidden,
                    // Never hide the last one: an empty chart says nothing.
                    onToggle = if (stacked) ({ if (i in hidden) hidden.remove(i) else if (shown.size > 1) hidden.add(i) }) else null,
                    onSolo = if (stacked) ({ hidden.clear(); hidden.addAll(names.indices.filter { it != i }) }) else null,
                )
            },
            widest = values.map { v -> (v.map { money(it) } + money(v.sum())).maxByOrNull { it.length } ?: "" },
            action = {
                // With some layers hidden, one tap shows them all again.
                AnimatedVisibility(
                    hidden.isNotEmpty(),
                    enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.6f),
                    exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.6f),
                ) {
                    Box(
                        Modifier.offset(x = CornerNudge.x, y = CornerNudge.y).size(40.dp).clip(CircleShape)
                            .clickable(onClickLabel = "Show all", role = androidx.compose.ui.semantics.Role.Button) { hidden.clear() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_revert), "Show all", Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            },
        )
        Spacer(Modifier.height(16.dp))
        // Where each bucket's bars reach, as the charts draw them, so a touch above them is empty space.
        val hit = { o: Offset, size: Size ->
            val b = bucketAt((o.x / size.width).coerceIn(0f, 1f), buckets.size)
            val h = size.height
            val (top, bottom) = if (stacked) {
                val totals = buckets.indices.map { k -> shown.sumOf { values[it][k].coerceAtLeast(0.0) } }
                val hi = totals.max().takeIf { it > 0 } ?: 1.0
                (h - h * (totals[b] / hi).toFloat()) to h
            } else {
                val all = values.flatten()
                val hi = maxOf(all.max(), 0.0)
                val span = (hi - minOf(all.min(), 0.0)).takeIf { it > 0 } ?: 1.0
                val base = h * (hi / span).toFloat()
                val up = values.maxOf { it[b] }.coerceAtLeast(0.0)
                val down = (-values.minOf { it[b] }).coerceAtLeast(0.0)
                (base - h * (up / span).toFloat()) to (base + h * (down / span).toFloat())
            }
            b.takeIf { o.y in (top - reach)..(bottom + reach) }
        }
        val along = { o: Offset, size: Size -> bucketAt((o.x / size.width).coerceIn(0f, 1f), buckets.size) }
        val chart = Modifier.fillMaxWidth().height(ChartHeight).testTag("chart")
            .scrub(onPick = { picked = it }, hit = hit, slide = along)
        if (stacked) StackedBars(shown.map { values[it] }, shown.map { colors[it] }, chart, guideColor(), selected = picked)
        else GroupedBars(buckets.indices.map { b -> values.map { it[b] } }, colors, chart, guideColor(), selected = picked)
        BucketAxis(data)
    }
}

/**
 * What this widget shows on the dashboard: the dashboard's range, or always
 * last month. Each side shows what it would read, so the choice is concrete.
 */
@Composable
private fun DashboardChoice(widget: Widget, ledger: Ledger, dashboard: Period, onChange: (Widget) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val range = remember(ledger, dashboard) { Analytics(ledger, dashboard) }
    val month = remember(ledger) { Analytics(ledger, Period.LastMonth) }
    val metric = (widget.kind as? WidgetKind.Stat)?.metric
    Column {
        Text("On your dashboard", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false, true).forEach { last ->
                val on = widget.kind.lastMonth == last
                val bg by animateColorAsState(if (on) colors.primary else colors.surfaceContainer, motion.fastEffectsSpec(), label = "choiceBg")
                val fg by animateColorAsState(if (on) colors.onPrimary else colors.onSurface, motion.fastEffectsSpec(), label = "choiceFg")
                Column(
                    Modifier
                        .weight(1f)
                        .clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                        .background(bg)
                        .clickable { if (!on) onChange(widget.copy(kind = widget.kind.withLastMonth(last))) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    val label = if (last) "Last month" else "Follows the range, ${dashboard.label}"
                    if (metric != null) {
                        Text(label, style = MaterialTheme.typography.labelMedium, color = fg.copy(alpha = 0.8f), maxLines = 1)
                        Text(figure(metric, (if (last) month else range).value(metric)), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = fg)
                    } else {
                        // A list has no figure to show; the choice is the whole label.
                        Text(label, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1)
                    }
                }
            }
        }
    }
}

/**
 * A card that drops from the pencil in the top bar, over a dimmed page; a tap
 * outside or back puts it away.
 */
@Composable
private fun EditPopover(visible: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f))
                    .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            enter = fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = 0.85f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f)),
            exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.85f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f)),
            modifier = Modifier.align(Alignment.TopEnd).padding(top = com.alayshoo.nuo.ui.components.TopBarHeight, start = 16.dp, end = 12.dp),
        ) {
            Box(
                Modifier
                    .widthIn(max = 360.dp)
                    .shadow(8.dp, androidx.compose.foundation.shape.RoundedCornerShape(28.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, androidx.compose.foundation.shape.RoundedCornerShape(28.dp))
                    // Swallows taps, so touching the card does not dismiss it.
                    .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
                    .padding(20.dp),
            ) { content() }
        }
    }
}

/** A light tick each time the pick moves on, like a dial's detents. */
@Composable
private fun Tick(at: Any?) {
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(at) { if (at != null) haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
}

private val LongDate = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK)
private fun longDate(d: LocalDate) = LongDate.format(d)

/**
 * Moves a 40 dp touch area at the readout's top end to share a centre with
 * the card's top-right corner (24 dp radius): 4 dp in from the top and the
 * side, past the card's 18 dp top and 16 dp side padding.
 */
private val CornerNudge = androidx.compose.ui.unit.DpOffset(16.dp - 4.dp, 4.dp - 18.dp)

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

/** Opens a transaction listed on a page, to edit it; nothing where none is provided. */
internal val LocalOpenTransaction = androidx.compose.runtime.staticCompositionLocalOf<((Transaction) -> Unit)?> { null }

/** A transaction as on the Transactions page; tapping it opens it, where the page allows. */
@Composable
internal fun TxLine(t: Transaction, ledger: Ledger) {
    val open = LocalOpenTransaction.current
    val top = ledger.topCategory(t.categoryId)
    Line(
        title = t.description,
        subtitle = listOfNotNull(categoryPath(top, ledger.category(t.categoryId)) ?: t.kind.label, shortDate(t.date)).joinToString(" · "),
        trailing = (if (t.amount.signum() > 0) "+" else "") + money(t.amount.toDouble(), withCents = true, currency = ledger.currencyOf(t.productId)),
        leading = {
            if (top != null) HueBadge(top.series.color, 32.dp)
            else IconBadge(if (t.amount.signum() > 0) R.drawable.ic_arrow_down else R.drawable.ic_arrow_up, 32.dp)
        },
        onClick = open?.let { { it(t) } },
        onClickLabel = "Edit",
    )
}
