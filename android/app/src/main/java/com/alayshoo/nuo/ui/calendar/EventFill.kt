package com.alayshoo.nuo.ui.calendar

import android.content.Intent
import android.os.Bundle
import android.provider.CalendarContract
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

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

    companion object {
        // The most the server takes (server/src/calendar/mod.rs): cut here, rather than refused on saving.
        private const val MaxTitle = 300
        private const val MaxPlace = 300
        private const val MaxNotes = 8_000

        private val Texts = listOf(CalendarContract.Events.TITLE, CalendarContract.Events.EVENT_LOCATION, CalendarContract.Events.DESCRIPTION, CalendarContract.Events.RRULE, CalendarContract.Events.EVENT_TIMEZONE)
        private val Times = listOf(CalendarContract.EXTRA_EVENT_BEGIN_TIME, CalendarContract.EXTRA_EVENT_END_TIME)

        /** The extras of an [Intent.ACTION_INSERT] that Nuo reads, and none of the rest. */
        fun extras(from: Intent): Bundle = Bundle().apply {
            // Extras that can't be unpacked here throw at the first look: then there's nothing to read.
            runCatching {
                Texts.forEach { k -> from.getCharSequenceExtra(k)?.let { putString(k, it.toString().trim().take(MaxNotes)) } }
                Times.forEach { k -> if (from.hasExtra(k)) putLong(k, from.getLongExtra(k, -1)) }
                if (from.hasExtra(CalendarContract.EXTRA_EVENT_ALL_DAY)) putBoolean(CalendarContract.EXTRA_EVENT_ALL_DAY, from.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
            }
        }

        /** Null when there is nothing to fill in. */
        fun of(intent: Intent, home: ZoneId): EventFill? {
            val x = extras(intent)
            if (x.isEmpty) return null
            fun text(key: String, max: Int = 1_000) = x.getString(key).orEmpty().trim().take(max)
            val allDay = x.getBoolean(CalendarContract.EXTRA_EVENT_ALL_DAY)
            // Only a place's zone: apps that name "UTC" or an offset mean the moment, which the phone's own clock shows better.
            val zone = text(CalendarContract.Events.EVENT_TIMEZONE)
                .takeIf { it.contains('/') && !it.startsWith("Etc/") && it in ZoneId.getAvailableZoneIds() }?.let(ZoneId::of)
            fun at(key: String): LocalDateTime? = if (key !in Times || !x.containsKey(key)) null else moment(x.getLong(key), zone ?: home, allDay)
            val start = at(CalendarContract.EXTRA_EVENT_BEGIN_TIME)
            val end = start?.let { s ->
                val e = at(CalendarContract.EXTRA_EVENT_END_TIME)
                when {
                    // Ending at midnight, a whole-day event's last day is the one before.
                    allDay -> e?.takeIf { it > s }?.let { if (it.toLocalTime() == LocalTime.MIDNIGHT) it.minusDays(1) else it }?.toLocalDate()?.atStartOfDay()?.let { maxOf(it, s) } ?: s
                    e != null && e > s -> e
                    else -> s.plusHours(1)
                }
            }
            val (repeat, rule) = repeat(text(CalendarContract.Events.RRULE), start, zone ?: home, allDay)
            return EventFill(
                title = text(CalendarContract.Events.TITLE, MaxTitle).replace(Regex("\\s*\\n\\s*"), " "), start = start, end = end, allDay = allDay,
                zone = zone.takeIf { !allDay && start != null && it != home }, place = text(CalendarContract.Events.EVENT_LOCATION, MaxPlace),
                notes = text(CalendarContract.Events.DESCRIPTION, MaxNotes), repeat = repeat, rule = rule,
            )
        }

        /**
         * A time as the event's zone reads it, or null if it's no sensible one.
         * Whole days are sent as midnight, by some apps in UTC (as Android keeps
         * them) and by others on the phone's clock: either is the day it says.
         */
        private fun moment(millis: Long, zone: ZoneId, allDay: Boolean): LocalDateTime? {
            if (millis == -1L) return null
            val at = Instant.ofEpochMilli(millis)
            val utc = at.atOffset(ZoneOffset.UTC).toLocalDateTime()
            if (utc.year !in 1900..2200) return null
            if (allDay && utc.toLocalTime() == LocalTime.MIDNIGHT) return utc
            return at.atZone(zone).toLocalDateTime().withSecond(0).withNano(0)
        }

        private val Codes = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

        /** An RRULE as the form's choices. One the form can't show in full isn't half kept: it reads as not repeating. */
        internal fun repeat(rrule: String, start: LocalDateTime?, zone: ZoneId, allDay: Boolean): Pair<Repeat, RepeatRule?> {
            val never = Repeat.Never to null
            val parts = rrule.removePrefix("RRULE:").split(';').filter { it.isNotBlank() }
                .associate { it.substringBefore('=').trim().uppercase() to it.substringAfter('=', "").trim().uppercase() }
            val unit = when (parts["FREQ"]) {
                "DAILY" -> RepeatUnit.Day
                "WEEKLY" -> RepeatUnit.Week
                "MONTHLY" -> RepeatUnit.Month
                "YEARLY" -> RepeatUnit.Year
                else -> return never
            }
            var every = 1
            var days = emptySet<DayOfWeek>()
            var until: LocalDate? = null
            var times: Int? = null
            for ((k, v) in parts) when (k) {
                "FREQ", "WKST" -> {}
                "INTERVAL" -> every = v.toIntOrNull()?.takeIf { it in 1..999 } ?: return never
                "COUNT" -> times = v.toIntOrNull()?.takeIf { it in 1..999 } ?: return never
                "UNTIL" -> until = until(v, start, zone, allDay) ?: return never
                "BYDAY" -> {
                    if (unit != RepeatUnit.Week) return never
                    days = v.split(',').map { d -> Codes.indexOf(d.trim()).takeIf { it >= 0 }?.let { DayOfWeek.of(it + 1) } ?: return never }.toSet()
                }
                // Said again of the day it starts on, these add nothing.
                "BYMONTHDAY" -> if (unit == RepeatUnit.Day || unit == RepeatUnit.Week || start == null || v != "${start.dayOfMonth}") return never
                "BYMONTH" -> if (unit != RepeatUnit.Year || start == null || v != "${start.monthValue}") return never
                else -> return never
            }
            // Weeks that count from another day only differ when some are skipped.
            if (unit == RepeatUnit.Week && every > 1 && days.size > 1 && parts["WKST"].let { it != null && it != "MO" }) return never
            // Every week on the day it starts on is just every week.
            if (start != null && days == setOf(start.dayOfWeek)) days = emptySet()
            if (every == 1 && days.isEmpty() && until == null && times == null) return when (unit) {
                RepeatUnit.Day -> Repeat.Daily
                RepeatUnit.Week -> Repeat.Weekly
                RepeatUnit.Month -> Repeat.Monthly
                RepeatUnit.Year -> Repeat.Yearly
            } to null
            return Repeat.Custom to RepeatRule(every, unit, days, until, times)
        }

        /** "20270301" or "20270301T090000Z": the last day it can fall on, starting when it does. */
        private fun until(v: String, start: LocalDateTime?, zone: ZoneId, allDay: Boolean): LocalDate? = runCatching {
            val day = LocalDate.parse(v.take(8), java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
            // Whole days end on the date as written, whatever the hour after it says.
            if (allDay || v.length < 15) return@runCatching day
            val at = day.atTime(v.substring(9, 11).toInt(), v.substring(11, 13).toInt())
                .let { if (v.endsWith("Z")) it.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime() else it }
            if (start != null && start.toLocalTime() > at.toLocalTime()) at.toLocalDate().minusDays(1) else at.toLocalDate()
        }.getOrNull()
    }
}
