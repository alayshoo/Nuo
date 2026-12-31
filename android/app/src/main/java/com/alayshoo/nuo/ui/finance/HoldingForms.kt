package com.alayshoo.nuo.ui.finance

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.width
import com.alayshoo.nuo.R
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.FlowKind
import com.alayshoo.nuo.finance.Goal
import com.alayshoo.nuo.finance.GoalSource
import com.alayshoo.nuo.finance.GoalMath
import com.alayshoo.nuo.finance.SourceSet
import java.math.BigDecimal
import java.math.RoundingMode
import com.alayshoo.nuo.finance.currencyName
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.finance.InstitutionType
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.finance.Money
import com.alayshoo.nuo.finance.currencySign
import com.alayshoo.nuo.finance.money
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.ui.theme.Series
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A form open over a page, saved as a code: "fi3" edits institution 3, "fi0"
 * makes one; "fp0.3" makes a product at institution 3, "fs0.5" a snapshot of
 * product 5.
 */
internal sealed interface Form {
    val code: String
    /** The row it edits; 0 makes a new one. */
    val id: Long

    data class Inst(override val id: Long) : Form { override val code = "fi$id" }
    data class Class(override val id: Long) : Form { override val code = "fc$id" }
    data class Prod(override val id: Long, val institutionId: Long = 0) : Form { override val code = "fp$id.$institutionId" }
    data class Snap(override val id: Long, val productId: Long = 0) : Form { override val code = "fs$id.$productId" }
    /** A category; a new one is a sub-category of [parentId], or top-level of [kind] when that is 0. */
    data class Cat(override val id: Long, val parentId: Long = 0, val kind: FlowKind = FlowKind.Expense) : Form {
        override val code = "${if (kind == FlowKind.Income) "fn" else "fk"}$id.$parentId"
    }
    /** A transaction; a new one goes in [productId] when it isn't 0. */
    data class Tx(override val id: Long, val productId: Long = 0) : Form { override val code = "ft$id.$productId" }
    data class Goal(override val id: Long) : Form { override val code = "fg$id" }
    /** What one product puts towards goal [goalId]; [id] is the product, and 0 picks one. */
    data class Source(val goalId: Long, override val id: Long) : Form { override val code = "fo$goalId.$id" }
    /** The main currency: there is always one, so it is never new. */
    data object Currency : Form { override val code = "fm1"; override val id = 1L }

    companion object {
        fun of(code: String): Form? {
            val (a, b) = code.drop(2).split('.').let { it[0].toLong() to (it.getOrNull(1)?.toLong() ?: 0) }
            return when (code.take(2)) {
                "fi" -> Inst(a)
                "fc" -> Class(a)
                "fp" -> Prod(a, b)
                "fs" -> Snap(a, b)
                "fk" -> Cat(a, b, FlowKind.Expense)
                "fn" -> Cat(a, b, FlowKind.Income)
                "ft" -> Tx(a, b)
                "fg" -> Goal(a)
                "fo" -> Source(a, b)
                "fm" -> Currency
                else -> null
            }
        }
    }
}

/**
 * The sheets for [code], sliding up from the bottom; null closes them. A form
 * can open another over itself ("fp0.3>fc0": a new class while making a
 * product), and closing that one goes back to the first as it was left.
 */
@Composable
internal fun HoldingForm(code: String?, ledger: Ledger, onCode: (String?) -> Unit) {
    // The page, and the form on it, are as they were on coming back from another tab.
    com.alayshoo.nuo.ui.components.LostIfClosed(code != null, "The form in Finance isn't saved.", lasting = "finance-form")
    val levels = code?.split('>').orEmpty()
    // What is open now, not when a layer was drawn: a save that answers late must not reopen what was closed meanwhile.
    val now by rememberUpdatedState(levels)
    BackHandler(enabled = levels.isNotEmpty()) { onCode(levels.dropLast(1).joinToString(">").ifEmpty { null }) }
    Box(Modifier.fillMaxSize()) {
        for (depth in 0 until MaxDepth) {
            val mine = levels.getOrNull(depth)
            FormLayer(
                mine?.let(Form::of), ledger,
                // Closes this layer, and what is over it, only while it is still the one open at this depth.
                onDismiss = { if (mine != null && now.getOrNull(depth) == mine) onCode(now.take(depth).joinToString(">").ifEmpty { null }) },
                onOpen = { child ->
                    if (depth + 1 < MaxDepth && now.getOrNull(depth) == mine) onCode((now.take(depth + 1) + child).joinToString(">"))
                },
            )
        }
    }
}

private const val MaxDepth = 2

@Composable
private fun FormLayer(form: Form?, ledger: Ledger, onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    val motion = MaterialTheme.motionScheme
    // What it last showed, so it slides away with its content rather than empty.
    var shown by remember { mutableStateOf(form) }
    if (form != null) shown = form
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(form != null, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            form != null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            val f = shown ?: return@AnimatedVisibility
            // A new form starts from its own row, not from what the last one held.
            key(f.code) {
                // The row as it was when the form opened: it stays an edit of that row while it slides away.
                val row = remember { f.row(ledger) }
                // Gone from under an open edit (deleted elsewhere, or here): close rather than turn into a new one.
                val gone = (f.id != 0L && f.row(ledger) == null) || !f.parentThere(ledger)
                LaunchedEffect(gone) { if (gone && form != null) onDismiss() }
                // An edit whose row was never there shows nothing: the effect above closes it.
                if (f.id == 0L || row != null) {
                    when (f) {
                        is Form.Inst -> InstitutionForm(ledger, row as Institution?, onDismiss)
                        is Form.Class -> AssetClassForm(ledger, row as AssetClass?, onDismiss)
                        is Form.Prod -> ProductForm(ledger, row as Product?, f.institutionId, onDismiss, onOpen)
                        is Form.Snap -> SnapshotForm(ledger, row as Snapshot?, f.productId, onDismiss)
                        is Form.Cat -> CategoryForm(ledger, row as Category?, f.parentId, f.kind, onDismiss)
                        is Form.Tx -> TransactionForm(ledger, row as Transaction?, f.productId, onDismiss, onOpen)
                        is Form.Goal -> GoalForm(ledger, row as Goal?, onDismiss)
                        is Form.Source -> SourceForm(ledger, f.goalId, row as GoalSource?, onDismiss)
                        is Form.Currency -> CurrencyForm(ledger, onDismiss)
                    }
                }
            }
        }
    }
}

/** A new row's parent (a snapshot's product, a product's institution) is still there. */
private fun Form.parentThere(ledger: Ledger): Boolean = when (this) {
    is Form.Snap -> id != 0L || ledger.products.any { it.id == productId }
    is Form.Prod -> id != 0L || ledger.institutions.any { it.id == institutionId }
    is Form.Cat -> id != 0L || parentId == 0L || ledger.categories.any { it.id == parentId }
    is Form.Source -> ledger.goal(goalId) != null
    else -> true
}

private fun Form.row(ledger: Ledger): Any? = when (this) {
    is Form.Inst -> ledger.institutions.firstOrNull { it.id == id }
    is Form.Class -> ledger.assetClasses.firstOrNull { it.id == id }
    is Form.Prod -> ledger.products.firstOrNull { it.id == id }
    is Form.Snap -> ledger.snapshots.firstOrNull { it.id == id }
    is Form.Cat -> ledger.categories.firstOrNull { it.id == id }
    is Form.Tx -> ledger.transactions.firstOrNull { it.id == id }
    is Form.Goal -> ledger.goal(id)
    is Form.Source -> ledger.goal(goalId)?.source(id)
    is Form.Currency -> ledger.currency
}

// The forms.

