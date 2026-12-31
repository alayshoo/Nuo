package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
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
import androidx.compose.foundation.layout.wrapContentWidth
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.links.LinkKeys
import com.alayshoo.nuo.ui.notes.BinLine
import com.alayshoo.nuo.ui.notes.Empty
import com.alayshoo.nuo.ui.notes.Moved
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteCard
import com.alayshoo.nuo.ui.notes.NoteEditor
import com.alayshoo.nuo.ui.notes.NoteItem
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NotesView
import com.alayshoo.nuo.ui.notes.SearchPill
import com.alayshoo.nuo.ui.notes.SectionHead
import com.alayshoo.nuo.ui.notes.UndoMove
import com.alayshoo.nuo.ui.notes.changedSince
import com.alayshoo.nuo.ui.notes.onWall
import com.alayshoo.nuo.ui.notes.rememberWallMotion
import com.alayshoo.nuo.ui.notes.shownIn
import com.alayshoo.nuo.ui.notes.wall
import com.alayshoo.nuo.ui.notes.wallSpring
import com.alayshoo.nuo.ui.notes.withoutBlankLines
import com.alayshoo.nuo.ui.parcels.untracked
import java.time.LocalDateTime
import kotlinx.coroutines.delay

/** A note asked for from elsewhere in the app. */
internal sealed interface NoteAsk {
    class Open(val id: Long) : NoteAsk
    class New(val list: Boolean) : NoteAsk
}

/**
 * The note on the page. What's written there is laid over the note as it is
 * now in the store ([stored]), counted from [base], the note as last kept or
 * opened: so what synced in meanwhile isn't undone.
 *
 * It's saved one save at a time, and only what the store says it kept counts
 * as kept. What couldn't be, as when the disk is full, is only here: it goes
 * with the next save, and what was to follow this one, such as closing the
 * page, doesn't happen.
 */
