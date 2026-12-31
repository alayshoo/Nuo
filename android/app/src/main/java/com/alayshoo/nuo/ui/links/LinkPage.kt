package com.alayshoo.nuo.ui.links

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.hm
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.isDark
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/**
 * What can be linked to something: the calendar's events and tasks, a
 * parcel, or notes. Files (a ticket's PDF, say) join here later as a kind of their
 * own, with their own list on the same page.
 */
enum class LinkKind(val label: String, val icon: Int) {
    Calendar("Calendar", R.drawable.ic_tab_calendar),
    Parcel("Parcel", R.drawable.ic_parcel),
    Notes("Notes", R.drawable.ic_notes),
}

/** What the link page is linking from. */
sealed interface LinkFrom {
    data class FromNote(val id: Long) : LinkFrom
    data class FromEvent(val event: CalEvent) : LinkFrom
}

/**
 * The page behind a chain button: everything of one kind that could be
 * linked, with a search, ticks on what's linked already, and a button to
 * make a new one. A tap links or unlinks right away; back closes it.
 * Several kinds show as a selector along the top, each with its own page;
 * one that isn't a list draws itself whole, as [other].
 *
 * Where a kind has something above its list (the calendar's months), the
 * search is a button at the top until it's wanted: then its box takes that
 * place, with the keyboard up, until it's closed.
 */
@Composable
fun LinkPage(
    /** What this links to: "Link to note". */
    heading: String,
    /** What's being linked, in a few words: the note's or the event's title. */
    subject: String,
    kinds: List<LinkKind>,
    onBack: () -> Unit,
    /** The new button's words for a kind: "New note", say. */
    newLabel: (LinkKind) -> String,
    onNew: (LinkKind) -> Unit,
    /** Above the list for a kind, in the search's place until it's asked for: the calendar's months, say. */
    header: (@Composable (LinkKind) -> Unit)? = null,
    /** The whole page for a kind that isn't a list. */
    other: @Composable (LinkKind) -> Unit = {},
    /** The list for a kind, given the search. */
    list: LazyListScope.(LinkKind, query: String) -> Unit,
    /** Where the list starts, by index, whenever [startKey] changes: today's place in the month, say. */
    startAt: (LinkKind, query: String) -> Int = { _, _ -> 0 },
    startKey: Any? = null,
    /** False while it fades out: Back then belongs to what's under it. */
    active: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var kind by rememberSaveable { mutableStateOf(kinds.first()) }
    var query by rememberSaveable { mutableStateOf("") }
    // With something above the list, the search waits behind its button.
    var asked by rememberSaveable { mutableStateOf(false) }
    val folds = header != null
    val searching = asked || !folds
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    fun closeSearch() { query = ""; asked = false }
    BackHandler(active) { if (query.isNotEmpty() || asked) closeSearch() else onBack() }
    Column(modifier.fillMaxSize().background(colors.surface).testTag("link-page")) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(start = 8.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", onBack)
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text(heading, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface, maxLines = 1)
                Text(subject, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (folds && !asked && kind != LinkKind.Parcel) NuoIconButton(R.drawable.ic_search, "Search ${kind.label.lowercase()}", { asked = true })
        }
        if (kinds.size > 1) KindSelector(kinds, kind) { if (it != kind) { closeSearch(); kind = it } }
        if (kind == LinkKind.Parcel) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(top = 20.dp)) { other(kind) }
            return@Column
        }
        if (header == null) SearchPill(query, { query = it }, "Search ${kind.label.lowercase()}", Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        else AnimatedContent(
            asked, transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
            contentAlignment = Alignment.Center, label = "linkSearch", modifier = Modifier.padding(vertical = 8.dp),
        ) { open ->
            // The same height either way, so the list under them stays put.
            Box(Modifier.fillMaxWidth().height(88.dp), contentAlignment = Alignment.Center) {
                if (open) {
                    val focus = remember { FocusRequester() }
                    val keyboard = LocalSoftwareKeyboardController.current
                    LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                    SearchPill(query, { query = it }, "Search ${kind.label.lowercase()}", Modifier.padding(horizontal = 20.dp), focus, onClose = ::closeSearch)
                } else header(kind)
            }
        }
        val state = rememberLazyListState()
        LaunchedEffect(kind, query.isBlank(), startKey) { state.scrollToItem(startAt(kind, query)) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag("link-list"),
            state = state,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
        ) { list(kind, query) }
        // Out of the way while searching: the keyboard has its place.
        if (!(folds && searching)) Box(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 20.dp)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(CircleShape)
                    .background(colors.secondaryContainer)
                    .clickable(role = Role.Button) { onNew(kind) },
                contentAlignment = Alignment.Center,
            ) { Text(newLabel(kind), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = colors.onSecondaryContainer) }
        }
    }
}

