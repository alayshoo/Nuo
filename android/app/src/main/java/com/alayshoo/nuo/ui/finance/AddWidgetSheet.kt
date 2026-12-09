package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.FlowKind
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.theme.Poppins
import com.alayshoo.nuo.ui.theme.Series

/** The kinds of widget on offer, in the order the picker shows them. */
private enum class Choice(val title: String, val blurb: String) {
    Figure("Figure", "One number, like a balance or your savings rate"),
    Line("Line", "How values move over time"),
    Bars("Bars", "Money in and out, period by period"),
    Stacked("Stacked bars", "How a total splits up over time"),
    Ring("Ring", "How a total splits up today"),
    Rows("List", "Transactions worth a look"),
    Goal("Goal", "How close you are to a goal, or what they all hold"),
}

/** At most this many series in one chart, so it stays readable. */
private const val MaxSeries = 4

private val PickerCardTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)

/**
 * Picks a widget in two steps: the kind of chart, shown as a little preview
 * of itself, then what goes in it.
 */
@Composable
fun AddWidgetSheet(visible: Boolean, ledger: Ledger, onAdd: (WidgetKind) -> Unit, onDismiss: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            SheetContent(ledger, onAdd)
        }
    }
}

/** The sheet itself: rounded at the top to match the page it rises over. */
@Composable
private fun SheetContent(ledger: Ledger, onAdd: (WidgetKind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var choice by remember { mutableStateOf<Choice?>(null) }
    val picked = remember { mutableStateListOf<Metric>() }
    val fadeInSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fadeOutSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    BackHandler(enabled = choice != null) { choice = null; picked.clear() }

    Column(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.82f)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .background(colors.surface)
            .clickable(remember { MutableInteractionSource() }, indication = null) {},
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.padding(top = 10.dp, bottom = 2.dp).size(36.dp, 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
        AnimatedContent(
            targetState = choice,
            transitionSpec = { fadeIn(fadeInSpec) togetherWith fadeOut(fadeOutSpec) },
            label = "picker",
        ) { step ->
            Column(Modifier.fillMaxSize()) {
                Header(step, picked, onBack = { choice = null; picked.clear() }) {
                    when (step) {
                        Choice.Line -> onAdd(WidgetKind.Line(picked.toList()))
                        Choice.Bars -> onAdd(WidgetKind.Bars(picked.filterIsInstance<Metric.Flow>()))
                        else -> {}
                    }
                }
                when (step) {
                    null -> KindGrid { choice = it }
                    Choice.Figure -> MetricList(ledger, sections(ledger, step), picked = emptyList(), canPick = { true }) { onAdd(WidgetKind.Stat(it)) }
                    Choice.Line, Choice.Bars -> MetricList(
                        ledger, sections(ledger, step), picked = picked,
                        // Money and shares never share an axis: picking one kind greys out the other.
                        canPick = { m ->
                            m in picked || (picked.size < MaxSeries && (picked.isEmpty() || (picked.first() is Metric.Ratio) == (m is Metric.Ratio)))
                        },
                    ) { m -> if (m in picked) picked.remove(m) else picked.add(m) }
                    Choice.Stacked, Choice.Ring -> OptionList(
                        Breakdown.entries.map { b -> b.label to { onAdd(if (step == Choice.Ring) WidgetKind.Ring(b) else WidgetKind.Stacked(b)) } },
                    )
                    Choice.Rows -> OptionList(TxList.entries.map { l -> l.label to { onAdd(WidgetKind.Rows(l)) } })
                    Choice.Goal -> GoalOptions(ledger, onAdd)
                }
            }
        }
    }
}

@Composable
private fun Header(step: Choice?, picked: List<Metric>, onBack: () -> Unit, onConfirm: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(60.dp).padding(start = if (step == null) 24.dp else 8.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (step != null) NuoIconButton(R.drawable.ic_back, "Back", onClick = onBack)
        Column(Modifier.weight(1f)) {
            Text(step?.title ?: "Add a widget", style = SheetTitle, color = colors.primary)
            if (step == Choice.Line || step == Choice.Bars) {
                Text("Pick up to $MaxSeries", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        }
        if (step == Choice.Line || step == Choice.Bars) {
            val ready = picked.isNotEmpty()
            Text(
                "Add",
                style = MaterialTheme.typography.labelLarge,
                color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (ready) colors.primary else colors.surfaceContainer)
                    .clickable(enabled = ready, onClick = onConfirm)
                    .padding(horizontal = 20.dp, vertical = 11.dp),
            )
        }
    }
}

/** The kinds, two to a row, each drawn as a small example of itself. */
@Composable
private fun KindGrid(onPick: (Choice) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(Choice.entries) { c ->
            Column(
                Modifier
                    .clip(RoundedCornerShape(22.dp))
                    .background(colors.surfaceContainer)
                    .clickable { onPick(c) }
                    .padding(14.dp),
            ) {
                Box(
                    Modifier.fillMaxWidth().height(76.dp).clip(RoundedCornerShape(14.dp)).background(colors.surfaceContainerHigh).padding(10.dp),
                    contentAlignment = Alignment.Center,
                ) { Preview(c) }
                Spacer(Modifier.height(10.dp))
                Text(c.title, style = PickerCardTitle, color = colors.onSurface)
                Spacer(Modifier.height(2.dp))
                Text(c.blurb, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, minLines = 2, maxLines = 2)
            }
        }
    }
}

/** A made-up example of each kind, in the chart palette. */
@Composable
private fun Preview(c: Choice) {
    val colors = MaterialTheme.colorScheme
    val guide = colors.onSurfaceVariant.copy(alpha = 0.25f)
    val teal = Series.Teal.color
    val saffron = Series.Saffron.color
    when (c) {
        Choice.Figure -> Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Text("30%", style = SheetTitle, color = colors.onSurface)
            Spacer(Modifier.width(10.dp))
            LineChart(listOf(listOf(3.0, 4.0, 3.6, 5.0, 4.6, 6.0, 7.0)), listOf(Series.Jade.color), Modifier.weight(1f).height(26.dp))
        }
        Choice.Line -> LineChart(
            listOf(listOf(2.0, 3.0, 2.8, 4.0, 4.4, 5.6, 6.4), listOf(1.0, 1.4, 1.2, 1.6, 2.4, 2.2, 3.0)),
            listOf(teal, saffron), Modifier.fillMaxSize(), guide,
        )
        Choice.Bars -> GroupedBars(
            listOf(listOf(5.0, 3.0), listOf(5.0, 3.6), listOf(6.0, 2.8), listOf(5.0, 4.0), listOf(5.4, 3.2)),
            listOf(teal, saffron), Modifier.fillMaxSize(), guide,
        )
        Choice.Stacked -> StackedBars(
            listOf(listOf(3.0, 3.2, 3.4, 3.6, 3.9, 4.0), listOf(2.0, 2.2, 2.1, 2.6, 2.8, 3.0), listOf(1.0, 1.2, 1.4, 1.3, 1.6, 1.8)),
            listOf(teal, saffron, Series.Magenta.color), Modifier.fillMaxSize(), guide,
        )
        Choice.Ring -> Row(verticalAlignment = Alignment.CenterVertically) {
            Donut(listOf(4.0, 3.0, 2.0, 1.0), listOf(teal, saffron, Series.Magenta.color, Series.Violet.color), Modifier.size(52.dp), thickness = 0.26f)
            Spacer(Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf(teal to 38, saffron to 28, Series.Magenta.color to 20).forEach { (c, w) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(c))
                        Spacer(Modifier.width(5.dp))
                        Box(Modifier.size(w.dp, 5.dp).clip(CircleShape).background(guide))
                    }
                }
            }
        }
        Choice.Goal -> Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            Text("65%", style = SheetTitle, color = colors.onSurface)
            Spacer(Modifier.weight(1f))
            Vial(0.65, Series.Magenta.color, Modifier.size(52.dp))
        }
        Choice.Rows -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
            listOf(54, 40, 62).forEach { w ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(w.dp, 6.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.45f)))
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.size(22.dp, 6.dp).clip(CircleShape).background(colors.onSurface.copy(alpha = 0.7f)))
                }
            }
        }
    }
}

