package com.alayshoo.nuo.ui.links

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.alayshoo.nuo.ui.calendar.AddEventSheet
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventFill
import com.alayshoo.nuo.ui.calendar.LocalCalendars
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.parcels.ParcelLookup
import com.alayshoo.nuo.ui.parcels.ParcelTab
import com.alayshoo.nuo.ui.parcels.tracking
import com.alayshoo.nuo.ui.parcels.untracked
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId

/**
 * The link page for what asked for it. From a note: the calendar, a month
 * at a time, and the calendar's own form for a new event or task; or a
 * parcel to track. From an
 * event: the notes, and a new note that opens in the Notes tab.
 */
@Composable
fun LinkPageFor(
    from: LinkFrom,
    notes: List<Note>,
    onNotes: (List<Note>) -> Unit,
    events: List<CalEvent>,
    calendars: List<Cal>,
    today: LocalDate,
    now: LocalDateTime,
    home: ZoneId,
    /** Saves a new event or task to the calendar, and moves its links over to the id the server gives it. */
    onSaveEvent: (CalEvent) -> Unit,
    onOpenNote: (Long) -> Unit,
    /** Looks a parcel up before it's tracked. */
    parcels: ParcelLookup,
    onBack: () -> Unit,
    /** False while it fades out: Back then belongs to what's under it. */
    active: Boolean = true,
    /** The month on the wheel, for the calendar to fetch what's in it. */
    onMonth: (YearMonth) -> Unit = {},
    /** The id a new note is kept under until the server gives it one. */
    newNoteId: () -> Long = { -System.nanoTime() },
) {
    fun change(id: Long, f: (Note) -> Note) = onNotes(notes.map { if (it.id == id) f(it) else it })
    when (from) {
        is LinkFrom.FromNote -> {
            val note = notes.firstOrNull { it.id == from.id } ?: return
            val subject = note.title.ifBlank { note.body.lineSequence().firstOrNull { it.isNotBlank() } ?: note.items.firstOrNull()?.text ?: "Note" }
            var month by remember { mutableStateOf(YearMonth.from(today)) }
            // The calendar only holds a few months around where it was looked at: the wheel's month is fetched.
            LaunchedEffect(month) { onMonth(month) }
            // The form for a new event or task: when it starts, while it's open.
            var draft by remember { mutableStateOf<LocalDateTime?>(null) }
            val months = remember(today, events) { monthsAround(today, events) }
            CompositionLocalProvider(LocalCalendars provides calendars) {
                Box(Modifier.fillMaxSize()) {
                    LinkPage(
                        active = active,
                        heading = "Link to note",
                        subject = subject,
                        kinds = listOf(LinkKind.Calendar, LinkKind.Parcel),
                        onBack = onBack,
                        newLabel = { "New event or task" },
                        onNew = {
                            draft = if (month == YearMonth.from(today)) now.toLocalDate().atTime(now.hour, 0).plusHours(1) else month.atDay(1).atTime(9, 0)
                        },
                        header = { MonthWheel(months, month) { month = it } },
                        other = {
                            ParcelTab(
                                note.parcel, parcels, now, home,
                                // Back to the note, which shows it.
                                onTrack = { p -> if (active) { change(note.id) { it.tracking(p) }; onBack() } },
                                onStop = { change(note.id) { it.untracked() } },
                            )
                        },
                        startAt = { _, query -> calendarStart(events, month, query, today) },
                        startKey = month,
                        list = { _, query ->
                            calendarItems(events, month, query, note.events.toSet()) { e ->
                                change(note.id) { n -> n.copy(events = if (e.id in n.events) n.events - e.id else n.events + e.id) }
                            }
                        },
                    )
                    AddEventSheet(
                        draft, today, home,
                        onSave = { e, _ ->
                            // Linked under its stand-in id at once, then under the server's once it has one.
                            change(note.id) { n -> n.copy(events = n.events + e.id) }
                            onSaveEvent(e)
                            month = YearMonth.from(e.firstDay)
                            draft = null
                        },
                        onDismiss = { draft = null },
                        fill = EventFill(title = subject),
                    )
                }
            }
        }
        is LinkFrom.FromEvent -> {
            val e = from.event
            LinkPage(
                active = active,
                heading = if (e.task) "Link to task" else "Link to event",
                subject = e.title,
                kinds = listOf(LinkKind.Notes),
                onBack = onBack,
                newLabel = { "New note" },
                onNew = new@{
                    if (!active) return@new
                    val id = newNoteId()
                    onNotes(notes + Note(id, title = com.alayshoo.nuo.ui.notes.oneLine(e.title), events = listOf(e.id), edited = now))
                    onOpenNote(id)
                },
                list = { _, query ->
                    noteItems(notes, query, notes.filter { e.id in it.events }.map { it.id }.toSet()) { n ->
                        change(n.id) { it.copy(events = if (e.id in it.events) it.events - e.id else it.events + e.id) }
                    }
                },
            )
        }
    }
}
