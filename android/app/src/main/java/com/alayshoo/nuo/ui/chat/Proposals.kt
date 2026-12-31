package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.Proposal
import com.alayshoo.nuo.server.ProposalView
import com.alayshoo.nuo.server.ProposedChange
import com.alayshoo.nuo.server.text
import com.alayshoo.nuo.ui.finance.CardTitle
import com.alayshoo.nuo.ui.finance.SectionStyle
import com.alayshoo.nuo.ui.finance.SheetTitle
import com.alayshoo.nuo.ui.theme.Series
import java.math.BigDecimal
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

// What each kind of change looks like, everywhere it shows: new in jade, edited in saffron, removed in coral.

@Composable
private fun opColor(op: ProposedChange.Op): Color = when (op) {
    ProposedChange.Op.Create -> Series.Jade.color
    ProposedChange.Op.Update -> Series.Saffron.color
    ProposedChange.Op.Delete -> Series.Coral.color
}

private fun opIcon(op: ProposedChange.Op): Int = when (op) {
    ProposedChange.Op.Create -> R.drawable.ic_plus
    ProposedChange.Op.Update -> R.drawable.ic_edit
    ProposedChange.Op.Delete -> R.drawable.ic_minus
}

/** "6 new, 2 edited, 1 removed". */
internal fun ProposalView.countsText(): String = listOfNotNull(
    creates.takeIf { it > 0 }?.let { "$it new" },
    updates.takeIf { it > 0 }?.let { "$it edited" },
    deletes.takeIf { it > 0 }?.let { "$it removed" },
).joinToString(", ").ifEmpty { "No changes" }

private fun Proposal.Status.words(): String = when (this) {
    Proposal.Status.Pending -> "Waiting for you"
    Proposal.Status.Applying -> "Applying"
    Proposal.Status.Applied -> "Applied"
    Proposal.Status.Rejected -> "Rejected"
    Proposal.Status.Failed -> "Couldn't apply"
    Proposal.Status.Reverted -> "Undone"
    Proposal.Status.Replaced -> "Replaced"
}

/** How the chip in the chat names where a proposal stands. */
private fun Proposal.Status.chipWords(): String = when (this) {
    Proposal.Status.Pending -> "Proposed"
    Proposal.Status.Applying -> "Being applied"
    Proposal.Status.Applied -> "Changes applied"
    Proposal.Status.Rejected -> "Changes rejected"
    Proposal.Status.Failed -> "Couldn't be applied"
    Proposal.Status.Reverted -> "Changes undone"
    Proposal.Status.Replaced -> "Corrected"
}

/** Only notes change, but for what's made alongside them. */
internal fun Proposal.notesOnly() = domain == "calendar" && view.changes.filter { !it.linked }.let { c -> c.isNotEmpty() && c.all { it.entity == "note" } }

/** "Event added", "Task updated", "Note added, with a task": what a single calendar change did; null for any other proposal, or one not in place. */
internal fun Proposal.calendarWords(): String? {
    if (domain != "calendar" || status != Proposal.Status.Applied) return null
    // Occurrences of one event ticked off are a row each.
    val change = view.changes.filter { !it.linked }.let { rows -> if (rows.all { it.id != null }) rows.distinctBy { it.entity to it.id } else rows }.singleOrNull() ?: return null
    fun kind(c: ProposedChange) = when {
        c.entity == "note" -> "note"
        c.row.text("kind") == "task" -> "task"
        else -> "event"
    }
    val what = kind(change).replaceFirstChar { it.uppercase() }
    val with = view.changes.firstOrNull { it.linked }?.let { ", with a ${kind(it)}" }.orEmpty()
    return when (change.op) {
        ProposedChange.Op.Create -> "$what added$with"
        ProposedChange.Op.Update -> "$what updated$with"
        ProposedChange.Op.Delete -> if (change.entity == "note") "Note moved to the bin" else "$what removed"
    }
}

/** Nuo made this change without asking, and it went in (even if undone since). */
private val Proposal.madeUnasked get() = auto && (status == Proposal.Status.Applied || status == Proposal.Status.Reverted)

