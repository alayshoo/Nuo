package com.alayshoo.nuo.ui.calendar

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.theme.NuoPalette
import com.alayshoo.nuo.ui.theme.Poppins
import java.time.LocalDate
import java.time.LocalTime

private sealed interface AgendaRow {
    val date: LocalDate
    val key: String
    data class Month(override val date: LocalDate) : AgendaRow { override val key get() = "m-$date" }
    data class Day(override val date: LocalDate, val events: List<CalEvent>) : AgendaRow { override val key get() = dayKey(date) }
    companion object { fun dayKey(day: LocalDate) = "d-$day" }
}

/** The day a row's key stands for; null for a month's name. */
private fun dayOf(key: Any?): LocalDate? = (key as? String)?.takeIf { it.startsWith("d-") }?.let { LocalDate.parse(it.drop(2)) }

/** How far back and ahead the list reaches from where it opens. */
private const val BackDays = 60L
private const val AheadDays = 180L

private val DayNumber = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 22.sp)

/**
 * Agenda: the days that have something on, one under the other, each month
 * under its name. Today is always there, even when it's empty, with a line
 * at the time it is now.
 */
@Composable
internal fun AgendaView(
    events: List<CalEvent>,
    today: LocalDate,
    now: LocalTime,
    anchor: LocalDate,
    /** Bumped by the Today button: the list glides back to today. */
    jumps: Int,
    onFocus: (LocalDate) -> Unit,
    onOpen: (CalEvent) -> Unit,
    onToggle: (CalEvent) -> Unit,
    /** Today is out of the list's reach: open it afresh there. */
    onReanchor: (LocalDate) -> Unit,
) {
    val rows = remember(events, today, anchor) {
        val out = mutableListOf<AgendaRow>()
        var month: LocalDate? = null
        var d = anchor.minusDays(BackDays)
        val until = anchor.plusDays(AheadDays)
        val days = events.byDay(d, until)
        while (d <= until) {
            val on = days[d].orEmpty()
            if (on.isNotEmpty() || d == today || d == anchor) {
                val m = d.withDayOfMonth(1)
                if (m != month) { out += AgendaRow.Month(m); month = m }
                out += AgendaRow.Day(d, on)
            }
            d = d.plusDays(1)
        }
        out
    }
    // The first day shown from [day] on, or the last there is.
    fun dayFrom(day: LocalDate): Int =
        rows.indexOfFirst { it is AgendaRow.Day && it.date >= day }.let { if (it >= 0) it else rows.indexOfLast { r -> r is AgendaRow.Day } }.coerceAtLeast(0)
    // Where a day sits in the list, with its month's name above it when it's the first day shown in that month.
    fun startOf(day: LocalDate): Int {
        val i = dayFrom(day)
        return if (i > 0 && rows[i - 1] is AgendaRow.Month) i - 1 else i
    }
    // The day the list is held on: the one it opened on, or today after the button, until it's scrolled by hand.
    // The events often come after the list has opened. On its own it would then stay on the row at its top, and
    // when that's a month's name the days filled in under it push the day asked for out of view.
    var held by rememberSaveable { mutableStateOf<LocalDate?>(anchor) }
    // Where a finger left the list: the first day in view, and how far down the page it was. The days around it can go
    // and come back (the app reopened before its events are in, another window of them fetched), and the list with them:
    // on its own it would then stay on whatever was left at its top, often a month's name.
    var leftOn by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var leftAt by rememberSaveable { mutableIntStateOf(0) }
    var gliding by remember { mutableStateOf(false) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = remember { startOf(anchor) })
    val placed = remember(rows) { held?.let { startOf(it) } }
    DisposableEffect(list, placed, rows) {
        val left = leftOn
        if (placed != null) list.requestScrollToItem(placed)
        // Not under a moving finger: that would stop it.
        else if (left != null && !list.isScrollInProgress) list.requestScrollToItem(dayFrom(left), -leftAt)
        onDispose { }
    }
    LaunchedEffect(list) {
        var was = false
        snapshotFlow {
            // A finger on a list too short to scroll moves nothing, so it doesn't count.
            val byHand = list.isScrollInProgress && !gliding && (list.canScrollForward || list.canScrollBackward)
            val top = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= list.firstVisibleItemIndex && dayOf(it.key) != null }
            Triple(byHand, dayOf(top?.key), top?.offset ?: 0)
        }.collect { (byHand, day, at) ->
            // Once more as it stops, for the last of the way.
            if ((byHand || was && !gliding) && day != null) { held = null; leftOn = day; leftAt = at }
            was = byHand
        }
    }
    LaunchedEffect(list, rows) {
        snapshotFlow {
            // The day it's held on, even when too little comes after it to bring it to the top; else the one it was left on,
            // even while its events are away, so it's the days around it that are fetched; else the first in view.
            held?.takeIf { d -> list.layoutInfo.visibleItemsInfo.any { it.key == AgendaRow.dayKey(d) } }
                ?: leftOn?.takeIf { held == null }
                ?: rows.drop(list.firstVisibleItemIndex).firstOrNull { it is AgendaRow.Day }?.date
        }.collect { day -> day?.let(onFocus) }
    }
    val seen = remember { jumps }
    LaunchedEffect(jumps) {
        if (jumps == seen) return@LaunchedEffect
        val i = rows.indexOfFirst { it is AgendaRow.Day && it.date == today }
        if (i < 0) { onReanchor(today); return@LaunchedEffect }
        val at = startOf(today)
        held = today
        gliding = true
        try {
            val info = list.layoutInfo
            val seenNow = info.visibleItemsInfo.firstOrNull { it.index == at }
            if (seenNow != null) {
                // In view: one glide straight there.
                list.animateScrollBy(seenNow.offset.toFloat(), spring(stiffness = Spring.StiffnessMediumLow))
            } else {
                // Off screen, the rows between aren't measured, so a glide to it would hop from guess to guess.
                // It starts a screen short of today instead, on the side it's coming from, and glides that known distance in one go.
                val run = (info.viewportEndOffset - info.viewportStartOffset) * 0.8f
                val fromBelow = list.firstVisibleItemIndex > at
                list.scrollToItem(at, if (fromBelow) run.toInt() else 0)
                if (!fromBelow) list.scrollBy(-run)
                val start = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == at }
                val left = start?.let { it.offset.toFloat() } ?: if (fromBelow) -run else run
                list.animateScrollBy(left, spring(stiffness = Spring.StiffnessMediumLow))
            }
        } finally {
            gliding = false
        }
    }
    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize().testTag("agenda"),
        contentPadding = PaddingValues(top = TopBarBottom - 16.dp, bottom = 96.dp),
    ) {
        items(rows, key = { it.key }) { row ->
            when (row) {
                is AgendaRow.Month -> Text(
                    monthName(row.date) + if (row.date.year != today.year) " ${row.date.year}" else "",
                    style = CalTitle,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, top = 22.dp, bottom = 6.dp),
                )
                is AgendaRow.Day -> AgendaDay(row.date, row.events, today, now, onOpen, onToggle)
            }
        }
    }
}

