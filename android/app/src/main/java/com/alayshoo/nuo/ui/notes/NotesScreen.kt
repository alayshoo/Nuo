package com.alayshoo.nuo.ui.notes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.hm
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.parcels.untracked
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** The calendar's sheet springs: up softly without overshooting, down a little quicker. */
private val NoteIn = spring<androidx.compose.ui.unit.IntOffset>(dampingRatio = 0.86f, stiffness = 420f)
private val NoteOut = spring<androidx.compose.ui.unit.IntOffset>(dampingRatio = 1f, stiffness = 650f)
private val PageInset = 16.dp

/** The page is dark: note colours go deep rather than light. */
@Composable
internal fun isDark(): Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f

/** A note's card colour, or the plain card colour for one without. */
@Composable
internal fun Note.cardColor(): Color {
    val base = MaterialTheme.colorScheme.surfaceContainer
    return tint?.card(base, isDark()) ?: base
}

/**
 * The Notes tab: a wall of notes in two columns (or one), pinned ones first,
 * with search at the top. Tapping a note opens it full page;
 * the buttons at the bottom start a new note or a new list.
 */
@Composable
fun NotesTab(
    notes: List<Note>,
    view: NotesView,
    onView: (NotesView) -> Unit,
    /** A note saved: a new one joins the wall, a changed one takes its old place. With it, the note as the page had it before. */
    onSave: (Note, base: Note?) -> Unit,
    /** Gone for good, from the bin. */
    onDelete: (Note) -> Unit,
    onEmptyBin: () -> Unit,
    onOpenMenu: () -> Unit,
    now: LocalDateTime,
    /** The calendar's events and tasks, to show and pick the ones a note is linked to. */
    events: List<CalEvent> = emptyList(),
    /** Opens the link page for the note with this id. */
    onLink: (Long) -> Unit = {},
    /** Opens an event or task in the calendar. */
    onOpenEvent: (CalEvent) -> Unit = {},
    /** A note to open, asked for from the calendar or the widget; [NewNoteRequest] for a new one. */
    openRequest: Long? = null,
    onOpenRequestShown: () -> Unit = {},
    /** The id a new note is kept under until the server gives it one. */
    newId: () -> Long = { -System.nanoTime() },
    sync: com.alayshoo.nuo.server.LedgerSync = com.alayshoo.nuo.server.LedgerSync.Synced,
    onSync: () -> Unit = {},
    syncProblem: String? = null,
    asOf: Long? = null,
    /** Why the last change wasn't saved, until it's been read. */
    unsaved: String? = null,
    onUnsavedRead: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var grid by rememberSaveable { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf("") }
    // The note open full page: an existing one by id, or a new one being written.
    var openId by rememberSaveable { mutableStateOf<Long?>(null) }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    // Counts each time a note is opened: the editor starts afresh for each, even a new draft
    // after another (they share an id) or the same note opened again as it slides away.
    var opening by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    fun openNote(id: Long) { opening++; draft = null; openId = id }
    fun openDraft(kind: String) { opening++; openId = null; draft = kind }
    // The note just put away or taken out, while that can still be undone.
    var moved by androidx.compose.runtime.remember { mutableStateOf<Moved?>(null) }
    // Why the sync failed, opened from the warning.
    var explaining by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(syncProblem) { if (syncProblem == null) explaining = false }
    // The open note as it stands, kept if the tab is left from the Dock with it open.
    val onPage = androidx.compose.runtime.remember { mutableStateOf<Note?>(null) }
    // By identity: references to the same local function read as equal whatever they hold,
    // which would leave the first note's keep here for every note after it.
    val keepOnLeave = androidx.compose.runtime.remember { mutableStateOf<((Note, Boolean) -> Unit)?>(null, androidx.compose.runtime.referentialEqualityPolicy()) }
    androidx.compose.runtime.LaunchedEffect(openRequest) {
        if (openRequest == null) return@LaunchedEffect
        // The one already open: it stays as it is on the page.
        if (openRequest != NewNoteRequest && openRequest == openId) { onOpenRequestShown(); return@LaunchedEffect }
        // Asked for another (as from the widget) with one open here: that one is kept first.
        onPage.value?.let { n -> keepOnLeave.value?.invoke(n, true) }
        if (openRequest == NewNoteRequest) openDraft("note") else openNote(openRequest)
        onOpenRequestShown()
    }
    val shown = notes.shownIn(view, query)
    val pinned = if (view == NotesView.All) shown.filter { it.pinned } else emptyList()
    val others = shown - pinned.toSet()
    val open = openId?.let { id -> notes.firstOrNull { it.id == id } }
        ?: draft?.let { kind -> Note(id = DraftId, items = if (kind == "list") listOf(NoteItem("")) else emptyList(), edited = now) }
    // The open note gone from the list while open (deleted elsewhere, or the bin emptied): it
    // closes, and what was on the page goes with it rather than coming back as a new note.
    // Only once it's been seen: one asked for before the notes have loaded waits for them.
    val seenOpen = androidx.compose.runtime.remember { mutableStateOf<Long?>(null) }
    androidx.compose.runtime.SideEffect { if (open != null && openId != null) seenOpen.value = openId }
    androidx.compose.runtime.LaunchedEffect(open == null, openId) {
        if (openId != null && open == null && seenOpen.value == openId) { openId = null; onPage.value = null; seenOpen.value = null }
    }

    Box(modifier.fillMaxSize().testTag("notes")) {
        val full = StaggeredGridItemSpan.FullLine
        val wall = rememberWallMotion()
        LazyVerticalStaggeredGrid(
            state = wall.state,
            columns = StaggeredGridCells.Fixed(if (grid) 2 else 1),
            contentPadding = PaddingValues(start = PageInset, end = PageInset, top = TopBarBottom, bottom = 112.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalItemSpacing = 10.dp,
            modifier = Modifier.fillMaxSize().testTag("notes-wall").wall(wall, listOf(grid, view, pinned.map { it.id }, others.map { it.id }), start = PageInset, end = PageInset),
        ) {
            item(key = "search", span = full) { SearchPill(query) { query = it } }
            if (view == NotesView.Trash && shown.isNotEmpty()) {
                item(key = "bin", span = full) { BinLine(onEmptyBin, Modifier.onWall(wall, "bin")) }
            }
            if (shown.isEmpty()) {
                item(key = "empty", span = full) { Empty(view, query, Modifier.onWall(wall, "empty")) }
            }
            if (pinned.isNotEmpty()) {
                item(key = "pinned-head", span = full) { SectionHead("Pinned", Modifier.onWall(wall, "pinned-head")) }
                items(pinned, key = { it.id }) { NoteCard(it, events, now, grid, wall) { openNote(it.id) } }
                if (others.isNotEmpty()) item(key = "others-head", span = full) { SectionHead("Others", Modifier.onWall(wall, "others-head")) }
            }
            items(others, key = { it.id }) { NoteCard(it, events, now, grid, wall) { openNote(it.id) } }
        }
        NuoTopBar(
            title = view.title,
            onOpenMenu = onOpenMenu,
            actions = {
                com.alayshoo.nuo.ui.finance.SyncBadge(sync, { if (sync == com.alayshoo.nuo.server.LedgerSync.Failed && syncProblem != null) explaining = true else onSync() })
                NuoIconButton(
                    icon = if (grid) R.drawable.ic_view_list else R.drawable.ic_view_grid,
                    contentDescription = if (grid) "Show as a list" else "Show as a grid",
                    onClick = { grid = !grid },
                )
            },
        )
        if (view != NotesView.Trash && view != NotesView.Archive) {
            NewButtons(
                onNote = { openDraft("note") },
                onList = { openDraft("list") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 20.dp),
            )
        }

        // Beside the buttons, or above them where the text is too large for both to fit.
        val besideButtons = androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.05f
        UndoMove(moved, Modifier.align(Alignment.BottomStart).padding(start = 20.dp, bottom = if (besideButtons) 20.dp else 88.dp), onGone = { moved = null }) { m ->
            moved = null
            // As it is now: only where it was comes back, not what it said.
            notes.firstOrNull { it.id == m.id }?.let { n -> onSave(m.back(n), n) }
        }

        // Kept, and left open, when the app goes to the background: it may be locked, or its
        // process ended, before it's back.
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
        androidx.compose.runtime.DisposableEffect(lifecycle) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) onPage.value?.let { n -> keepOnLeave.value?.invoke(n, false) }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                onPage.value?.let { n -> keepOnLeave.value?.invoke(n, true) }
            }
        }
        com.alayshoo.nuo.ui.components.KeptBeforeClosing { onPage.value?.let { n -> keepOnLeave.value?.invoke(n, false) } }
        // A note opens as an event does: rising from the bottom over a dimmed wall, on the same springs.
        com.alayshoo.nuo.ui.calendar.Scrim(open != null, onDismiss = {})
        AnimatedVisibility(
            visible = open != null,
            enter = slideInVertically(NoteIn) { it },
            exit = slideOutVertically(NoteOut) { it },
        ) {
            // How far up it is: its top corners round off while it travels, and the status bar takes its colour as it arrives.
            val up by transition.animateFloat({ spring(dampingRatio = 1f, stiffness = 420f) }, label = "noteUp") { if (it == androidx.compose.animation.EnterExitState.Visible) 1f else 0f }
            // Kept while it fades out, so the page doesn't empty as it goes.
            var last by androidx.compose.runtime.remember { mutableStateOf(open) }
            if (open != null) last = open
            last?.let { note -> androidx.compose.runtime.key(opening) {
                // The note as the editor last had it saved (opened, or kept on the way to the link
                // page): what's kept is what was changed since, laid over the note as it is now, so
                // what synced in meanwhile isn't undone. Closed, it's what was kept, which is what
                // the editor still holds if the note is opened again as it slides away.
                val opened = androidx.compose.runtime.remember(note.id) { mutableStateOf(note) }
                // Tracking a parcel, or its arriving, pins the note or puts that back: not a change made on the page.
                androidx.compose.runtime.LaunchedEffect(note.pinned) { opened.value = opened.value.copy(pinned = note.pinned) }
                // Keeps what's on the page and closes it, however it's left; or, with [close]
                // false, keeps it and leaves it open, counting later changes from it.
                fun keep(closed: Note, close: Boolean) {
                    // Once only: a second Back as it fades out would keep a new note twice.
                    if (openId == null && draft == null) return
                    // Links were made and unmade on the link page, against the note as saved.
                    val changed = if (closed.id == DraftId) closed.copy(events = note.events, parcel = note.parcel) else closed.changedSince(opened.value, onto = note)
                    val edited = if (close) changed.withoutBlankLines() else changed
                    val isNew = edited.id == DraftId
                    var keptId: Long? = null
                    when {
                        isNew && edited.isBlank -> {}
                        isNew -> { val id = newId(); keptId = id; onSave(edited.copy(id = id, edited = now), null) }
                        edited.copy(edited = note.edited) != note -> onSave(edited.copy(edited = now), opened.value)
                    }
                    if (close && edited.shelf != note.shelf && !(isNew && edited.isBlank)) {
                        val only = !isNew && edited.copy(shelf = note.shelf, pinned = note.pinned) == note
                        moved = Moved(keptId ?: note.id, note.shelf, edited.shelf, pinned = if (isNew) false else note.pinned, edited = note.edited.takeIf { only })
                    }
                    if (!isNew) opened.value = closed
                    if (close) { openId = null; draft = null; onPage.value = null }
                    else if (keptId != null) {
                        // A new note kept: it stays open as the note it now is.
                        opened.value = closed.copy(id = keptId); onPage.value = closed.copy(id = keptId)
                        openId = keptId; draft = null
                        // Refused by the store, it never shows: then the page closes, as for a note gone.
                        seenOpen.value = keptId
                    }
                }
                keepOnLeave.value = ::keep
                NoteEditor(
                    band = up * up * up,
                    modifier = Modifier.clip(RoundedCornerShape(topStart = 28.dp * (1f - up), topEnd = 28.dp * (1f - up))),
                    note = note,
                    now = now,
                    events = events,
                    onChange = { if (open != null) onPage.value = it },
                    // Saved before going: the tab, and the editor with it, is left behind.
                    onOpenEvent = { e -> onPage.value?.let { keep(it, true) }; onOpenEvent(e) },
                    onLink = onLink@{ edited ->
                        // A second tap before the page has caught up: the new note is already kept.
                        if (edited.id == DraftId && draft == null) return@onLink
                        // A new note is kept first, so there's something to link.
                        val kept = if (edited.id == DraftId) edited.copy(id = newId(), edited = now) else edited.changedSince(opened.value, onto = note)
                        if (edited.id == DraftId) onSave(kept, null) else if (kept.copy(edited = note.edited) != note) onSave(kept.copy(edited = now), opened.value)
                        // What's on the page is saved now: later changes are counted from it.
                        opened.value = edited.copy(id = kept.id)
                        openId = kept.id; draft = null
                        onLink(kept.id)
                    },
                    onUnlink = { e -> onSave(note.copy(events = note.events - e.id), null) },
                    onStopTracking = { onSave(note.untracked(), null) },
                    onClose = { keep(it, true) },
                    onDelete = { if ((openId != null || draft != null) && it.id != DraftId) onDelete(it); openId = null; draft = null; onPage.value = null },
                )
            } }
        }
        BackHandler(enabled = open == null && query.isNotEmpty()) { query = "" }
        // A change that came to nothing is said right away: it has just gone from the wall.
        com.alayshoo.nuo.ui.finance.SyncProblem(unsaved != null, unsaved, asOf, onRetry = onSync, onDismiss = onUnsavedRead, title = "That change wasn't saved", retry = "Sync again")
        com.alayshoo.nuo.ui.finance.SyncProblem(explaining && syncProblem != null && unsaved == null, syncProblem, asOf, onRetry = onSync, onDismiss = { explaining = false })
    }
}

