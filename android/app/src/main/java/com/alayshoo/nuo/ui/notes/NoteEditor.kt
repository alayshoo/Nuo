package com.alayshoo.nuo.ui.notes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.components.NuoIconButton
import java.time.LocalDateTime

/** Which tray is open under the note. */
private enum class Tray { None, Colour, Link, Delete }

/** How round the note's lower corners go as it draws back from a tray. */
private val Retracted = 28.dp

/**
 * A note, full page, in its own colour: title, then its text or its list,
 * then what it's linked to in the calendar. Pin, calendar and archive sit at
 * the top; colour, the list switch and the bin at the bottom. Colour, the
 * calendar and the bin each open a tray: the note's colour draws back up
 * and the tray sits on the plain page under it. Leaving saves the note; a
 * new one left blank is dropped.
 */
@Composable
internal fun NoteEditor(
    note: Note,
    now: LocalDateTime,
    events: List<CalEvent>,
    onNewEvent: (CalEvent) -> Unit,
    onOpenEvent: (CalEvent) -> Unit,
    onClose: (Note) -> Unit,
    onDelete: (Note) -> Unit,
) {
    var n by remember(note.id) { mutableStateOf(note) }
    var tray by remember(note.id) { mutableStateOf(Tray.None) }
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val bg by animateColorAsState(if (n.tint == null) colors.surfaceContainerLow else n.cardColor(), motion.defaultEffectsSpec(), label = "noteBg")
    val corner by animateDpAsState(if (tray == Tray.None) 0.dp else Retracted, motion.defaultSpatialSpec(), label = "noteCorner")
    val inBin = n.shelf == NoteShelf.Trash
    fun toggle(t: Tray) { tray = if (tray == t) Tray.None else t }
    BackHandler { if (tray != Tray.None) tray = Tray.None else onClose(n) }

    Column(
        Modifier
            .fillMaxSize()
            .background(colors.surface)
            .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
            .imePadding()
            .testTag("note-editor"),
    ) {
        // The note itself, in its colour; it draws back up when a tray opens under it.
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(bottomStart = corner.coerceAtLeast(0.dp), bottomEnd = corner.coerceAtLeast(0.dp)))
                .background(bg),
        ) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                NuoIconButton(R.drawable.ic_back, "Back", { onClose(n) })
                Spacer(Modifier.weight(1f))
                if (inBin) {
                    NuoIconButton(R.drawable.ic_revert, "Put back", { onClose(n.copy(shelf = NoteShelf.Notes)) })
                } else {
                    ToolButton(R.drawable.ic_pin, if (n.pinned) "Unpin" else "Pin", n.pinned) { n = n.copy(pinned = !n.pinned) }
                    ToolButton(R.drawable.ic_tab_calendar, "Link to the calendar", tray == Tray.Link) { toggle(Tray.Link) }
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

                val linked = linkedTo(n, events)
                if (linked.isNotEmpty()) {
                    Text(
                        "In the calendar", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 28.dp, bottom = 8.dp),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        linked.forEach { e ->
                            LinkedEvent(e, now, onOpen = { onOpenEvent(e) }, onUnlink = if (inBin) null else ({ n = n.copy(events = n.events - e.id) }))
                        }
                    }
                }
                if (n.byNuo) {
                    FlowRow(Modifier.padding(top = 20.dp)) { SmallChip(R.drawable.ic_tab_nuo, "Kept by Nuo") }
                }
                Spacer(Modifier.height(24.dp))
            }

            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!inBin) {
                    ToolButton(R.drawable.ic_palette, "Colour", tray == Tray.Colour) { toggle(Tray.Colour) }
                    NuoIconButton(
                        if (n.isList) R.drawable.ic_notes else R.drawable.ic_checklist,
                        if (n.isList) "Make it a note" else "Make it a list",
                        { n = if (n.isList) n.toText() else n.toList() },
                    )
                } else Spacer(Modifier.width(48.dp))
                Spacer(Modifier.weight(1f))
                Text(
                    if (note.id < 0) "New" else editedLabel(note.edited, now),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (!inBin) Spacer(Modifier.width(48.dp))
                ToolButton(R.drawable.ic_trash, if (inBin) "Delete for good" else "Move to bin", tray == Tray.Delete) { toggle(Tray.Delete) }
            }
        }

        // The tray, on the plain page under the note.
        AnimatedVisibility(
            tray != Tray.None,
            enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        ) {
            // Kept while it closes, so it doesn't empty as it goes.
            var shown by remember { mutableStateOf(tray) }
            if (tray != Tray.None) shown = tray
            AnimatedContent(shown, transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) }, label = "tray") { t ->
                when (t) {
                    Tray.Colour -> ColourTray(n.tint) { n = n.copy(tint = it) }
                    Tray.Link -> LinkTray(
                        events.filter { it.id !in n.events && !it.holiday && (if (it.allDay) it.lastDay >= now.toLocalDate() else it.end > now) && !(it.task && it.done) }
                            .sortedBy { it.start }.take(4),
                        now,
                        onNew = { task ->
                            val day = now.toLocalDate().plusDays(1)
                            val start = day.atTime(if (task) 9 else 10, 0)
                            val e = CalEvent(
                                id = System.nanoTime(),
                                title = n.title.ifBlank { n.body.lineSequence().firstOrNull { it.isNotBlank() } ?: n.items.firstOrNull()?.text ?: "" }.ifBlank { "Note" }.take(80),
                                start = start, end = start.plusMinutes(if (task) 30 else 60),
                                tint = n.tint?.let { t -> EventTint.entries.firstOrNull { it.name == t.name } } ?: EventTint.Pink,
                                task = task,
                            )
                            onNewEvent(e)
                            n = n.copy(events = n.events + e.id); tray = Tray.None
                        },
                        onPick = { e -> n = n.copy(events = n.events + e.id); tray = Tray.None },
                    )
                    Tray.Delete -> ConfirmTray(
                        if (inBin) "Delete this note for good? It can't be brought back." else "Move this note to the bin? It stays there for 7 days.",
                        if (inBin) "Delete for good" else "Move to bin",
                        onCancel = { tray = Tray.None },
                        onConfirm = { if (inBin) onDelete(n) else onClose(n.copy(shelf = NoteShelf.Trash, pinned = false)) },
                    )
                    Tray.None -> Spacer(Modifier.height(1.dp))
                }
            }
        }
    }
}