/** The kinds side by side across the page, the one shown lifted off the rest. */
@Composable
private fun KindSelector(kinds: List<LinkKind>, kind: LinkKind, onKind: (LinkKind) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp).clip(CircleShape).background(colors.surfaceContainer).padding(4.dp),
    ) {
        kinds.forEach { k ->
            val on = k == kind
            val ink = if (on) colors.primary else colors.onSurfaceVariant
            Row(
                Modifier
                    .weight(1f)
                    .height(44.dp)
                    .then(if (on) Modifier.shadow(2.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.14f)) else Modifier)
                    .clip(CircleShape)
                    .background(if (on) (if (isDark()) Color(0xFF3A3936) else Color.White) else Color.Transparent)
                    // The one shown takes no tint: under a resting mouse it would no longer stand out.
                    .clickable(remember { MutableInteractionSource() }, if (on) null else LocalIndication.current, role = Role.Tab) { onKind(k) }
                    .semantics { selected = on },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(painterResource(k.icon), null, tint = ink, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(k.label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SearchPill(
    query: String, onQuery: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
    focus: FocusRequester? = null,
    /** Closes the search, for one that was opened; else its cross only clears it. */
    onClose: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .padding(start = 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_search), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            BasicTextField(
                query, onQuery, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth().then(if (focus != null) Modifier.focusRequester(focus) else Modifier).testTag("link-search"),
            )
        }
        if (onClose != null) NuoIconButton(R.drawable.ic_close, "Close search", onClose, iconSize = 18.dp)
        else if (query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { onQuery("") }, iconSize = 18.dp)
    }
}

/** Linked or not, at a row's end: a filled round with a tick, or an empty ring. */
@Composable
private fun LinkMark(linked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val fill by androidx.compose.animation.core.animateFloatAsState(if (linked) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "linked")
    Box(
        Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(colors.primary.copy(alpha = fill))
            .border(1.6.dp, androidx.compose.ui.graphics.lerp(colors.outline, colors.primary, fill), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (fill > 0f) Icon(painterResource(R.drawable.ic_check), null, tint = colors.onPrimary, modifier = Modifier.size(16.dp).graphicsLayer { alpha = fill; scaleX = 0.6f + 0.4f * fill; scaleY = scaleX })
    }
}

/** One thing that could be linked: what it looks like, what it is, and whether it's linked. */
@Composable
private fun LinkRow(linked: Boolean, onToggle: () -> Unit, tag: String, mark: @Composable () -> Unit, title: String, line: String?, done: Boolean = false, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = Role.Checkbox, onClick = onToggle)
            .semantics {
                contentDescription = (if (linked) "Unlink " else "Link ") + title
                toggleableState = androidx.compose.ui.state.ToggleableState(linked)
            }
            .padding(vertical = 10.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        mark()
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title, style = MaterialTheme.typography.bodyLarge, color = if (done) colors.onSurfaceVariant else colors.onSurface,
                textDecoration = if (done) TextDecoration.LineThrough else null, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            line?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Spacer(Modifier.width(8.dp))
        LinkMark(linked)
    }
}

private val MonthShort = DateTimeFormatter.ofPattern("MMM")
private val DayHead = DateTimeFormatter.ofPattern("EEE d MMM")

/**
 * The months on a wheel: they scroll sideways and settle with one in the
 * middle, on a pink circle that stays put. That one is the month shown; a
 * month's name darkens and grows as it slides into the circle, so the pick
 * is plain while it's still moving. A tap brings a month to the middle.
 *
 * The month on the circle is Expressive about it: in Poppins at its
 * heaviest and much larger than the rest, it swells a little further while
 * the wheel turns under it and pops back into place on a bouncy spring as it
 * settles. The others stay small and light, so the one picked carries the row.
 */
@Composable
fun MonthWheel(months: List<YearMonth>, selected: YearMonth, onPick: (YearMonth) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val state = rememberLazyListState(initialFirstVisibleItemIndex = months.indexOf(selected).coerceAtLeast(0))
    val fling = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state, androidx.compose.foundation.gestures.snapping.SnapPosition.Center)
    // How near each month sits to the middle, 1 there and 0 a slot away or more.
    fun nearness(index: Int): Float {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return 0f
        val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2f
        val d = kotlin.math.abs(item.offset + item.size / 2f - middle) / item.size
        return (1f - d).coerceIn(0f, 1f)
    }
    val centred by androidx.compose.runtime.remember {
        androidx.compose.runtime.derivedStateOf {
            val info = state.layoutInfo
            val middle = (info.viewportStartOffset + info.viewportEndOffset) / 2f
            info.visibleItemsInfo.minByOrNull { kotlin.math.abs(it.offset + it.size / 2f - middle) }?.index
        }
    }
    // Turning to a month picked some other way: the months it passes on the way aren't picks.
    var steering by androidx.compose.runtime.remember { mutableStateOf(false) }
    // The month in the middle is the one shown, as soon as it gets there.
    LaunchedEffect(centred) { if (!steering) centred?.let { months.getOrNull(it) }?.let { if (it != selected) onPick(it) } }
    // Picked some other way (a new event saved in another month): the wheel turns to it.
    LaunchedEffect(selected) {
        val i = months.indexOf(selected)
        if (i >= 0 && centred != i && !state.isScrollInProgress) {
            steering = true
            try { state.animateScrollToItem(i) } finally { steering = false }
        }
    }
    // The picked month's pop: a touch bigger on the move, then a bouncy spring back as the wheel lands.
    val pop by androidx.compose.animation.core.animateFloatAsState(
        if (state.isScrollInProgress) 1.12f else 1f,
        androidx.compose.animation.core.spring(dampingRatio = 0.35f, stiffness = 420f),
        label = "pop",
    )
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().height(88.dp).testTag("month-wheel")) {
        val slot = 76.dp
        val page = colors.surface
        Box(Modifier.align(Alignment.Center).size(72.dp).clip(CircleShape).background(com.alayshoo.nuo.ui.theme.NuoPalette.Pink))
        androidx.compose.foundation.lazy.LazyRow(
            state = state,
            flingBehavior = fling,
            contentPadding = PaddingValues(horizontal = ((maxWidth - slot) / 2).coerceAtLeast(0.dp)),
            // The months fade out towards the edges rather than being cut there.
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    // The page's own colour, thickest at the edges, laid over the months there.
                    drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(0f to page, 0.2f to page.copy(alpha = 0f), 0.8f to page.copy(alpha = 0f), 1f to page))
                },
        ) {
            itemsIndexed(months, key = { _, m -> m.toString() }) { i, m ->
                val t by androidx.compose.runtime.remember(i) { androidx.compose.runtime.derivedStateOf { nearness(i) } }
                Column(
                    Modifier
                        .width(slot)
                        .fillMaxSize()
                        .clickable(androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null, role = Role.Button) {
                            scope.launch { state.animateScrollToItem(i) }
                        }
                        .semantics { contentDescription = m.atDay(1).format(MonthLong); this.selected = m == selected }
                        .graphicsLayer {
                            // On the circle the month pops as the wheel moves and lands.
                            val k = 1f + (pop - 1f) * t
                            scaleX = k; scaleY = k
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    // One label each: its colour follows the middle in, and it snaps to the heavy weight halfway there.
                    // Its size grows smoothly whatever the weight, as each weight is drawn at the scale that keeps it so.
                    val heavy = t > 0.5f
                    val ink = androidx.compose.ui.graphics.lerp(colors.onSurfaceVariant.copy(alpha = 0.7f), Ink, t)
                    val want = 14f + 8f * t
                    Text(
                        m.atDay(1).format(MonthShort),
                        style = if (heavy) Picked else Plain,
                        color = ink,
                        maxLines = 1, softWrap = false,
                        modifier = Modifier.graphicsLayer { val k = want / if (heavy) 22f else 14f; scaleX = k; scaleY = k },
                    )
                    Text(
                        "${m.year}",
                        style = if (heavy) PickedYear else PlainYear,
                        color = ink.copy(alpha = ink.alpha * 0.8f),
                        maxLines = 1, softWrap = false,
                    )
                }
            }
        }
    }
}