/** Everything a chart of this kind can show, grouped. */
private fun sections(ledger: Ledger, step: Choice): List<Pair<String, List<Metric>>> {
    val flowsOnly = step == Choice.Bars
    val inOut = listOf(Metric.Income, Metric.Spending, Metric.Saved) + if (flowsOnly) emptyList() else listOf(Metric.SavingsRate)
    val categories = ledger.categories.filter { it.parentId == null && it.kind == FlowKind.Expense }.map { Metric.CategorySpending(it.id) }
    val balances = listOf(Metric.NetWorth) + ledger.assetClasses.sortedBy { it.sortOrder }.map { Metric.AssetClassValue(it.id) }
    val institutions = ledger.institutions.map { Metric.InstitutionValue(it.id) }
    return listOfNotNull(
        ("Balances" to balances).takeUnless { flowsOnly },
        ("Institutions" to institutions).takeUnless { flowsOnly },
        "Money in and out" to inOut,
        "Spending by category" to categories,
    )
}

@Composable
private fun MetricList(
    ledger: Ledger,
    sections: List<Pair<String, List<Metric>>>,
    picked: List<Metric>,
    canPick: (Metric) -> Boolean,
    onClick: (Metric) -> Unit,
) {
    LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp)) {
        sections.forEach { (title, metrics) ->
            item(key = title) {
                Text(title, style = SectionStyle, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp))
            }
            items(metrics, key = { it.key }) { m ->
                OptionRow(ledger.label(m), selected = m in picked, enabled = canPick(m), leading = { MetricBadge(ledger, m) }) { onClick(m) }
            }
        }
    }
}