@Composable
private fun InstitutionForm(ledger: Ledger, old: Institution?, onDone: () -> Unit) {
    val session = LocalSession.current
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    var type by rememberSaveable { mutableStateOf(old?.type ?: InstitutionType.Bank) }
    var notes by rememberSaveable { mutableStateOf(old?.notes.orEmpty()) }
    val held = old?.let { o -> ledger.products.count { it.institutionId == o.id } } ?: 0
    Sheet(if (old == null) "New institution" else "Edit institution") {
        Label("Name")
        Field(name, { name = it }, "Like Millennium or Trade Republic", KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        Label("Type")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            InstitutionType.entries.forEach { t -> Chip(t.label, t == type) { type = t } }
        }
        Label("Notes")
        Field(notes, { notes = it }, "Anything worth remembering", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        Errors()
        SaveButton(old == null, ready = name.isNotBlank()) {
            session.saveInstitution(Institution(old?.id ?: 0, name.trim(), type, notes.trim())) { onDone() }
        }
        if (old != null) {
            if (held > 0) Note("To delete it, first move or delete the ${count(held, "product")} held here.")
            else DeleteButton("Delete institution", "Delete ${old.name}?") { session.deleteInstitution(old.id) { onDone() } }
        }
    }
}

@Composable
private fun AssetClassForm(ledger: Ledger, old: AssetClass?, onDone: () -> Unit) {
    val session = LocalSession.current
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    val unused = Series.entries.firstOrNull { s -> ledger.assetClasses.none { it.series == s } } ?: Series.Teal
    var series by rememberSaveable { mutableStateOf(old?.series ?: unused) }
    var liability by rememberSaveable { mutableStateOf(old?.isLiability ?: false) }
    val used = old?.let { o -> ledger.products.count { it.assetClassId == o.id } } ?: 0
    Sheet(if (old == null) "New asset class" else "Edit asset class") {
        Label("Name")
        Field(name, { name = it }, "Like Cash, ETFs or Mortgage", KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        Label("Colour")
        SeriesRow(series) { series = it }
        Label("Counts as")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("Something owned", !liability) { liability = false }
            Chip("Something owed", liability) { liability = true }
        }
        Errors()
        SaveButton(old == null, ready = name.isNotBlank()) {
            session.saveAssetClass(AssetClass(old?.id ?: 0, name.trim(), series, liability, old?.sortOrder ?: 0)) { onDone() }
        }
        if (old != null) {
            if (used > 0) Note("To delete it, first move the ${count(used, "product")} in it to another class.")
            else DeleteButton("Delete asset class", "Delete ${old.name}?") { session.deleteAssetClass(old.id) { onDone() } }
        }
    }
}

/** What each kind is called here: an expense is spending. */
internal val TxKind.shown: String get() = if (this == TxKind.Expense) "Spending" else label

/** Which way the money goes for a new transaction of this kind, until the user says otherwise. */
private val TxKind.out: Boolean get() = this == TxKind.Expense || this == TxKind.Fee || this == TxKind.Transfer

/**
 * A transaction, all of it: what it was, how much and which way, its kind,
 * its category (spending and income only), when, in which account, and who
 * with. A new one starts as spending, today, in [productId] or the account
 * used most.
 */
@Composable
private fun TransactionForm(ledger: Ledger, old: Transaction?, productId: Long, onDone: () -> Unit, onOpen: (String) -> Unit) {
    val session = LocalSession.current
    val colors = MaterialTheme.colorScheme
    val usual = remember {
        productId.takeIf { id -> ledger.products.any { it.id == id } }
            ?: ledger.transactions.groupingBy { it.productId }.eachCount()
                .filterKeys { id -> ledger.products.any { it.id == id && !it.archived } }
                .maxByOrNull { it.value }?.key
            ?: ledger.products.firstOrNull { !it.archived }?.id ?: 0L
    }
    var description by rememberSaveable { mutableStateOf(old?.description.orEmpty()) }
    var out by rememberSaveable { mutableStateOf(old?.let { it.amount.signum() < 0 } ?: true) }
    var value by rememberSaveable { mutableStateOf(old?.amount?.abs()?.let(::cents).orEmpty()) }
    var kind by rememberSaveable { mutableStateOf(old?.kind ?: TxKind.Expense) }
    // 0 is uncategorised.
    var category by rememberSaveable { mutableStateOf(old?.categoryId ?: 0L) }
    var date by rememberSaveable { mutableStateOf((old?.date ?: ledger.today).toString()) }
    var product by rememberSaveable { mutableStateOf(old?.productId ?: usual) }
    var counterparty by rememberSaveable { mutableStateOf(old?.counterparty.orEmpty()) }
    var quantity by rememberSaveable { mutableStateOf(old?.quantity?.let(::plain).orEmpty()) }
    // A category made from here ("New category") is the one meant: pick it once it lands. Only one the
    // user made: a category a refresh brings, or none at all if they backed out, picks nothing.
    var asked by rememberSaveable { mutableStateOf(false) }
    val made = session.createdCategory
    var before by rememberSaveable { mutableStateOf(made) }
    LaunchedEffect(made) {
        if (asked && made != null && made != before) { category = made; asked = false }
        before = made
    }
    val flow = when (kind) {
        TxKind.Expense -> FlowKind.Expense
        TxKind.Income -> FlowKind.Income
        else -> null
    }
    // Only a category of the kind it is now: another kind's, or one deleted meanwhile, goes.
    val fitting = category.takeIf { id -> flow != null && ledger.categories.any { it.id == id && it.kind == flow } }
    val account = ledger.products.firstOrNull { it.id == product }
    // Untouched, a prefilled figure is the stored one: "1234.567" must not be read back as thousands.
    val size = if (old != null && value == cents(old.amount.abs())) old.amount.abs() else number(value, money = true)?.abs()
    // A trade's units, or any the row already has (shares moved between accounts): shown, so never kept unseen.
    val showUnits = kind == TxKind.Trade || old?.quantity != null
    val units = when {
        !showUnits || quantity.isBlank() -> null
        old?.quantity != null && quantity == plain(old.quantity) -> old.quantity
        else -> number(quantity)
    }
    // An imported row may have no description; left as it was, it doesn't block a save.
    val described = description.isNotBlank() || (old != null && description == old.description)
    val ready = described && size != null && size.signum() != 0 && account != null &&
        (!showUnits || quantity.isBlank() || units != null)
    fun save() {
        val signed = if (out) size!!.negate() else size!!
        session.saveTransaction(
            Transaction(
                id = old?.id ?: 0, productId = product, date = LocalDate.parse(date), amount = signed,
                description = if (old != null && description == old.description) old.description else description.trim(),
                kind = kind, counterparty = if (old != null && counterparty == old.counterparty) old.counterparty else counterparty.trim(),
                categoryId = fitting, transferGroup = old?.transferGroup, quantity = units,
            ),
            was = old,
        ) { onDone() }
    }
    // Up top, in reach however far the sheet scrolls: picking a category doesn't save on its own.
    Sheet(if (old == null) "New transaction" else "Transaction", action = { ConfirmButton(old == null, ready, onClick = ::save) }) {
        Label("Description")
        Field(description, { description = it }, "Like Pingo Doce or Salary", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        Label("Amount" + if (account == null || account.currency == "EUR") "" else ", in ${account.currency}")
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("Money out", out) { out = true }
            Chip("Money in", !out) { out = false }
        }
        Spacer(Modifier.height(8.dp))
        Field(
            value, { v -> value = decimalInput(v, signed = false) }, "0.00", KeyboardOptions(keyboardType = KeyboardType.Decimal),
            prefix = currencySign(account?.currency ?: Money.main).trim(),
        )
        Label("Kind")
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TxKind.entries.forEach { k ->
                Chip(k.shown, k == kind) {
                    kind = k
                    // A new one follows its kind; an existing one keeps the direction it has.
                    if (old == null) out = k.out
                }
            }
        }
        if (flow != null) {
            Label("Category")
            CategoryPicker(ledger, flow, fitting ?: 0L) { category = it }
            Spacer(Modifier.height(6.dp))
            Chip("+ " + (if (flow == FlowKind.Income) "New income category" else "New spending category"), false) {
                asked = true
                onOpen(Form.Cat(0, kind = flow).code)
            }
        }
        Label("Date")
        DateField(date) { date = it }
        Label("Account")
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ledger.products.filter { !it.archived || it.id == product }.forEach { p ->
                val at = ledger.institutions.firstOrNull { it.id == p.institutionId }?.name
                Chip(if (at == null || at == p.name) p.name else "$at · ${p.name}", p.id == product) { product = p.id }
            }
        }
        if (showUnits) {
            Label("Units bought, or sold with a minus")
            Field(quantity, { v -> quantity = decimalInput(v) }, "Like 12.5 shares", KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
        Label("Who with")
        Field(counterparty, { counterparty = it }, "The shop, person or company, if you like", KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        old?.transferGroup?.let { group ->
            val other = ledger.transactions.firstOrNull { it.transferGroup == group && it.id != old.id }
            val there = other?.let { o -> ledger.products.firstOrNull { it.id == o.productId }?.name }
            Note(
                "This is one side of a ${if (old.kind == TxKind.Trade) "trade" else "transfer"}. " +
                    (if (there != null) "The other side, in $there, " else "The other side ") +
                    "doesn't change with it.",
            )
        }
        if (old != null) DeleteButton("Delete transaction", "Delete ${old.description}?") { session.deleteTransaction(old.id) { onDone() } }
    }
}

/** An amount with its cents: "42.10", not "42.1". */
private fun cents(d: java.math.BigDecimal): String = d.setScale(maxOf(2, d.stripTrailingZeros().scale()), java.math.RoundingMode.UNNECESSARY).toPlainString()

/**
 * The categories of one kind, each group in its colour as on the charts:
 * the top-level category itself, for what fits none of its sub-categories,
 * then those; and Uncategorised (0).
 */
@Composable
private fun CategoryPicker(ledger: Ledger, kind: FlowKind, picked: Long, onPick: (Long) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // One choice across every group: at most one is picked.
    Column(Modifier.selectableGroup()) {
        ledger.categories.filter { it.kind == kind && it.parentId == null }.forEachIndexed { i, top ->
            val hue = top.series.color
            Row(Modifier.padding(start = 4.dp, top = if (i == 0) 0.dp else 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(hue))
                Spacer(Modifier.width(8.dp))
                Text(top.name, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HueChip(if (ledger.categories.any { it.parentId == top.id }) "${top.name}, in general" else top.name, hue, picked == top.id) { onPick(top.id) }
                ledger.categories.filter { it.parentId == top.id }.forEach { s -> HueChip(s.name, hue, picked == s.id) { onPick(s.id) } }
            }
        }
        Spacer(Modifier.height(14.dp))
        HueChip("Uncategorised", colors.onSurfaceVariant, picked == 0L) { onPick(0L) }
    }
}

/** A date that opens a calendar when tapped. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateField(date: String, onDate: (String) -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    Text(
        DateLabel.format(LocalDate.parse(date)),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(onClickLabel = "Change the date") { picking = true }
            .padding(horizontal = 18.dp, vertical = 14.dp),
    )
    if (picking) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { onDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString()) }
                    picking = false
                }) { Text("Done") }
            },
            dismissButton = { TextButton(onClick = { picking = false }) { Text("Cancel") } },
        ) { DatePicker(state) }
    }
}

/**
 * A category to pick, tinted in its colour; picked, it fills with it. Text on
 * a filled chip is dark or white, whichever reads on that colour.
 */
@Composable
private fun HueChip(label: String, hue: Color, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (fill, ink) = remember(hue) { filled(hue) }
    Row(
        Modifier
            .clip(CircleShape)
            .background(if (selected) fill else hue.copy(alpha = 0.14f))
            .selectable(selected = selected, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) ink else colors.onSurface)
    }
}

/**
 * A filled chip's colour and the text on it: dark or white, whichever reads
 * better; where neither reaches 4.5:1, the colour is darkened under white.
 */
private fun filled(hue: Color): Pair<Color, Color> {
    val dark = Color(0xFF1A1C1C)
    fun contrast(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }
    if (contrast(hue, dark) >= 4.5f && contrast(hue, dark) >= contrast(hue, Color.White)) return hue to dark
    var fill = hue
    var step = 0
    while (contrast(fill, Color.White) < 4.5f && step < 10) {
        fill = androidx.compose.ui.graphics.lerp(hue, Color.Black, 0.06f * ++step)
    }
    return fill to Color.White
}

@Composable
private fun CategoryForm(ledger: Ledger, old: Category?, parentId: Long, kind: FlowKind, onDone: () -> Unit) {
    val session = LocalSession.current
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    // A sub-category: one being edited, or a new one under [parentId].
    var parent by rememberSaveable { mutableStateOf(old?.parentId ?: parentId.takeIf { it != 0L }) }
    val sub = parent != null
    val ownKind = old?.kind ?: ledger.categories.firstOrNull { it.id == parent }?.kind ?: kind
    val tops = ledger.categories.filter { it.parentId == null && it.kind == ownKind }
    val unused = Series.entries.firstOrNull { s -> tops.none { it.series == s } } ?: Series.Teal
    var series by rememberSaveable { mutableStateOf(old?.series ?: unused) }
    val under = ledger.categories.firstOrNull { it.id == parent }
    val title = when {
        old == null && sub -> "New sub-category"
        old == null -> "New category"
        sub -> "Edit sub-category"
        else -> "Edit category"
    }
    Sheet(title) {
        if (old == null && under != null) Note("Under ${under.name}, in its colour.")
        Label("Name")
        Field(name, { name = it }, if (sub) "Like Groceries or Fuel" else "Like Food or Transport", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        if (!sub) {
            Label("Colour")
            SeriesRow(series) { series = it }
        } else if (old != null) {
            // Moving it is a correction, so only an existing sub-category offers it.
            Label("Under")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                tops.forEach { t -> Chip(t.name, t.id == parent) { parent = t.id } }
            }
        }
        Errors()
        SaveButton(old == null, ready = name.isNotBlank() && (!sub || under != null)) {
            session.saveCategory(Category(old?.id ?: 0, name.trim(), ownKind, under?.series ?: series, parent)) { onDone() }
        }
        if (old != null) {
            val subs = ledger.subcategories(old.id).size
            val used = ledger.transactions.count { it.categoryId == old.id }
            val oldParent = ledger.categories.firstOrNull { it.id == old.parentId }
            val its = if (used == 1) "its one transaction" else "its $used transactions"
            when {
                subs > 0 -> Note("To delete it, first delete its ${if (subs == 1) "sub-category" else "$subs sub-categories"}.")
                used > 0 && oldParent != null -> Note("If you delete it, $its ${if (used == 1) "moves" else "move"} to ${oldParent.name}.")
                used > 0 -> Note("If you delete it, $its ${if (used == 1) "becomes" else "become"} uncategorised.")
            }
            if (subs == 0) DeleteButton(if (sub) "Delete sub-category" else "Delete category", "Delete ${old.name}?") { session.deleteCategory(old.id) { onDone() } }
        }
    }
}

@Composable
private fun ProductForm(ledger: Ledger, old: Product?, institutionId: Long, onDone: () -> Unit, onForm: (String) -> Unit) {
    val session = LocalSession.current
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    var inst by rememberSaveable { mutableStateOf(old?.institutionId ?: institutionId) }
    var cls by rememberSaveable { mutableStateOf(old?.assetClassId ?: ledger.assetClasses.minByOrNull { it.sortOrder }?.id ?: 0L) }
    var currency by rememberSaveable { mutableStateOf(old?.currency ?: "EUR") }
    var identifier by rememberSaveable { mutableStateOf(old?.identifier.orEmpty()) }
    var archived by rememberSaveable { mutableStateOf(old?.archived ?: false) }
    // A class made from here ("New class") is the one meant: pick it once it lands, and only that one.
    var known by rememberSaveable { mutableStateOf<List<Long>?>(null) }
    LaunchedEffect(ledger.assetClasses) {
        val waited = known ?: return@LaunchedEffect
        ledger.assetClasses.filter { it.id !in waited }.maxByOrNull { it.id }?.let { cls = it.id; known = null }
    }
    val ready = name.isNotBlank() && currency.length == 3 &&
        ledger.institutions.any { it.id == inst } && ledger.assetClasses.any { it.id == cls }
    Sheet(if (old == null) "New product" else "Edit product") {
        Label("Name")
        Field(name, { name = it }, "Like Current account or VWCE", KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        // Moving it to another institution is a correction, so only an existing product offers it.
        if (old != null) {
            Label("Held at")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ledger.institutions.forEach { i -> Chip(i.name, i.id == inst) { inst = i.id } }
            }
        }
        Label("Asset class")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ledger.assetClasses.sortedBy { it.sortOrder }.forEach { c -> Chip(c.name, c.id == cls) { cls = c.id } }
            Chip("New class", false) {
                known = ledger.assetClasses.map { it.id }
                onForm(Form.Class(0).code)
            }
        }
        Label("Currency")
        Field(currency, { v -> currency = v.filter { it.isLetter() }.take(3).uppercase() }, "EUR", KeyboardOptions(capitalization = KeyboardCapitalization.Characters))
        Label("Identifier")
        Field(identifier, { identifier = it }, "IBAN ending, ISIN or ticker", KeyboardOptions())
        if (old != null) {
            Label("Status")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("Active", !archived) { archived = false }
                Chip("Archived", archived) { archived = true }
            }
        }
        Errors()
        SaveButton(old == null, ready) {
            session.saveProduct(
                Product(old?.id ?: 0, inst, cls, name.trim(), currency, identifier.trim(), archived),
            ) { onDone() }
        }
        if (old != null) {
            val snaps = ledger.snapshots.count { it.productId == old.id }
            val txs = ledger.transactions.count { it.productId == old.id }
            val history = listOfNotNull(
                if (snaps > 0) count(snaps, "snapshot") else null,
                if (txs > 0) count(txs, "transaction") else null,
            )
            if (history.isNotEmpty()) Note("Deleting it deletes its ${history.joinToString(" and ")} too. Archiving keeps them.")
            DeleteButton("Delete product", "Delete ${old.name}${if (history.isEmpty()) "" else " and its history"}?") {
                session.deleteProduct(old.id) { onDone() }
            }
        }
    }
}