/** What [p] changes, as the review says it. */
private fun dataWords(p: Proposal) = if (p.domain == "calendar") "calendar" else "finances"

// In the chat.

/**
 * A proposal still waiting, at the end of the conversation: what it is,
 * what it does in counts, and a way into the review beside the chat.
 */
@Composable
internal fun ProposalCard(p: Proposal, onReview: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClickLabel = "Review the changes", onClick = onReview)
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp)
            .testTag("proposal-card"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(colors.primary), contentAlignment = Alignment.Center) {
                Icon(painterResource(if (p.notesOnly()) R.drawable.ic_tab_notes else if (p.domain == "calendar") R.drawable.ic_tab_calendar else R.drawable.ic_records), if (p.notesOnly()) "Note changes" else if (p.domain == "calendar") "Calendar changes" else "Finance changes", tint = colors.onPrimary, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(14.dp))
            Text(p.summary, style = CardTitle, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.height(12.dp))
        // A stacked bar of the batch, by kind of change, over the counts.
        OpBar(p.view, Modifier.fillMaxWidth().height(6.dp))
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            OpCount(ProposedChange.Op.Create, p.view.creates, "new")
            OpCount(ProposedChange.Op.Update, p.view.updates, "edited")
            OpCount(ProposedChange.Op.Delete, p.view.deletes, "removed")
            Spacer(Modifier.weight(1f))
            Text("Review", style = MaterialTheme.typography.labelLarge, color = colors.primary)
        }
    }
}

@Composable
private fun OpBar(v: ProposalView, modifier: Modifier) {
    val total = (v.creates + v.updates + v.deletes).coerceAtLeast(1)
    Row(modifier.clip(CircleShape), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        listOf(ProposedChange.Op.Create to v.creates, ProposedChange.Op.Update to v.updates, ProposedChange.Op.Delete to v.deletes)
            .filter { it.second > 0 }
            .forEach { (op, n) -> Box(Modifier.weight(n.toFloat() / total).fillMaxHeight().background(opColor(op))) }
    }
}

@Composable
private fun OpCount(op: ProposedChange.Op, n: Int, word: String) {
    if (n == 0) return
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(opColor(op)))
        Spacer(Modifier.width(6.dp))
        Text("$n $word", style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
    }
}

/**
 * A decided proposal, quietly in the answer that made it: how it ended. A
 * single calendar change, which Nuo makes without asking, says what it did.
 * Opens the review, where it can be undone.
 */
@Composable
internal fun ProposalChip(p: Proposal, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val calendar = p.calendarWords()
    val icon = if (calendar != null) (if (p.notesOnly()) R.drawable.ic_tab_notes else R.drawable.ic_tab_calendar) else when (p.status) {
        Proposal.Status.Applied, Proposal.Status.Applying -> R.drawable.ic_check
        Proposal.Status.Reverted -> R.drawable.ic_revert
        else -> R.drawable.ic_minus
    }
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(role = Role.Button, onClickLabel = "Show the changes", onClick = onClick)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .testTag("proposal-chip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)) {
                    append(calendar ?: p.status.chipWords())
                }
                withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  ·  ${p.summary}") }
            },
            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

// The review, beside the chat.

/**
 * A proposal laid out to be checked: where it stands, what it does in
 * counts and money, then every change by kind of row, each read the way
 * the Finance pages read it, with edits as the old value struck through
 * beside the new one. Approving or rejecting stays at the foot.
 */
