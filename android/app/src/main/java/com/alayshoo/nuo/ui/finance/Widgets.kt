package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.finance.Period
import androidx.compose.runtime.remember
import com.alayshoo.nuo.finance.Slice
import com.alayshoo.nuo.finance.committed
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.moneyShort
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.Series

/** What a widget draws. The user picks one of these, then the metrics in it. */
sealed interface WidgetKind {
    /** One figure; with room, a sparkline under it. [lastMonth]: last month's, whatever the range. */
    data class Stat(val metric: Metric, val lastMonth: Boolean = false) : WidgetKind
    /** Metrics over time as lines. */
    data class Line(val metrics: List<Metric>) : WidgetKind
    /** Flows per period, side by side. */
    data class Bars(val metrics: List<Metric.Flow>) : WidgetKind
    /** A breakdown per period, stacked. */
    data class Stacked(val breakdown: Breakdown) : WidgetKind
    /** A breakdown as a ring, with its parts listed. */
    data class Ring(val breakdown: Breakdown) : WidgetKind
    /** Rows of transactions. [lastMonth]: from last month only, whatever the range. */
    data class Rows(val list: TxList, val lastMonth: Boolean = false) : WidgetKind
    /** How far along one savings goal is. */
    data class Goal(val id: Long) : WidgetKind
    /** How much of the net worth goals hold, and what's free: as a ring, or as one bar. */
    data class Committed(val ring: Boolean) : WidgetKind
}

/** Whether this widget is set to last month rather than the dashboard's range. */
val WidgetKind.lastMonth: Boolean
    get() = (this as? WidgetKind.Stat)?.lastMonth == true || (this as? WidgetKind.Rows)?.lastMonth == true

/**
 * Whether last month means anything for this widget: amounts over time (flows,
 * the savings rate) and the largest one-offs. A balance is today's either way,
 * and the latest transactions are the latest.
 */
val WidgetKind.canUseLastMonth: Boolean
    get() = when (this) {
        is WidgetKind.Stat -> metric !is Metric.Balance
        is WidgetKind.Rows -> list == TxList.Largest
        else -> false
    }

/** The same widget, set to last month or back to the range. */
fun WidgetKind.withLastMonth(on: Boolean): WidgetKind = when (this) {
    is WidgetKind.Stat -> copy(lastMonth = on)
    is WidgetKind.Rows -> copy(lastMonth = on)
    else -> this
}

/** Which transactions a list widget shows. */
enum class TxList(val label: String) {
    Largest("Largest one-offs"),
    Latest("Latest transactions"),
}

/** A widget on the grid: [w] by [h] cells of the four-column grid. */
data class Widget(override val id: String, val kind: WidgetKind, override val w: Int, override val h: Int) : GridTile {
    override val sizes: SizeRange get() = kind.sizes
    override fun resized(w: Int, h: Int) = copy(w = w, h = h)
}

/** The net worth card at the top of Finance, which opens like a widget but is not one of them. */
val NetWorthWidget = Widget("#net-worth", WidgetKind.Stat(Metric.NetWorth), 4, 2)

/**
 * What the Finance tab starts with, until the user arranges their own: only
 * what any ledger has, so nothing points at an account or goal that isn't there.
 */
val DefaultWidgets = listOf(
    Widget("alloc", WidgetKind.Ring(Breakdown.AssetClass), 2, 2),
    Widget("rate", WidgetKind.Stat(Metric.SavingsRate), 2, 1),
    Widget("spent", WidgetKind.Stat(Metric.Spending), 2, 1),
    Widget("flows", WidgetKind.Bars(listOf(Metric.Income, Metric.Spending)), 4, 2),
    Widget("cats", WidgetKind.Stacked(Breakdown.SpendingCategory), 4, 2),
    Widget("largest", WidgetKind.Rows(TxList.Largest), 2, 2),
    Widget("latest", WidgetKind.Rows(TxList.Latest), 2, 2),
    Widget("classes", WidgetKind.Stacked(Breakdown.AssetClass), 4, 2),
)

