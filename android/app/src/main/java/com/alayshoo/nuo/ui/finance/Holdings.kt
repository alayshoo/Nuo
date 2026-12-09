package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.finance.percent
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Holdings: everything held, by institution, then one institution or one
 * product opened up with its value over time, like net worth. A product lists
 * every snapshot behind its line. Everything here can be added, edited and
 * deleted, through the forms in HoldingForms.kt.
 */

/** Where in Holdings: the overview, an institution, or a product. Saved as "all", "i3", "p5". */
private sealed interface Spot {
    val code: String

    data object All : Spot { override val code = "all" }
    data class Inst(val id: Long) : Spot { override val code = "i$id" }
    data class Prod(val id: Long) : Spot { override val code = "p$id" }

    companion object {
        fun of(code: String): Spot = when (code.firstOrNull()) {
            'i' -> Inst(code.drop(1).toLong())
            'p' -> Prod(code.drop(1).toLong())
            else -> All
        }
    }
}

/** No overshoot: a page that bounces in jiggles the text on it. */
private val Glide = spring<IntOffset>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)

@Composable
internal fun HoldingsScreen(ledger: Ledger, onBack: () -> Unit) {
    // The way here, as codes: the overview first, then whatever was opened from it.
    var path by rememberSaveable { mutableStateOf("all") }
    val stack = path.split(',').map(Spot::of)
    // A row deleted (here, or by a refresh) takes its page with it.
    val live = stack.takeWhile { spot ->
        when (spot) {
            Spot.All -> true
            is Spot.Inst -> ledger.institutions.any { it.id == spot.id }
            is Spot.Prod -> ledger.products.any { it.id == spot.id }
        }
    }
    val here = live.last()
    // Forget pages whose row is gone: a new row can take a deleted one's id, and must not reopen it.
    androidx.compose.runtime.LaunchedEffect(live) {
        val kept = live.joinToString(",") { it.code }
        if (kept != path) path = kept
    }
    fun open(spot: Spot) { path = (live + spot).joinToString(",") { it.code } }
    fun back() { if (live.size > 1) path = live.dropLast(1).joinToString(",") { it.code } else onBack() }

    var form by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(onBack = { if (form != null) form = null else back() })

    Box(Modifier.fillMaxSize()) {
        androidx.compose.runtime.CompositionLocalProvider(LocalOpenTransaction provides { t -> form = Form.Tx(t.id).code }) { AnimatedContent(
            here,
            transitionSpec = {
                val forward = targetState !is Spot.All && (initialState is Spot.All || (initialState is Spot.Inst && targetState is Spot.Prod))
                val dir = if (forward) 1 else -1
                (slideInHorizontally(Glide) { dir * it / 5 } + fadeIn()) togetherWith (slideOutHorizontally(Glide) { -dir * it / 5 } + fadeOut())
            },
            label = "holdings",
        ) { spot ->
            when (spot) {
                Spot.All -> Overview(ledger, onInstitution = { open(Spot.Inst(it)) }, onProduct = { open(Spot.Prod(it)) }, onForm = { form = it })
                is Spot.Inst -> InstitutionPage(ledger, spot.id, onProduct = { open(Spot.Prod(it)) }, onForm = { form = it })
                is Spot.Prod -> ProductPage(ledger, spot.id, onForm = { form = it })
            }
        } }
        val title = when (here) {
            Spot.All -> "Holdings"
            is Spot.Inst -> ledger.institutions.firstOrNull { it.id == here.id }?.name.orEmpty()
            is Spot.Prod -> ledger.products.firstOrNull { it.id == here.id }?.name.orEmpty()
        }
        NuoTopBar(
            title = title, onOpenMenu = ::back, icon = R.drawable.ic_back, iconDescription = "Back",
            actions = {
                when (here) {
                    Spot.All -> {}
                    is Spot.Inst -> NuoIconButton(R.drawable.ic_edit, "Edit institution", onClick = { form = Form.Inst(here.id).code })
                    is Spot.Prod -> NuoIconButton(R.drawable.ic_edit, "Edit product", onClick = { form = Form.Prod(here.id).code })
                }
            },
        )
        HoldingForm(form, ledger, onCode = { form = it })
    }
}

// The overview.

/**
 * Today's total, how it splits across asset classes, and each institution
 * with the products held there. Tapping an institution or product opens it.
 */