@Composable
fun ProposalReview(
    p: Proposal, chats: Chats, ledger: Ledger?, onClose: () -> Unit, modifier: Modifier = Modifier,
    /** It came in from the right, over a chat that went left; false where it takes the chat's place. */
    beside: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var busy by remember(p.id) { mutableStateOf(false) }
    var error by remember(p.id) { mutableStateOf<String?>(null) }
    var rejecting by rememberSaveable(p.id) { mutableStateOf(false) }
    var note by rememberSaveable(p.id) { mutableStateOf("") }

    fun act(block: suspend () -> Result<*>) {
        busy = true
        error = null
        scope.launch {
            block().onFailure { error = Chats.describe(it) }.onSuccess { rejecting = false }
            busy = false
        }
    }

    Column(modifier.fillMaxSize().background(colors.surface).testTag("proposal-review")) {
        // Its own bar: the way back to the chat points the way the chat went.
        Row(Modifier.fillMaxWidth().height(com.alayshoo.nuo.ui.components.TopBarHeight).padding(start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            com.alayshoo.nuo.ui.components.NuoIconButton(
                R.drawable.ic_back, "Back to the chat", onClick = onClose,
                modifier = Modifier.graphicsLayer { rotationZ = if (beside) 180f else 0f },
            )
            Spacer(Modifier.width(4.dp))
            Text(if (p.madeUnasked) "What changed" else "Review changes", style = MaterialTheme.typography.titleMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
            StatusPill(p.status)
        }
        val groups = remember(p) { p.view.changes.groupBy { it.entity }.toList().sortedBy { EntityOrder.indexOf(it.first).let { i -> if (i < 0) 99 else i } } }
        val expanded = remember(p.id) { mutableStateMapOf<String, Boolean>() }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "head") {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text(p.summary, style = SheetTitle, color = colors.primary)
                    Spacer(Modifier.height(2.dp))
                    Text("${if (p.madeUnasked) "Changed" else "Proposed"} by Nuo ${moment(p.createdAt)}", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
                }
            }
            item(key = "counts") { Counts(p.view) }
            if (p.view.byCategory.isNotEmpty() || p.view.byProduct.isNotEmpty()) item(key = "money") { NewMoney(p.view, ledger) }
            p.note?.takeIf { it.isNotBlank() }?.let { n ->
                item(key = "note") { Banner(if (p.status == Proposal.Status.Rejected) "Your note to Nuo: $n" else n) }
            }
            groups.forEach { (entity, changes) ->
                item(key = "h-$entity") {
                    Row(Modifier.padding(start = 4.dp, top = 8.dp, end = 4.dp), verticalAlignment = Alignment.Bottom) {
                        Text(entityTitle(entity, changes.size), style = SectionStyle, color = colors.primary, modifier = Modifier.weight(1f))
                        Text(
                            changes.groupingBy { it.op }.eachCount().entries.sortedBy { it.key.ordinal }
                                .joinToString(" · ") { (op, n) -> "$n ${opWord(op)}" },
                            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                        )
                    }
                }
                item(key = "g-$entity") {
                    val all = expanded[entity] == true
                    val shown = if (all || changes.size <= GroupCap + 2) changes else changes.take(GroupCap)
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(colors.surfaceContainerHigh).padding(vertical = 6.dp),
                    ) {
                        shown.forEachIndexed { i, c ->
                            if (i > 0) Box(Modifier.padding(start = 62.dp, end = 16.dp).fillMaxWidth().height(1.dp).background(colors.surfaceContainer))
                            ChangeRow(c, ledger)
                        }
                        if (shown.size < changes.size) {
                            Text(
                                "Show all ${changes.size}",
                                style = MaterialTheme.typography.labelLarge, color = colors.primary,
                                modifier = Modifier.padding(start = 62.dp, top = 6.dp, bottom = 6.dp).clip(CircleShape)
                                    .clickable { expanded[entity] = true }.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
        Footer(p, busy, error, rejecting, note, onNote = { note = it.take(2000) },
            onApprove = { act { chats.decide(p, approve = true) } },
            onReject = { if (!rejecting) rejecting = true else act { chats.decide(p, approve = false, note = note) } },
            onCancelReject = { rejecting = false },
            onRevert = { act { chats.revert(p) } },
            onRecheck = { act { chats.proposal(p.id) } },
            onClose = onClose,
        )
    }
}

private const val GroupCap = 8
private val EntityOrder = listOf("event", "note", "transaction", "snapshot", "product", "institution", "asset_class", "category", "goal", "goal_source")

private fun opWord(op: ProposedChange.Op) = when (op) {
    ProposedChange.Op.Create -> "new"
    ProposedChange.Op.Update -> "edited"
    ProposedChange.Op.Delete -> "removed"
}

private fun entityTitle(entity: String, n: Int): String = when (entity) {
    "transaction" -> if (n == 1) "Transaction" else "Transactions"
    "event" -> if (n == 1) "Event" else "Events"
    "note" -> if (n == 1) "Note" else "Notes"
    "snapshot" -> if (n == 1) "Balance" else "Balances"
    "product" -> if (n == 1) "Account" else "Accounts"
    "institution" -> if (n == 1) "Institution" else "Institutions"
    "asset_class" -> if (n == 1) "Asset class" else "Asset classes"
    "category" -> if (n == 1) "Category" else "Categories"
    "goal" -> if (n == 1) "Goal" else "Goals"
    "goal_source" -> if (n == 1) "Money for a goal" else "Money for goals"
    else -> entity.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
private fun StatusPill(s: Proposal.Status) {
    val colors = MaterialTheme.colorScheme
    val tint = when (s) {
        Proposal.Status.Pending, Proposal.Status.Applying -> colors.primary
        Proposal.Status.Applied -> Series.Jade.color
        Proposal.Status.Failed -> colors.error
        else -> colors.onSurfaceVariant
    }
    Row(
        Modifier.clip(CircleShape).background(tint.copy(alpha = 0.12f)).padding(horizontal = 12.dp, vertical = 6.dp).testTag("proposal-status"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(tint))
        Spacer(Modifier.width(6.dp))
        Text(s.words(), style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

/** Three tiles, one per kind of change, so the size of the batch reads at a glance. */
@Composable
private fun Counts(v: ProposalView) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CountTile(ProposedChange.Op.Create, v.creates, "New", Modifier.weight(1f))
        CountTile(ProposedChange.Op.Update, v.updates, "Edited", Modifier.weight(1f))
        CountTile(ProposedChange.Op.Delete, v.deletes, "Removed", Modifier.weight(1f))
    }
}

@Composable
private fun CountTile(op: ProposedChange.Op, n: Int, label: String, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val tint = opColor(op)
    Column(
        modifier.clip(RoundedCornerShape(20.dp)).background(if (n > 0) tint.copy(alpha = 0.10f) else colors.surfaceContainer).padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(opIcon(op)), null, tint = if (n > 0) tint else colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer)
        }
        Spacer(Modifier.height(4.dp))
        Text("$n", style = SheetTitle, color = if (n > 0) colors.onSurface else colors.onSurfaceVariant)
    }
}

/**
 * The money in the new transactions: the total, then where it goes, as a
 * bar per top-level category in that category's colour, and per account.
 */
@Composable
private fun NewMoney(v: ProposalView, ledger: Ledger?) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(colors.surfaceContainerHigh).padding(16.dp)) {
        Text("New transactions", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
        Spacer(Modifier.height(6.dp))
        v.byProduct.groupBy { it.currency }.forEach { (currency, totals) ->
            val sum = totals.fold(BigDecimal.ZERO) { a, t -> a + t.amount }
            val n = totals.sumOf { it.count }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(money(sum, currency), style = SheetTitle, color = colors.onSurface)
                Spacer(Modifier.width(8.dp))
                Text("in $n transaction${if (n == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(bottom = 4.dp))
            }
        }
        if (v.byCategory.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            val biggest = v.byCategory.maxOf { it.amount.abs() }.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
            v.byCategory.sortedByDescending { it.amount.abs() }.forEach { t ->
                val hue = ledger?.categories?.firstOrNull { it.parentId == null && it.name == t.name }?.series?.color ?: colors.onSurfaceVariant
                Column(Modifier.padding(vertical = 5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(hue))
                        Spacer(Modifier.width(8.dp))
                        Text(t.name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
                        Text("${t.count} · ", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text(money(t.amount, t.currency), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface)
                    }
                    Spacer(Modifier.height(5.dp))
                    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(colors.surfaceContainer)) {
                        Box(Modifier.fillMaxWidth(t.amount.abs().divide(biggest, 4, java.math.RoundingMode.HALF_UP).toFloat().coerceIn(0.02f, 1f)).fillMaxHeight().clip(CircleShape).background(hue))
                    }
                }
            }
        }
        if (v.byProduct.size > 1 || v.byProduct.isNotEmpty() && v.byCategory.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                "Into " + v.byProduct.joinToString(", ") { "${it.name} (${it.count})" },
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
            )
        }
    }
}

/**
 * One change: a mark for what kind it is, the row as a person reads it,
 * and for an edit each field that changes, old struck through, new beside.
 */
@Composable
private fun ChangeRow(c: ProposedChange, ledger: Ledger?) {
    val colors = MaterialTheme.colorScheme
    val row = c.row
    val gone = c.op == ProposedChange.Op.Delete
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("change")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OpMark(c.op, 32.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title(c.entity, row),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = if (gone) colors.onSurfaceVariant else colors.onSurface,
                    textDecoration = if (gone) TextDecoration.LineThrough else null,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                subtitle(c.entity, row)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            figure(c.entity, row)?.let { f ->
                Spacer(Modifier.width(10.dp))
                Text(
                    f, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = if (gone) colors.onSurfaceVariant else colors.onSurface,
                    textDecoration = if (gone) TextDecoration.LineThrough else null,
                )
            }
        }
        if (c.op == ProposedChange.Op.Update) {
            val fields = edits(c)
            if (fields.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier.padding(start = 46.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.surfaceContainer.copy(alpha = 0.7f)).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    fields.forEach { (label, old, new) -> FieldEdit(label, old, new) }
                }
            }
        }
    }
}

@Composable
private fun OpMark(op: ProposedChange.Op, size: Dp) {
    val tint = opColor(op)
    Box(Modifier.size(size).clip(CircleShape).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(opIcon(op)), contentDescription = opWord(op), tint = tint, modifier = Modifier.size(size * 0.5f))
    }
}

