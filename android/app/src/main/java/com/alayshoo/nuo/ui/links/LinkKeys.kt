package com.alayshoo.nuo.ui.links

import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.changedSince

/**
 * Notes keep links as linkKey has them (a repeating event once, for all its
 * occurrences); the pages work on what's shown, so a note goes to them with
 * every occurrence of what it's linked to, and comes back with what was
 * ticked or unticked there turned back into keys.
 */
class LinkKeys(private val calendars: CalendarStore, private val store: NotesStore, private val events: () -> List<CalEvent>) {
    /** A note as kept, for the pages. */
    fun shown(n: Note): Note {
        val keys = n.events.map(calendars::settled).toSet()
        val hits = events().filter { calendars.linkKey(it.id) in keys }
        val found = hits.map { calendars.linkKey(it.id) }.toSet()
        return n.copy(events = hits.map { it.id } + n.events.filter { calendars.settled(it) !in found })
    }

    /** A note from the pages, to keep. */
    private fun kept(n: Note): Note {
        val old = store.notes.firstOrNull { it.id == n.id } ?: return n.copy(events = n.events.map(calendars::linkKey).distinct())
        val was = shown(old).events
        val gone = (was - n.events.toSet()).map(calendars::linkKey).toSet()
        val added = (n.events - was.toSet()).map(calendars::linkKey)
        return n.copy(events = (old.events.filter { calendars.settled(it) !in gone } + added).distinctBy(calendars::settled))
    }

    /** Keeps [n], written on a page that had it as [base]. */
    fun save(n: Note, base: Note? = null, onKept: (Boolean) -> Unit = {}) = store.save(kept(n), base, onKept)

    /**
     * Only the notes the link page changed or made, laid over each as it is
     * now: the rest of [list] is as it was [drawn], maybe older than the store.
     */
    fun saveChanged(drawn: List<Note>, list: List<Note>) {
        val before = drawn.associateBy { it.id }
        list.filter { before[it.id] != it }.forEach { n ->
            val kept = kept(n)
            val now = store.notes.firstOrNull { it.id == n.id }
            val base = before[n.id]
            store.save(if (now != null && base != null) n.changedSince(base, onto = now).copy(events = kept.events, parcel = if (n.parcel?.asked != base.parcel?.asked) n.parcel else now.parcel) else kept)
        }
    }

    /** The notes linked to the event shown as [event], those in the bin left out. */
    fun notesOf(event: Long): List<Note> {
        val key = calendars.linkKey(event)
        return store.notes.filter { n -> n.shelf != NoteShelf.Trash && n.events.any { calendars.settled(it) == key } }
    }

    fun unlink(note: Long, event: Long) {
        val key = calendars.linkKey(event)
        store.update(store.notes.map { if (it.id == note) it.copy(events = it.events.filter { e -> calendars.settled(e) != key }) else it })
    }
}
