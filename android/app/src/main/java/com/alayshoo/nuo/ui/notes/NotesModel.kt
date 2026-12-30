package com.alayshoo.nuo.ui.notes

import androidx.compose.ui.graphics.Color
import java.time.LocalDateTime

/**
 * A note's colour: a clear pastel by day and a deep, rich shade by night,
 * as solid colours of their own rather than washes over the page. [hue] is
 * the calendar hue it echoes, for swatches elsewhere.
 */
enum class NoteTint(val label: String, private val hue: Long, private val light: Long, private val dark: Long) {
    Pink("Pink", 0xFFF286BB, 0xFFF8C8DC, 0xFF6C394F),
    Teal("Teal", 0xFF5EC3D1, 0xFFB4DDD3, 0xFF0C625D),
    Lavender("Lavender", 0xFFA890F4, 0xFFD3BFDB, 0xFF472E5B),
    Sage("Sage", 0xFF7DBE7A, 0xFFCFE3C2, 0xFF264D3B),
    Amber("Amber", 0xFFE3AB45, 0xFFFFF5B0, 0xFF7C4A03),
    Sky("Sky", 0xFF6EA8EE, 0xFFAECCDC, 0xFF256377),
    Coral("Coral", 0xFFF27D72, 0xFFFAAFA8, 0xFF77172E),
    Stone("Stone", 0xFFBDB5AB, 0xFFE9E3D4, 0xFF4B443A),
    ;

    val swatch: Color get() = Color(hue)

    /** The card's colour, by day or by night. [base] is the page's card colour, for colours that blend with it. */
    @Suppress("UNUSED_PARAMETER")
    fun card(base: Color, dark: Boolean): Color = Color(if (dark) this.dark else light)
}

/** One line of a list note. [id] keeps it the same line while it's edited, ticked and moved. */
data class NoteItem(val text: String, val done: Boolean = false, val id: Long = NoteItemIds.next())

private object NoteItemIds {
    private val last = java.util.concurrent.atomic.AtomicLong()
    fun next() = last.incrementAndGet()
}

/** Where a note lives: on the main wall, put away, or on its way out. */
enum class NoteShelf { Notes, Archive, Trash }

/**
 * What was changed from [base] to this, laid over [onto]: fields left alone
 * take [onto]'s, as when the note changed elsewhere while it was open. Links
 * are [onto]'s, made on the link page against the note as saved.
 */
fun Note.changedSince(base: Note, onto: Note): Note = onto.copy(
    title = if (title != base.title) title else onto.title,
    body = if (body != base.body) body else onto.body,
    // Lines by what they say and whether they're ticked: which is which is only the phone's.
    items = if (items.map { it.text to it.done } != base.items.map { it.text to it.done }) items else onto.items,
    tint = if (tint != base.tint) tint else onto.tint,
    pinned = if (pinned != base.pinned) pinned else onto.pinned,
    shelf = if (shelf != base.shelf) shelf else onto.shelf,
    parcel = if (parcel?.asked != base.parcel?.asked) parcel else onto.parcel,
)

/** Without the lines started and never written, which would stay on the wall as empty boxes. A list of nothing else keeps one. */
fun Note.withoutBlankLines(): Note =
    if (items.none { it.text.isBlank() }) this else copy(items = items.filter { it.text.isNotBlank() }.ifEmpty { items.take(1) })

private val LineBreaks = Regex("[\\n\\r\\u000B\\u000C\\u0085\\u2028\\u2029]+")

/** A title is one line, though it may wrap: any line breaks, as from a paste, become spaces. */
fun oneLine(title: String): String =
    if (LineBreaks.containsMatchIn(title)) title.split(LineBreaks).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ") else title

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
    /** The parcel it tracks, if any: pinned while it does (see [com.alayshoo.nuo.ui.parcels.tracking]). */
    val parcel: com.alayshoo.nuo.ui.parcels.Parcel? = null,
) {
    val isList: Boolean get() = items.isNotEmpty()
    val isBlank: Boolean get() = title.isBlank() && body.isBlank() && items.all { it.text.isBlank() } && parcel == null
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

/** Parcels at three points of their way, for the demo. */
object DemoParcels {
    private fun at(t: LocalDateTime) = t.withSecond(0).withNano(0).toString()

    fun shoes(now: LocalDateTime) = com.alayshoo.nuo.ui.parcels.Parcel(
        "RR123456785PT", "ctt", "CTT", wasPinned = false, stage = "out_for_delivery", expected = now.toLocalDate(), checkedAt = 1,
        events = listOf(
            com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.withHour(8).withMinute(12)), "Out for delivery", "Lisboa"),
            com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.withHour(5).withMinute(40)), "Arrived at the delivery centre", "Lisboa"),
            com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.minusDays(4).withHour(11).withMinute(30)), "Accepted by the carrier", "Madrid"),
        ),
    )

    fun phoneCase(now: LocalDateTime) = com.alayshoo.nuo.ui.parcels.Parcel(
        "620012344417", "inpost", "InPost", wasPinned = true, stage = "ready_for_pickup", checkedAt = 1,
        collectBy = now.toLocalDate().plusDays(3), collectAt = "Locker, Rua da Palma",
        events = listOf(com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.minusDays(1).withHour(18).withMinute(22)), "Waiting in the locker", "Rua da Palma")),
    )

    fun grinder(now: LocalDateTime) = com.alayshoo.nuo.ui.parcels.Parcel(
        "00340434161094042557", "dhl", "DHL", wasPinned = false, stage = "in_transit", expected = now.toLocalDate().plusDays(2), checkedAt = 1,
        events = listOf(
            com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.withHour(2).withMinute(15)), "Left the sorting centre", "Leipzig"),
            com.alayshoo.nuo.ui.parcels.ParcelEvent(at(now.minusDays(1).withHour(15).withMinute(48)), "Picked up from the shop", "Berlin"),
        ),
    )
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
        Note(
            12, "Running shoes", body = "Size 42. Keep the box until they fit: returns until 12 Jan.",
            tint = NoteTint.Stone, pinned = true, edited = now.minusHours(3),
            parcel = DemoParcels.shoes(now),
        ),
        Note(13, "Phone case", pinned = true, edited = now.minusHours(30), parcel = DemoParcels.phoneCase(now)),
        Note(
            14, "Coffee grinder", body = "You asked me to follow this order. Returns until 28 Jan.",
            pinned = true, edited = now.minusHours(31), byNuo = true, parcel = DemoParcels.grinder(now),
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