@Composable
private fun FieldEdit(label: String, old: String, new: String) {
    val colors = MaterialTheme.colorScheme
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSurfaceVariant, textDecoration = TextDecoration.LineThrough)) { append(old) }
                withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  →  ") }
                withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.SemiBold)) { append(new) }
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** The bottom of the review: approve or reject while it waits, undo once applied, or why it couldn't be. */
@Composable
private fun Footer(
    p: Proposal, busy: Boolean, error: String?, rejecting: Boolean, note: String, onNote: (String) -> Unit,
    onApprove: () -> Unit, onReject: () -> Unit, onCancelReject: () -> Unit, onRevert: () -> Unit, onRecheck: () -> Unit, onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val surface = colors.surface
    Column(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(0f to surface.copy(alpha = 0f), 0.18f to surface))
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
    ) {
        if (error != null) {
            Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 10.dp))
        }
        when (p.status) {
            Proposal.Status.Pending -> {
                AnimatedVisibility(
                    rejecting,
                    enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically(),
                ) {
                    NoteField(note, onNote)
                }
                if (rejecting) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) { ActionPill("Cancel", primary = false, enabled = !busy, onClick = onCancelReject) }
                        Box(Modifier.weight(1f)) { ActionPill(if (busy) "Rejecting…" else "Reject", primary = true, enabled = !busy, onClick = onReject) }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) { ActionPill("Reject", primary = false, enabled = !busy, onClick = onReject) }
                        Box(Modifier.weight(1.6f)) { ActionPill(if (busy) "Applying…" else "Approve", primary = true, enabled = !busy, onClick = onApprove) }
                    }
                }
            }
            Proposal.Status.Applied -> {
                Text(
                    "Applied ${p.decidedAt?.let(::moment) ?: ""}. Your ${dataWords(p)} ${if (p.domain == "calendar") "has" else "have"} these changes now.".replace("  ", " "),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp),
                )
                if (p.recordId != null) ConfirmPill(if (busy) "Undoing…" else "Undo these changes", "Only these changes are undone.", enabled = !busy, onConfirm = onRevert)
            }
            Proposal.Status.Applying -> {
                Text("Being applied now.", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
                ActionPill(if (busy) "Checking…" else "Check again", primary = false, enabled = !busy, onClick = onRecheck)
            }
            Proposal.Status.Rejected, Proposal.Status.Replaced -> ActionPill("Back to the chat", primary = false, enabled = true, onClick = onClose)
            Proposal.Status.Reverted -> {
                Text("Applied, then undone. Your ${dataWords(p)} ${if (p.domain == "calendar") "is as it was" else "are as they were"} before.", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
                ActionPill("Back to the chat", primary = false, enabled = true, onClick = onClose)
            }
            Proposal.Status.Failed -> {
                Text("Nothing was changed. Ask Nuo to look again.", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
                ActionPill("Back to the chat", primary = false, enabled = true, onClick = onClose)
            }
        }
    }
}

