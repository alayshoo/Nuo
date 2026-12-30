package com.alayshoo.nuo.ui.calendar

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * What another app put in an event it asks Nuo to add ("Add to calendar"):
 * the form opens filled in with it, and nothing is saved until Save. Any app
 * can send one, so whatever doesn't read as it should is left out.
 */
data class EventFill(
    val title: String = "",
    /** Null when the app didn't say: the form picks the next hour, as for any new event. */
    val start: LocalDateTime? = null,
    /** With a [start]: when it ends, or its last day when [allDay]. */
    val end: LocalDateTime? = null,
    val allDay: Boolean = false,
    /** The zone its times are in, when the app named a place other than the phone's. */
    val zone: ZoneId? = null,
    val place: String = "",
    val notes: String = "",
    val repeat: Repeat = Repeat.Never,
    val rule: RepeatRule? = null,
) {
    /** The day it starts on, by the phone's clock. */
    fun day(home: ZoneId): LocalDate? =
        if (zone == null || allDay) start?.toLocalDate() else start?.atZone(zone)?.withZoneSameInstant(home)?.toLocalDate()

    /** Read from what the other app sent in EventIntents.kt. */
    companion object
}
