package com.alayshoo.nuo.ui.links

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.isDark
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/**
 * What can be linked to something: the calendar's events and tasks, or
 * notes. Files (a ticket's PDF, say) join here later as a kind of their
 * own, with their own list on the same page.
 */
enum class LinkKind(val label: String) {
    Calendar("Calendar"),
    Notes("Notes"),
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
 * Several kinds show as tabs along the top.
 */
@Composable
fun LinkPage(
    /** What's being linked, in a few words: the note's or the event's title. */
    subject: String,
    kinds: List<LinkKind>,
    onBack: () -> Unit,
    /** The new button's words for a kind: "New note", say. */
    newLabel: (LinkKind) -> String,
    onNew: (LinkKind) -> Unit,
    /** Above the list for a kind, under the search: the calendar's months, say. */
    header: @Composable (LinkKind, query: String) -> Unit = { _, _ -> },
    /** The list for a kind, given the search. */
    list: LazyListScope.(LinkKind, query: String) -> Unit,
    /** Where the list starts, by index, whenever [startKey] changes: today's place in the month, say. */
    startAt: (LinkKind, query: String) -> Int = { _, _ -> 0 },
    startKey: Any? = null,
    modifier: Modifier = Modifier,
) {
    var kind by rememberSaveable { mutableStateOf(kinds.first()) }
    var query by rememberSaveable { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    BackHandler { if (query.isNotEmpty()) query = "" else onBack() }
    Column(modifier.fillMaxSize().background(colors.surface).testTag("link-page")) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            NuoIconButton(R.drawable.ic_back, "Back", onBack)
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text("Link", style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
                Text(subject, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (kinds.size > 1) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                kinds.forEach { k -> Chip(k.label, k == kind) { kind = k } }
            }
        }
        SearchPill(query, { query = it }, "Search ${kind.label.lowercase()}", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        header(kind, query)
        val state = rememberLazyListState()
        LaunchedEffect(kind, query.isBlank(), startKey) { state.scrollToItem(startAt(kind, query)) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag("link-list"),
            state = state,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) { list(kind, query) }
        Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(CircleShape)
                    .background(colors.secondaryContainer)
                    .clickable(role = Role.Button) { onNew(kind) }
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(painterResource(R.drawable.ic_plus), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(newLabel(kind), style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            }
        }
    }
}

@Composable
private fun SearchPill(query: String, onQuery: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .height(48.dp)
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
                modifier = Modifier.fillMaxWidth().testTag("link-search"),
            )
        }
        if (query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { onQuery("") }, iconSize = 18.dp)
    }
}

@Composable
private fun Chip(text: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .height(36.dp)
            .clip(CircleShape)
            .background(if (on) colors.secondaryContainer else Color.Transparent)
            .then(if (on) Modifier else Modifier.border(1.dp, colors.outlineVariant, CircleShape))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant, maxLines = 1)
    }
}

/** Linked or not, at a row's end: a filled round with a tick, or an empty ring. */
@Composable
private fun LinkMark(linked: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(if (linked) colors.primary else Color.Transparent)
            .border(1.6.dp, if (linked) colors.primary else colors.outline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (linked) Icon(painterResource(R.drawable.ic_check), null, tint = colors.onPrimary, modifier = Modifier.size(16.dp))
    }
}

/** One thing that could be linked: what it looks like, what it is, and whether it's linked. */
@Composable
private fun LinkRow(linked: Boolean, onToggle: () -> Unit, tag: String, mark: @Composable () -> Unit, title: String, line: String?, done: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (linked) colors.secondaryContainer.copy(alpha = 0.6f) else Color.Transparent)
            .clickable(role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = (if (linked) "Unlink " else "Link ") + title }
            .padding(start = 10.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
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
private val Clock = DateTimeFormatter.ofPattern("HH:mm")

/** A run of months to pick one from, the picked one filled; a new year shows its number. */
@Composable
fun MonthStrip(months: List<YearMonth>, selected: YearMonth, today: LocalDate, onPick: (YearMonth) -> Unit) {
    val state = rememberLazyListState()
    LaunchedEffect(Unit) { state.scrollToItem((months.indexOf(selected) - 1).coerceAtLeast(0)) }
    LazyRow(
        state = state,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("month-strip"),
    ) {
        items(months, key = { it.toString() }) { m ->
            val label = m.atDay(1).format(MonthShort) + if (m.year != today.year || m.monthValue == 1) " ${m.year}" else ""
            Chip(label, m == selected) { onPick(m) }
        }
    }
}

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
                modifier = Modifier.padding(start = 10.dp, top = 12.dp, bottom = 2.dp),
            )
        }
        itemsIndexed(list, key = { _, e -> "event-${e.id}" }) { _, e ->
            val time = when {
                e.allDay && e.lastDay != e.firstDay -> "Until ${e.lastDay.format(DayHead)}"
                e.allDay -> if (e.task) "Any time" else "All day"
                e.task -> "Due ${e.start.format(Clock)}"
                else -> "${e.start.format(Clock)} – ${e.end.format(Clock)}"
            }
            LinkRow(
                e.id in linked, { onToggle(e) }, "pick-event-${e.id}",
                mark = { EventMark(e) }, title = e.title,
                line = (if (e.task) "Task  ·  " else "") + time + (e.place?.let { "  ·  $it" } ?: ""), done = e.done,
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

/** The months the strip offers: a few back, a year ahead, and any the calendar has something in. */
fun monthsAround(today: LocalDate, events: List<CalEvent>): List<YearMonth> {
    val now = YearMonth.from(today)
    val span = (-3L..12L).map { now.plusMonths(it) }
    return (span + events.map { YearMonth.from(it.firstDay) }).distinct().sorted()
}