@Composable
private fun NoteField(note: String, onNote: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    BasicTextField(
        value = note, onValueChange = com.alayshoo.nuo.ui.components.lostIfClosed(note, onNote), textStyle = style, cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("reject-note"),
        decorationBox = { field ->
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(colors.surfaceContainerHigh).padding(horizontal = 18.dp, vertical = 14.dp)) {
                if (note.isEmpty()) Text("Tell Nuo what's wrong (optional)", style = style.copy(color = colors.onSurfaceVariant))
                field()
            }
        },
    )
}

// Reading a row.

private fun title(entity: String, r: Map<String, kotlinx.serialization.json.JsonElement>): String = when (entity) {
    "transaction" -> r.text("description") ?: "Transaction"
    "event" -> r.text("title") ?: "Event"
    "note" -> r.text("title") ?: r.text("text")?.lineSequence()?.firstOrNull()?.take(60) ?: r.text("list")?.lineSequence()?.firstOrNull()?.removePrefix("✓ ")?.let { "List: $it" } ?: "Note"
    "snapshot" -> r.text("product")?.let { "$it balance" } ?: "Balance"
    "goal_source" -> r.text("product")?.let { p -> r.text("goal")?.let { "$p towards $it" } ?: p } ?: "Money for a goal"
    else -> r.text("name") ?: r.text("full_name") ?: entityTitle(entity, 1)
}