/** Whether everything this widget shows is in the ledger: an asset class, institution, category or goal can be gone. */
fun Ledger.has(kind: WidgetKind): Boolean {
    fun has(m: Metric): Boolean = when (m) {
        is Metric.AssetClassValue -> assetClasses.any { it.id == m.id }
        is Metric.InstitutionValue -> institutions.any { it.id == m.id }
        is Metric.ProductValue -> products.any { it.id == m.id }
        is Metric.CategorySpending -> category(m.id) != null
        else -> true
    }
    return when (kind) {
        is WidgetKind.Stat -> has(kind.metric)
        is WidgetKind.Line -> kind.metrics.all(::has)
        is WidgetKind.Bars -> kind.metrics.all(::has)
        is WidgetKind.Goal -> goal(kind.id) != null
        else -> true
    }
}

fun Ledger.label(metric: Metric): String = when (metric) {
    Metric.NetWorth -> "Net worth"
    is Metric.AssetClassValue -> assetClasses.firstOrNull { it.id == metric.id }?.name ?: "Asset class"
    is Metric.InstitutionValue -> institutions.firstOrNull { it.id == metric.id }?.name ?: "Institution"
    is Metric.ProductValue -> products.firstOrNull { it.id == metric.id }?.name ?: "Product"
    Metric.Income -> "Income"
    Metric.Spending -> "Spending"
    Metric.Saved -> "Saved"
    is Metric.CategorySpending -> category(metric.id)?.name ?: "Category"
    Metric.SavingsRate -> "Savings rate"
}

internal fun Ledger.seriesOf(metric: Metric, index: Int): Series = when (metric) {
    is Metric.AssetClassValue -> assetClasses.firstOrNull { it.id == metric.id }?.series ?: Series.Teal
    is Metric.CategorySpending -> topCategory(metric.id)?.series ?: Series.Teal
    Metric.Income -> Series.Teal
    Metric.Spending -> Series.Saffron
    Metric.SavingsRate -> Series.Jade
    else -> Series.entries[index % Series.entries.size]
}

private val FigureLarge = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp)
private val FigureSmall = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp)

