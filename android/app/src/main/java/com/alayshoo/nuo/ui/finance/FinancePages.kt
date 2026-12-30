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
import androidx.compose.ui.semantics.Role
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
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.ui.shell.FinancePage
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val Hero = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 36.sp)
internal val SectionStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)
internal val CardTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp)
private val RowTitle @Composable get() = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)

/** One of the Finance pages behind the menu, with a back arrow in place of the burger. */
@Composable
fun FinancePageScreen(page: FinancePage, ledger: Ledger, onBack: () -> Unit, modifier: Modifier = Modifier) {
    // Holdings goes deeper than one page, and has its own bar and back.
    if (page == FinancePage.Holdings) return HoldingsScreen(ledger, onBack)
    // A goal opened from the Goals page, by id.
    var goal by rememberSaveable { mutableStateOf<Long?>(null) }
    val open = goal?.let { ledger.goal(it) }
    // A goal deleted while open is forgotten, so a new one with its id doesn't open by itself.
    androidx.compose.runtime.LaunchedEffect(goal, open) { if (goal != null && open == null) goal = null }
    BackHandler(onBack = { if (open != null) goal = null else onBack() })
    var form by rememberSaveable { mutableStateOf<String?>(null) }
    Box(modifier.fillMaxSize()) {
        androidx.compose.runtime.CompositionLocalProvider(LocalOpenGoal provides remember { { id: Long -> goal = id } }) {
            when (page) {
                FinancePage.Holdings -> {}
                FinancePage.Transactions -> TransactionsPage(ledger, onForm = { form = it })
                FinancePage.Goals -> androidx.compose.animation.AnimatedContent(open?.id, label = "goal") { id ->
                    val g = id?.let { ledger.goal(it) }
                    if (g == null) GoalsPage(ledger, onGoal = { goal = it }, onForm = { form = it })
                    else Box(Modifier.fillMaxSize().testTag("goal-${g.id}")) { Page { goalDetail(g, ledger, onForm = { form = it }) } }
                }
                FinancePage.Records -> RecordsPage(ledger)
                FinancePage.Setup -> SetupPage(ledger, onForm = { form = it })
            }
            NuoTopBar(
                title = open?.name ?: page.title, onOpenMenu = { if (open != null) goal = null else onBack() }, icon = R.drawable.ic_back, iconDescription = "Back",
                actions = {
                    if (page == FinancePage.Goals && open != null) NuoIconButton(R.drawable.ic_edit, "Edit goal", onClick = { form = Form.Goal(open.id).code })
                    else if (page == FinancePage.Goals) NuoIconButton(R.drawable.ic_plus, "New goal", onClick = { form = Form.Goal(0).code })
                    if (page == FinancePage.Transactions) NuoIconButton(R.drawable.ic_plus, "New transaction", onClick = { form = Form.Tx(0).code })
                },
            )
            HoldingForm(form, ledger, onCode = { form = it })
        }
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
    /** What tapping does, for TalkBack ("Change category"). */
    onClickLabel: String? = null,
    /** Marks the row as needing a look: a soft red behind it, inset so its text stays in line with the others. */
    warn: Boolean = false,
    /** More for a subtitle that explains or warns, which has to be read whole. */
    subtitleLines: Int = 1,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (warn) Modifier.padding(horizontal = 8.dp).clip(RoundedCornerShape(18.dp)).background(colors.error.copy(alpha = 0.09f))
                else Modifier,
            )
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, onClick = onClick) else Modifier)
            .padding(horizontal = if (warn) 8.dp else 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = RowTitle, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = subtitleLines, overflow = TextOverflow.Ellipsis)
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

// Transactions.

private enum class TxFilter(val label: String, val kinds: Set<TxKind>) {
    All("All", TxKind.entries.toSet()),
    Spending("Spending", setOf(TxKind.Expense)),
    Income("Income", setOf(TxKind.Income)),
    Investing("Investing", setOf(TxKind.Dividend, TxKind.Interest, TxKind.Trade, TxKind.Fee)),
    Transfers("Transfers", setOf(TxKind.Transfer)),
}