private fun subtitle(entity: String, r: Map<String, kotlinx.serialization.json.JsonElement>): String? = listOfNotNull(
    *when (entity) {
        "transaction" -> arrayOf(path(r.text("parent_category"), r.text("category")) ?: r.text("kind")?.let(::plainWord), r.text("product"), r.text("date")?.let(::day))
        "event" -> arrayOf(r.text("calendar"), eventWhen(r), r.text("place"), r.text("repeat")?.replaceFirstChar { it.uppercase() }, r.text("colour")?.let(::plainWord))
        "note" -> arrayOf(
            r.text("list")?.lines()?.let { l -> l.count { !it.startsWith("✓ ") }.let { open -> if (open == l.size) "${l.size} to do" else "$open to do, ${l.size - open} done" } }
                ?: r.text("text")?.takeIf { r.text("title") != null }?.lineSequence()?.firstOrNull()?.take(60),
            r.text("where")?.takeIf { it != "Notes" },
            r.text("parcel")?.let { "Tracking $it" },
            if (truthy(r.text("pinned")) && r.text("parcel") == null) "Pinned" else null,
            r.text("colour")?.let(::plainWord),
            r.text("linked")?.let { "Linked to $it" },
        )
        "snapshot" -> arrayOf(r.text("institution"), r.text("date")?.let(::day), r.text("quantity")?.let { "$it units" })
        "product" -> arrayOf(r.text("institution"), r.text("asset_class"), r.text("identifier"), if (truthy(r.text("is_liability"))) "Liability" else null)
        "institution" -> arrayOf(r.text("type")?.let(::plainWord), r.text("notes"))
        "asset_class" -> arrayOf(if (truthy(r.text("is_liability"))) "Liability" else "Asset", r.text("series")?.let(::seriesName))
        "category" -> arrayOf(r.text("parent")?.let { "Under $it" } ?: "Top level", r.text("kind")?.let(::plainWord))
        "goal" -> arrayOf(r.text("currency")?.let { com.alayshoo.nuo.finance.currencyName(it) }, r.text("series")?.let(::seriesName))
        "goal_source" -> arrayOf(r.text("institution"))
        else -> emptyArray()
    },
).joinToString(" · ").ifEmpty { null }