/** The inside of one widget card. */
@Composable
fun WidgetBody(widget: Widget, range: Analytics, modifier: Modifier = Modifier) {
    val ledger = range.ledger
    // Set to last month, a widget reads last month whatever the dashboard's range.
    val pinned = widget.kind.lastMonth && widget.kind.canUseLastMonth
    val data = if (pinned) remember(ledger) { Analytics(ledger, Period.LastMonth) } else range
    val colors = MaterialTheme.colorScheme
    val guide = colors.onSurfaceVariant.copy(alpha = 0.25f)
    val small = widget.w == 1
    val goal = widget.kind as? WidgetKind.Goal
    if (goal != null && small && widget.h == 1) {
        GoalCell(goal, ledger, modifier)
        return
    }
    Column(modifier.fillMaxSize().padding(if (small) 12.dp else 16.dp)) {
        when (val kind = widget.kind) {
            is WidgetKind.Stat -> {
                val metric = kind.metric
                if (pinned && !small) {
                    // Set to last month, the card says so after its title, in a quieter colour.
                    Text(
                        androidx.compose.ui.text.buildAnnotatedString {
                            append(ledger.label(metric))
                            pushStyle(androidx.compose.ui.text.SpanStyle(color = colors.onSurfaceVariant))
                            append(" · Last month")
                            pop()
                        },
                        style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                } else Title(ledger.label(metric))
                val value = data.value(metric)
                val points = data.series(metric)
                val line = points.map { it.value }
                val dotted = listOf(points.map { it.capped })
                val noIncome = metric == Metric.SavingsRate && data.total(Metric.Income) <= 0
                val capped = metric == Metric.SavingsRate && data.rate.capped && !noIncome
                val trend = metric !is Metric.Flow && !pinned
                val figure = @Composable {
                    Text(
                        when {
                            noIncome -> "—"
                            // In parentheses: held at −100%, not the true figure.
                            capped -> "(${percent(value)})"
                            metric is Metric.Ratio -> percent(value)
                            small -> moneyShort(value)
                            else -> money(value)
                        },
                        style = if (small) FigureSmall else FigureLarge, color = colors.onSurface, maxLines = 1,
                    )
                }
                if (widget.h == 1 && widget.w >= 2 && trend) {
                    // One row high: the sparkline sits beside the figure.
                    Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        figure()
                        Spacer(Modifier.width(12.dp))
                        LineChart(listOf(line), listOf(ledger.seriesOf(metric, 0).color), Modifier.weight(1f).height(28.dp), dotted = dotted)
                    }
                } else figure()
                // A one-cell card has no room beside its title, so it says so under its figure.
                if (pinned && small && widget.h == 1) Caption("Last month")
                if (widget.h >= 2 && widget.w >= 2 && trend) {
                    Spacer(Modifier.height(6.dp))
                    LineChart(listOf(line), listOf(ledger.seriesOf(metric, 0).color), Modifier.fillMaxWidth().weight(1f), dotted = dotted)
                } else if (widget.h >= 2) {
                    Spacer(Modifier.weight(1f))
                    Caption(
                        if (noIncome) (if (pinned) "Last month · " else "") + "no income came in"
                        else if (capped) (if (pinned) "Last month · " else "") + "capped, only ${money(data.total(Metric.Income))} came in"
                        else if (metric == Metric.SavingsRate) (if (pinned) "Last month: " else "") + "${money(data.total(Metric.Saved))} kept of ${money(data.total(Metric.Income))}"
                        else if (pinned) "Last month"
                        else "Over the selected range",
                    )
                }
            }
            is WidgetKind.Line -> {
                Title(sentence(kind.metrics.map { ledger.label(it) }))
                val points = kind.metrics.map { m -> data.series(m) }
                val lines = points.map { p -> p.map { it.value } }
                if (kind.metrics.size > 1) {
                    Spacer(Modifier.height(6.dp))
                    Legend(kind.metrics.mapIndexed { i, m -> ledger.label(m) to ledger.seriesOf(m, i).color }, wrap = true)
                }
                Spacer(Modifier.height(8.dp))
                LineChart(lines, kind.metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color }, Modifier.fillMaxWidth().weight(1f), guide, dotted = points.map { p -> p.map { it.capped } })
            }
            is WidgetKind.Bars -> {
                Row(verticalAlignment = Alignment.Top) {
                    Title(sentence(kind.metrics.map { ledger.label(it) }), Modifier.weight(1f))
                    Legend(kind.metrics.mapIndexed { i, m -> ledger.label(m) to ledger.seriesOf(m, i).color })
                }
                Spacer(Modifier.height(10.dp))
                val flows = kind.metrics.map { data.flow(it) }
                GroupedBars(
                    groups = data.buckets.indices.map { b -> flows.map { it[b].value } },
                    colors = kind.metrics.mapIndexed { i, m -> ledger.seriesOf(m, i).color },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    guide = guide,
                )
                Axis(data)
            }
            is WidgetKind.Stacked -> {
                val stack = data.stack(kind.breakdown)
                Title(kind.breakdown.label)
                Spacer(Modifier.height(6.dp))
                Legend(stack.layers.map { it.label to (it.series?.color ?: colors.onSurfaceVariant) }, wrap = true)
                Spacer(Modifier.height(10.dp))
                StackedBars(
                    stack.layers.map { it.values },
                    stack.layers.map { it.series?.color ?: colors.onSurfaceVariant },
                    Modifier.fillMaxWidth().weight(1f),
                    guide,
                )
                Axis(data)
            }
            is WidgetKind.Ring -> {
                val slices = data.slices(kind.breakdown)
                val total = slices.sumOf { it.value }
                val wide = widget.w >= 3
                Title(kind.breakdown.label)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Donut(slices.map { it.value }, slices.map { it.series?.color ?: colors.onSurfaceVariant }, Modifier.size(if (wide) 104.dp else 56.dp), thickness = if (wide) 0.2f else 0.24f)
                    Spacer(Modifier.width(if (wide) 28.dp else 12.dp))
                    // Wide, the legend keeps a readable width rather than stretching across the card.
                    Column(if (wide) Modifier.widthIn(max = 200.dp).weight(1f, fill = false) else Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        slices.forEach { SliceRow(it, total) }
                    }
                }
            }
            is WidgetKind.Goal -> {
                val goal = ledger.goal(kind.id)
                Title(goal?.name ?: "Goal", lines = if (widget.h >= 2) 2 else 1)
                val progress = goal?.progress ?: 0.0
                val color = goal?.series?.color ?: colors.onSurfaceVariant
                val figure = @Composable {
                    Text(percent(progress), style = if (small) FigureSmall else FigureLarge, color = colors.onSurface, maxLines = 1)
                }
                if (widget.h == 1) {
                    // One row high: the figure, and the pie at the far end.
                    Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        figure()
                        Spacer(Modifier.weight(1f))
                        Vial(progress, color, Modifier.size(if (small) 26.dp else 40.dp))
                    }
                } else {
                    figure()
                    Spacer(Modifier.height(8.dp))
                    // Taller, the pie takes the rest of the card, tucked into its far corner.
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.BottomEnd) {
                        Vial(progress, color, Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true))
                    }
                }
            }
            is WidgetKind.Committed -> {
                val c = remember(data) { data.committed() }
                if (kind.ring) {
                    val wide = widget.w >= 3
                    Title(CommittedTitle)
                    Spacer(Modifier.height(10.dp))
                    val parts = foldGoals(c, rows = widget.h * 2 + 1)
                    val shown = parts.filter { it.value > 0 }
                    Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Box(contentAlignment = Alignment.Center) {
                            Donut(shown.map { it.value }, shown.map { committedColor(it) }, Modifier.size(if (wide) 104.dp else 64.dp), thickness = if (wide) 0.16f else 0.18f)
                            Text(percent(c.share), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                        }
                        Spacer(Modifier.width(if (wide) 28.dp else 12.dp))
                        Column(if (wide) Modifier.widthIn(max = 200.dp).weight(1f, fill = false) else Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val total = parts.sumOf { it.value }
                            parts.forEach { SliceRow(it, total, committedColor(it)) }
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Title(CommittedTitle, Modifier.weight(1f))
                        Text(percent(c.share), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                    }
                    if (widget.h >= 2) {
                        Spacer(Modifier.height(2.dp))
                        Text(money(c.held), style = FigureLarge, color = colors.onSurface, maxLines = 1)
                        Caption("of ${money(c.netWorth)} · ${money(c.free)} free")
                    }
                    val parts = c.slices
                    if (widget.h >= 2) {
                        Spacer(Modifier.weight(1f))
                        SplitBar(parts.map { it.value }, parts.map { committedColor(it) }, Modifier.fillMaxWidth().height(20.dp))
                    } else {
                        // One row high, the bar takes all the room under the title.
                        Spacer(Modifier.height(8.dp))
                        SplitBar(parts.map { it.value }, parts.map { committedColor(it) }, Modifier.fillMaxWidth().weight(1f))
                    }
                    if (widget.h >= 2) {
                        Spacer(Modifier.height(10.dp))
                        Legend(foldGoals(c, rows = 5).map { it.label to committedColor(it) }, wrap = true)
                    }
                }
            }
            is WidgetKind.Rows -> {
                Title(if (pinned) "Last month's largest" else kind.list.label)
                Spacer(Modifier.height(8.dp))
                val n = widget.h * 3 - 1
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    (if (kind.list == TxList.Largest) data.largestExpenses(n) else data.latest(n)).forEach { t ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(t.description, style = MaterialTheme.typography.bodySmall, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Spacer(Modifier.width(8.dp))
                            Text(moneyShort(kotlin.math.abs(t.amount.toDouble()), currency = ledger.currencyOf(t.productId)).let { if (t.amount.signum() > 0) "+$it" else it }, style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                        }
                    }
                }
            }
        }
    }
}

