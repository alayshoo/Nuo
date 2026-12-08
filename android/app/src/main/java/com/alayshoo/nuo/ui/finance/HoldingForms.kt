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
import com.alayshoo.nuo.finance.InstitutionType
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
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
    else -> true
}

private fun Form.row(ledger: Ledger): Any? = when (this) {
    is Form.Inst -> ledger.institutions.firstOrNull { it.id == id }
    is Form.Class -> ledger.assetClasses.firstOrNull { it.id == id }
    is Form.Prod -> ledger.products.firstOrNull { it.id == id }
    is Form.Snap -> ledger.snapshots.firstOrNull { it.id == id }
    is Form.Cat -> ledger.categories.firstOrNull { it.id == id }
    is Form.Tx -> ledger.transactions.firstOrNull { it.id == id }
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
    Sheet(if (old == null) "New transaction" else "Transaction", action = { ConfirmButton(old == null, ready, ::save) }) {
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
            prefix = if (account == null || account.currency == "EUR") "€" else null,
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
        Label((if (owed) "Owed on that date" else "Value on that date") + if (product.currency == "EUR") "" else ", in ${product.currency}")
        Field(
            value, { v -> value = decimalInput(v) }, "0.00", KeyboardOptions(keyboardType = KeyboardType.Decimal),
            prefix = if (product.currency == "EUR") "€" else null,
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

// Pieces of a form.

@Composable
private fun Sheet(title: String, action: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    LaunchedEffect(Unit) { session.clearError() }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 640.dp)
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
private fun ConfirmButton(creating: Boolean, ready: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val session = LocalSession.current
    val label = when {
        session.busy -> "Saving…"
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