@Composable
private fun AgendaDay(day: LocalDate, events: List<CalEvent>, today: LocalDate, now: LocalTime, onOpen: (CalEvent) -> Unit, onToggle: (CalEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val isToday = day == today
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 6.dp, bottom = 6.dp)) {
        Column(Modifier.width(56.dp).padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(weekdayShort(day), style = MaterialTheme.typography.labelMedium, color = if (isToday) colors.primary else colors.onSurfaceVariant)
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(if (isToday) NuoPalette.Pink else androidx.compose.ui.graphics.Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Text("${day.dayOfMonth}", style = DayNumber, color = if (isToday) NuoPalette.Ink else colors.onSurface)
            }
        }
        Spacer(Modifier.width(8.dp))
        // A task alone, shorter than the day beside it, sits at its middle.
        val alone = events.singleOrNull()?.task == true
        Column(Modifier.weight(1f).then(if (alone) Modifier.align(Alignment.CenterVertically) else Modifier), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (events.isEmpty()) {
                Box(Modifier.heightIn(min = 52.dp).padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
                    Text("Nothing planned", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            // Today, a line marks now: before the first event still to start.
            val nowAt = if (isToday) events.indexOfFirst { !it.allDay && !it.multiDay && it.start.toLocalTime() > now }.let { if (it < 0) events.size else it } else -1
            events.forEachIndexed { i, e ->
                if (i == nowAt) NowLine()
                if (e.task) AgendaTask(e, onOpen, onToggle) else AgendaEvent(e, day, onOpen)
            }
            if (nowAt == events.size && events.isNotEmpty()) NowLine()
        }
    }
}

@Composable
private fun NowLine() {
    val pink = EventTint.Pink.color
    Row(Modifier.fillMaxWidth().height(10.dp).testTag("now"), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(pink))
        Box(Modifier.weight(1f).height(2.dp).background(pink))
    }
}

@Composable
private fun AgendaEvent(e: CalEvent, day: LocalDate, onOpen: (CalEvent) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .eventCard(e, 14.dp)
            .clickable { onOpen(e) }
            .padding(start = 14.dp, end = 12.dp, top = 9.dp, bottom = 10.dp),
    ) {
        Text(
            e.title,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            color = e.tint.onFill(), maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            e.whenOn(day) + (e.place?.let { "  ·  $it" } ?: ""),
            style = MaterialTheme.typography.labelMedium,
            color = e.tint.onFillQuiet(), maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A task: the outlined capsule it is in the other views, one line tall, with its tick at the front. */
@Composable
private fun AgendaTask(e: CalEvent, onOpen: (CalEvent) -> Unit, onToggle: (CalEvent) -> Unit) {
    val quiet = e.ink().copy(alpha = 0.7f)
    val text = MaterialTheme.typography.labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = TaskHeight).eventCard(e, 0.dp).clickable { onOpen(e) }.padding(end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Ticked off right from the list: anywhere in the capsule's end, as the tick is small.
        Box(
            Modifier
                .size(TaskHeight)
                .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Checkbox) { onToggle(e) }
                .semantics { contentDescription = if (e.done) "Done" else "Mark as done" },
            contentAlignment = Alignment.Center,
        ) { TaskMark(e.done, e.tint.color, TickSize, check = e.tint.ink) }
        // The title takes what it needs; the place has what's left.
        Row(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(
                e.title, style = text.copy(fontWeight = FontWeight.SemiBold, textDecoration = if (e.done) TextDecoration.LineThrough else null),
                color = e.ink(), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            e.place?.let { Text(it, style = text, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp)) }
        }
        // All day goes without saying, and a done task wears its tick.
        if (!e.done && !e.allDay) Text("Due ${hm(e.start.toLocalTime())}", style = text.copy(fontSize = 12.sp), color = quiet, maxLines = 1, modifier = Modifier.padding(start = 10.dp))
    }
}

private val TaskHeight = 32.dp
private val TickSize = 17.dp