/** "Income and spending": names after the first lose their capital unless they are proper names. */
internal fun sentence(labels: List<String>): String = labels.mapIndexed { i, l ->
    if (i > 0 && l in setOf("Income", "Spending", "Saved", "Net worth")) l.lowercase() else l
}.joinToString(" and ")

@Composable
private fun Title(text: String, modifier: Modifier = Modifier, lines: Int = 1) {
    Text(
        text, modifier = modifier,
        // On two lines, a word too long for one breaks where a hyphen can go, not mid-syllable.
        style = if (lines > 1) MaterialTheme.typography.labelLarge.copy(
            lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph,
            hyphens = androidx.compose.ui.text.style.Hyphens.Auto,
            // A name over two lines reads as one block: tighter than the label's single-line spacing.
            lineHeight = 17.sp,
        ) else MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        maxLines = lines, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
}

/** Dot and name per series. Text stays in text colours; only the dot carries the hue. */
@Composable
internal fun Legend(items: List<Pair<String, Color>>, wrap: Boolean = false) {
    @Composable
    fun item(label: String, color: Color) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(5.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
    if (wrap) {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items.forEach { (l, c) -> item(l, c) }
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { items.forEach { (l, c) -> item(l, c) } }
    }
}

@Composable
private fun SliceRow(slice: Slice, total: Double, color: Color = slice.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(6.dp))
        Text(slice.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(4.dp))
        Text(
            percent(slice.value / total), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.width(30.dp),
        )
    }
}