/** The picked month: Poppins at its heaviest, big and tight. */
private val Picked = androidx.compose.ui.text.TextStyle(
    fontFamily = com.alayshoo.nuo.ui.theme.Poppins, fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
    fontSize = androidx.compose.ui.unit.TextUnit(22f, androidx.compose.ui.unit.TextUnitType.Sp),
    lineHeight = androidx.compose.ui.unit.TextUnit(24f, androidx.compose.ui.unit.TextUnitType.Sp),
    letterSpacing = androidx.compose.ui.unit.TextUnit(-0.4f, androidx.compose.ui.unit.TextUnitType.Sp),
)
private val PickedYear = androidx.compose.ui.text.TextStyle(
    fontFamily = com.alayshoo.nuo.ui.theme.Poppins, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
    fontSize = androidx.compose.ui.unit.TextUnit(11f, androidx.compose.ui.unit.TextUnitType.Sp),
    lineHeight = androidx.compose.ui.unit.TextUnit(13f, androidx.compose.ui.unit.TextUnitType.Sp),
)

/** The months off the circle: small and light. */
private val Plain = androidx.compose.ui.text.TextStyle(
    fontFamily = com.alayshoo.nuo.ui.theme.Figtree, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
    fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp),
    lineHeight = androidx.compose.ui.unit.TextUnit(24f, androidx.compose.ui.unit.TextUnitType.Sp),
)
private val PlainYear = androidx.compose.ui.text.TextStyle(
    fontFamily = com.alayshoo.nuo.ui.theme.Figtree,
    fontSize = androidx.compose.ui.unit.TextUnit(11f, androidx.compose.ui.unit.TextUnitType.Sp),
    lineHeight = androidx.compose.ui.unit.TextUnit(13f, androidx.compose.ui.unit.TextUnitType.Sp),
)

