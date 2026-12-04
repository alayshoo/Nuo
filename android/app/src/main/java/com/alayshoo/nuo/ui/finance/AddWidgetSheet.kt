package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.graphics.graphicsLayer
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

/** The kinds of widget on offer, in the order the picker lists them. */
private enum class Choice(val title: String, val blurb: String) {
    Figure("Figure", "One number: a balance, or a total over the range"),
    Line("Line", "Balances or flows over time"),
    Bars("Bars", "Income, spending or a category per period, side by side"),
    Stacked("Stacked bars", "How a total splits up, period by period"),
    Ring("Ring", "How a total splits up, as a ring"),
    Rate("Savings rate", "The share of income you kept"),
    Largest("Largest one-offs", "The biggest expenses that are not regular bills"),
}

/** At most this many series in one chart, so it stays readable. */
private const val MaxSeries = 4

private val SectionStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * Picks a widget in two steps: the kind of chart, then what goes in it. Kinds
 * that need nothing more are added straight away.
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

    Column(
        Modifier
            .fillMaxWidth()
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
            Column(Modifier.fillMaxWidth()) {
                // Header: back once a kind is chosen, the title, and Add when there is a choice to confirm.
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (step != null) {
                        NuoIconButton(R.drawable.ic_chevron, "Back", onClick = { choice = null; picked.clear() }, modifier = Modifier.padding(end = 4.dp).graphicsLayer { rotationZ = 180f })
                    } else {
                        Spacer(Modifier.width(16.dp))
                    }
                    Text(step?.title ?: "Add a widget", style = MaterialTheme.typography.titleLarge, color = colors.primary, modifier = Modifier.weight(1f))
                    if (step == Choice.Line || step == Choice.Bars) {
                        val ready = picked.isNotEmpty()
                        Text(
                            "Add",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
                            modifier = Modifier
                                .padding(end = 8.dp)
                                .clip(CircleShape)
                                .background(if (ready) colors.primary else colors.surfaceContainer)
                                .clickable(enabled = ready) {
                                    onAdd(if (step == Choice.Line) WidgetKind.Line(picked.toList()) else WidgetKind.Bars(picked.filterIsInstance<Metric.Flow>()))
                                }
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                ) {
                    when (step) {
                        null -> items(Choice.entries) { c ->
                            Option(c.title, c.blurb) {
                                when (c) {
                                    Choice.Rate -> onAdd(WidgetKind.SavingsRate)
                                    Choice.Largest -> onAdd(WidgetKind.Largest)
                                    else -> choice = c
                                }
                            }
                        }
                        Choice.Figure -> metricSections(ledger, flowsOnly = false).forEach { (title, metrics) ->
                            item(key = title) { Section(title) }
                            items(metrics, key = { it.key }) { m -> Option(ledger.label(m)) { onAdd(WidgetKind.Stat(m)) } }
                        }
                        Choice.Line, Choice.Bars -> metricSections(ledger, flowsOnly = step == Choice.Bars).forEach { (title, metrics) ->
                            item(key = title) { Section(title) }
                            items(metrics, key = { it.key }) { m ->
                                val on = m in picked
                                Option(ledger.label(m), selected = on, enabled = on || picked.size < MaxSeries) {
                                    if (on) picked.remove(m) else picked.add(m)
                                }
                            }
                        }
                        Choice.Stacked, Choice.Ring -> items(Breakdown.entries) { b ->
                            Option(b.label) { onAdd(if (step == Choice.Ring) WidgetKind.Ring(b) else WidgetKind.Stacked(b)) }
                        }
                        else -> {}
                    }
                }
            }
        }
    }
}

/** Everything a chart can show, grouped: balances first, then flows. */
private fun metricSections(ledger: Ledger, flowsOnly: Boolean): List<Pair<String, List<Metric>>> {
    val flows = listOf(Metric.Income, Metric.Spending, Metric.Saved)
    val categories = ledger.categories.filter { it.parentId == null && it.kind == FlowKind.Expense }.map { Metric.CategorySpending(it.id) }
    val balances = listOf(Metric.NetWorth) + ledger.assetClasses.sortedBy { it.sortOrder }.map { Metric.AssetClassValue(it.id) }
    val institutions = ledger.institutions.map { Metric.InstitutionValue(it.id) }
    return listOfNotNull(
        ("Balances" to balances).takeUnless { flowsOnly },
        ("Institutions" to institutions).takeUnless { flowsOnly },
        "Money in and out" to flows,
        "Spending by category" to categories,
    )
}

@Composable
private fun Section(title: String) {
    Text(title, style = SectionStyle, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp))
}

/** A pill row, like a chat in the menu. Selected rows sit on the indicator colour with a tick. */
@Composable
private fun Option(title: String, blurb: String? = null, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(if (blurb != null) 20.dp else 24.dp))
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = if (blurb != null) 12.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
            if (blurb != null) Text(blurb, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (selected) Text("✓", style = MaterialTheme.typography.titleMedium, color = colors.primary)
    }
}