/** Asks [NotesTab] to open a new note, as from the widget. */
const val NewNoteRequest = Long.MIN_VALUE

/** The note being written, until it's kept under an id of its own. */
internal const val DraftId = Long.MIN_VALUE + 1

/** A note that went from one shelf to another, and what puts it back; [edited] is when it last changed, if moving it was all that did. */
internal data class Moved(val id: Long, val from: NoteShelf, val to: NoteShelf, val pinned: Boolean, val edited: LocalDateTime?) {
    val said: String
        get() = when (to) {
            NoteShelf.Archive -> "Archived"
            NoteShelf.Trash -> "Moved to bin"
            NoteShelf.Notes -> if (from == NoteShelf.Archive) "Unarchived" else "Put back"
        }

    /** [n] where it was before the move. */
    fun back(n: Note) = n.copy(shelf = from, pinned = pinned, edited = edited ?: n.edited)
}

/** Says where a note went, for a few seconds, with a way back: "Archived  Undo". Beside the buttons for a new note. */
@Composable
internal fun UndoMove(moved: Moved?, modifier: Modifier, onGone: () -> Unit, onUndo: (Moved) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val patience = androidx.compose.ui.platform.LocalAccessibilityManager.current
    androidx.compose.runtime.LaunchedEffect(moved) {
        if (moved == null) return@LaunchedEffect
        kotlinx.coroutines.delay(patience?.calculateRecommendedTimeoutMillis(UndoMs, containsText = true, containsControls = true) ?: UndoMs)
        onGone()
    }
    // Kept while it fades out, so it doesn't empty as it goes.
    var last by androidx.compose.runtime.remember { mutableStateOf(moved) }
    if (moved != null) last = moved
    AnimatedVisibility(
        moved != null, modifier,
        enter = fadeIn(motion.defaultEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it },
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.9f),
    ) {
        Row(
            Modifier
                .height(56.dp)
                .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.18f))
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh)
                .padding(start = 22.dp, end = 6.dp)
                .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }
                .testTag("note-moved"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(last?.said.orEmpty(), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier.height(44.dp).clip(CircleShape).clickable(role = Role.Button) { moved?.let(onUndo) }.padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Undo", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
        }
    }
}