private fun figure(entity: String, r: Map<String, kotlinx.serialization.json.JsonElement>): String? = when (entity) {
    "transaction" -> r.text("amount")?.toBigDecimalOrNull()?.let { (if (it.signum() > 0) "+" else "") + money(it, r.text("currency")) }
    "snapshot" -> r.text("value")?.toBigDecimalOrNull()?.let { money(it, r.text("currency")) }
    "goal" -> r.text("target")?.toBigDecimalOrNull()?.let { money(it, r.text("currency")) }
    "goal_source" -> r.text("amount")?.toBigDecimalOrNull()?.let { money(it, r.text("currency")) }
    else -> null
}

/** The fields an edit changes, as label, old and new; the category and its group read as one path. */
private fun edits(c: ProposedChange): List<Triple<String, String, String>> {
    val b = c.before.orEmpty()
    val a = c.after.orEmpty()
    val fields = c.changed.ifEmpty { a.keys.filter { b[it] != a[it] } }
    if (c.entity == "event") return eventEdits(fields, b, a)
    if (c.entity == "note") return fields.map { f ->
        fun v(r: Map<String, kotlinx.serialization.json.JsonElement>) = when (f) {
            "pinned" -> if (truthy(r.text(f))) "Pinned" else "Not pinned"
            "colour" -> r.text(f)?.let(::plainWord) ?: "None"
            "list" -> r.text(f)?.replace("\n", ", ") ?: "None"
            else -> r.text(f) ?: "None"
        }
        Triple(when (f) { "linked" -> "Linked to"; "where" -> "Where"; "parcel" -> "Parcel"; else -> fieldName(f) }, v(b), v(a))
    }
    return buildList {
        if ("category" in fields || "parent_category" in fields) {
            add(Triple("Category", path(b.text("parent_category"), b.text("category")) ?: "None", path(a.text("parent_category"), a.text("category")) ?: "None"))
        }
        fields.filter { it != "category" && it != "parent_category" && it != "id" }.forEach { f ->
            add(Triple(fieldName(f), value(f, b), value(f, a)))
        }
    }
}

private fun path(parent: String?, cat: String?): String? = when {
    cat == null -> null
    parent == null || parent == cat -> cat
    else -> "$parent › $cat"
}

private fun value(field: String, r: Map<String, kotlinx.serialization.json.JsonElement>): String {
    val v = r.text(field) ?: return "None"
    return when (field) {
        "amount", "value", "target", "saved", "unit_price" -> v.toBigDecimalOrNull()?.let { money(it, r.text("currency")) } ?: v
        "date" -> day(v)
        "is_liability", "archived" -> if (truthy(v)) "Yes" else "No"
        "kind", "type" -> plainWord(v)
        "series" -> seriesName(v)
        else -> v
    }
}

/** A stored colour by the name it shows as: "lime" is turquoise now. */
private fun seriesName(v: String): String =
    com.alayshoo.nuo.ui.theme.Series.entries.firstOrNull { it.name.equals(v, ignoreCase = true) }?.label ?: v

private fun fieldName(f: String): String = when (f) {
    "parent_category" -> "Category group"
    "product" -> "Account"
    "asset_class" -> "Asset class"
    "is_liability" -> "Liability"
    "unit_price" -> "Unit price"
    "fx_rate" -> "Exchange rate"
    "transfer_group" -> "Transfer"
    "series" -> "Colour"
    "full_name" -> "Name"
    "goal_currency" -> "Goal currency"
    else -> f.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** "expense" → "Expense", "pension_fund" → "Pension fund". */
private fun plainWord(s: String) = s.replace('_', ' ').replaceFirstChar { it.uppercase() }

private val DayFormat = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)
private fun day(s: String): String = runCatching { DayFormat.format(LocalDate.parse(s.take(10))) }.getOrDefault(s)