internal class OpenNote(
    val id: Long,
    start: Note,
    new: Boolean,
    private val stored: () -> Note?,
    private val save: (note: Note, base: Note?, onKept: (Boolean) -> Unit) -> Unit,
    private val now: () -> LocalDateTime = LocalDateTime::now,
) {
    /** Until it's first kept, a new note is only here. */
    val draft: Note = start
    var isNew by mutableStateOf(new)
        private set
    private var base: Note = start
    /** The note as the editor shows it. */
    private var shown: Note = start
    /** Archived, binned or put back on the way out, which the editor doesn't show. */
    private var leaving: Note? = null
    val page: Note get() = leaving?.let { shown.copy(shelf = it.shelf, pinned = it.pinned) } ?: shown

    private var saving = false
    /** Asked to keep again while it was saving. */
    private var again = false
    private val after = mutableListOf<() -> Unit>()

    /** The editor shows [n]. True if that's a change. */
    fun show(n: Note): Boolean = (n != shown).also { shown = n }

    /** Keeps the note as it's left, [n], maybe on another shelf, [then] goes on. */
    fun leave(n: Note, then: () -> Unit) {
        if (n.shelf != shown.shelf) { leaving = n; shown = n.copy(shelf = shown.shelf, pinned = shown.pinned) } else shown = n
        done(then)
    }

    /** Keeps the note as its page closes, without the lines started and never written. */
    fun done(then: (() -> Unit)? = null) { shown = shown.withoutBlankLines(); keep(then) }

    fun keep(then: (() -> Unit)? = null) {
        if (then != null) after += then
        if (saving) again = true else step()
    }

    private fun step() {
        again = false
        val at = stored()
        val sent = page
        // Gone from the list while open, it isn't brought back; a new one is kept once there's something in it.
        val next = when {
            at == null -> sent.takeIf { isNew && !it.isBlank }
            // Links are made and unmade against the note as saved.
            else -> sent.changedSince(base, onto = at).takeIf { it.copy(edited = at.edited) != at }
        }
        if (next == null) {
            if (at != null) base = sent
            val then = after.toList()
            after.clear()
            then.forEach { it() }
            return
        }
        saving = true
        save(next.copy(edited = now()), base.takeIf { !isNew }) { kept ->
            saving = false
            if (kept) {
                base = sent
                isNew = false
                // With what was typed meanwhile.
                if (again || after.isNotEmpty()) step()
            } else {
                again = false; after.clear(); leaving = null
            }
        }
    }

    /** What the editor, showing [on], should show now that the note changed: nothing new if there's something on it not kept yet. */
    fun newer(on: Note): Note? {
        val at = stored()
        if (at == null || isNew || saving || leaving != null) return null
        if (!sameWords(on, base) || sameWords(on, at.copy(pinned = on.pinned))) {
            // Pinned or not by its parcel: the editor follows, whatever is on it, so that's not a change made there.
            if (at.pinned != base.pinned) { base = base.copy(pinned = at.pinned); shown = shown.copy(pinned = at.pinned) }
            return null
        }
        base = at
        shown = at
        return at
    }

    private fun sameWords(a: Note, b: Note) = a.changedSince(b, onto = b) == b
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
    /** The page's width once a chat coming in or going beside it is in its place. */
    room: Dp,
) {
    var query by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<OpenNote?>(null) }
    // The editor starts afresh each time a note is opened, even the same one.
    var openings by remember { mutableIntStateOf(0) }
    // The note just archived, binned or put back, while that can still be undone.
    var moved by remember { mutableStateOf<Moved?>(null) }
    // Goes up as the page changes, so it's kept a moment after the typing stops.
    var typed by remember { mutableIntStateOf(0) }
    // From the store itself: what's called later than it was drawn, as after a pause in the typing, finds the note as it is by then.
    fun stored(id: Long) = store.notes.firstOrNull { it.id == id }?.let(links::shown)
    /** Keeps what's on the page, [then] goes on. What can't be kept stays on the page, with why. */
    fun keep(then: (() -> Unit)? = null) { open.let { if (it == null) then?.invoke() else it.keep(then) } }
    /** As [keep], with the page about to close. */
    fun done(then: () -> Unit) { open.let { if (it == null) then() else it.done(then) } }
    fun close(then: () -> Unit = {}) = done { open = null; then() }
    fun show(n: Note, new: Boolean = false) = done {
        openings++
        open = OpenNote(n.id, n, new, { stored(n.id) }, links::save)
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
    // A note that isn't on the shelf now shown closes.
    LaunchedEffect(view) { open?.let { o -> if (listOf(stored(o.id) ?: o.page).shownIn(view, "").isEmpty()) done { if (open === o) open = null } } }
    LaunchedEffect(typed) { if (typed > 0) { delay(1_200); keep() } }
    // Deleted elsewhere while open: it closes, once it's been in the list.
    val there = open?.let { o -> notes.firstOrNull { it.id == o.id } }
    var seen by remember { mutableStateOf<OpenNote?>(null) }
    SideEffect { if (there != null) seen = open }
    // Not one that has just gone because it couldn't be kept: its words are only on the page.
    LaunchedEffect(there == null, open) { if (there == null && open?.isNew == false && seen === open) open = null }
    SideEffect { keys.keep = ::keep }
    DisposableEffect(Unit) { onDispose { done {}; keys.nothingOpen() } }

    var explaining by remember { mutableStateOf(false) }
    LaunchedEffect(store.syncProblem) { if (store.syncProblem == null) explaining = false }
    val motion = MaterialTheme.motionScheme
    BoxWithConstraints(Modifier.fillMaxSize().testTag("notes")) {
        // The note takes a little over half, and leaves at least a column of the wall.
        fun pane(of: Dp) = (of * 0.52f).coerceIn(380.dp, 720.dp).coerceAtMost(of - 260.dp)
        val across = maxWidth
        val pane = pane(across)
        // The wall is laid out once for where the note and the chat will be, and its cards glide there along with
        // them: following those as they move would lay every card out again, in other columns, at each frame.
        val wall = if (open == null) room else room - pane(room)
        // The row over it goes with the note's edge.
        val out = animateFloatAsState(if (open == null) 0f else 1f, wallSpring(), label = "note")
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    // Read as it's laid out: the page isn't gone through again for each step of the way.
                    Modifier.layout { row, c ->
                        val w = (across - pane * out.value).roundToPx()
                        val placed = row.measure(c.copy(minWidth = w, maxWidth = w))
                        layout(w, placed.height) { placed.place(0, 0) }
                    }.toolRow(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).focusRequester(search).testTag("search")) { SearchPill(query, height = ToolHeight, small = true) { query = it } }
                    Spacer(Modifier.width(12.dp))
                    SyncBadge(store.sync, { if (store.sync == LedgerSync.Failed && store.syncProblem != null) explaining = true else store.reload() })
                    AnimatedVisibility(
                        view == NotesView.All && open == null,
                        enter = fadeIn(motion.defaultEffectsSpec()) + expandHorizontally(wallSpring(IntSize.VisibilityThreshold)),
                        exit = fadeOut(motion.fastEffectsSpec()) + shrinkHorizontally(wallSpring(IntSize.VisibilityThreshold)),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.width(6.dp))
                            Pill("New list") { start(list = true) }
                            Spacer(Modifier.width(12.dp))
                            NewButton("New note", "new-note") { start(list = false) }
                        }
                    }
                }
                val shown = remember(notes, view, query) { notes.shownIn(view, query) }
                val pinned = remember(shown, view) { if (view == NotesView.All) shown.filter { it.pinned } else emptyList() }
                val others = remember(shown, pinned) { shown - pinned.toSet() }
                val full = StaggeredGridItemSpan.FullLine
                // Under the note and as far as a chat is still to go, so cards on their way aren't cut off.
                val whole = max(room, across)
                val end = 16.dp + whole - wall
                val motions = rememberWallMotion()
                LazyVerticalStaggeredGrid(
                    StaggeredGridCells.Adaptive(220.dp),
                    Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(whole).fillMaxHeight().testTag("notes-wall")
                        .wall(motions, listOf(view, pinned.map { it.id }, others.map { it.id }), start = 16.dp, end = end),
                    motions.state,
                    contentPadding = PaddingValues(start = 16.dp, end = end, top = 4.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalItemSpacing = 12.dp,
                ) {
                    val card: @Composable (Note) -> Unit = { n ->
                        val on = open?.id == n.id
                        NoteCard(n, events, now, true, motions, open = on) { if (!on) show(n) }
                    }
                    if (view == NotesView.Trash && shown.isNotEmpty()) item(key = "bin", span = full) { BinLine(store::emptyBin, Modifier.onWall(motions, "bin")) }
                    if (shown.isEmpty()) item(key = "empty", span = full) { Empty(view, query, Modifier.onWall(motions, "empty")) }
                    if (pinned.isNotEmpty()) {
                        item(key = "pinned-head", span = full) { SectionHead("Pinned", Modifier.onWall(motions, "pinned-head")) }
                        items(pinned, key = { it.id }) { card(it) }
                        if (others.isNotEmpty()) item(key = "others-head", span = full) { SectionHead("Others", Modifier.onWall(motions, "others-head")) }
                    }
                    items(others, key = { it.id }) { card(it) }
                }
            }
            AnimatedVisibility(
                open != null,
                Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally(wallSpring(IntOffset.VisibilityThreshold)) { it },
                exit = slideOutHorizontally(wallSpring(IntOffset.VisibilityThreshold)) { it },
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
                            onOpenEvent = { close { onOpenEvent(it) } },
                            onLink = { keep { if (stored(o.id) != null) onLink(o.id) } },
                            onUnlink = { e -> stored(o.id)?.let { links.save(it.copy(events = it.events - e.id)) } },
                            onStopTracking = { stored(o.id)?.let { links.save(it.untracked()) } },
                            onClose = { n ->
                                if (open === o) {
                                    val before = stored(o.id)
                                    val from = before?.shelf ?: o.draft.shelf
                                    o.leave(n) {
                                        // Not for one dropped because nothing was ever written in it.
                                        val after = stored(o.id)
                                        if (after != null && after.shelf != from) {
                                            val only = before != null && after.copy(shelf = from, pinned = before.pinned, edited = before.edited) == before
                                            moved = Moved(o.id, from, after.shelf, before?.pinned ?: false, before?.edited?.takeIf { only })
                                        }
                                        if (open === o) open = null
                                    }
                                }
                            },
                            onDelete = { if (stored(o.id) != null) store.delete(o.id); open = null },
                            onChange = { if (open === o && o.show(it)) typed++ },
                            newer = { shown -> if (open === o) o.newer(shown) else null },
                            modifier = Modifier.requiredWidth(pane).fillMaxHeight().padding(top = 8.dp, end = 8.dp, bottom = 8.dp).clip(RoundedCornerShape(16.dp)),
                        )
                    }
                }
            }
        }
        UndoMove(moved, Modifier.align(Alignment.BottomStart).padding(20.dp), onGone = { moved = null }) { m ->
            moved = null
            fun back() { stored(m.id)?.let { n -> links.save(m.back(n), n) } }
            // Opened again from where it went, it closes first, with what was written there kept.
            if (open?.id == m.id) close(::back) else back()
        }
        SyncProblem(store.unsaved != null, store.unsaved, store.asOf, onRetry = store::reload, onDismiss = store::clearUnsaved, title = "That change wasn't saved", retry = "Sync again")
        SyncProblem(explaining && store.syncProblem != null && store.unsaved == null, store.syncProblem, store.asOf, onRetry = store::reload, onDismiss = { explaining = false })
    }
}