private val MonthHeader = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.UK)

/** Every transaction, newest first, by month; searchable and filtered by kind. Tapping one opens it to edit. */
@Composable
private fun TransactionsPage(ledger: Ledger, onForm: (String) -> Unit) {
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
                val net = txs.filter { it.kind == TxKind.Expense || it.kind == TxKind.Income }.sumOf { ledger.inMain(it) }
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
                            trailing = (if (t.amount.signum() > 0) "+" else "") + money(t.amount.toDouble(), withCents = true, currency = ledger.currencyOf(t.productId)),
                            leading = {
                                if (top != null) HueBadge(top.series.color, 36.dp)
                                else IconBadge(if (t.amount.signum() > 0) R.drawable.ic_arrow_down else R.drawable.ic_arrow_up, 36.dp)
                            },
                            onClick = { onForm(Form.Tx(t.id).code) },
                            onClickLabel = "Edit",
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
 * Reverting undoes exactly that change, on the server; it can't be put back from here.
 */
@Composable
private fun RecordsPage(ledger: Ledger) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    // The one last asked for: what went wrong is said on its card.
    var asked by remember { mutableStateOf<Long?>(null) }
    val expanded = remember { mutableStateMapOf<Long, Boolean>() }
    Page {
        item { Intro("Every change Nuo has made to your finances. If one is wrong, revert it: exactly what it did is undone, and nothing else.") }
        val byDay = ledger.records.sortedByDescending { it.at }.groupBy { it.at.toLocalDate() }
        byDay.forEach { (day, records) ->
            item(key = "d-$day") { Section(shortDate(day)) }
            items(records, key = { it.id }) { r ->
                RecordCard(
                    r, expanded[r.id] == true, enabled = !session.busy, error = session.error.takeIf { asked == r.id },
                    onToggle = { expanded[r.id] = expanded[r.id] != true },
                    onRevert = { asked = r.id; session.revertRecord(r.id) },
                )
            }
        }
    }
}

private val TimeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)