private val DateLabel = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SnapshotForm(ledger: Ledger, old: Snapshot?, productId: Long, onDone: () -> Unit) {
    val session = LocalSession.current
    val product = ledger.products.firstOrNull { it.id == (old?.productId ?: productId) } ?: return
    val owed = ledger.assetClasses.firstOrNull { it.id == product.assetClassId }?.isLiability == true
    var date by rememberSaveable { mutableStateOf((old?.date ?: ledger.today).toString()) }
    var value by rememberSaveable { mutableStateOf(old?.value?.let(::plain).orEmpty()) }
    var quantity by rememberSaveable { mutableStateOf(old?.quantity?.let(::plain).orEmpty()) }
    var note by rememberSaveable { mutableStateOf(old?.note.orEmpty()) }
    // Untouched, a prefilled figure is the stored one: "1234.567" must not be read back as thousands.
    val amount = if (old != null && value == plain(old.value)) old.value else number(value, money = true)
    val units = when {
        quantity.isBlank() -> null
        old?.quantity != null && quantity == plain(old.quantity) -> old.quantity
        else -> number(quantity)
    }
    val ready = amount != null && (quantity.isBlank() || units != null)
    Sheet(if (old == null) "New snapshot" else "Edit snapshot") {
        Text(product.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp))
        Label("Date")
        DateField(date) { date = it }
        // What is owed reads as on the statement, a positive amount; a card in credit can go below zero.
        Label((if (owed) "Owed on that date" else "Value on that date") + if (product.currency == ledger.currency) "" else ", in ${product.currency}")
        Field(
            value, { v -> value = decimalInput(v) }, "0.00", KeyboardOptions(keyboardType = KeyboardType.Decimal),
            prefix = currencySign(product.currency).trim(),
        )
        Label("Units held, if it has any")
        Field(quantity, { v -> quantity = decimalInput(v, signed = false) }, "Like 12.5 shares", KeyboardOptions(keyboardType = KeyboardType.Decimal))
        Label("Note")
        Field(note, { note = it }, "Where the figure came from", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        Errors()
        SaveButton(old == null, ready) {
            session.saveSnapshot(
                Snapshot(product.id, LocalDate.parse(date), amount!!, units, id = old?.id ?: 0, note = note.trim()),
            ) { onDone() }
        }
        if (old != null) DeleteButton("Delete snapshot", "Delete the snapshot of ${DateLabel.format(old.date)}?") { session.deleteSnapshot(old.id) { onDone() } }
    }
}