/** An icon button that shows when it's on: a soft round behind it. */
@Composable
private fun ToolButton(icon: Int, description: String, on: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    NuoIconButton(
        icon, description, onClick,
        tint = if (on) colors.primary else colors.onSecondaryContainer,
        modifier = if (on) Modifier.clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)) else Modifier,
    )
}

/** An event or task the note is linked to: its colour, title and when; a tap opens it in the calendar. */
@Composable
private fun LinkedEvent(e: CalEvent, now: LocalDateTime, onOpen: () -> Unit, onUnlink: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface.copy(alpha = 0.55f))
            .clickable(role = Role.Button, onClick = onOpen)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
            .testTag("linked-${e.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        EventMark(e)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.title, style = MaterialTheme.typography.bodyLarge, color = if (e.done) colors.onSurfaceVariant else colors.onSurface,
                textDecoration = if (e.done) TextDecoration.LineThrough else null, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                (if (e.task) "Task  ·  " else "Event  ·  ") + whenLabel(e, now),
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
            )
        }
        if (onUnlink != null) NuoIconButton(R.drawable.ic_close, "Unlink ${e.title}", onUnlink, tint = colors.onSurfaceVariant, iconSize = 16.dp)
        else Spacer(Modifier.height(48.dp))
    }
}

/** A task's ring or an event's dot, in its colour. */
@Composable
private fun EventMark(e: CalEvent) {
    Box(Modifier.size(32.dp).clip(CircleShape).background(e.tint.color.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(if (e.task) R.drawable.ic_kind_task else R.drawable.ic_kind_event), null, tint = e.tint.color, modifier = Modifier.size(18.dp))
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

/** No colour, then the eight, each a solid circle of the colour the note would take; the note's own is ringed. */
@Composable
private fun ColourTray(tint: NoteTint?, onTint: (NoteTint?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp).testTag("colour-tray"),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        (listOf<NoteTint?>(null) + NoteTint.entries).forEach { t ->
            val on = t == tint
            val fill = if (t == null) colors.surfaceContainerLow else t.card(colors.surfaceContainer, isDark())
            Box(
                Modifier
                    .size(38.dp)
                    // The note's own colour: a ring around it, a little apart.
                    .border(2.dp, if (on) colors.onSurface else Color.Transparent, CircleShape)
                    .padding(if (on) 4.dp else 0.dp)
                    .clip(CircleShape)
                    .background(fill)
                    .then(if (t == null) Modifier.border(1.dp, colors.outlineVariant, CircleShape) else Modifier)
                    .clickable(role = Role.RadioButton) { onTint(t) }
                    .semantics { contentDescription = t?.label ?: "No colour" },
            )
        }
    }
}

/** A new task or event from the note, or one already in the calendar to link it to. */
@Composable
private fun LinkTray(upcoming: List<CalEvent>, now: LocalDateTime, onNew: (task: Boolean) -> Unit, onPick: (CalEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 12.dp).testTag("link-tray")) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TrayPill("New task", R.drawable.ic_kind_task, primary = true, Modifier.weight(1f)) { onNew(true) }
            TrayPill("New event", R.drawable.ic_kind_event, primary = true, Modifier.weight(1f)) { onNew(false) }
        }
        if (upcoming.isNotEmpty()) {
            Text("Or link one coming up", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 4.dp))
            upcoming.forEach { e ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button) { onPick(e) }
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EventMark(e)
                    Spacer(Modifier.width(12.dp))
                    Text(e.title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(whenLabel(e, now), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/** In place of the colours: what's about to happen, and a button to do it. */
@Composable
private fun ConfirmTray(line: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 14.dp).testTag("delete-tray")) {
        Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TrayPill("Cancel", null, primary = false, Modifier.weight(1f), onClick = onCancel)
            TrayPill(action, R.drawable.ic_trash, primary = true, Modifier.weight(1f), danger = true, onClick = onConfirm)
        }
    }
}

@Composable
private fun TrayPill(label: String, icon: Int?, primary: Boolean, modifier: Modifier = Modifier, danger: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill = when {
        danger -> colors.error
        primary -> colors.secondaryContainer
        else -> Color.Transparent
    }
    val ink = when {
        danger -> colors.onError
        primary -> colors.onSecondaryContainer
        else -> colors.onSurface
    }
    Row(
        modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(fill)
            .then(if (primary) Modifier else Modifier.border(1.dp, colors.outlineVariant, CircleShape))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, tint = ink, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
    }
}