/** Text on Nuo's pink, in both themes. */
private val Ink = Color(0xFF141414)
private val MonthLong = DateTimeFormatter.ofPattern("MMMM yyyy")

/** The calendar's events and tasks of one month, by day, or every one matching a search. */
fun LazyListScope.calendarItems(events: List<CalEvent>, month: YearMonth, query: String, linked: Set<Long>, onToggle: (CalEvent) -> Unit) {
    val q = query.trim()
    val shown = calendarShown(events, month, q)
    if (shown.isEmpty()) {
        item(key = "none") { Nothing(if (q.isNotEmpty()) "Nothing in the calendar matches \u201c$q\u201d." else "Nothing in the calendar this month.") }
        return
    }
    shown.groupBy { it.firstDay }.forEach { (day, list) ->
        item(key = "day-$day") {
            Text(
                day.format(DayHead), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.animateItem().padding(top = 14.dp, bottom = 2.dp),
            )
        }
        itemsIndexed(list, key = { _, e -> "event-${e.id}" }) { _, e ->
            val time = when {
                e.allDay && e.lastDay != e.firstDay -> "Until ${e.lastDay.format(DayHead)}"
                e.allDay -> if (e.task) "Any time" else "All day"
                e.task -> "Due ${hm(e.start.toLocalTime())}"
                else -> "${hm(e.start.toLocalTime())} – ${hm(e.end.toLocalTime())}"
            }
            LinkRow(
                e.id in linked, { onToggle(e) }, "pick-event-${e.id}",
                mark = { EventMark(e) }, title = e.title,
                line = (if (e.task) "Task  ·  " else "") + time + (e.place?.let { "  ·  $it" } ?: ""), done = e.done,
                modifier = Modifier.animateItem(),
            )
        }
    }
}