/**
 * What a typed amount means, or null if it isn't one. A separator used more
 * than once, or before the last one of the other kind, groups thousands:
 * "1.250,50" and "1,250.50" are both 1250.5. A lone separator is the decimal
 * point, except in [money] when exactly three digits follow it: amounts carry
 * cents, so "1,250" and "1.250" are 1250, as the app itself writes them.
 */
internal fun number(text: String, money: Boolean = false): java.math.BigDecimal? {
    val t = text.trim()
    if (t.isEmpty() || t.any { !it.isDigit() && it != '.' && it != ',' && it != '-' }) return null
    val seps = t.filter { it == '.' || it == ',' }
    val normal = when {
        seps.isEmpty() -> t
        // Two kinds: the last is the point, the rest group thousands.
        seps.toSet().size == 2 -> {
            val point = maxOf(t.lastIndexOf('.'), t.lastIndexOf(','))
            val whole = t.substring(0, point)
            if (whole.any { it == t[point] }) return null
            // The groups before the point are thousands: three digits each after the first.
            if (whole.trimStart('-').split('.', ',').drop(1).any { it.length != 3 }) return null
            t.substring(0, point).filter { it.isDigit() || it == '-' } + "." + t.substring(point + 1)
        }
        // One kind, more than once: thousands only, every group three digits.
        seps.length > 1 -> {
            val groups = t.split(seps[0])
            if (groups.drop(1).any { it.length != 3 }) return null
            groups.joinToString("")
        }
        money && groupsThousands(t, seps[0]) -> t.replace(seps, "")
        else -> t.replace(',', '.')
    }
    return normal.toBigDecimalOrNull()
}

/** "1,250" but not "0,125" or "12,50": three digits after a separator, a whole number before it. */
private fun groupsThousands(t: String, sep: Char): Boolean {
    val whole = t.substringBefore(sep).trimStart('-')
    return t.substringAfter(sep).length == 3 && whole.isNotEmpty() && whole != "0"
}

/** Keeps only what a decimal can hold: digits, separators, and a leading minus where [signed]. */
private fun decimalInput(v: String, signed: Boolean = true): String {
    val kept = v.filter { it.isDigit() || it == '.' || it == ',' }
    return if (signed && v.trimStart().startsWith('-')) "-$kept" else kept
}

// Goals.

/** A goal's name, price, currency and colour. A new one opens on its own page, to add what feeds it. */
@Composable
private fun GoalForm(ledger: Ledger, old: Goal?, onDone: () -> Unit) {
    val session = LocalSession.current
    val openGoal = LocalOpenGoal.current
    var name by rememberSaveable { mutableStateOf(old?.name.orEmpty()) }
    var price by rememberSaveable { mutableStateOf(old?.target?.let(::plain).orEmpty()) }
    var currency by rememberSaveable { mutableStateOf(old?.currency ?: ledger.currency) }
    val unused = Series.entries.firstOrNull { s -> ledger.goals.none { it.series == s } } ?: Series.Teal
    var series by rememberSaveable { mutableStateOf(old?.series ?: unused) }
    // Untouched, the stored price: as text, its third decimal would read as thousands.
    val target = if (old != null && price == plain(old.target)) old.target else typedOf(price)
    val ready = name.isNotBlank() && target != null &&
        (old == null || name.trim() != old.name || target.compareTo(old.target) != 0 || currency != old.currency || series != old.series)
    fun save() {
        if (old == null) session.createGoal(name.trim(), target!!, currency, series) { g -> onDone(); openGoal?.invoke(g.id) }
        else session.updateGoal(old.copy(name = name.trim(), target = target!!, currency = currency, series = series), was = old, onDone)
    }
    Sheet(if (old == null) "New goal" else "Edit goal", action = { ConfirmButton(old == null, ready, onClick = ::save) }) {
        Label("What it's for")
        Field(name, { name = it }, "Like a new bike", KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        Label("Price")
        Field(price, { v -> price = decimalInput(v, signed = false) }, "0", KeyboardOptions(keyboardType = KeyboardType.Decimal), prefix = currencySign(currency).trim())
        // The main currency, the goal's own, and those its accounts could be in: anything with a rate.
        val choices = (listOf(ledger.currency, currency) + ledger.products.filter { !it.archived }.map { it.currency })
            .distinct().filter { ledger.fx.canConvert(it) || it == currency }
        if (choices.size > 1) {
            Label("Currency")
            FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                choices.forEach { c -> Chip(currencyName(c), c == currency) { currency = c } }
            }
        }
        Label("Colour")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { SeriesRow(series) { series = it } }
        }
        if (old != null) {
            Note("Deleting a goal leaves its accounts as they are: only what was set aside for it goes.")
            DeleteButton("Delete goal", "Delete ${old.name}?") { session.deleteGoal(old.id, onDone) }
        }
    }
}

/**
 * Accounts towards a goal. A new one starts by picking accounts, by
 * institution and kind, then sets how much of each; one already feeding the
 * goal opens straight on its amount.
 */
@Composable
private fun SourceForm(ledger: Ledger, goalId: Long, old: GoalSource?, onDone: () -> Unit) {
    val goal = ledger.goal(goalId) ?: return
    if (old != null) return SourceAmount(ledger, goal, old.productId, old, onBack = null, onDone = onDone)
    // Saved as ids joined by commas, so a rotation keeps the pick.
    var pickedCode by rememberSaveable { mutableStateOf("") }
    var step by rememberSaveable { mutableStateOf(0) }
    val picked = pickedCode.split(',').mapNotNull { it.toLongOrNull() }.filter { id -> ledger.products.any { it.id == id } }
    when {
        step == 0 || picked.isEmpty() -> SourcePicker(ledger, goal, picked, { pickedCode = it.joinToString(",") }) { step = 1 }
        picked.size == 1 -> SourceAmount(ledger, goal, picked[0], null, onBack = { step = 0 }, onDone = onDone)
        else -> SourcesAmounts(ledger, goal, picked, onBack = { step = 0 }, onDone = onDone)
    }
}

/** What an account holds today (its latest snapshot and the transactions since), and what other goals than [goalId] already take from it. */
internal class Room(ledger: Ledger, goalId: Long, productId: Long) {
    val held = ledger.holds(productId)
    private val price = GoalMath.unitPrice(ledger, productId)

    /** What [source] is worth before rounding to the cent: its units at today's price, or its amount. */
    fun exact(source: GoalSource): BigDecimal = source.units?.let { u -> price?.let { u.multiply(it) } } ?: source.amount

    /**
     * What the other goals take, before rounding: units split between goals
     * add up to what the account holds, rounded once, as the server counts them.
     */
    val elsewhere: BigDecimal = ledger.goals.filter { it.id != goalId }.mapNotNull { it.source(productId)?.let(::exact) }
        .fold(BigDecimal.ZERO, BigDecimal::add)
    /** What's left for this goal; null with no snapshot, and never below 0. */
    val free: BigDecimal? = held?.value?.minus(elsewhere)?.max(BigDecimal.ZERO)

    /**
     * How far asking [exact] of this account (its worth before rounding) goes
     * past what it holds, counting the other goals and rounding once; null
     * when it fits. A sale since can leave goals asking too much: it still
     * says by how much, so the form can warn.
     */
    fun over(exact: BigDecimal): BigDecimal? =
        held?.let { ((exact + elsewhere).setScale(2, RoundingMode.HALF_UP) - it.value).takeIf { o -> o.signum() > 0 } }

    /**
     * Whether asking [exact] where this goal took [old] (both before
     * rounding) is refused, as the server refuses it: it raises what goals
     * take from the account past what it holds. Lowering is fine, even while
     * still over; so is anything against an account nothing values.
     */
    fun refuses(exact: BigDecimal, old: BigDecimal?): Boolean =
        exact > (old ?: BigDecimal.ZERO) && over(exact) != null
}

/**
 * How an account's share can be counted in units (shares, fund units) at its
 * latest price, as the server prices them. Null [price] when nothing prices
 * its units: then it can only be an amount.
 */
internal class Pricing(ledger: Ledger, productId: Long) {
    val price: BigDecimal? = GoalMath.unitPrice(ledger, productId)?.takeIf { it.signum() > 0 }
    /** Decimals its units come in: whole ones, unless a snapshot or a trade holds a fraction. */
    val scale: Int = (ledger.snapshots.filter { it.productId == productId }.mapNotNull { it.quantity } +
        ledger.transactions.filter { it.productId == productId }.mapNotNull { it.quantity })
        .maxOfOrNull { it.stripTrailingZeros().scale().coerceIn(0, 6) } ?: 0
    fun units(amount: BigDecimal, rounding: RoundingMode = RoundingMode.DOWN): BigDecimal =
        amount.divide(price!!, scale, rounding).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
    fun worth(units: BigDecimal): BigDecimal = GoalMath.worth(units, price!!)
    /**
     * All the units [room] has free: the most whose worth, with the other
     * goals', rounds to no more than the account holds. Units split between
     * goals each come to a fraction of a cent more than their share, so they
     * are counted before rounding, as the server does.
     */
    fun unitsIn(room: Room): BigDecimal {
        val free = room.free?.takeIf { it.signum() > 0 } ?: return BigDecimal.ZERO
        val step = BigDecimal.ONE.movePointLeft(scale)
        // Within half a cent of what's free: at most a step or two too many.
        var u = units(free + BigDecimal("0.005"))
        repeat(2) { if (u.signum() > 0 && room.over(u.multiply(price!!)) != null) u -= step }
        if (u.signum() > 0 && room.over(u.multiply(price!!)) != null) u = units(free)
        return u.max(BigDecimal.ZERO).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
    }
    /**
     * Units enough for [needs], rounded up, when [room] has them free; else
     * all the units it has free: never more than the form allows.
     */
    fun unitsFor(needs: BigDecimal, room: Room): BigDecimal =
        unitsIn(room).let { all -> units(needs, RoundingMode.UP).takeIf { it <= all } ?: all }
}

