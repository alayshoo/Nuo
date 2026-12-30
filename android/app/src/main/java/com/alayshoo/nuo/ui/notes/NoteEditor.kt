package com.alayshoo.nuo.ui.notes

import androidx.compose.runtime.key
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.parcels.LinkedParcel
import com.alayshoo.nuo.ui.parcels.stickOut
import java.time.LocalDateTime

/** Which tray is open under the note. */
private enum class Tray { None, Colour, Delete }

/** How round the note's lower corners go as it draws back from a tray. */
private val Retracted = 28.dp

/**
 * A note, full page, in its own colour: title, then its text or its list,
 * then what it's linked to. Pin, link and archive sit at the top; colour,
 * the list switch and the bin at the bottom. Archive and the bin act at once
 * and close the note, as the wall then offers to undo it; only deleting for
 * good, from the bin, asks first. That and colour open a tray: the note's
 * colour draws back up and the tray sits on the plain page under it. Leaving
 * saves the note; a new one left blank is dropped.
 */
@Composable
internal fun NoteEditor(
    note: Note,
    now: LocalDateTime,
    events: List<CalEvent>,
    onOpenEvent: (CalEvent) -> Unit,
    /** Opens the link page for the note as it stands. */
    onLink: (Note) -> Unit,
    onUnlink: (CalEvent) -> Unit,
    onStopTracking: () -> Unit = {},
    onClose: (Note) -> Unit,
    onDelete: (Note) -> Unit,
    /** The note as it stands on the page, at every change, so leaving some other way keeps it too. */
    onChange: (Note) -> Unit = {},
    /** Asked when the note as kept changes: what the page should show instead, if it has nothing of its own to lose. */
    newer: (Note) -> Note? = { null },
    /** How much of its colour the status bar takes: none while it's still rising into place. */
    band: Float = 1f,
    modifier: Modifier = Modifier,
) {
    var n by remember(note.id) { mutableStateOf(note) }
    // Undo and redo: each change, typing run together into one while it keeps on in the same field.
    val past = remember(note.id) { androidx.compose.runtime.mutableStateListOf<Note>() }
    val future = remember(note.id) { androidx.compose.runtime.mutableStateListOf<Note>() }
    var typing by remember(note.id) { mutableStateOf<String?>(null) }
    var typedAt by remember(note.id) { androidx.compose.runtime.mutableLongStateOf(0L) }
    fun edit(next: Note, field: String? = null) {
        if (next == n) return
        val at = System.currentTimeMillis()
        if (field == null || field != typing || at - typedAt > 1500) {
            past.add(n)
            if (past.size > 200) past.removeAt(0)
        }
        future.clear(); typing = field; typedAt = at
        n = next
    }
    fun undo() { past.removeLastOrNull()?.let { future.add(n); n = it; typing = null } }
    fun redo() { future.removeLastOrNull()?.let { past.add(n); n = it; typing = null } }
    // Pinned or not by its parcel meanwhile (see NotesTab): the page follows, and undoing doesn't undo it.
    androidx.compose.runtime.LaunchedEffect(note.pinned) {
        // The page's own change, now saved, isn't one to follow.
        if (n.pinned == note.pinned) return@LaunchedEffect
        // First what else changed with it, while the page still is as it was kept.
        newer(n)?.let { edit(it) }
        n = n.copy(pinned = note.pinned)
        past.replaceAll { it.copy(pinned = note.pinned) }
        future.replaceAll { it.copy(pinned = note.pinned) }
    }
    // Turning a list with ticked lines into a note asks first what becomes of them.
    var askTicked by remember(note.id) { mutableStateOf(false) }
    androidx.compose.runtime.SideEffect { onChange(n) }
    androidx.compose.runtime.LaunchedEffect(note) { newer(n)?.let { edit(it) } }
    var tray by remember(note.id) { mutableStateOf(Tray.None) }
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val bg by animateColorAsState(if (n.tint == null) colors.surfaceContainerLow else n.cardColor(), motion.defaultEffectsSpec(), label = "noteBg")
    val corner by animateDpAsState(if (tray == Tray.None) 0.dp else Retracted, motion.defaultSpatialSpec(), label = "noteCorner")
    val inBin = n.shelf == NoteShelf.Trash
    fun toggle(t: Tray) { tray = if (tray == t) Tray.None else t }
    BackHandler { if (askTicked) askTicked = false else if (tray != Tray.None) tray = Tray.None else onClose(n) }
    com.alayshoo.nuo.ui.components.TintTopBand(bg.copy(alpha = bg.alpha * band))
    // A new note is there to be written in: once it has risen into place, the cursor goes to it.
    val write = remember(note.id) { FocusRequester() }
    var writeItem by remember(note.id) { mutableStateOf<Long?>(null) }
    val landed = band > 0.95f
    androidx.compose.runtime.LaunchedEffect(landed) {
        if (landed && note.id == DraftId && n.isBlank) { if (n.isList) writeItem = n.items.first().id else write.requestFocus() }
    }

    Box(modifier.fillMaxSize()) {
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.surface)
            .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
            .imePadding()
            .testTag("note-editor"),
    ) {
        // The note itself, in its colour; it draws back up when a tray opens under it.
        Box(Modifier.weight(1f).fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(bottomStart = corner.coerceAtLeast(0.dp), bottomEnd = corner.coerceAtLeast(0.dp)))
                .background(bg),
        ) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                NuoIconButton(R.drawable.ic_back, "Back", { onClose(n) })
                Spacer(Modifier.weight(1f))
                if (!inBin) {
                    val off = colors.onSecondaryContainer.copy(alpha = 0.32f)
                    NuoIconButton(
                        R.drawable.ic_undo, "Undo", { undo() }, tint = if (past.isEmpty()) off else colors.onSecondaryContainer,
                        modifier = Modifier.semantics { if (past.isEmpty()) disabled() },
                    )
                    NuoIconButton(
                        R.drawable.ic_redo, "Redo", { redo() }, tint = if (future.isEmpty()) off else colors.onSecondaryContainer,
                        modifier = Modifier.semantics { if (future.isEmpty()) disabled() },
                    )
                    // Undo and redo, apart from what acts on the note as a whole.
                    Box(Modifier.padding(horizontal = 6.dp).size(1.dp, 24.dp).background(colors.onSurface.copy(alpha = 0.12f)))
                }
                if (inBin) {
                    NuoIconButton(R.drawable.ic_revert, "Put back", { onClose(n.copy(shelf = NoteShelf.Notes)) })
                } else {
                    ToolButton(R.drawable.ic_pin, if (n.pinned) "Unpin" else "Pin", n.pinned) { edit(n.copy(pinned = !n.pinned)) }
                    NuoIconButton(R.drawable.ic_link, "Link", { tray = Tray.None; onLink(n) })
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
                // One line, though it may wrap: Enter goes on to the note instead of breaking it.
                val focus = androidx.compose.ui.platform.LocalFocusManager.current
                val input = androidx.compose.ui.platform.LocalInputModeManager.current
                Field(
                    n.title, { edit(n.copy(title = oneLine(it)), "title") }, "Title",
                    MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                    Modifier.padding(top = 8.dp, bottom = 12.dp).testTag("note-title"),
                    onEnter = {
                        focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Next)
                        // On a keyboard, a line's tick box takes focus before its words do.
                        if (input.inputMode == androidx.compose.ui.input.InputMode.Keyboard && n.items.any { !it.done }) focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Next)
                    },
                )
                if (n.isList) ListEditor(n.items, { n.items }, writeItem, { writeItem = it }) { items, field -> edit(n.copy(items = items), field) }
                else Field(n.body, { edit(n.copy(body = it), "body") }, "Note", MaterialTheme.typography.bodyLarge, Modifier.fillMaxWidth().testTag("note-body"), write)

                // Links are made and unmade on the link page, so they're read from the note as saved.
                val linked = linkedTo(note, events, now)
                if (linked.isNotEmpty() || note.parcel != null) {
                    Text(
                        "Linked", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 28.dp, bottom = 8.dp),
                    )
                    // Out a little to each side, so their round corners sit well under the word above.
                    Column(Modifier.stickOut(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        note.parcel?.let { LinkedParcel(it, now, java.time.ZoneId.systemDefault(), onStop = if (inBin) null else onStopTracking) }
                        linked.forEach { e ->
                            LinkedEvent(e, now, onOpen = { onOpenEvent(e) }, onUnlink = if (inBin) null else ({ onUnlink(e) }))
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
                        {
                            tray = Tray.None
                            if (n.isList && n.items.any { it.done && it.text.isNotBlank() }) askTicked = true
                            else edit(if (n.isList) n.toText(keepTicked = false) else n.toList())
                        },
                    )
                } else Spacer(Modifier.width(48.dp))
                Spacer(Modifier.weight(1f))
                Text(
                    if (note.id == DraftId) "New" else editedLabel(note.edited, now),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (!inBin) Spacer(Modifier.width(48.dp))
                ToolButton(R.drawable.ic_trash, if (inBin) "Delete for good" else "Move to bin", tray == Tray.Delete) {
                    if (inBin) toggle(Tray.Delete) else onClose(n.copy(shelf = NoteShelf.Trash, pinned = false))
                }
            }
        }
        // With a tray open, a tap anywhere on the note closes it.
        if (tray != Tray.None) Box(
            Modifier
                .matchParentSize()
                .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { tray = Tray.None }
                .semantics { contentDescription = "Close" }
                .testTag("tray-outside"),
        )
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
                    Tray.Colour -> ColourTray(n.tint) { edit(n.copy(tint = it)) }
                    Tray.Delete -> ConfirmTray(
                        "Delete this note for good? It can't be brought back.", "Delete for good",
                        onCancel = { tray = Tray.None },
                        onConfirm = { onDelete(n) },
                    )
                    Tray.None -> Spacer(Modifier.height(1.dp))
                }
            }
        }
    }
    if (askTicked || n.isList) TickedModal(
        visible = askTicked,
        count = n.items.count { it.done && it.text.isNotBlank() },
        onKeep = { askTicked = false; edit(n.toText(keepTicked = true)) },
        onDrop = { askTicked = false; edit(n.toText(keepTicked = false)) },
        onCancel = { askTicked = false },
    )
    }
}

