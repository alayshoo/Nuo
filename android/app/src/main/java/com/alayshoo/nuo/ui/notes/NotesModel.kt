package com.alayshoo.nuo.ui.notes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import java.time.LocalDateTime

/**
 * A note's colour. The same hues as the calendar's events, mixed well into
 * the page so a wall of notes stays calm: light washes by day, deep ones by night.
 */
enum class NoteTint(val label: String, private val hue: Long) {
    Pink("Pink", 0xFFF286BB),
    Teal("Teal", 0xFF5EC3D1),
    Lavender("Lavender", 0xFFA890F4),
    Sage("Sage", 0xFF7DBE7A),
    Amber("Amber", 0xFFE3AB45),
    Sky("Sky", 0xFF6EA8EE),
    Coral("Coral", 0xFFF27D72),
    Stone("Stone", 0xFFBDB5AB),
    ;

    val swatch: Color get() = Color(hue)

    /** The card: the hue over the page's own card colour, lighter by day and deeper by night. */
    fun card(base: Color, dark: Boolean): Color = lerp(base, Color(hue), if (dark) 0.42f else 0.46f)
}

/** One line of a list note. [id] keeps it the same line while it's edited, ticked and moved. */
data class NoteItem(val text: String, val done: Boolean = false, val id: Long = NoteItemIds.next())

private object NoteItemIds {
    private val last = java.util.concurrent.atomic.AtomicLong()
    fun next() = last.incrementAndGet()
}

/** Where a note lives: on the main wall, put away, or on its way out. */
enum class NoteShelf { Notes, Archive, Trash }

data class Note(
    val id: Long,
    val title: String = "",
    /** The text of a plain note; empty for a list. */
    val body: String = "",
    /** A list note's lines; a plain note has none. */
    val items: List<NoteItem> = emptyList(),
    val tint: NoteTint? = null,
    val pinned: Boolean = false,
    /**
     * The calendar's events and tasks it's linked to, by id. A link goes both
     * ways: the note shows them, and each of them shows the note. Either can
     * be made, changed or deleted without the other; unlinking leaves both.
     */
    val events: List<Long> = emptyList(),
    val shelf: NoteShelf = NoteShelf.Notes,
    val edited: LocalDateTime,
    /** Written or last changed by Nuo, from a chat. */
    val byNuo: Boolean = false,
) {
    val isList: Boolean get() = items.isNotEmpty()
    val isBlank: Boolean get() = title.isBlank() && body.isBlank() && items.all { it.text.isBlank() }
}

/** What the wall shows: the main notes, the archive or the bin. */
sealed interface NotesView {
    data object All : NotesView
    data object Archive : NotesView
    data object Trash : NotesView
}

val NotesView.title: String
    get() = when (this) {
        NotesView.All -> "Notes"
        NotesView.Archive -> "Archive"
        NotesView.Trash -> "Bin"
    }

/** The notes [view] shows, matching [query] if there is one, newest change first. */
fun List<Note>.shownIn(view: NotesView, query: String): List<Note> {
    val q = query.trim()
    return filter { n ->
        when (view) {
            NotesView.All -> n.shelf == NoteShelf.Notes
            NotesView.Archive -> n.shelf == NoteShelf.Archive
            NotesView.Trash -> n.shelf == NoteShelf.Trash
        }
    }.filter { n ->
        q.isEmpty() || n.title.contains(q, true) || n.body.contains(q, true) ||
            n.items.any { it.text.contains(q, true) }
    }.sortedByDescending { it.edited }
}

/** The demo calendar's events the demo notes link to (see DemoCalendar.events). */
object DemoLinks {
    const val PackForPorto = 5L
    const val DesignReview = 13L
    const val PortoTrip = 19L
}

/** A week of notes to draw the shell with, around [now]. */
object DemoNotes {
    fun notes(now: LocalDateTime): List<Note> = listOf(
        Note(
            1, "Groceries",
            items = listOf(
                NoteItem("Oat milk"), NoteItem("Eggs"), NoteItem("Spinach"), NoteItem("Sourdough"),
                NoteItem("Coffee beans", done = true), NoteItem("Lemons", done = true),
            ),
            tint = NoteTint.Sage, pinned = true, edited = now.minusHours(2),
        ),
        Note(
            2, "Wi-Fi at the flat", body = "Network: Casa-5G\nPassword is on the router, under the sticker.",
            pinned = true, edited = now.minusDays(9),
        ),
        Note(
            3, "Porto weekend",
            body = "Francesinha at Café Santiago, not the tourist place. Walk across the bridge at sunset. Ask Inês about the port cellar she liked in Gaia.",
            tint = NoteTint.Sky, events = listOf(DemoLinks.PortoTrip, DemoLinks.PackForPorto), edited = now.minusHours(5),
        ),
        Note(
            4, "", body = "A budget view that shows the month as a river: money flowing in at the top, out along the banks.",
            tint = NoteTint.Lavender, edited = now.minusDays(1),
        ),
        Note(
            5, "Shakshuka",
            body = "Onion, peppers, garlic. Cumin and paprika. A tin of tomatoes, simmer 10 min. Crack 4 eggs in, lid on for 6.",
            tint = NoteTint.Amber, edited = now.minusDays(2),
        ),
        Note(
            6, "Before the review",
            items = listOf(NoteItem("Numbers for Q4"), NoteItem("Ask about the team offsite"), NoteItem("Send slides to Marta", done = true)),
            tint = NoteTint.Coral, events = listOf(DemoLinks.DesignReview), edited = now.minusHours(20),
        ),
        Note(
            7, "Books people mentioned", body = "The Overstory\nPiranesi\nKlara and the Sun",
            edited = now.minusDays(4), byNuo = true,
        ),
        Note(
            8, "", body = "Call the dentist back about Thursday.",
            tint = NoteTint.Pink, edited = now.minusMinutes(40),
        ),
        Note(
            9, "Plant care", body = "Monstera: water when the top 3 cm are dry. Fern: mist every other day.",
            tint = NoteTint.Teal, edited = now.minusDays(6),
        ),
        Note(10, "Old flat inventory", body = "Sofa, desk, two lamps.", shelf = NoteShelf.Archive, edited = now.minusDays(40)),
        Note(11, "Draft", body = "Never mind.", shelf = NoteShelf.Trash, edited = now.minusDays(3)),
    )
}

/**
 * How the calendar reaches notes: the notes linked to one of its events or
 * tasks, and what to do on opening or unlinking one, or on asking for the
 * link page. The calendar keeps no notes of its own.
 */
class NoteLinks(
    /** The notes linked to the event with this id. */
    val linked: (Long) -> List<Note>,
    val onOpen: (Long) -> Unit,
    val onUnlink: (note: Long, event: Long) -> Unit,
    /** Opens the link page for the event. */
    val onLinkPage: (com.alayshoo.nuo.ui.calendar.CalEvent) -> Unit,
)
