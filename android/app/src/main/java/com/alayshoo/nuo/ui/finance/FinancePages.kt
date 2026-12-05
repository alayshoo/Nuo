package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.FlowKind
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Record
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.shell.FinancePage
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val Hero = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 36.sp)
internal val SectionStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)
private val CardTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp)
private val RowTitle @Composable get() = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)

/** One of the Finance pages behind the menu, with a back arrow in place of the burger. */
@Composable
fun FinancePageScreen(page: FinancePage, ledger: Ledger, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    Box(modifier.fillMaxSize()) {
        when (page) {
            FinancePage.Holdings -> HoldingsPage(ledger)
            FinancePage.Transactions -> TransactionsPage(ledger)
            FinancePage.Goals -> GoalsPage(ledger)
            FinancePage.Records -> RecordsPage(ledger)
            FinancePage.Setup -> SetupPage(ledger)
        }
        NuoTopBar(title = page.title, onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}

@Composable
internal fun Page(content: LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().testTag("page"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** A raised card, like a widget. */
@Composable
internal fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(vertical = 8.dp),
    ) { content() }
}

@Composable
internal fun Intro(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
internal fun Section(text: String, modifier: Modifier = Modifier) {
    Text(text, style = SectionStyle, color = MaterialTheme.colorScheme.primary, modifier = modifier.padding(start = 4.dp, top = 8.dp))
}

/** A row in a card: badge, two lines, and a figure on the right. */
@Composable
internal fun Line(
    title: String,
    subtitle: String? = null,
    trailing: String? = null,
    trailingSub: String? = null,
    leading: (@Composable () -> Unit)?,
    onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = RowTitle, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(trailing, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                if (trailingSub != null) Text(trailingSub, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

// Holdings.

/**
 * Where everything is: today's total, how it splits across asset classes, and
 * each institution with the products held there.
 */
/** Every goal: what is put aside across them, then each with its pie and how far along it is. */
@Composable
private fun GoalsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    val saved = ledger.goals.sumOf { it.saved.toDouble() }
    val target = ledger.goals.sumOf { it.target.toDouble() }
    Page {
        item {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text("Saved towards goals", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                Text(money(saved), style = Hero, color = colors.onSurface)
                Spacer(Modifier.height(4.dp))
                Text("${percent(if (target > 0) saved / target else 0.0)} of ${money(target)} across ${ledger.goals.size} goals", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            }
        }
        item(key = "goals") {
            Card {
                ledger.goals.forEach { g ->
                    Line(
                        g.name,
                        subtitle = "${money(g.saved.toDouble())} of ${money(g.target.toDouble())}",
                        trailing = percent(g.progress),
                        leading = { GoalPie(g.progress, g.series.color, Modifier.size(40.dp)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HoldingsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    val latest = remember(ledger) { ledger.snapshots.groupBy { it.productId }.mapValues { (_, s) -> s.maxBy { it.date } } }
    val classes = ledger.assetClasses.associateBy { it.id }
    fun signed(productId: Long): Double {
        val p = ledger.products.first { it.id == productId }
        val v = latest[productId]?.value?.toDouble() ?: 0.0
        return if (classes[p.assetClassId]?.isLiability == true) -v else v
    }
    val total = ledger.products.sumOf { signed(it.id) }
    val byClass = ledger.assetClasses.filter { !it.isLiability }.sortedBy { it.sortOrder }
        .map { c -> c to ledger.products.filter { it.assetClassId == c.id }.sumOf { signed(it.id) } }.filter { it.second > 0 }
    val assets = byClass.sumOf { it.second }

    Page {
        item {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text("Net worth today", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                Text(money(total), style = Hero, color = colors.onSurface)
                Spacer(Modifier.height(12.dp))
                // Allocation as one strip, a 2 dp gap between parts.
                Row(Modifier.fillMaxWidth().height(14.dp).clip(CircleShape), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    byClass.forEach { (c, v) -> Box(Modifier.weight(v.toFloat()).height(14.dp).background(c.series.color)) }
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    byClass.forEach { (c, v) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(c.series.color))
                            Spacer(Modifier.width(6.dp))
                            Text("${c.name} ${percent(v / assets)}", style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
                        }
                    }
                }
            }
        }
        ledger.institutions.forEach { inst ->
            val products = ledger.products.filter { it.institutionId == inst.id }
            item(key = "inst-${inst.id}") {
                Card {
                    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Monogram(inst.name, 40.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(inst.name, style = CardTitle, color = colors.onSurface)
                            Text("${inst.type.label} · ${products.size} product${if (products.size == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
                        }
                        Text(money(products.sumOf { signed(it.id) }), style = CardTitle, color = colors.onSurface)
                    }
                    products.forEach { p ->
                        val c = classes.getValue(p.assetClassId)
                        val s = latest[p.id]
                        Line(
                            title = p.name,
                            subtitle = listOf(c.name, p.identifier).filter { it.isNotBlank() }.joinToString(" · "),
                            trailing = money(signed(p.id)),
                            trailingSub = if (c.isLiability) "owed" else s?.let { "on ${shortDate(it.date)}" },
                            leading = { HueBadge(c.series.color, 32.dp) },
                        )
                    }
                }
            }
        }
    }
}

// Transactions.

private enum class TxFilter(val label: String, val kinds: Set<TxKind>) {
    All("All", TxKind.entries.toSet()),
    Spending("Spending", setOf(TxKind.Expense)),
    Income("Income", setOf(TxKind.Income)),
    Investing("Investing", setOf(TxKind.Dividend, TxKind.Interest, TxKind.Trade, TxKind.Fee)),
    Transfers("Transfers", setOf(TxKind.Transfer)),
}

private val MonthHeader = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)

/** Every transaction, newest first, by month; searchable and filtered by kind. */
@Composable
private fun TransactionsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(TxFilter.All) }
    val products = ledger.products.associateBy { it.id }
    val institutions = ledger.institutions.associateBy { it.id }
    val shown = remember(ledger, query, filter) {
        val q = query.trim()
        ledger.transactions
            .filter { it.kind in filter.kinds }
            .filter { t ->
                q.isEmpty() || t.description.contains(q, true) ||
                    ledger.category(t.categoryId)?.name?.contains(q, true) == true ||
                    ledger.topCategory(t.categoryId)?.name?.contains(q, true) == true
            }
            .sortedWith(compareByDescending<Transaction> { it.date }.thenByDescending { it.id })
    }
    val months = remember(shown) { shown.groupBy { it.date.withDayOfMonth(1) } }

    Page {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SearchField(query, { query = it }, "Search transactions or categories")
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TxFilter.entries.forEach { f -> Chip(f.label, f == filter) { filter = f } }
                }
            }
        }
        months.forEach { (month, txs) ->
            item(key = "m-$month") {
                val net = txs.filter { it.kind == TxKind.Expense || it.kind == TxKind.Income }.sumOf { it.amount.toDouble() }
                Row(Modifier.padding(horizontal = 4.dp).padding(top = 8.dp), verticalAlignment = Alignment.Bottom) {
                    Text(MonthHeader.format(month), style = SectionStyle, color = colors.primary, modifier = Modifier.weight(1f))
                    Text("${if (net >= 0) "+" else ""}${money(net)} net", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
            item(key = "c-$month") {
                Card {
                    txs.forEach { t ->
                        val top = ledger.topCategory(t.categoryId)
                        val cat = ledger.category(t.categoryId)
                        val where = products[t.productId]?.let { institutions[it.institutionId]?.name }
                        Line(
                            title = t.description,
                            subtitle = listOfNotNull(
                                categoryPath(top, cat) ?: t.kind.label,
                                where,
                                shortDate(t.date),
                            ).joinToString(" · "),
                            trailing = (if (t.amount.signum() > 0) "+" else "") + money(t.amount.toDouble(), withCents = true),
                            leading = {
                                if (top != null) HueBadge(top.series.color, 36.dp)
                                else IconBadge(if (t.amount.signum() > 0) R.drawable.ic_arrow_down else R.drawable.ic_arrow_up, 36.dp)
                            },
                        )
                    }
                }
            }
        }
        if (shown.isEmpty()) item { Intro("Nothing matches.") }
    }
}

/** "Food › Groceries", or just "Salary" for a top-level category. */
internal fun categoryPath(top: Category?, cat: Category?): String? = when {
    top == null -> null
    cat == null || cat.id == top.id -> top.name
    else -> "${top.name} › ${cat.name}"
}

// Records.

/**
 * Every change Nuo made to the ledger, newest first, with what it touched.
 * Reverting undoes exactly that change; restoring puts it back.
 */
@Composable
private fun RecordsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    val reverted = remember { mutableStateMapOf<Long, Boolean>().apply { ledger.records.forEach { put(it.id, it.reverted) } } }
    val expanded = remember { mutableStateMapOf<Long, Boolean>() }
    Page {
        item { Intro("Every change Nuo has made to your finances. If one is wrong, revert it: exactly what it did is undone, and nothing else.") }
        val byDay = ledger.records.sortedByDescending { it.at }.groupBy { it.at.toLocalDate() }
        byDay.forEach { (day, records) ->
            item(key = "d-$day") { Section(shortDate(day)) }
            items(records, key = { it.id }) { r ->
                RecordCard(
                    r, reverted[r.id] == true, expanded[r.id] == true,
                    onToggle = { expanded[r.id] = expanded[r.id] != true },
                    onRevert = { reverted[r.id] = reverted[r.id] != true },
                )
            }
        }
    }
}

private val TimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)

@Composable
private fun RecordCard(r: Record, reverted: Boolean, expanded: Boolean, onToggle: () -> Unit, onRevert: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainerHigh)
            .clickable(onClick = onToggle)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            IconBadge(if (r.removed > 0) R.drawable.ic_minus else if (r.edited > 0) R.drawable.ic_edit else R.drawable.ic_plus, 36.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    r.summary, style = RowTitle,
                    color = if (reverted) colors.onSurfaceVariant else colors.onSurface,
                    textDecoration = if (reverted) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    listOf(TimeFormat.format(r.at), r.source).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (r.added > 0) Tag("${r.added} added")
                if (r.edited > 0) Tag("${r.edited} changed")
                if (r.removed > 0) Tag("${r.removed} removed")
                if (reverted) Tag("Reverted")
            }
            Text(
                if (reverted) "Restore" else "Revert",
                style = MaterialTheme.typography.labelLarge,
                color = if (reverted) colors.onPrimary else colors.primary,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (reverted) colors.primary else colors.surfaceContainer)
                    .clickable(onClick = onRevert)
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
        AnimatedVisibility(
            expanded,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec()),
        ) {
            Column(Modifier.padding(top = 12.dp)) {
                r.details.forEach { d ->
                    Text(d, style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace), color = colors.onSecondaryContainer, modifier = Modifier.padding(vertical = 2.dp))
                }
            }
        }
    }
}

@Composable
private fun Tag(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

// Setup.

/** The structure the ledger lives in: institutions, asset classes and categories. Only you change it. */
@Composable
private fun SetupPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    Page {
        item { Intro("The structure your finances live in. Nuo files things into it but never changes it; only you do.") }

        item { SetupHeader("Institutions", "Add institution") }
        item {
            Card {
                ledger.institutions.forEach { inst ->
                    val n = ledger.products.count { it.institutionId == inst.id }
                    Line(inst.name, "${inst.type.label} · $n product${if (n == 1) "" else "s"}", leading = { Monogram(inst.name) }, onClick = {})
                }
            }
        }

        item { SetupHeader("Asset classes", "Add asset class") }
        item {
            Card {
                ledger.assetClasses.sortedBy { it.sortOrder }.forEach { c ->
                    val n = ledger.products.count { it.assetClassId == c.id }
                    Line(
                        c.name,
                        listOfNotNull(if (c.isLiability) "Liability, counts against net worth" else null, "$n product${if (n == 1) "" else "s"}").joinToString(" · "),
                        leading = { HueBadge(c.series.color) }, onClick = {},
                    )
                }
            }
        }

        for (kind in FlowKind.entries) {
            val tops = ledger.categories.filter { it.parentId == null && it.kind == kind }
            item { SetupHeader(if (kind == FlowKind.Expense) "Spending categories" else "Income categories", "Add category") }
            item {
                Card {
                    tops.forEach { top -> CategoryRow(ledger, top) }
                }
            }
        }
    }
}

@Composable
private fun SetupHeader(title: String, action: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Section(title, Modifier.weight(1f).padding(top = 0.dp))
        Row(
            Modifier.clip(CircleShape).background(colors.surfaceContainer).clickable {}.padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(action.removePrefix("Add ").replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        }
    }
}

/** A top-level category, with its sub-categories as chips beneath. */
@Composable
private fun CategoryRow(ledger: Ledger, top: Category) {
    val colors = MaterialTheme.colorScheme
    val subs = ledger.subcategories(top.id)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HueBadge(top.series.color)
            Spacer(Modifier.width(14.dp))
            Text(top.name, style = RowTitle, color = colors.onSurface, modifier = Modifier.weight(1f))
            Text(
                if (subs.isEmpty()) "No sub-categories" else "${subs.size} sub-categor${if (subs.size == 1) "y" else "ies"}",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
        }
        FlowRow(
            Modifier.padding(start = 50.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            subs.forEach { Tag(it.name) }
            Row(
                Modifier.clip(CircleShape).clickable {}.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_plus), null, tint = colors.primary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Sub-category", style = MaterialTheme.typography.labelMedium, color = colors.primary)
            }
        }
    }
}

// Shared controls.

@Composable
internal fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) colors.onPrimary else colors.onSecondaryContainer,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (selected) colors.primary else colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
    )
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, hint: String) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(colors.onSurface),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().height(48.dp).clip(CircleShape).background(colors.surfaceContainer).padding(start = 14.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_search), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text(hint, style = style.copy(color = colors.onSurfaceVariant))
                    field()
                }
            }
        },
    )
}