@Composable
private fun RecordCard(r: Record, expanded: Boolean, enabled: Boolean, error: String?, onToggle: () -> Unit, onRevert: () -> Unit) {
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
                    color = if (r.reverted) colors.onSurfaceVariant else colors.onSurface,
                    textDecoration = if (r.reverted) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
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
                if (r.reverted) Tag("Reverted")
            }
            if (!r.reverted) Text(
                "Revert",
                style = MaterialTheme.typography.labelLarge,
                color = colors.primary,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.surfaceContainer)
                    .clickable(enabled = enabled, onClick = onRevert)
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
        if (error != null) Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(top = 10.dp))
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
private fun Tag(text: String, onClick: (() -> Unit)? = null) {
    Text(
        text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = "Edit $text", role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

// Setup.

/** The structure the ledger lives in: institutions, asset classes and categories. Only you change it. */
@Composable
private fun SetupPage(ledger: Ledger, onForm: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Page {
        item { Intro("The structure your finances live in. Nuo files things into it but never changes it; only you do.") }

        item { Section("Currency") }
        item {
            Card {
                Line(
                    "Main currency",
                    "${com.alayshoo.nuo.finance.currencyName(ledger.currency)} · totals and charts add up in it",
                    trailing = com.alayshoo.nuo.finance.currencySign(ledger.currency).trim(),
                    leading = { IconBadge(R.drawable.ic_coins) },
                    onClick = { onForm(Form.Currency.code) },
                    onClickLabel = "Change",
                )
                // Accounts in a currency with no rate can't be added up with the rest.
                // The main currency itself, when it has no rate; otherwise the open accounts' currencies that have none.
                val stuck = if (!ledger.fx.canConvert(ledger.currency)) listOf(ledger.currency)
                else ledger.products.filter { !it.archived && !ledger.fx.canConvert(it.currency) }.map { it.currency }.distinct()
                Text(
                    when {
                        stuck.isNotEmpty() -> "No exchange rate for ${stuck.joinToString(", ")} yet, so totals leave those accounts out."
                        ledger.fx.asOf != null -> "Exchange rates from the European Central Bank, as of ${shortDate(ledger.fx.asOf)}."
                        else -> "No exchange rates yet: the server fetches them while it's unlocked."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stuck.isNotEmpty()) colors.error else colors.onSecondaryContainer,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
                )
            }
        }

        item { SetupHeader("Institutions", "Add institution") { onForm(Form.Inst(0).code) } }
        item {
            Card {
                ledger.institutions.forEach { inst ->
                    val n = ledger.products.count { it.institutionId == inst.id }
                    Line(inst.name, "${inst.type.label} · $n product${if (n == 1) "" else "s"}", leading = { Monogram(inst.name) }, onClick = { onForm(Form.Inst(inst.id).code) })
                }
            }
        }

        item { SetupHeader("Asset classes", "Add asset class") { onForm(Form.Class(0).code) } }
        item {
            Card {
                ledger.assetClasses.sortedBy { it.sortOrder }.forEach { c ->
                    val n = ledger.products.count { it.assetClassId == c.id }
                    Line(
                        c.name,
                        listOfNotNull(if (c.isLiability) "Liability, counts against net worth" else null, "$n product${if (n == 1) "" else "s"}").joinToString(" · "),
                        leading = { HueBadge(c.series.color) }, onClick = { onForm(Form.Class(c.id).code) },
                    )
                }
            }
        }

        for (kind in FlowKind.entries) {
            val tops = ledger.categories.filter { it.parentId == null && it.kind == kind }
            item {
                SetupHeader(if (kind == FlowKind.Expense) "Spending categories" else "Income categories", if (kind == FlowKind.Expense) "Add a spending category" else "Add an income category") {
                    onForm(Form.Cat(0, kind = kind).code)
                }
            }
            item {
                Card {
                    if (tops.isEmpty()) {
                        Text(
                            "None yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                        )
                    }
                    tops.forEach { top -> CategoryRow(ledger, top, onForm) }
                }
            }
        }
    }
}

/** "Add asset class" shows as "Asset class"; "Add a spending category", said in full to TalkBack, shows as "Category". */
private fun visible(action: String): String =
    (if (action.startsWith("Add a ") || action.startsWith("Add an ")) action.substringAfterLast(' ') else action.removePrefix("Add "))
        .replaceFirstChar { it.uppercase() }

@Composable
internal fun SetupHeader(title: String, action: String, onClick: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Section(title, Modifier.weight(1f).padding(top = 0.dp))
        Row(
            Modifier.clip(CircleShape).background(colors.surfaceContainer).clickable(onClickLabel = action, onClick = onClick).padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(visible(action), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        }
    }
}

/** A top-level category, with its sub-categories as chips beneath. */
@Composable
private fun CategoryRow(ledger: Ledger, top: Category, onForm: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val subs = ledger.subcategories(top.id)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(onClickLabel = "Edit ${top.name}") { onForm(Form.Cat(top.id).code) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HueBadge(top.series.color)
            Spacer(Modifier.width(14.dp))
            Text(top.name, style = RowTitle, color = colors.onSurface, modifier = Modifier.weight(1f))
        }
        FlowRow(
            Modifier.padding(start = 66.dp, end = 16.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            subs.forEach { s -> Tag(s.name) { onForm(Form.Cat(s.id).code) } }
            Row(
                Modifier.clip(CircleShape).clickable(onClickLabel = "Add a sub-category to ${top.name}", role = Role.Button) { onForm(Form.Cat(0, parentId = top.id).code) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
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
internal fun SearchField(query: String, onQuery: (String) -> Unit, hint: String) {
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