/**
 * Turning a list with ticked lines into a note: a small card over the dimmed
 * note asks whether those lines come along. A tap off it changes nothing.
 */
@Composable
private fun TickedModal(visible: Boolean, count: Int, onKeep: () -> Unit, onDrop: () -> Unit, onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    com.alayshoo.nuo.ui.calendar.Scrim(visible, onCancel)
    AnimatedVisibility(
        visible,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(motion.defaultEffectsSpec()) + androidx.compose.animation.scaleIn(motion.defaultSpatialSpec(), initialScale = 0.9f),
        exit = fadeOut(motion.fastEffectsSpec()) + androidx.compose.animation.scaleOut(motion.fastSpatialSpec(), targetScale = 0.95f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier
                    .padding(horizontal = 28.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(colors.surfaceContainerHigh)
                    .clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}
                    .padding(24.dp)
                    .testTag("ticked-modal"),
            ) {
                Text("Keep the ticked lines?", style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                Spacer(Modifier.height(10.dp))
                Text(
                    if (count == 1) "One line is ticked off. It can come into the note as text, or be left out."
                    else "$count lines are ticked off. They can come into the note as text, or be left out.",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(22.dp))
                TrayPill("Keep them", null, primary = true, Modifier.fillMaxWidth(), onClick = onKeep)
                Spacer(Modifier.height(10.dp))
                TrayPill("Leave them out", null, primary = false, Modifier.fillMaxWidth(), onClick = onDrop)
                Spacer(Modifier.height(4.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        "Cancel", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                        modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onCancel).padding(horizontal = 20.dp, vertical = 14.dp),
                    )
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
        com.alayshoo.nuo.ui.links.EventMark(e)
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

/** A list's lines become text, one per line; ticked ones come too, after the rest, only if [keepTicked]. */
private fun Note.toText(keepTicked: Boolean) = copy(
    body = (items.filter { !it.done } + if (keepTicked) items.filter { it.done } else emptyList())
        .filter { it.text.isNotBlank() }.joinToString("\n") { it.text },
    items = emptyList(),
)

/** Each line of the text becomes a line of the list. */
private fun Note.toList() = copy(items = body.lines().filter { it.isNotBlank() }.map { NoteItem(it.trim()) }.ifEmpty { listOf(NoteItem("")) }, body = "")

/** Text on the page. With [onEnter], Enter does that instead of breaking the line, on screen or on a keyboard. */
@Composable
private fun Field(
    value: String, onValue: (String) -> Unit, hint: String, style: TextStyle, modifier: Modifier = Modifier, focus: FocusRequester? = null,
    onEnter: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Box(modifier) {
        if (value.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant.copy(alpha = 0.7f))
        BasicTextField(
            value, onValue,
            textStyle = style.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = if (onEnter == null) ImeAction.Default else ImeAction.Next),
            keyboardActions = if (onEnter == null) KeyboardActions.Default else KeyboardActions(onNext = { onEnter() }),
            modifier = Modifier.fillMaxWidth().then(if (focus != null) Modifier.focusRequester(focus) else Modifier).then(
                if (onEnter == null) Modifier else Modifier.onPreviewKeyEvent {
                    if (it.key != Key.Enter && it.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                    if (it.type == KeyEventType.KeyDown) onEnter()
                    true
                },
            ),
        )
    }
}

/**
 * The lines still to do, a row to add one, then the ticked ones under a line.
 * Ticking one plays out where it is (the box fills with a bounce, a line
 * strikes through the words) before it moves down to the ticked ones, and it
 * eases into its new place; unticking runs the same the other way.
 * The keyboard's Next starts another line under the one being written.
 */
@Composable
private fun ListEditor(
    items: List<NoteItem>,
    /** The lines as they are at this moment: a keyboard can correct a word and press Next before the page has caught up. */
    current: () -> List<NoteItem>,
    /** The line the cursor is to go to, until it has. */
    write: Long?,
    onWrite: (Long?) -> Unit,
    onItems: (List<NoteItem>, field: String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Lines just ticked or unticked, by the group they were in: the change is made at once (so saving,
    // undo and quick taps all see it) but the line stays in its old group while the strike plays.
    val turning = remember { androidx.compose.runtime.mutableStateMapOf<Long, Boolean>() }
    fun groupOf(item: NoteItem) = turning[item.id] ?: item.done
    // Lines that have just moved between groups: only they ease in; the rest are simply there.
    val moved = remember { mutableSetOf<Long>() }
    fun replace(id: Long, f: (NoteItem) -> NoteItem) = current().map { if (it.id == id) f(it) else it }
    fun add(after: NoteItem? = null) {
        val items = current()
        // A line left empty is already the next one.
        if (after != null && items.none { it.id == after.id && it.text.isNotBlank() }) return
        val new = NoteItem("")
        val at = if (after == null) items.size else items.indexOfFirst { it.id == after.id } + 1
        onItems(items.take(at) + new + items.drop(at), null)
        onWrite(new.id)
    }
    @Composable
    fun line(item: NoteItem) {
        val focus = remember { FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(write == item.id) { if (write == item.id) { focus.requestFocus(); onWrite(null) } }
        val shownDone = item.done
        // 0 to 1 as the line is struck: the words' line draws across, the box fills.
        val strike by animateFloatAsState(
            if (shownDone) 1f else 0f,
            androidx.compose.animation.core.tween(260, easing = androidx.compose.animation.core.FastOutSlowInEasing),
            label = "strike",
        )
        val pop by animateFloatAsState(
            if (turning.containsKey(item.id)) 1.25f else 1f,
            androidx.compose.animation.core.spring(dampingRatio = 0.4f, stiffness = 700f),
            label = "tickPop",
        )
        // Arriving in its group (a ticked line moving down, or back up), it eases in.
        val arrive = remember { androidx.compose.animation.core.MutableTransitionState(!moved.remove(item.id)).apply { targetState = true } }
        AnimatedVisibility(
            arrive,
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
        ) {
            Row(Modifier.fillMaxWidth().height(44.dp).testTag("item-${item.text}"), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Checkbox) {
                            val was = groupOf(item)
                            turning[item.id] = was
                            onItems(replace(item.id) { it.copy(done = !item.done) }, null)
                            scope.launch {
                                kotlinx.coroutines.delay(320)
                                if (turning[item.id] == was) {
                                    turning.remove(item.id)
                                    moved.add(item.id)
                                }
                            }
                        }
                        .semantics {
                            contentDescription = if (shownDone) "Untick ${item.text}" else "Tick ${item.text}"
                            toggleableState = androidx.compose.ui.state.ToggleableState(shownDone)
                        },
                    contentAlignment = Alignment.Center,
                ) { Tick(shownDone, modifier = Modifier.graphicsLayer { scaleX = pop; scaleY = pop }) }
                Spacer(Modifier.width(6.dp))
                Box(Modifier.weight(1f)) {
                    val ink = androidx.compose.ui.graphics.lerp(colors.onSurface, colors.onSurfaceVariant, strike)
                    val style = MaterialTheme.typography.bodyLarge.copy(color = ink)
                    if (item.text.isEmpty()) Text("List item", style = style, color = colors.onSurfaceVariant.copy(alpha = 0.7f))
                    // The strike: a line drawn across the words, as far as it has got.
                    var width by remember { androidx.compose.runtime.mutableIntStateOf(0) }
                    BasicTextField(
                        item.text, { t -> onItems(replace(item.id) { it.copy(text = t) }, "item-${item.id}") },
                        singleLine = true, textStyle = style, cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                        keyboardActions = KeyboardActions(onNext = { add(item) }),
                        onTextLayout = { width = it.size.width.coerceAtMost(it.getLineRight(0).toInt().coerceAtLeast(0)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focus)
                            .drawWithContent {
                                drawContent()
                                if (strike > 0f && width > 0) {
                                    val y = size.height / 2f
                                    drawLine(ink, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(width * strike, y), strokeWidth = 1.5.dp.toPx())
                                }
                            },
                    )
                }
                NuoIconButton(R.drawable.ic_close, "Remove ${item.text}", { onItems(current().filter { it.id != item.id }, null) }, tint = colors.onSurfaceVariant, iconSize = 16.dp)
            }
        }
    }
    items.filter { !groupOf(it) }.forEach { key(it.id) { line(it) } }
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button) { add() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(6.dp))
        Text("List item", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
    }
    val done = items.filter { groupOf(it) }
    if (done.isNotEmpty()) {
        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.onSurface.copy(alpha = 0.08f))
        Text("${done.size} ticked", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp, bottom = 4.dp))
        done.forEach { key(it.id) { line(it) } }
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
                    .border(1.dp, colors.onSurface.copy(alpha = 0.22f), CircleShape)
                    .clickable(role = Role.RadioButton) { onTint(t) }
                    .semantics { contentDescription = t?.label ?: "No colour"; selected = on },
            )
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
