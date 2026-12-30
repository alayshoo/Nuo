package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.links.LinkKeys
import com.alayshoo.nuo.ui.notes.BinLine
import com.alayshoo.nuo.ui.notes.Empty
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteCard
import com.alayshoo.nuo.ui.notes.NoteEditor
import com.alayshoo.nuo.ui.notes.NoteItem
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NotesView
import com.alayshoo.nuo.ui.notes.SearchPill
import com.alayshoo.nuo.ui.notes.SectionHead
import com.alayshoo.nuo.ui.notes.changedSince
import com.alayshoo.nuo.ui.notes.shownIn
import java.time.LocalDateTime
import kotlinx.coroutines.delay

/** A note asked for from elsewhere in the app. */
internal sealed interface NoteAsk {
    class Open(val id: Long) : NoteAsk
    class New(val list: Boolean) : NoteAsk
}

/**
 * The note on the page. What's written there is laid over the note as it is
 * now in the store, counted from [base], the note as last kept or opened: so
 * what synced in meanwhile isn't undone.
 */
private class OpenNote(val id: Long, start: Note, private val save: (Note) -> Unit, private val now: () -> LocalDateTime) {
    /** Until it's first kept, a new note is only here. */
    val draft: Note = start
    var isNew by mutableStateOf(false)
    var base: Note = start
    var page: Note = start

    fun keep(stored: Note?) {
        if (stored == null) {
            // Gone from the list while open, it isn't brought back; a new one is kept once there's something in it.
            if (!isNew || page.isBlank) return
            isNew = false
            save(page.copy(edited = now()))
        } else {
            // Links are made and unmade against the note as saved.
            val edited = page.changedSince(base, onto = stored)
            if (edited.copy(edited = stored.edited) != stored) save(edited.copy(edited = now()))
        }
        base = page
    }
}