/** Every goal together (what they hold of the net worth, as a ring or a bar), then each goal on its own. */
@Composable
private fun GoalOptions(ledger: Ledger, onAdd: (WidgetKind) -> Unit) {
    val teal = Series.Teal.color
    val magenta = Series.Magenta.color
    LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp)) {
        item(key = "all-title") {
            Text("All goals", style = SectionStyle, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp))
        }
        item(key = "ring") {
            OptionRow("Committed to goals, as a ring", leading = {
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    Donut(listOf(3.0, 1.2, 5.8), listOf(teal, magenta, FreeTone), Modifier.size(28.dp), thickness = 0.28f)
                }
            }) { onAdd(WidgetKind.Committed(ring = true)) }
        }
        item(key = "bar") {
            OptionRow("Committed to goals, as a bar", leading = {
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    SplitBar(listOf(3.0, 1.2, 5.8), listOf(teal, magenta, FreeTone), Modifier.size(30.dp, 10.dp))
                }
            }) { onAdd(WidgetKind.Committed(ring = false)) }
        }
        if (ledger.goals.isNotEmpty()) item(key = "one-title") {
            Text("One goal", style = SectionStyle, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp))
        }
        items(ledger.goals, key = { "goal-${it.id}" }) { g ->
            OptionRow(g.name, leading = { Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { Vial(g.progress, g.series.color, Modifier.size(32.dp)) } }) {
                onAdd(WidgetKind.Goal(g.id))
            }
        }
    }
}

@Composable
private fun OptionList(options: List<Pair<String, () -> Unit>>) {
    LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp)) {
        items(options) { (label, action) ->
            OptionRow(label, leading = { IconBadge(R.drawable.ic_plus) }, onClick = action)
        }
    }
}

/** A pill row with a badge. Picked rows sit on the indicator colour with a tick; unavailable ones fade. */
@Composable
private fun OptionRow(title: String, selected: Boolean = false, enabled: Boolean = true, leading: @Composable () -> Unit, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 8.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.graphicsLayer { alpha = if (enabled) 1f else 0.4f }) { leading() }
        Spacer(Modifier.width(14.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.weight(1f),
        )
        if (selected) Icon(painterResource(R.drawable.ic_check), null, tint = colors.primary, modifier = Modifier.size(20.dp))
    }
}