private const val UndoMs = 6_000L

/** Search across titles, text and list lines; [small] beside a computer's buttons, and as tall as [height] says. */
@Composable
internal fun SearchPill(query: String, hint: String = "Search your notes", height: Dp = 52.dp, small: Boolean = false, onQuery: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = if (small) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge
    Row(
        Modifier
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .padding(start = if (small) 14.dp else 18.dp, end = if (small) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(if (small) 18.dp else 20.dp))
        Spacer(Modifier.width(if (small) 10.dp else 12.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) Text(hint, style = style, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                query, onQuery,
                singleLine = true,
                textStyle = style.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().testTag("notes-search"),
            )
        }
        if (query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { onQuery("") }, if (small) Modifier.size(30.dp) else Modifier, iconSize = if (small) 16.dp else 18.dp)
    }
}

@Composable
internal fun SectionHead(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 6.dp, top = 8.dp, bottom = 2.dp),
    )
}

@Composable
internal fun BinLine(onEmpty: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    // The first tap turns it into the question: there's no way back from this one.
    var armed by androidx.compose.runtime.remember { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().padding(start = 6.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Notes in the bin go for good after 7 days.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(
            if (armed) "Tap again to empty" else "Empty bin", style = MaterialTheme.typography.labelLarge, color = if (armed) colors.error else colors.primary,
            modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) { if (armed) onEmpty() else armed = true }.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
internal fun Empty(view: NotesView, query: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (icon, line) = when {
        query.isNotBlank() -> R.drawable.ic_search to "Nothing matches \u201c${query.trim()}\u201d."
        view == NotesView.Archive -> R.drawable.ic_archive to "Notes you archive wait here, out of the way."
        view == NotesView.Trash -> R.drawable.ic_trash to "The bin is empty."
        else -> R.drawable.ic_tab_notes to "Notes you write, and ones Nuo keeps for you, show up here."
    }
    Column(modifier.fillMaxWidth().padding(top = 72.dp, start = 24.dp, end = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(32.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(line, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** One note on the [wall]: its title, a taste of its text or its first lines, and what's attached. It's ringed while it's [open] beside it. */
@Composable
internal fun NoteCard(note: Note, events: List<CalEvent>, now: LocalDateTime, grid: Boolean, wall: WallMotion, open: Boolean = false, onOpen: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    val ring = MaterialTheme.colorScheme.primary
    val color by androidx.compose.animation.animateColorAsState(note.cardColor(), motion.defaultEffectsSpec(), label = "card")
    val edge by androidx.compose.animation.animateColorAsState(if (open) ring else ring.copy(alpha = 0f), motion.fastEffectsSpec(), label = "ring")
    Column(
        Modifier
            .fillMaxWidth()
            .onWall(wall, note.id, color, edge)
            .clickable(onClick = onOpen)
            .testTag("note-${note.id}"),
    ) {
        NoteCardWords(note, events, now, grid)
        // Its parcel, in a box of its own set in the card.
        note.parcel?.let { com.alayshoo.nuo.ui.parcels.ParcelBox(it, now, Modifier.padding(start = 8.dp, end = 8.dp, top = if (note.isBare) 8.dp else 0.dp, bottom = 8.dp)) }
    }
}

/** Nothing on its card but its parcel. */
private val Note.isBare: Boolean get() = title.isBlank() && body.isBlank() && items.isEmpty() && !byNuo && events.isEmpty()

@Composable
private fun NoteCardWords(note: Note, events: List<CalEvent>, now: LocalDateTime, grid: Boolean) {
    if (note.isBare && note.parcel != null) return
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = if (note.parcel != null) 12.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (note.title.isNotBlank()) {
            Text(note.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (note.isList) {
            val open = note.items.filter { !it.done }
            val done = note.items.count { it.done }
            val max = if (grid) 6 else 4
            open.take(max).forEach { ListLine(it) }
            val more = open.size - max
            val tail = listOfNotNull(
                if (more > 0) "$more more" else null,
                if (done > 0) "$done ticked" else null,
            ).joinToString(" · ")
            if (tail.isNotEmpty()) Text(tail, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 26.dp))
        } else if (note.body.isNotBlank()) {
            Text(
                note.body,
                style = if (note.title.isBlank() && note.body.length < 60) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                color = colors.onSurface.copy(alpha = 0.86f),
                maxLines = if (grid) 9 else 4, overflow = TextOverflow.Ellipsis,
            )
        }
        val chips = buildList {
            linkedTo(note, events, now).forEach { add((if (it.task) R.drawable.ic_kind_task else R.drawable.ic_kind_event) to whenLabel(it, now)) }
            if (note.byNuo) add(R.drawable.ic_tab_nuo to "Nuo")
        }
        if (chips.isNotEmpty()) {
            androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                chips.forEach { (icon, text) -> SmallChip(icon, text) }
            }
        }
    }
}

@Composable
private fun ListLine(item: NoteItem) {
    val colors = MaterialTheme.colorScheme
    // The box stays by the first row of a line that runs to two.
    Row(verticalAlignment = Alignment.Top) {
        Tick(item.done, size = 16, modifier = Modifier.padding(top = 2.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            item.text, style = MaterialTheme.typography.bodyMedium,
            color = if (item.done) colors.onSurfaceVariant else colors.onSurface,
            textDecoration = if (item.done) TextDecoration.LineThrough else null,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A list line's box, ticked or not. */
@Composable
internal fun Tick(done: Boolean, size: Int = 20, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape((size * 0.3f).dp)
    // Ticking fills the box and springs the tick in; unticking drains it.
    val fill by animateFloatAsState(if (done) 1f else 0f, androidx.compose.animation.core.spring(dampingRatio = 0.5f, stiffness = 600f), label = "tick")
    Box(
        modifier
            .size(size.dp)
            .clip(shape)
            .background(colors.onSurfaceVariant.copy(alpha = fill.coerceIn(0f, 1f)))
            .border(1.6.dp, colors.onSurfaceVariant, shape),
        contentAlignment = Alignment.Center,
    ) {
        if (fill > 0.01f) Icon(
            painterResource(R.drawable.ic_check), null, tint = colors.surface,
            modifier = Modifier.size((size * 0.7f).dp).graphicsLayer { scaleX = fill; scaleY = fill },
        )
    }
}

@Composable
internal fun SmallChip(icon: Int?, text: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .height(26.dp)
            .clip(CircleShape)
            .background(colors.onSurface.copy(alpha = 0.07f))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(painterResource(icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
    }
}

/** A new list, small, beside the big button for a new note. */
@Composable
private fun NewButtons(onNote: () -> Unit, onList: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier
                .size(48.dp)
                .shadow(4.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.14f))
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh)
                .clickable(role = Role.Button, onClick = onList)
                .semantics { contentDescription = "New list" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_checklist), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
        }
        Box(
            Modifier
                .size(56.dp)
                .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.12f), spotColor = Color.Black.copy(alpha = 0.18f))
                .clip(CircleShape)
                .background(colors.secondaryContainer)
                .clickable(role = Role.Button, onClick = onNote)
                .semantics { contentDescription = "New note" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(26.dp))
        }
    }
}

private val DayMonth = DateTimeFormatter.ofPattern("d MMM")
private val Weekday = DateTimeFormatter.ofPattern("EEE")

/**
 * The events and tasks [note] is linked to that the calendar has, soonest
 * first. A repeating one comes once, as its next occurrence (or its last
 * one shown, when they're all past).
 */
internal fun linkedTo(note: Note, events: List<CalEvent>, now: LocalDateTime): List<CalEvent> =
    note.events.mapNotNull { id -> events.firstOrNull { it.id == id } }
        .sortedBy { it.start }
        .groupBy { e -> if (e.repeat == com.alayshoo.nuo.ui.calendar.Repeat.Never && e.rule == null) e.id else Triple(e.title, e.calendar, e.repeat to e.rule) }
        .values.map { same -> same.firstOrNull { it.end > now } ?: same.last() }
        .sortedBy { it.start }

/** "Today", "Tomorrow", "Thu", or "31 Dec" further out. */
internal fun dayLabel(day: java.time.LocalDate, now: LocalDateTime): String {
    val days = ChronoUnit.DAYS.between(now.toLocalDate(), day)
    return when {
        days == 0L -> "Today"
        days == 1L -> "Tomorrow"
        days == -1L -> "Yesterday"
        days in 2..6 -> day.format(Weekday)
        else -> day.format(DayMonth)
    }
}

/** When an event or task is, in a few words: "Tomorrow, 8:30", "Thu", or "Thu – Sat" for days on end. */
internal fun whenLabel(e: CalEvent, now: LocalDateTime): String = when {
    e.allDay && e.lastDay != e.firstDay -> "${dayLabel(e.firstDay, now)} – ${dayLabel(e.lastDay, now)}"
    e.allDay -> dayLabel(e.firstDay, now)
    else -> "${dayLabel(e.firstDay, now)}, ${hm(e.start.toLocalTime())}"
}

/** "Edited 14:20", "Edited yesterday", "Edited 12 Dec". */
internal fun editedLabel(at: LocalDateTime, now: LocalDateTime): String {
    val days = ChronoUnit.DAYS.between(at.toLocalDate(), now.toLocalDate())
    return "Edited " + when (days) {
        0L -> hm(at.toLocalTime())
        1L -> "yesterday"
        else -> at.format(DayMonth)
    }
}