/** One account's share as typed: units or an amount, and what it comes to in the account's currency. */
private class Share(typed: BigDecimal?, inUnits: Boolean, pricing: Pricing) {
    val units: BigDecimal? = if (inUnits && pricing.price != null) typed else null
    val amount: BigDecimal? = if (units != null) pricing.worth(units) else if (inUnits) null else typed
    /** [amount] before rounding to the cent, to check against what the account holds. */
    val exact: BigDecimal? = if (units != null) units.multiply(pricing.price!!) else amount
}

/** A share or a goal's price as typed, read like any other: money, or a number of [units]. */
internal fun typedOf(value: String, units: Boolean = false) = number(value, money = !units)?.takeIf { it.signum() > 0 }

/** "12 units", "1 unit", "0.5 units". */
internal fun unitsText(u: BigDecimal) = plain(u) + if (u.compareTo(BigDecimal.ONE) == 0) " unit" else " units"

/** The typed value moved to the other way of counting: an amount to units at today's price, or back. */
private fun switched(typed: BigDecimal?, toUnits: Boolean, pricing: Pricing): String {
    if (typed == null) return ""
    return if (toUnits) plain(pricing.units(typed)) else plain(pricing.worth(typed))
}

/**
 * A round step for a bar spanning [span]: the power of ten that splits it
 * into 20 to 200 steps (€10 on a €1,500 account, €1,000 on €40,000), never
 * finer than [finest].
 */
internal fun roundStep(span: Double, finest: BigDecimal): BigDecimal {
    if (span <= 0 || span.isNaN() || span.isInfinite()) return finest
    val exp = kotlin.math.floor(kotlin.math.log10(span / 20)).toInt()
    return BigDecimal.ONE.scaleByPowerOfTen(exp).max(finest)
}

/**
 * How much of one account goes towards a goal, in the account's currency, or
 * as a number of its units whose worth floats with the price. It shows what
 * the account holds and what other goals already take from it, and refuses
 * more than it holds; a share already over (the account fell since) can be
 * lowered, and warns until it fits.
 */
@Composable
private fun SourceAmount(ledger: Ledger, goal: Goal, productId: Long, old: GoalSource?, onBack: (() -> Unit)?, onDone: () -> Unit) {
    val session = LocalSession.current
    val colors = MaterialTheme.colorScheme
    val goalId = goal.id
    val pricing = remember(ledger, productId) { Pricing(ledger, productId) }
    // Units only make sense while something prices them; without a price the source is edited as its amount.
    val startInUnits = old?.units != null && pricing.price != null
    var value by rememberSaveable { mutableStateOf((if (startInUnits) old?.units else old?.amount)?.let(::plain).orEmpty()) }
    var unitsChosen by rememberSaveable { mutableStateOf(startInUnits) }
    // If the price goes away while the sheet is open, it falls back to the amount.
    val inUnits = unitsChosen && pricing.price != null
    val product = ledger.products.firstOrNull { it.id == productId } ?: return
    fun typed() = if (!inUnits && old != null && value == plain(old.amount)) old.amount else typedOf(value, inUnits)
    val share = Share(typed(), inUnits, pricing)
    val amount = share.amount?.takeIf { it.signum() > 0 }
    val changed = when {
        old == null -> true
        share.units != null -> old.units == null || share.units.compareTo(old.units) != 0
        // Back from units to an amount; units that nothing prices are edited as their amount, so only a new amount counts.
        old.units != null && pricing.price != null -> true
        else -> amount?.compareTo(old.amount) != 0
    }
    // What it holds today, and what the other goals take.
    val room = remember(ledger, productId) { Room(ledger, goalId, productId) }
    val held = room.held
    val elsewhere = room.elsewhere
    val free = room.free?.takeIf { it.signum() > 0 }
    val exact = share.exact?.takeIf { amount != null }
    val over = exact?.let(room::over)
    // More than it holds can't be asked; an amount already over (a sale since) can only come down.
    val refused = exact != null && room.refuses(exact, old?.let(room::exact))
    val ready = amount != null && changed && !refused
    val c = product.currency
    fun save() = session.setGoalSources(goalId, listOf(SourceSet(productId, amount!!, share.units)), onDone)
    Sheet(if (old == null) "Add to ${goal.name}" else product.name, maxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.86f).dp, action = { ConfirmButton(old == null, ready, onClick = ::save) }) {
        PickedFrom(
            if (old == null) product.name else "Towards ${goal.name}",
            listOfNotNull(ledger.institutions.firstOrNull { it.id == product.institutionId }?.name?.let { "at $it" }, ledger.assetClasses.firstOrNull { it.id == product.assetClassId }?.name).joinToString(" · "),
            onBack,
        )
        // What the goal still needs, in the account's currency: the fill chip and the bar catch there.
        val needs = (goal.target - goal.saved + (old?.inGoalCurrency ?: BigDecimal.ZERO)).takeIf { it.signum() > 0 }
            ?.let { ledger.fx.convert(it, goal.currency, c, rounding = RoundingMode.UP) }
        if (pricing.price != null) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Chip("An amount", !inUnits) { if (inUnits) { value = switched(typed(), false, pricing); unitsChosen = false } }
                Chip("A number of units", inUnits) { if (!inUnits) { value = switched(typed(), true, pricing); unitsChosen = true } }
            }
        }
        Label(
            if (inUnits) "How many units are for this goal"
            else "How much of it is for this goal" + if (c != ledger.currency) ", in $c" else "",
        )
        if (inUnits) Field(value, { v -> value = decimalInput(v, signed = false) }, "0", KeyboardOptions(keyboardType = KeyboardType.Decimal), suffix = "units")
        else Field(value, { v -> value = decimalInput(v, signed = false) }, "0", KeyboardOptions(keyboardType = KeyboardType.Decimal), prefix = currencySign(c).trim())
        if (inUnits && pricing.price != null) {
            Note(
                (if (amount != null) "Worth ${money(amount.toDouble(), currency = c)} now, at ${money(pricing.price.toDouble(), withCents = true, currency = c)} each. "
                else "${money(pricing.price.toDouble(), withCents = true, currency = c)} each now. ") +
                    "What they count for moves with the price.",
            )
        } else if (amount != null && c != goal.currency) ledger.fx.convert(amount, c, goal.currency)?.let {
            // In the goal's own currency too, when that differs.
            Note("About ${money(it.toDouble(), currency = goal.currency)} towards the goal, at today's rate.")
        }
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (held == null) {
                Text("No snapshot yet, so there's nothing to check this against.", style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer)
            } else if (held.value.signum() <= 0) {
                Fact("Holds", money(held.value.toDouble(), currency = c) + " on ${shortDate(held.date)}")
                Text("Nothing in it to set aside.", style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer)
            } else {
                Fact("Holds", money(held.value.toDouble(), currency = c) + " on ${shortDate(held.date)}")
                Spacer(Modifier.height(10.dp))
                ShareBar(room, pricing, inUnits, share, c, free, needs) { value = it }
                Spacer(Modifier.height(10.dp))
                val mine = amount ?: BigDecimal.ZERO
                val left = (held.value - elsewhere - mine).max(BigDecimal.ZERO)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Key(MineColor, "This goal", money(mine.toDouble(), currency = c))
                    Key(FreeColor, "Free", money(left.toDouble(), currency = c))
                    if (elsewhere.signum() > 0) Key(OtherColor, "Other goals", money(elsewhere.toDouble(), currency = c))
                    if (over != null) Key(colors.error, "Short", money(over.toDouble(), currency = c))
                }
            }
        }
        // What's free, but never past what the goal still needs: the rest stays free for other goals.
        val fill = when {
            free == null || free.signum() <= 0 -> null
            needs != null && needs < free -> (if (inUnits && pricing.price != null) plain(pricing.unitsFor(needs, room)) else plain(needs)) to "Use the ${money(needs.toDouble(), currency = c)} it still needs"
            else -> (if (inUnits && pricing.price != null) plain(pricing.unitsIn(room)) else plain(free.setScale(2, RoundingMode.DOWN))) to "Use all that's free"
        }
        if (fill != null && typed()?.compareTo(BigDecimal(fill.first)) != 0) {
            Spacer(Modifier.height(10.dp))
            Row { Chip(fill.second, false) { value = fill.first } }
        }
        if (over != null) {
            Text(
                if (refused) "That's ${money(over.toDouble(), currency = c)} more than ${product.name} holds, counting the other goals. At most ${money((room.free ?: BigDecimal.ZERO).toDouble(), currency = c)} can go to this goal."
                else "${product.name} holds less than its goals ask since it changed: still ${money(over.toDouble(), currency = c)} too much. Lower this or another goal's share.",
                style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp),
            )
        }
        if (old != null) DeleteButton("Take it off this goal", "Stop counting ${product.name} towards ${goal.name}?") {
            session.setGoalSource(goalId, old.productId, BigDecimal.ZERO, onDone)
        }
    }
}

