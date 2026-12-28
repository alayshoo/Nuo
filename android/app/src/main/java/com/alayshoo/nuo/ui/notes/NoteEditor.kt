package com.alayshoo.nuo.ui.notes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import java.time.LocalDateTime

/** Which tray is open above the bottom bar. */
private enum class Tray { None, Colour, Labels }

/**
 * A note, full page, in its own colour: title, then its text or its list,
 * with pin, reminder and archive at the top and colour, labels and the
 * list switch at the bottom. Leaving saves it; a new note left blank is dropped.
 */
@Composable
internal fun NoteEditor(
    note: Note,
    labels: List<String>,
    now: LocalDateTime,
    onClose: (Note) -> Unit,
    onDelete: (Note) -> Unit,
) {
    var n by remember(note.id) { mutableStateOf(note) }
    var tray by remember(note.id) { mutableStateOf(Tray.None) }
    val colors = MaterialTheme.colorScheme
    val bg by animateColorAsState(n.cardColor().let { if (n.tint == null) colors.surface else it }, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "noteBg")
    val inBin = n.shelf == NoteShelf.Trash
    BackHandler { if (tray != Tray.None) tray = Tray.None else onClose(n) }

    Column(
        Modifier
            .fillMaxSize()
            .background(bg)
            .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
            .imePadding()
            .testTag("note-editor"),
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", { onClose(n) })
            Spacer(Modifier.weight(1f))
            if (inBin) {
                NuoIconButton(R.drawable.ic_revert, "Put back", { onClose(n.copy(shelf = NoteShelf.Notes)) })
                NuoIconButton(R.drawable.ic_trash, "Delete for good", { onDelete(n) }, tint = colors.error)
            } else {
                NuoIconButton(
                    R.drawable.ic_pin, if (n.pinned) "Unpin" else "Pin", { n = n.copy(pinned = !n.pinned) },
                    tint = if (n.pinned) colors.primary else colors.onSecondaryContainer,
                    modifier = if (n.pinned) Modifier.clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)) else Modifier,
                )
                NuoIconButton(R.drawable.ic_bell, if (n.reminder == null) "Remind me" else "Change reminder", {
                    // A shell for now: a reminder lands tomorrow morning; the picker comes with the real thing.
                    n = n.copy(reminder = if (n.reminder == null) now.toLocalDate().plusDays(1).atTime(9, 0) else null)
                })
                NuoIconButton(
                    R.drawable.ic_archive, if (n.shelf == NoteShelf.Archive) "Unarchive" else "Archive",
                    { onClose(n.copy(shelf = if (n.shelf == NoteShelf.Archive) NoteShelf.Notes else NoteShelf.Archive, pinned = false)) },
                )
            }
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Field(
                n.title, { n = n.copy(title = it) }, "Title",
                MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                Modifier.padding(top = 8.dp, bottom = 12.dp).testTag("note-title"),
            )
            if (n.isList) ListEditor(n.items) { n = n.copy(items = it) }
            else Field(n.body, { n = n.copy(body = it) }, "Note", MaterialTheme.typography.bodyLarge, Modifier.fillMaxWidth().testTag("note-body"))

            val chips = buildList {
                n.reminder?.let { add(R.drawable.ic_bell to reminderLabel(it, now)) }
                if (n.byNuo) add(R.drawable.ic_tab_nuo to "Kept by Nuo")
                n.labels.forEach { add(null to it) }
            }
            if (chips.isNotEmpty()) {
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 20.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    chips.forEach { (icon, text) -> SmallChip(icon, text) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }

        AnimatedVisibility(tray == Tray.Colour, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            ColourTray(n.tint) { n = n.copy(tint = it) }
        }
        AnimatedVisibility(tray == Tray.Labels, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            LabelTray(labels, n.labels) { l -> n = n.copy(labels = if (l in n.labels) n.labels - l else n.labels + l) }
        }

        Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!inBin) {
                NuoIconButton(R.drawable.ic_palette, "Colour", { tray = if (tray == Tray.Colour) Tray.None else Tray.Colour })
                NuoIconButton(R.drawable.ic_label, "Labels", { tray = if (tray == Tray.Labels) Tray.None else Tray.Labels })
                NuoIconButton(
                    if (n.isList) R.drawable.ic_notes else R.drawable.ic_checklist,
                    if (n.isList) "Make it a note" else "Make it a list",
                    { n = if (n.isList) n.toText() else n.toList() },
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (note.id < 0) "New" else editedLabel(note.edited, now),
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            if (!inBin) NuoIconButton(R.drawable.ic_trash, "Move to bin", { onClose(n.copy(shelf = NoteShelf.Trash, pinned = false)) })
            else Spacer(Modifier.width(48.dp))
        }
    }
}