private val Cents = DecimalFormat("#,##0.00", DecimalFormatSymbols(Locale.UK))
private val Symbols = mapOf("EUR" to "€", "USD" to "$", "GBP" to "£", "CHF" to "CHF ", "JPY" to "¥", "BRL" to "R$")

/** "−€42.10", "+€200.00", "£12.00"; other currencies by their code. */
internal fun money(v: BigDecimal?, currency: String?): String {
    if (v == null) return "None"
    val sign = if (v.signum() < 0) "−" else ""
    val n = Cents.format(v.abs())
    val c = currency.orEmpty()
    return Symbols[c]?.let { sign + it + n } ?: (sign + n + if (c.isNotEmpty()) " $c" else "")
}

/** SQLite booleans arrive as 0/1; accept true too. */
private fun truthy(v: String?): Boolean = v == "1" || v == "true"

// Calendar events.

private val EventDay = DateTimeFormatter.ofPattern("EEE d MMM", Locale.UK)
private val EventTime = DateTimeFormatter.ofPattern("H:mm", Locale.UK)

/** "Fri 18 Dec, 10:00 – 11:00", "Fri 18 – Sun 20 Dec", "Task, due Fri 18 Dec 11:00", with its zone when it has one. */
private fun eventWhen(r: Map<String, kotlinx.serialization.json.JsonElement>): String? {
    val start = r.text("start") ?: return null
    val end = r.text("end") ?: start
    val allDay = truthy(r.text("all_day"))
    val task = r.text("kind") == "task"
    val text = runCatching {
        if (allDay) {
            val a = LocalDate.parse(start)
            val b = LocalDate.parse(end)
            if (a == b) EventDay.format(a) else "${EventDay.format(a)} – ${EventDay.format(b)}"
        } else {
            val a = java.time.LocalDateTime.parse(start)
            val b = java.time.LocalDateTime.parse(end)
            when {
                task || a == b -> "${EventDay.format(a)}, ${EventTime.format(a)}"
                a.toLocalDate() == b.toLocalDate() -> "${EventDay.format(a)}, ${EventTime.format(a)} – ${EventTime.format(b)}"
                else -> "${EventDay.format(a)} ${EventTime.format(a)} – ${EventDay.format(b)} ${EventTime.format(b)}"
            }
        }
    }.getOrDefault(start)
    val zone = r.text("zone")?.let { " (${it.substringAfterLast('/').replace('_', ' ')} time)" }.orEmpty()
    return (if (task) "Due $text" else text) + zone
}

/** An event's edits: its times read as one line, a task's tick as words. */
private fun eventEdits(
    fields: List<String>,
    b: Map<String, kotlinx.serialization.json.JsonElement>,
    a: Map<String, kotlinx.serialization.json.JsonElement>,
): List<Triple<String, String, String>> = buildList {
    if (fields.any { it in setOf("start", "end", "all_day", "zone") }) add(Triple("When", eventWhen(b) ?: "None", eventWhen(a) ?: "None"))
    fields.filter { it !in setOf("start", "end", "all_day", "zone") }.forEach { f ->
        val label = when (f) {
            "kind" -> "Kind"
            "done" -> "Done"
            "colour" -> "Colour"
            "repeat" -> "Repeats"
            "reminders" -> "Notifications"
            else -> fieldName(f)
        }
        fun v(r: Map<String, kotlinx.serialization.json.JsonElement>) = when (f) {
            "done" -> if (truthy(r.text(f))) "Done" else "Not done"
            "kind" -> plainWord(r.text(f) ?: "event")
            "colour" -> r.text(f)?.let(::plainWord) ?: "The calendar's"
            "repeat" -> r.text(f)?.replaceFirstChar { it.uppercase() } ?: "Doesn't repeat"
            else -> r.text(f) ?: "None"
        }
        add(Triple(label, v(b), v(a)))
    }
}

@Composable
internal fun Banner(text: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.secondaryContainer.copy(alpha = 0.6f)).padding(horizontal = 14.dp, vertical = 10.dp),
    )
}