private val MineColor @Composable get() = com.alayshoo.nuo.ui.theme.Series.Teal.color
private val FreeColor @Composable get() = com.alayshoo.nuo.ui.theme.Series.Jade.color.copy(alpha = 0.55f)
private val OtherColor @Composable get() = com.alayshoo.nuo.ui.theme.Series.Saffron.color.copy(alpha = 0.7f)

/**
 * The commit bar for one account, in money or in its units. It catches on
 * what's free and on what the goal still needs ([needs], in the account's
 * currency), and otherwise moves in round steps for its size.
 */
@Composable
private fun ShareBar(room: Room, pricing: Pricing, inUnits: Boolean, share: Share, currency: String, free: BigDecimal?, needs: BigDecimal?, height: androidx.compose.ui.unit.Dp = 48.dp, onValue: (String) -> Unit) {
    val held = room.held?.value?.takeIf { it.signum() > 0 } ?: return
    val price = pricing.price
    if (inUnits && price != null) {
        val total = held.divide(price, java.math.MathContext.DECIMAL64)
        CommitBar(
            total = total,
            elsewhere = room.elsewhere.divide(price, java.math.MathContext.DECIMAL64),
            amount = share.units ?: BigDecimal.ZERO,
            step = roundStep(total.toDouble(), BigDecimal.ONE.scaleByPowerOfTen(-pricing.scale)),
            // Only what can be saved: what the goal needs, as far as there's room for it.
            snaps = listOfNotNull(free?.let { pricing.unitsIn(room) }, free?.let { needs?.let { n -> pricing.unitsFor(n, room) } }),
            describe = { unitsText(it) },
            height = height,
            onAmount = { onValue(plain(it)) },
        )
    } else {
        CommitBar(
            total = held,
            elsewhere = room.elsewhere,
            amount = share.amount ?: BigDecimal.ZERO,
            step = roundStep(held.toDouble(), BigDecimal("0.01")),
            snaps = listOfNotNull(free?.setScale(2, RoundingMode.DOWN), needs?.takeIf { free != null && it <= free }),
            describe = { money(it.toDouble(), currency = currency) },
            height = height,
            onAmount = { onValue(plain(it)) },
        )
    }
}