/** A list's lines become text, one per line; ticked ones go. */
private fun Note.toText() = copy(body = items.filter { !it.done && it.text.isNotBlank() }.joinToString("\n") { it.text }, items = emptyList())

/** Each line of the text becomes a line of the list. */
private fun Note.toList() = copy(items = body.lines().filter { it.isNotBlank() }.map { NoteItem(it.trim()) }.ifEmpty { listOf(NoteItem("")) }, body = "")

@Composable
private fun Field(value: String, onValue: (String) -> Unit, hint: String, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier) {
        if (value.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant.copy(alpha = 0.7f))
        BasicTextField(
            value, onValue,
            textStyle = style.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The lines still to do, a row to add one, then the ticked ones under a line. */
@Composable
private fun ListEditor(items: List<NoteItem>, onItems: (List<NoteItem>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val indexed = items.withIndex()
    @Composable
    fun line(i: Int, item: NoteItem) {
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Checkbox) { onItems(items.toMutableList().also { it[i] = item.copy(done = !item.done) }) }
                    .semantics { contentDescription = if (item.done) "Untick ${item.text}" else "Tick ${item.text}" },
                contentAlignment = Alignment.Center,
            ) { Tick(item.done) }
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) {
                val style = MaterialTheme.typography.bodyLarge.copy(
                    color = if (item.done) colors.onSurfaceVariant else colors.onSurface,
                    textDecoration = if (item.done) TextDecoration.LineThrough else null,
                )
                if (item.text.isEmpty()) Text("List item", style = style, color = colors.onSurfaceVariant.copy(alpha = 0.7f))
                BasicTextField(
                    item.text, { t -> onItems(items.toMutableList().also { it[i] = item.copy(text = t) }) },
                    singleLine = true, textStyle = style, cursorBrush = SolidColor(colors.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            NuoIconButton(R.drawable.ic_close, "Remove ${item.text}", { onItems(items.filterIndexed { j, _ -> j != i }) }, tint = colors.onSurfaceVariant, iconSize = 16.dp)
        }
    }
    indexed.filter { !it.value.done }.forEach { (i, item) -> line(i, item) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button) { onItems(items + NoteItem("")) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(6.dp))
        Text("List item", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
    }
    val done = indexed.filter { it.value.done }
    if (done.isNotEmpty()) {
        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.onSurface.copy(alpha = 0.08f))
        Text("${done.size} ticked", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, bottom = 4.dp))
        done.forEach { (i, item) -> line(i, item) }
    }
}

/** No colour, then the eight hues, the note's own ringed. */
@Composable
private fun ColourTray(tint: NoteTint?, onTint: (NoteTint?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val dark = isDark()
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        (listOf<NoteTint?>(null) + NoteTint.entries).forEach { t ->
            val on = t == tint
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(t?.card(colors.surfaceContainer, dark) ?: colors.surface)
                    .border(if (on) 2.dp else 1.dp, if (on) colors.primary else colors.outlineVariant, CircleShape)
                    .clickable(role = Role.RadioButton) { onTint(t) }
                    .semantics { contentDescription = t?.label ?: "No colour" },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    on -> Icon(painterResource(R.drawable.ic_check), null, tint = colors.primary, modifier = Modifier.size(18.dp))
                    t == null -> Box(Modifier.size(width = 22.dp, height = 2.dp).background(colors.outlineVariant))
                    else -> Box(Modifier.size(12.dp).clip(CircleShape).background(t.swatch))
                }
            }
        }
    }
}

/** Every label as a chip, the note's own filled in. */
@Composable
private fun LabelTray(labels: List<String>, on: List<String>, onToggle: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        labels.forEach { l ->
            val sel = l in on
            Row(
                Modifier
                    .height(36.dp)
                    .clip(CircleShape)
                    .background(if (sel) colors.secondaryContainer else Color.Transparent)
                    .then(if (sel) Modifier else Modifier.border(1.dp, colors.outlineVariant, CircleShape))
                    .clickable(role = Role.Checkbox) { onToggle(l) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (sel) {
                    Icon(painterResource(R.drawable.ic_check), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(l, style = MaterialTheme.typography.labelLarge, color = if (sel) colors.onSecondaryContainer else colors.onSurfaceVariant)
            }
        }
    }
}