@Composable
private fun Overview(ledger: Ledger, onInstitution: (Long) -> Unit, onProduct: (Long) -> Unit, onForm: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val now = remember(ledger) { ledger.valuator.valuesAt(ledger.today) }
    val classes = ledger.assetClasses.associateBy { it.id }
    /** Today's value, in the product's own currency; what is owed counts below zero. */
    fun own(p: Product): Double {
        val v = now[p.id] ?: 0.0
        return if (classes[p.assetClassId]?.isLiability == true) -v else v
    }
    /** As [own], in the main currency, so products in different currencies add up. */
    fun signed(p: Product): Double = ledger.inMain(own(p), p.currency)
    val total = ledger.products.sumOf(::signed)
    val byClass = ledger.assetClasses.filter { !it.isLiability }.sortedBy { it.sortOrder }
        .map { c -> c to ledger.products.filter { it.assetClassId == c.id }.sumOf(::signed) }.filter { it.second > 0 }
    val assets = byClass.sumOf { it.second }

    Page {
        item(key = "total") {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Text("Net worth today", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                Text(money(total), style = Hero, color = colors.onSurface)
                if (byClass.isNotEmpty()) {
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
        }
        item(key = "inst-header") { SetupHeader("Institutions", "Add institution") { onForm(Form.Inst(0).code) } }
        if (ledger.institutions.isEmpty()) {
            item(key = "none") { Intro("Nothing here yet. Add the bank, broker or exchange where you keep money, then the accounts and holdings you have there.") }
        }
        ledger.institutions.forEach { inst ->
            val products = ledger.products.filter { it.institutionId == inst.id }.sortedBy { it.archived }
            item(key = "inst-${inst.id}") {
                Card {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(onClickLabel = "Open ${inst.name}") { onInstitution(inst.id) }
                            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Monogram(inst.name, 40.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(inst.name, style = CardTitle, color = colors.onSurface)
                            Text("${inst.type.label} · ${count(products.size, "product")}", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
                        }
                        Text(money(products.sumOf(::signed)), style = CardTitle, color = colors.onSurface)
                    }
                    products.forEach { p -> ProductLine(ledger, p, own(p), onClick = { onProduct(p.id) }) }
                }
            }
        }
    }
}

/**
 * A product in a list: its class colour, name, class and identifier, and
 * today's [value] in its own currency, with the main currency's figure under
 * it when they differ.
 */
@Composable
private fun ProductLine(ledger: Ledger, p: Product, value: Double, onClick: () -> Unit) {
    val c = ledger.assetClasses.firstOrNull { it.id == p.assetClassId }
    Line(
        title = p.name,
        subtitle = listOfNotNull(c?.name, p.identifier.ifBlank { null }, if (p.archived) "Archived" else null).joinToString(" · "),
        trailing = money(value, currency = p.currency),
        trailingSub = when {
            p.currency != ledger.currency -> (ledger.fx.convert(value, p.currency, ledger.currency)?.let { "≈ " + money(it) } ?: "no rate yet") + if (c?.isLiability == true) " owed" else ""
            c?.isLiability == true -> "owed"
            else -> ledger.snapshots.lastOrNull { it.productId == p.id }?.let { "on ${shortDate(it.date)}" }
        },
        leading = { HueBadge(c?.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant, 32.dp) },
        onClick = onClick,
    )
}

// One institution.

/** Its value over time, like net worth, then every product held there. */
@Composable
private fun InstitutionPage(ledger: Ledger, id: Long, onProduct: (Long) -> Unit, onForm: (String) -> Unit) {
    val inst = ledger.institutions.firstOrNull { it.id == id } ?: return
    var period by rememberSaveable { mutableStateOf(Period.Year) }
    val data = remember(ledger, period) { Analytics(ledger, period) }
    val now = remember(ledger) { ledger.valuator.valuesAt(ledger.today) }
    val classes = ledger.assetClasses.associateBy { it.id }
    val products = ledger.products.filter { it.institutionId == id }.sortedBy { it.archived }
    Box(Modifier.fillMaxSize().testTag("institution-$id")) {
        Page {
            metrics(listOf(Metric.InstitutionValue(id)), data, { PeriodToggle(period) { period = it } }, held = false)
            item(key = "products-header") { SetupHeader("Products", "Add product") { onForm(Form.Prod(0, institutionId = id).code) } }
            item(key = "products") {
                if (products.isEmpty()) {
                    Intro("Nothing held here yet. Add an account, a fund or a card, then its value on a date.")
                } else {
                    Card {
                        products.forEach { p ->
                            val v = (now[p.id] ?: 0.0).let { if (classes[p.assetClassId]?.isLiability == true) -it else it }
                            ProductLine(ledger, p, v, onClick = { onProduct(p.id) })
                        }
                    }
                }
            }
            item(key = "about") { About(listOf("Type" to inst.type.label, "Notes" to inst.notes.ifBlank { "None" })) }
        }
    }
}

// One product.

private val LongDate = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)

/** How many snapshots and transactions show before "Show all". */
private const val Shown = 12

/** Its value over time, then every snapshot behind that line, then its transactions. */
@Composable
private fun ProductPage(ledger: Ledger, id: Long, onForm: (String) -> Unit) {
    val p = ledger.products.firstOrNull { it.id == id } ?: return
    val colors = MaterialTheme.colorScheme
    var period by rememberSaveable { mutableStateOf(Period.Year) }
    var allSnapshots by rememberSaveable { mutableStateOf(false) }
    var allTx by rememberSaveable { mutableStateOf(false) }
    val data = remember(ledger, period) { Analytics(ledger, period) }
    val snapshots = remember(ledger, id) { ledger.snapshots.filter { it.productId == id }.sortedByDescending { it.date } }
    val txs = remember(ledger, id) { ledger.transactions.filter { it.productId == id }.sortedWith(compareByDescending<com.alayshoo.nuo.finance.Transaction> { it.date }.thenByDescending { it.id }) }
    val cls = ledger.assetClasses.firstOrNull { it.id == p.assetClassId }
    val inst = ledger.institutions.firstOrNull { it.id == p.institutionId }
    Box(Modifier.fillMaxSize().testTag("product-$id")) {
        Page {
            metrics(listOf(Metric.ProductValue(id)), data, { PeriodToggle(period) { period = it } })
            item(key = "snap-header") { SetupHeader("Snapshots", "Add snapshot") { onForm(Form.Snap(0, productId = id).code) } }
            item(key = "snaps") {
                if (snapshots.isEmpty()) {
                    Intro("No snapshots yet. A snapshot is what this was worth on a date, from a statement or the app it lives in.")
                } else {
                    Card {
                        (if (allSnapshots) snapshots else snapshots.take(Shown)).forEach { s ->
                            SnapshotLine(s, p.currency, owed = cls?.isLiability == true, onClick = { onForm(Form.Snap(s.id).code) })
                        }
                        if (snapshots.size > Shown && !allSnapshots) ShowAll(snapshots.size) { allSnapshots = true }
                    }
                }
            }
            val fed = ledger.goalsFedBy(id)
            if (fed.isNotEmpty()) {
                item(key = "goals-title") { Section("Set aside for goals") }
                item(key = "goals") { GoalsFedCard(ledger, p, fed, onForm) }
            }
            item(key = "tx-title") { SetupHeader("Transactions", "Add transaction") { onForm(Form.Tx(0, productId = id).code) } }
            item(key = "tx") {
                if (txs.isEmpty()) {
                    Intro("No transactions yet. Add them one by one here, or ask Nuo to read a statement.")
                } else {
                    Card {
                        (if (allTx) txs else txs.take(Shown)).forEach { TxLine(it, ledger) }
                        if (txs.size > Shown && !allTx) ShowAll(txs.size) { allTx = true }
                    }
                }
            }
            item(key = "about") {
                About(
                    listOfNotNull(
                        "Held at" to (inst?.name ?: "—"),
                        "Asset class" to (cls?.name ?: "—") + if (cls?.isLiability == true) ", a liability" else "",
                        "Currency" to p.currency,
                        p.identifier.ifBlank { null }?.let { "Identifier" to it },
                        if (p.archived) "Status" to "Archived" else null,
                    ),
                )
            }
        }
    }
}

@Composable
private fun SnapshotLine(s: Snapshot, currency: String, owed: Boolean, onClick: () -> Unit) {
    Line(
        title = LongDate.format(s.date),
        subtitle = listOfNotNull(s.quantity?.let { "${plain(it)} units" }, s.note.ifBlank { null }).joinToString(" · ").ifBlank { null },
        trailing = money(s.value.toDouble(), withCents = true, currency = currency),
        trailingSub = if (owed) "owed" else null,
        leading = null,
        onClick = onClick,
    )
}

@Composable
private fun ShowAll(n: Int, onClick: () -> Unit) {
    Text(
        "Show all $n",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

/** Plain facts about a row, label over value. */
@Composable
private fun About(rows: List<Pair<String, String>>) {
    val colors = MaterialTheme.colorScheme
    Column {
        Section("Details")
        Spacer(Modifier.height(12.dp))
        Card {
            rows.forEach { (label, value) ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(label, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
                    Text(value, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                }
            }
        }
    }
}

internal fun count(n: Int, noun: String) = "$n $noun${if (n == 1) "" else "s"}"

/** "1,250.5", "3": a decimal as typed, without trailing zeros or exponents. */
internal fun plain(d: BigDecimal): String = d.stripTrailingZeros().toPlainString()

/**
 * The goals a product feeds, with how much each takes, and what is left of it:
 * or, when goals take more than its latest snapshot, by how much.
 */
@Composable
private fun GoalsFedCard(ledger: Ledger, p: Product, fed: List<Pair<com.alayshoo.nuo.finance.Goal, com.alayshoo.nuo.finance.GoalSource>>, onForm: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val held = ledger.commitment(p.id)
    Card {
        fed.forEach { (g, s) ->
            Line(
                g.name,
                subtitle = "${percent(g.progress)} of ${money(g.target.toDouble(), currency = g.currency)}",
                trailing = money(s.amount.toDouble(), currency = p.currency),
                leading = { Vial(g.progress, g.series.color, Modifier.size(32.dp)) },
                onClick = { onForm(Form.Source(g.id, p.id).code) },
                onClickLabel = "Change",
            )
        }
        if (held?.value != null) {
            val over = held.overBy
            Text(
                if (over != null) "Goals count on ${money(held.committed.toDouble(), currency = p.currency)}, ${money(over.toDouble(), currency = p.currency)} more than it held on ${shortDate(held.valueDate!!)}."
                else "${money((held.value - held.committed).toDouble(), currency = p.currency)} of it is free for other things.",
                style = MaterialTheme.typography.bodySmall,
                color = if (over != null) colors.error else colors.onSecondaryContainer,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}