private fun calendarShown(events: List<CalEvent>, month: YearMonth, q: String): List<CalEvent> = events
    .filter { !it.holiday }
    .filter { if (q.isNotEmpty()) it.title.contains(q, true) || (it.place?.contains(q, true) == true) else YearMonth.from(it.firstDay) == month }
    .distinctBy { it.id }
    .sortedWith(compareBy({ it.firstDay }, { !it.allDay }, { it.start }))

/** Where [day] (or the first day after it with something on) starts in [calendarItems]' list; the top when none does. */
fun calendarStart(events: List<CalEvent>, month: YearMonth, query: String, day: LocalDate): Int {
    if (query.isNotBlank()) return 0
    var index = 0
    calendarShown(events, month, "").groupBy { it.firstDay }.forEach { (d, list) ->
        if (d >= day) return index
        index += 1 + list.size
    }
    return 0
}

/** Every note but the bin's, newest change first, or the ones matching a search. */
fun LazyListScope.noteItems(notes: List<Note>, query: String, linked: Set<Long>, onToggle: (Note) -> Unit) {
    val q = query.trim()
    val shown = notes
        .filter { it.shelf != NoteShelf.Trash }
        .filter { n -> q.isEmpty() || n.title.contains(q, true) || n.body.contains(q, true) || n.items.any { it.text.contains(q, true) } }
        .sortedByDescending { it.edited }
    if (shown.isEmpty()) {
        item(key = "none") { Nothing(if (q.isNotEmpty()) "No notes match \u201c$q\u201d." else "No notes yet.") }
        return
    }
    items(shown, key = { "note-${it.id}" }) { n ->
        val first = n.title.ifBlank { n.body.lineSequence().firstOrNull { it.isNotBlank() } ?: n.items.firstOrNull()?.text ?: "Empty note" }
        val rest = when {
            n.title.isBlank() -> null
            n.isList -> "${n.items.count { !it.done }} to do"
            else -> n.body.lineSequence().firstOrNull { it.isNotBlank() }
        }
        LinkRow(
            n.id in linked, { onToggle(n) }, "pick-note-${n.id}",
            mark = { NoteMark(n) }, title = first,
            line = listOfNotNull(if (n.shelf == NoteShelf.Archive) "Archived" else null, rest).joinToString("  ·  ").ifEmpty { null },
            modifier = Modifier.animateItem(),
        )
    }
}

@Composable
private fun Nothing(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(top = 48.dp, start = 24.dp, end = 24.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}

/** A task's ring or an event's dot, in its colour. */
@Composable
fun EventMark(e: CalEvent) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(e.tint.color.copy(alpha = 0.22f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(if (e.task) R.drawable.ic_kind_task else R.drawable.ic_kind_event), null, tint = e.tint.color, modifier = Modifier.size(18.dp))
    }
}

/** A square of the note's colour with what kind of note it is. */
@Composable
fun NoteMark(n: Note) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
            .background(n.tint?.card(colors.surfaceContainer, isDark()) ?: colors.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(if (n.isList) R.drawable.ic_checklist else R.drawable.ic_notes), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(17.dp))
    }
}

/** The months the wheel offers: two years back, three ahead, and any the calendar has something in. */
fun monthsAround(today: LocalDate, events: List<CalEvent>): List<YearMonth> {
    val now = YearMonth.from(today)
    val span = (-24L..36L).map { now.plusMonths(it) }
    return (span + events.map { YearMonth.from(it.firstDay) }).distinct().sorted()
}