/** The notes: a wall of them, and the one being read or written open beside it. */
@Composable
internal fun NotesPage(
    store: NotesStore,
    notes: List<Note>,
    links: LinkKeys,
    view: NotesView,
    now: LocalDateTime,
    events: List<CalEvent>,
    keys: Shortcuts,
    /** Goes up each time the search is asked for from the keyboard. */
    searches: Int,
    ask: NoteAsk?,
    onAsked: () -> Unit,
    onOpenEvent: (CalEvent) -> Unit,
    onLink: (Long) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<OpenNote?>(null) }
    // The editor starts afresh each time a note is opened, even the same one.
    var openings by remember { mutableIntStateOf(0) }
    // Goes up as the page changes, so it's kept a moment after the typing stops.
    var typed by remember { mutableIntStateOf(0) }
    fun stored(id: Long) = notes.firstOrNull { it.id == id }
    fun keep() { open?.let { it.keep(stored(it.id)) } }
    fun close() { keep(); open = null }
    fun show(n: Note, new: Boolean = false) {
        keep()
        openings++
        open = OpenNote(n.id, n, links::save, { LocalDateTime.now() }).also { it.isNew = new }
    }
    fun start(list: Boolean) = show(Note(store.newId(), items = if (list) listOf(NoteItem("")) else emptyList(), edited = now), new = true)

    val search = remember { FocusRequester() }
    var searched by remember { mutableIntStateOf(0) }
    LaunchedEffect(searches) { if (searches != searched) { searched = searches; if (searches > 0) search.requestFocus() } }
    // One asked for before the notes have loaded waits for them.
    LaunchedEffect(ask, notes) {
        when (ask) {
            null -> return@LaunchedEffect
            is NoteAsk.New -> start(ask.list)
            is NoteAsk.Open -> show(stored(ask.id) ?: return@LaunchedEffect)
        }
        onAsked()
    }
    LaunchedEffect(view) { if (open != null && ask == null) close() }
    LaunchedEffect(typed) { if (typed > 0) { delay(1_200); keep() } }
    // Deleted elsewhere while open: it closes, once it's been in the list.
    val there = open?.let { stored(it.id) }
    var seen by remember { mutableStateOf<OpenNote?>(null) }
    SideEffect { if (there != null) seen = open }
    LaunchedEffect(there == null, open) { if (there == null && open != null && seen === open) open = null }
    SideEffect { keys.keep = ::keep }
    DisposableEffect(Unit) { onDispose { keys.keep(); keys.keep = {} } }

    var explaining by remember { mutableStateOf(false) }
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize().testTag("notes")) {
        // The note takes a little over half, and leaves at least a column of the wall.
        val pane = (maxWidth * 0.52f).coerceIn(380.dp, 720.dp).coerceAtMost(maxWidth - 260.dp)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().height(ToolRow).padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).focusRequester(search)) { SearchPill(query) { query = it } }
                    Spacer(Modifier.width(12.dp))
                    SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
                    if (view == NotesView.All && open == null) {
                        Spacer(Modifier.width(6.dp))
                        Pill("New list") { start(list = true) }
                        Spacer(Modifier.width(8.dp))
                        NewButton("New note", "new-note") { start(list = false) }
                    }
                }
                val shown = notes.shownIn(view, query)
                val pinned = if (view == NotesView.All) shown.filter { it.pinned } else emptyList()
                val others = shown - pinned.toSet()
                val full = StaggeredGridItemSpan.FullLine
                LazyVerticalStaggeredGrid(
                    StaggeredGridCells.Adaptive(220.dp),
                    Modifier.fillMaxSize().testTag("notes-wall"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalItemSpacing = 12.dp,
                ) {
                    val card: @Composable (Note) -> Unit = { n ->
                        val on = open?.id == n.id
                        Box(if (on) Modifier.border(2.dp, colors.primary, RoundedCornerShape(20.dp)) else Modifier) { NoteCard(n, events, now, true) { if (!on) show(n) } }
                    }
                    if (view == NotesView.Trash && shown.isNotEmpty()) item(key = "bin", span = full) { BinLine(store::emptyBin) }
                    if (shown.isEmpty()) item(key = "empty", span = full) { Empty(view, query) }
                    if (pinned.isNotEmpty()) {
                        item(key = "pinned-head", span = full) { SectionHead("Pinned") }
                        items(pinned, key = { it.id }) { card(it) }
                        if (others.isNotEmpty()) item(key = "others-head", span = full) { SectionHead("Others") }
                    }
                    items(others, key = { it.id }) { card(it) }
                }
            }
            AnimatedVisibility(
                open != null,
                enter = expandHorizontally(spring(dampingRatio = 0.9f, stiffness = 500f), Alignment.Start) + fadeIn(),
                exit = shrinkHorizontally(spring(dampingRatio = 1f, stiffness = 700f), Alignment.Start) + fadeOut(),
            ) {
                // Kept while it closes, so the page doesn't empty as it goes.
                var last by remember { mutableStateOf(open) }
                if (open != null) last = open
                last?.let { o ->
                    key(openings) {
                        NoteEditor(
                            // As stored, for its links and when it was last changed; the words are the editor's own.
                            note = stored(o.id) ?: o.draft,
                            now = now,
                            events = events,
                            onOpenEvent = { close(); onOpenEvent(it) },
                            onLink = { keep(); if (stored(o.id) != null || !o.isNew) onLink(o.id) },
                            onUnlink = { e -> stored(o.id)?.let { links.save(it.copy(events = it.events - e.id)) } },
                            onClose = { o.page = it; close() },
                            onDelete = { if (stored(o.id) != null) store.delete(o.id); open = null },
                            onChange = { if (open === o && it != o.page) { o.page = it; typed++ } },
                            modifier = Modifier.requiredWidth(pane).fillMaxHeight().padding(top = 8.dp, end = 8.dp, bottom = 8.dp).clip(RoundedCornerShape(16.dp)),
                        )
                    }
                }
            }
        }
        SyncProblem(store.unsaved != null, store.unsaved, store.asOf, onRetry = store::reload, onDismiss = store::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && store.syncProblem != null && store.unsaved == null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
}