/** Where the amount is for, with a way back to the picker when there is one. */
@Composable
private fun PickedFrom(title: String, subtitle: String, onBack: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        if (onBack != null) {
            Text(
                "Change", style = MaterialTheme.typography.labelLarge, color = colors.primary,
                modifier = Modifier.clip(CircleShape).clickable(onClick = onBack).padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

/** Picked, not, or some of what's under it. */
private enum class Picked { None, Some, All }

private fun pickedOf(ids: List<Long>, picked: Set<Long>): Picked = when (ids.count { it in picked }) {
    0 -> Picked.None
    ids.size -> Picked.All
    else -> Picked.Some
}

/** A checkbox that can also be partly ticked, for a group. */
@Composable
private fun TriCheck(state: Picked, size: androidx.compose.ui.unit.Dp = 24.dp) {
    val colors = MaterialTheme.colorScheme
    val on = state != Picked.None
    Box(
        Modifier.size(size).clip(RoundedCornerShape(7.dp))
            .background(if (on) colors.primary else Color.Transparent)
            .then(if (on) Modifier else Modifier.border(2.dp, colors.outline, RoundedCornerShape(7.dp))),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(painterResource(if (state == Picked.All) R.drawable.ic_check else R.drawable.ic_minus), null, tint = colors.onPrimary, modifier = Modifier.size(size * 0.7f))
    }
}

/**
 * The accounts a goal can come from, by institution: each a card that opens
 * to its accounts by kind, with a box to take all of an institution, all of
 * a kind there, or one account at a time.
 */
@Composable
private fun SourcePicker(ledger: Ledger, goal: Goal, picked: List<Long>, onPicked: (List<Long>) -> Unit, onNext: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val owed = ledger.assetClasses.filter { it.isLiability }.map { it.id }.toSet()
    // Any open account that isn't a debt and doesn't feed this goal yet.
    val open = ledger.products.filter { !it.archived && it.assetClassId !in owed && goal.source(it.id) == null }
    val pickedSet = picked.toSet()
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim()
    fun Product.matches(): Boolean = q.isEmpty() || name.contains(q, true) || identifier.contains(q, true) ||
        ledger.institutions.firstOrNull { it.id == institutionId }?.name?.contains(q, true) == true ||
        ledger.assetClasses.firstOrNull { it.id == assetClassId }?.name?.contains(q, true) == true
    val groups = ledger.institutions.mapNotNull { i -> open.filter { it.institutionId == i.id && it.matches() }.takeIf { it.isNotEmpty() }?.let { i to it } }
    // A short list opens every card; a long one starts closed, so the institutions fit on screen.
    var openCode by rememberSaveable { mutableStateOf(if (open.size <= 8) groups.joinToString(",") { it.first.id.toString() } else "") }
    val opened = openCode.split(',').mapNotNull { it.toLongOrNull() }.toSet()
    fun toggle(ids: List<Long>) {
        onPicked(if (ids.all { it in pickedSet }) picked.filter { it !in ids } else picked + ids.filter { it !in pickedSet })
    }
    val rooms = remember(ledger, goal.id) { open.associate { it.id to Room(ledger, goal.id, it.id) } }
    // Taller than other sheets: it's a list to look through.
    val tall = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.86f).dp
    Sheet("Add to ${goal.name}", maxHeight = tall, action = { ConfirmButton(true, picked.isNotEmpty(), label = if (picked.isEmpty()) "Next" else "Next · ${picked.size}", onClick = onNext) }) {
        Text(
            "Pick the accounts it comes from. You'll set how much of each next.",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 12.dp),
        )
        if (open.isEmpty()) {
            Text(
                "Every account already feeds this goal, or there are none to use yet. Debts can't feed goals.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp),
            )
        }
        if (open.size > 8) {
            SearchField(query, { query = it }, "Search accounts, tickers or kinds")
            Spacer(Modifier.height(12.dp))
        }
        if (open.isNotEmpty() && groups.isEmpty()) {
            Text("Nothing matches \"$q\".", style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            groups.forEach { (inst, products) ->
                val ids = products.map { it.id }
                val isOpen = q.isNotEmpty() || inst.id in opened
                val freeMain = products.mapNotNull { p -> rooms[p.id]?.free?.let { ledger.fx.convert(it, p.currency, ledger.currency) } }
                    .fold(java.math.BigDecimal.ZERO, java.math.BigDecimal::add)
                val count = ids.count { it in pickedSet }
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(colors.surfaceContainerHigh).testTag("pick-inst-${inst.id}"),
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(onClickLabel = if (isOpen) "Close" else "Open") { openCode = (if (inst.id in opened) opened - inst.id else opened + inst.id).joinToString(",") }
                            .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Monogram(inst.name, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(inst.name, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                            Text(
                                (if (products.size == 1) "1 account" else "${products.size} accounts") + (if (freeMain.signum() > 0) " · ${money(freeMain.toDouble())} free" else " · nothing free") + if (count > 0) " · $count picked" else "",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                            )
                        }
                        Icon(
                            painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = if (isOpen) 90f else 0f },
                        )
                        Box(
                            Modifier.clip(CircleShape)
                                .toggleable(value = count == ids.size, role = androidx.compose.ui.semantics.Role.Checkbox) { toggle(ids) }
                                .semantics { contentDescription = "All at ${inst.name}" }
                                .padding(10.dp),
                        ) { TriCheck(pickedOf(ids, pickedSet)) }
                    }
                    androidx.compose.animation.AnimatedVisibility(isOpen) {
                        Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
                            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(1.dp).background(colors.outlineVariant.copy(alpha = 0.5f)))
                            val kinds = ledger.assetClasses.mapNotNull { k -> products.filter { it.assetClassId == k.id }.takeIf { it.isNotEmpty() }?.let { k to it } }
                            kinds.forEachIndexed { i, (kind, items) ->
                                val kindIds = items.map { it.id }
                                // A kind with more than one account can be taken whole.
                                if (kinds.size > 1 || items.size > 1) Row(
                                    Modifier.fillMaxWidth()
                                        .then(if (items.size > 1) Modifier.toggleable(value = kindIds.all { it in pickedSet }, role = androidx.compose.ui.semantics.Role.Checkbox) { toggle(kindIds) } else Modifier)
                                        .padding(start = 14.dp, end = 18.dp, top = if (i == 0) 12.dp else 16.dp, bottom = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(kind.series.color))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "${kind.name} · ${items.size}", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (items.size > 1) {
                                        Text(if (kindIds.all { it in pickedSet }) "All picked" else "Pick all", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                                        Spacer(Modifier.width(10.dp))
                                        TriCheck(pickedOf(kindIds, pickedSet), 20.dp)
                                    }
                                }
                                items.forEach { p ->
                                    val room = rooms[p.id]
                                    val free = room?.free
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .toggleable(value = p.id in pickedSet, role = androidx.compose.ui.semantics.Role.Checkbox) { toggle(listOf(p.id)) }
                                            .padding(start = 14.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(p.name, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                            Text(
                                                when {
                                                    room?.held == null -> "No snapshot yet"
                                                    free == null || free.signum() == 0 -> "Nothing free"
                                                    room.elsewhere.signum() > 0 -> "${money(free.toDouble(), currency = p.currency)} free of ${money(room.held.value.toDouble(), currency = p.currency)}"
                                                    else -> "${money(free.toDouble(), currency = p.currency)} free"
                                                },
                                                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                                            )
                                        }
                                        TriCheck(if (p.id in pickedSet) Picked.All else Picked.None, 22.dp)
                                    }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                        }
                    }
                }
            }
        }
    }
}

/**
 * How much of each picked account goes towards the goal, each in its own
 * currency: all that's free to start with, or just what the goal needs.
 */
@Composable
private fun SourcesAmounts(ledger: Ledger, goal: Goal, picked: List<Long>, onBack: () -> Unit, onDone: () -> Unit) {
    val session = LocalSession.current
    val colors = MaterialTheme.colorScheme
    val products = picked.mapNotNull { id -> ledger.products.firstOrNull { it.id == id } }
    val rooms = remember(ledger, goal.id, picked) { products.associate { it.id to Room(ledger, goal.id, it.id) } }
    val pricings = remember(ledger, picked) { products.associate { it.id to Pricing(ledger, it.id) } }
    // Accounts counted in units, saved as ids joined by commas.
    var unitsCode by rememberSaveable { mutableStateOf("") }
    val inUnits = unitsCode.split(',').mapNotNull { it.toLongOrNull() }.toSet()
    /** An amount in the account's currency, typed the way that account is counted. */
    fun typed(id: Long, amount: BigDecimal?, rounding: RoundingMode = RoundingMode.DOWN): String {
        if (amount == null || amount.signum() <= 0) return ""
        val p = pricings[id]
        return if (id in inUnits && p?.price != null) plain(p.units(amount, rounding)) else plain(amount.setScale(2, rounding))
    }
    /** All that's free in an account, typed the way it is counted. */
    fun allFreeIn(id: Long): String {
        val p = pricings[id]
        val room = rooms[id]
        return if (id in inUnits && p?.price != null && room?.free != null) plain(p.unitsIn(room)).takeIf { BigDecimal(it).signum() > 0 }.orEmpty()
        else typed(id, room?.free)
    }
    fun allFree() = products.associate { p -> p.id to allFreeIn(p.id) }
    // What the goal still needs, taken from each account in turn until it's met.
    val needs = (goal.target - goal.saved).max(BigDecimal.ZERO)
    fun justNeeded(): Map<Long, String> {
        var left = needs
        return products.associate { p ->
            val free = rooms[p.id]?.free ?: BigDecimal.ZERO
            val freeInGoal = ledger.fx.convert(free, p.currency, goal.currency, rounding = RoundingMode.DOWN) ?: BigDecimal.ZERO
            val take = if (left.signum() <= 0) null else if (freeInGoal <= left) allFreeIn(p.id)
            else {
                // What's left to find, rounded up, but never past what's free here.
                val want = (ledger.fx.convert(left, goal.currency, p.currency, rounding = RoundingMode.UP) ?: free).min(free)
                val pricing = pricings[p.id]
                if (p.id in inUnits && pricing?.price != null) plain(pricing.unitsFor(want, rooms.getValue(p.id))).takeIf { BigDecimal(it).signum() > 0 }
                else typed(p.id, want.setScale(2, RoundingMode.UP).min(free.setScale(2, RoundingMode.DOWN)))
            }
            left -= freeInGoal.min(left.max(BigDecimal.ZERO))
            p.id to take.orEmpty()
        }
    }
    var codes by rememberSaveable { mutableStateOf(allFree().entries.joinToString(";") { "${it.key}=${it.value}" }) }
    val values = codes.split(';').mapNotNull { e -> e.split('=').takeIf { it.size == 2 }?.let { (k, v) -> k.toLongOrNull()?.let { it to v } } }.toMap()
    fun set(id: Long, v: String) { codes = (values + (id to v)).entries.joinToString(";") { "${it.key}=${it.value}" } }
    val shares = products.associate { p -> p.id to Share(typedOf(values[p.id].orEmpty(), p.id in inUnits), p.id in inUnits, pricings.getValue(p.id)) }
    val amounts = shares.mapValues { (_, s) -> s.amount?.takeIf { it.signum() > 0 } }
    val together = products.mapNotNull { p -> amounts[p.id]?.let { ledger.fx.convert(it, p.currency, goal.currency) } }.fold(BigDecimal.ZERO, BigDecimal::add)
    // New sources all: none may ask more than is free.
    val refused = products.any { p -> amounts[p.id] != null && shares[p.id]?.exact?.let { rooms.getValue(p.id).refuses(it, null) } == true }
    val ready = amounts.values.any { it != null } && !refused
    val c = goal.currency
    fun save() = session.setGoalSources(goal.id, products.mapNotNull { p -> amounts[p.id]?.let { SourceSet(p.id, it, shares[p.id]?.units) } }, onDone)
    Sheet("Add to ${goal.name}", maxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.86f).dp, action = { ConfirmButton(true, ready, onClick = ::save) }) {
        PickedFrom("${products.size} accounts", products.mapNotNull { p -> ledger.institutions.firstOrNull { it.id == p.institutionId }?.name }.distinct().joinToString(", "), onBack)
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 12.dp)) {
            Fact("Together", money(together.toDouble(), currency = c))
            Fact("The goal still needs", money(needs.toDouble(), currency = c))
            val beyond = together - needs
            if (needs.signum() > 0 && beyond.signum() > 0) {
                Text("That's ${money(beyond.toDouble(), currency = c)} more than it needs, held for it all the same.", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(top = 6.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val all = allFree()
            Chip("All that's free", products.all { (values[it.id] ?: "") == all[it.id] }) { codes = all.entries.joinToString(";") { "${it.key}=${it.value}" } }
            if (needs.signum() > 0) {
                val just = justNeeded()
                Chip("Just what it needs", products.all { (values[it.id] ?: "") == just[it.id] }) { codes = just.entries.joinToString(";") { "${it.key}=${it.value}" } }
            }
        }
        Spacer(Modifier.height(12.dp))
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            products.forEach { p ->
                val room = rooms.getValue(p.id)
                val pricing = pricings.getValue(p.id)
                val share = shares.getValue(p.id)
                val units = p.id in inUnits && pricing.price != null
                val amount = amounts[p.id]
                val over = if (amount != null) share.exact?.let(room::over) else null
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(colors.surfaceContainerHigh).padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            Text(
                                when {
                                    over != null -> "${money(over.toDouble(), currency = p.currency)} more than is free"
                                    room.held == null -> "No snapshot yet"
                                    units && amount != null -> "Worth ${money(amount.toDouble(), currency = p.currency)} now"
                                    else -> "${money((room.free ?: BigDecimal.ZERO).toDouble(), currency = p.currency)} free"
                                } + (ledger.institutions.firstOrNull { it.id == p.institutionId }?.let { " · ${it.name}" } ?: ""),
                                style = MaterialTheme.typography.bodySmall, color = if (over != null) colors.error else colors.onSecondaryContainer,
                                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.width(140.dp)) {
                            if (units) Field(values[p.id].orEmpty(), { v -> set(p.id, decimalInput(v, signed = false)) }, "0", KeyboardOptions(keyboardType = KeyboardType.Decimal), suffix = "units")
                            else Field(values[p.id].orEmpty(), { v -> set(p.id, decimalInput(v, signed = false)) }, "0", KeyboardOptions(keyboardType = KeyboardType.Decimal), prefix = currencySign(p.currency).trim())
                        }
                    }
                    val needsHere = ledger.fx.convert(needs, goal.currency, p.currency, rounding = RoundingMode.UP)?.takeIf { it.signum() > 0 }
                    ShareBar(room, pricing, units, share, p.currency, room.free?.takeIf { it.signum() > 0 }, needsHere, height = 40.dp) { set(p.id, it) }
                    if (room.elsewhere.signum() > 0 || pricing.price != null) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (room.elsewhere.signum() > 0) "${money(room.elsewhere.toDouble(), currency = p.currency)} with other goals" else "",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.weight(1f),
                        )
                        if (pricing.price != null) {
                            Text(
                                if (units) "Count as an amount" else "Count in units",
                                style = MaterialTheme.typography.labelLarge, color = colors.primary,
                                modifier = Modifier.clip(CircleShape).clickable {
                                    set(p.id, switched(typedOf(values[p.id].orEmpty(), units), !units, pricing))
                                    unitsCode = (if (units) inUnits - p.id else inUnits + p.id).joinToString(",")
                                }.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
        if (refused) {
            Text(
                "An account can't give more than is free in it. Lower the ones in red.",
                style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp),
            )
        }
        Note("Leave one at 0 to skip it. Units count for whatever they're worth as the price moves.")
    }
}

/**
 * What an account holds, as a bar: this goal's share from the left, in the
 * goal's colour, what's still free in the middle, and what other goals hold
 * on the right. Dragging along it sets the amount, in round [step]s; it
 * catches on [snaps] (what's free, what the goal still needs). Asking more
 * than is free reaches into the other goals' part, in red. [total],
 * [elsewhere] and [amount] are all in the bar's measure: money or units.
 */
@Composable
private fun CommitBar(
    total: BigDecimal,
    elsewhere: BigDecimal,
    amount: BigDecimal,
    step: BigDecimal,
    snaps: List<BigDecimal>,
    describe: (BigDecimal) -> String,
    height: androidx.compose.ui.unit.Dp = 48.dp,
    onAmount: (BigDecimal) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val whole = total.toDouble()
    val others = elsewhere.toDouble().coerceIn(0.0, whole)
    val mine = amount.toDouble()
    val freeEnd = whole - others
    val onAmountNow by rememberUpdatedState(onAmount)
    val snapsNow by rememberUpdatedState(snaps)
    // Read when a touch lands, not when the touch handlers were made: switching to units changes them.
    val totalNow by rememberUpdatedState(total)
    val stepNow by rememberUpdatedState(step)
    fun rounded(raw: Double): BigDecimal {
        val t = totalNow
        val s = stepNow
        val r = BigDecimal(raw).divide(s, 0, RoundingMode.HALF_UP).multiply(s)
        // The far end is all of it, even when that isn't a round number.
        return (if (r > t) t else r).max(BigDecimal.ZERO).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }
    }
    fun at(x: Float, width: Float) {
        val t = totalNow.toDouble()
        val raw = (x / width).coerceIn(0f, 1f).toDouble() * t
        val near = snapsNow.firstOrNull { kotlin.math.abs(it.toDouble() - raw) <= t * 0.025 }
        onAmountNow(near ?: rounded(raw))
    }
    val over = colors.error
    val mineColor = MineColor
    val freeColor = FreeColor
    val otherColor = OtherColor
    androidx.compose.foundation.Canvas(
        Modifier
            .fillMaxWidth()
            .height(height)
            .testTag("commit-bar")
            .pointerInput(Unit) {
                detectTapGestures { at(it.x, size.width.toFloat()) }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(onDragStart = { at(it.x, size.width.toFloat()) }) { change, _ ->
                    change.consume()
                    at(change.position.x, size.width.toFloat())
                }
            }
            .semantics {
                contentDescription = "This goal takes ${describe(amount)} of ${describe(total)}"
                progressBarRangeInfo = androidx.compose.ui.semantics.ProgressBarRangeInfo(mine.toFloat().coerceIn(0f, whole.toFloat()), 0f..whole.toFloat())
                setProgress { v -> onAmountNow(rounded(v.toDouble())); true }
            },
    ) {
        // Material 3 Expressive: a thick track in rounded pieces, a slim upright handle with a gap either side.
        val h = (size.height / 2).coerceAtMost(24.dp.toPx())
        val top = (size.height - h) / 2
        val handleW = 4.dp.toPx()
        val gap = 6.dp.toPx()
        val split = 3.dp.toPx()
        val outer = h / 2
        val inner = 6.dp.toPx()
        val w = size.width
        fun x(v: Double) = (v / whole).toFloat().coerceIn(0f, 1f) * w
        val hx = x(mine).coerceIn(handleW / 2, w - handleW / 2)
        // A piece of track from [l] to [r]; the ends that are the track's own are fully round, the others only a little.
        fun piece(l: Float, r: Float, c: Color) {
            if (r - l < 1f) return
            val leftR = if (l <= 0.5f) outer else inner
            val rightR = if (r >= w - 0.5f) outer else inner
            val cl = androidx.compose.ui.geometry.CornerRadius(minOf(leftR, (r - l) / 2))
            val cr = androidx.compose.ui.geometry.CornerRadius(minOf(rightR, (r - l) / 2))
            drawPath(
                androidx.compose.ui.graphics.Path().apply {
                    addRoundRect(androidx.compose.ui.geometry.RoundRect(l, top, r, top + h, topLeftCornerRadius = cl, topRightCornerRadius = cr, bottomRightCornerRadius = cr, bottomLeftCornerRadius = cl))
                },
                c,
            )
        }
        val freeEndX = x(freeEnd)
        val beforeHandle = hx - handleW / 2 - gap
        val afterHandle = hx + handleW / 2 + gap
        // Left of the handle: this goal's share, and in red the part that reaches past what's free.
        if (mine > freeEnd) {
            piece(0f, minOf(freeEndX - split / 2, beforeHandle), mineColor)
            piece(freeEndX + split / 2, beforeHandle, over)
        } else piece(0f, beforeHandle, mineColor)
        // Right of the handle: what's free, then what other goals hold.
        if (afterHandle < freeEndX - split / 2) piece(afterHandle, freeEndX - split / 2, freeColor)
        piece(maxOf(afterHandle, freeEndX + split / 2), w, otherColor)
        // The handle: an upright pill, taller than the track.
        drawRoundRect(
            if (mine > freeEnd) over else mineColor,
            topLeft = androidx.compose.ui.geometry.Offset(hx - handleW / 2, 0f),
            size = androidx.compose.ui.geometry.Size(handleW, size.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(handleW / 2),
        )
    }
}

/** A swatch, its name and its amount, under the commit bar. */
@Composable
private fun Key(color: Color, label: String, value: String, outlined: Boolean = false) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(10.dp).clip(CircleShape).background(color)
                    .then(if (outlined) Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape) else Modifier),
            )
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(start = 16.dp))
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurface)
    }
}

