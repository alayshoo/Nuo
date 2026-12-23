package com.alayshoo.nuo.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** The calendar kept on the phone, sealed under its own key from the master key (see [Seal]). */
object CalendarSeal {
    private val seal = Seal("nuo calendar cache v1")

    fun seal(masterKey: ByteArray, snapshot: CalendarSnapshot): ByteArray =
        seal.seal(masterKey, CalendarJson.snapshotJson(snapshot).toString().toByteArray())

    fun open(masterKey: ByteArray, blob: ByteArray): CalendarSnapshot? = seal.open(masterKey, blob)?.let { plain ->
        runCatching { CalendarJson.snapshot(Json.parseToJsonElement(plain.decodeToString()).jsonObject) }.getOrNull()
    }
}

/**
 * The calendar's part of the open bucket: what may be read while Nuo is
 * locked, for the Home Screen widget (doc 02, "The open bucket").
 */
interface SharedCalendar {
    /** Whether event titles are left out, so the widget says "Busy". */
    var hideTitles: Boolean
    fun publish(snapshot: CalendarSnapshot)
    /** Whether the last [publish] couldn't be written, as when the phone was locked meanwhile: it's to be done again. */
    val owed: Boolean get() = false
    fun clear()
}