/** First and last bucket under a chart. */
@Composable
private fun Axis(data: Analytics) {
    val b = data.buckets
    if (b.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Caption(com.alayshoo.nuo.finance.monthLabel(b.first()))
        Spacer(Modifier.weight(1f))
        Caption(com.alayshoo.nuo.finance.monthLabel(b.last()))
    }
}

/** What a widget is called, on its card and on its expanded page. */
fun Ledger.title(kind: WidgetKind): String = when (kind) {
    is WidgetKind.Stat -> label(kind.metric)
    is WidgetKind.Line -> sentence(kind.metrics.map { label(it) })
    is WidgetKind.Bars -> sentence(kind.metrics.map { label(it) })
    is WidgetKind.Stacked -> kind.breakdown.label
    is WidgetKind.Ring -> kind.breakdown.label
    is WidgetKind.Rows -> kind.list.label
    is WidgetKind.Goal -> goal(kind.id)?.name ?: "Goal"
    is WidgetKind.Committed -> CommittedTitle
}

internal const val CommittedTitle = "Committed to goals"

/** What's free, beside the goals' own colours: a quiet tone, the part nothing has claimed. */
internal val FreeTone: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f)

/** Goals folded into "Other goals" past [rows] rows, so the list fits; what's free stays last. */
internal fun foldGoals(c: com.alayshoo.nuo.finance.Committed, rows: Int): List<Slice> {
    val free = Slice("free", "Free", null, c.free)
    val goals = if (c.goals.size <= rows - 1) c.goals
    else c.goals.take((rows - 2).coerceAtLeast(0)) + Slice("others", "Other goals", null, c.goals.drop((rows - 2).coerceAtLeast(0)).sumOf { it.value })
    return goals + free
}

@Composable
internal fun committedColor(s: Slice): Color = when (s.key) {
    "free" -> FreeTone
    "others" -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
    else -> s.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant
}

/** A one-cell goal: the card itself is the vial, filling to the goal's progress behind its name and figure. */
@Composable
private fun GoalCell(kind: WidgetKind.Goal, ledger: com.alayshoo.nuo.finance.Ledger, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val goal = ledger.goal(kind.id)
    val progress = goal?.progress ?: 0.0
    Box(modifier.fillMaxSize()) {
        Vial(progress, goal?.series?.color ?: colors.onSurfaceVariant, Modifier.matchParentSize(), whole = true)
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            // The figure sits at the bottom, which leaves room for a name on two lines.
            Title(goal?.name ?: "Goal", lines = 2)
            Spacer(Modifier.weight(1f))
            Text(percent(progress), style = FigureSmall, color = colors.onSurface, maxLines = 1)
        }
    }
}