/** The main currency: totals, charts and the agent's answers come in it. Only those with a rate can be picked. */
@Composable
private fun CurrencyForm(ledger: Ledger, onDone: () -> Unit) {
    val session = LocalSession.current
    var picked by rememberSaveable { mutableStateOf(ledger.currency) }
    var query by rememberSaveable { mutableStateOf("") }
    // In use first (the main one and the accounts'), then every other one with a rate, by name.
    val used = (listOf(ledger.currency) + ledger.products.map { it.currency }).distinct()
    val all = (used + ledger.fx.latest.keys.sortedBy(::currencyName)).distinct().filter { ledger.fx.canConvert(it) || it == ledger.currency }
    val shown = all.filter { query.isBlank() || currencyName(it).contains(query.trim(), ignoreCase = true) || it.contains(query.trim(), ignoreCase = true) }
    Sheet("Main currency", action = { ConfirmButton(false, picked != ledger.currency) { session.setMainCurrency(picked, onDone) } }) {
        Note("Net worth, charts and spending add up in it, each account converted at the European Central Bank's rate on the day. Accounts keep their own currency.")
        Spacer(Modifier.height(12.dp))
        SearchField(query, { query = it }, "Search currencies")
        Spacer(Modifier.height(8.dp))
        Column(Modifier.selectableGroup()) {
            shown.forEach { c ->
                val on = c == picked
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .then(if (on) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier)
                        .selectable(on, role = androidx.compose.ui.semantics.Role.RadioButton) { picked = c }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(currencySign(c).trim(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(52.dp))
                    Column(Modifier.weight(1f)) {
                        Text(currencyName(c), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            c + if (c in used && c != ledger.currency) " · used by an account" else if (c == ledger.currency) " · now" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    if (on) Icon(painterResource(R.drawable.ic_check), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

// Pieces of a form.

@Composable
private fun Sheet(title: String, action: (@Composable () -> Unit)? = null, maxHeight: androidx.compose.ui.unit.Dp = 640.dp, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    LaunchedEffect(Unit) { session.clearError() }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .background(colors.surface)
            .clickable(remember { MutableInteractionSource() }, indication = null) {}
            .navigationBarsPadding()
            .imePadding()
            .testTag("holding-form"),
    ) {
        Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 14.dp).size(36.dp, 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
        // With its own button, the title stays put over what scrolls, and so do errors from saving.
        if (action != null) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = SheetTitle, color = colors.primary, modifier = Modifier.weight(1f))
                    action()
                }
                Errors()
            }
        }
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
        ) {
            if (action == null) Text(title, style = SheetTitle, color = colors.primary)
            content()
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun Note(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp),
    )
}

@Composable
private fun Errors() {
    val session = LocalSession.current
    session.error?.let {
        Spacer(Modifier.height(14.dp))
        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun SaveButton(creating: Boolean, ready: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    Spacer(Modifier.height(22.dp))
    Text(
        when {
            session.busy -> "Saving…"
            creating -> "Add"
            else -> "Save"
        },
        style = MaterialTheme.typography.labelLarge,
        color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(if (ready) colors.primary else colors.surfaceContainer)
            .clickable(enabled = ready && !session.busy, onClick = onClick)
            .padding(vertical = 15.dp),
    )
}

/** Save, small, beside a sheet's title: a check and the word, filled once there is something to save. */
@Composable
private fun ConfirmButton(creating: Boolean, ready: Boolean, label: String? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    val label = when {
        session.busy -> "Saving…"
        label != null -> label
        creating -> "Add"
        else -> "Save"
    }
    Row(
        Modifier
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .background(if (ready) colors.primary else colors.surfaceContainer)
            .clickable(enabled = ready && !session.busy, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_check), null, tint = if (ready) colors.onPrimary else colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (ready) colors.onPrimary else colors.onSurfaceVariant)
    }
}

/** Asks once more before deleting: the first tap turns it into the question. */
@Composable
private fun DeleteButton(label: String, question: String, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    var armed by rememberSaveable { mutableStateOf(false) }
    Spacer(Modifier.height(10.dp))
    Text(
        if (armed) "$question Tap again to delete" else label,
        style = MaterialTheme.typography.labelLarge,
        color = colors.error,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .then(if (armed) Modifier.background(colors.errorContainer) else Modifier)
            .clickable(enabled = !session.busy) { if (armed) onDelete() else armed = true }
            .padding(vertical = 15.dp, horizontal = 16.dp),
    )
}

@Composable
private fun SeriesRow(selected: Series, onSelect: (Series) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Series.entries.forEach { s ->
            val on = s == selected
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .then(if (on) Modifier.border(2.dp, s.color, CircleShape).padding(5.dp) else Modifier)
                    .clip(CircleShape)
                    .background(s.color)
                    .clickable(onClickLabel = s.label) { onSelect(s) },
            )
        }
    }
}
