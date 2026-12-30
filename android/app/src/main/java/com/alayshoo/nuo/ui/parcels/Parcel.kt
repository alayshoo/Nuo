package com.alayshoo.nuo.ui.parcels

import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.dayLabel
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One thing that happened to a parcel, in the carrier's words. */
data class ParcelEvent(
    /** An instant with its offset, or the carrier's own clock or day without one. */
    val at: String?,
    val what: String,
    val place: String?,
)

/** A parcel a note tracks: its number, and what its carrier last said, as the server has it. */
data class Parcel(
    val number: String,
    /** The carrier, as the server's tracking service names it; none until it's known. */
    val carrier: String? = null,
    val carrierName: String? = null,
    /** The tracking link it came from, for carriers that ask for it. */
    val url: String? = null,
    /** What some carriers ask for besides the number: the postcode, say. */
    val details: Map<String, String> = emptyMap(),
    /** Whether the note was pinned before it was tracked; none once that has been put back, or the user has pinned or unpinned it. */
    val wasPinned: Boolean? = null,
    val stage: String? = null,
    /** The day it should arrive. */
    val expected: LocalDate? = null,
    /** The last day to collect it, and where. */
    val collectBy: LocalDate? = null,
    val collectAt: String? = null,
    /** Newest first. */
    val events: List<ParcelEvent> = emptyList(),
    /** What the carrier asks for before it answers. */
    val needs: String? = null,
    /** Why there's no answer. */
    val problem: String? = null,
    /** When the carrier last answered (epoch ms). */
    val checkedAt: Long? = null,
) {
    /** What was asked for, apart from what the carrier says of it: only this is the user's to change. */
    val asked: List<Any?> get() = listOf(number, url, details)

    /** Nothing said yet, one way or the other: the server is still asking. */
    val unknown: Boolean get() = checkedAt == null && problem == null
}

/** The note tracking [p]: pinned while it does, with how it was before kept for later. The same one again leaves the pin as it is. */
fun Note.tracking(p: Parcel): Note =
    if (parcel?.number == p.number) copy(parcel = p.copy(wasPinned = parcel.wasPinned))
    else copy(parcel = p.copy(wasPinned = parcel?.wasPinned ?: pinned), pinned = shelf == NoteShelf.Notes || pinned)

/** The note without its parcel, pinned or not as it was before it had one. */
fun Note.untracked(): Note = copy(
    parcel = null,
    pinned = parcel?.wasPinned?.takeIf { shelf == NoteShelf.Notes } ?: pinned,
)

/** How far along it is, in quarters: known to the carrier, on its way, nearly there, there. */
val Parcel.steps: Int
    get() = when (stage) {
        "pending", "registered" -> 1
        "accepted", "in_transit", "customs", "exception", "returned" -> 2
        "out_for_delivery", "failed_attempt", "ready_for_pickup" -> 3
        "delivered" -> 4
        else -> 0
    }

private fun stageWords(stage: String): String = when (stage) {
    "pending" -> "Waiting for the carrier"
    "registered" -> "Getting ready to send"
    "customs" -> "At customs"
    "out_for_delivery" -> "Out for delivery"
    "failed_attempt" -> "Delivery missed"
    "ready_for_pickup" -> "Ready to collect"
    "delivered" -> "Delivered"
    "returned" -> "Back with its sender"
    "exception" -> "Held up"
    else -> "On the way"
}

private fun LocalDate.inWords(now: LocalDateTime) = dayLabel(this, now).let { if (it == "Today" || it == "Tomorrow") it.lowercase() else it }

/** What matters most now, in a few words: when it comes, or what to do about it. */
fun Parcel.headline(now: LocalDateTime): String {
    val today = now.toLocalDate()
    return when (stage) {
        null -> if (problem == null) "Looking it up" else "No news yet"
        "ready_for_pickup" -> collectBy?.let { "Collect by ${it.inWords(now)}" } ?: stageWords(stage)
        "out_for_delivery" -> "Arrives today"
        "delivered", "returned", "failed_attempt", "exception" -> stageWords(stage)
        else -> expected?.takeIf { it >= today }?.let { "Arrives ${it.inWords(now)}" } ?: stageWords(stage)
    }
}

/** Under the headline: where it's at, and who has it. */
fun Parcel.line(now: LocalDateTime, zone: ZoneId): String {
    val said = when {
        stage == null -> null
        stage == "ready_for_pickup" && collectAt != null -> collectAt
        else -> stageWords(stage).takeIf { it != headline(now) } ?: events.firstOrNull()?.day(zone)?.let { dayLabel(it, now) }
    }
    return listOfNotNull(said, carrierName).joinToString(" · ").ifEmpty { short }
}

/** The number, cut in the middle to fit. */
val Parcel.short: String get() = if (number.length > 12) number.take(4) + "…" + number.takeLast(4) else number

private val Clock = DateTimeFormatter.ofPattern("HH:mm")

private fun ParcelEvent.moment(zone: ZoneId): LocalDateTime? = at?.let { t ->
    runCatching { OffsetDateTime.parse(t).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(t) }.getOrNull()
}

private fun ParcelEvent.day(zone: ZoneId): LocalDate? = moment(zone)?.toLocalDate() ?: at?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }

/** When and where, as "Today, 08:12 · Lisboa"; what there is of it. */
fun ParcelEvent.whenAndWhere(now: LocalDateTime, zone: ZoneId): String {
    val day = day(zone)?.let { dayLabel(it, now) }
    val time = moment(zone)?.format(Clock)
    return listOfNotNull(listOfNotNull(day, time).joinToString(", ").ifEmpty { null }, place).joinToString(" · ")
}

/** What a pasted number, link or message holds, as the server reads it. */
data class FoundParcel(
    val number: String,
    val carrier: String?,
    val carrierName: String?,
    val url: String?,
) {
    fun parcel() = Parcel(number, carrier, carrierName, url)
}

/** Looks parcels up before they're linked, through the server. */
interface ParcelLookup {
    /** The number in [text] and its carrier, without asking the carrier. */
    suspend fun find(text: String): FoundParcel
    /** Where [p] is. The carrier can take a minute to answer. */
    suspend fun look(p: Parcel): Parcel
}

/** A number typed or pasted by itself, which can be tracked without looking it up; null for a link or a message. */
fun plainNumber(text: String): String? {
    val t = text.trim()
    if (t.split(Regex("\\s+")).any { w -> w.length > 3 && w.all { it.isLetter() } }) return null
    val n = t.filterNot { it.isWhitespace() }.uppercase()
    return n.takeIf { it.length in 6..40 && it.all { c -> c in 'A'..'Z' || c in '0'..'9' || c == '-' } && it.count(Char::isDigit) >= 4 }
}

/** What a carrier asks for, by the server's name for it: the field's hint, and the words under it. */
fun needHint(need: String): String = when (need) {
    "postcode" -> "Delivery postcode"
    "phoneDigits" -> "Last digits of the phone number"
    else -> "House number"
}
