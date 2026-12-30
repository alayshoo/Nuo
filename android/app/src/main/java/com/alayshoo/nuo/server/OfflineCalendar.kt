package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * One change made on the phone, on its way to the server. [id] is what it
 * changes; for something made here it's a negative stand-in, until the
 * server gives it its own. [key] is the server's way to tell a change sent
 * again from a new one.
 */
data class CalendarChange(
    val key: String,
    val op: Op,
    val id: Long,
    /** The new event or calendar, or the fields that change. */
    val body: JsonObject,
    /** What it's about, to name it if the server refuses it. */
    val label: String,
    /** The server has it, but the copy kept here is from before. */
    val sent: Boolean = false,
) {
    enum class Op { CreateEvent, ChangeEvent, DeleteEvent, CreateCalendar, ChangeCalendar, DeleteCalendar }

    /** With the server's id for what was made here as [stand]. */
    fun naming(stand: Long, real: Long): CalendarChange = copy(
        id = if (id == stand) real else id,
        body = if (body.longOrNull("calendar") == stand) JsonObject(body + ("calendar" to JsonPrimitive(real))) else body,
    )
}

/**
 * The changes not in the copy yet, oldest first, and the next stand-in id to
 * give; the server's ids for the latest stand-ins; and the changes it
 * refused, until the user has read of them.
 */
class CalendarChanges(val next: Long, val list: List<CalendarChange>, val named: Map<Long, Long> = emptyMap(), val refused: List<String> = emptyList()) {
    fun json(): JsonObject = buildJsonObject {
        put("next", next)
        put("named", JsonObject(named.entries.associate { (stand, real) -> "$stand" to JsonPrimitive(real) }))
        put("refused", JsonArray(refused.map(::JsonPrimitive)))
        put("changes", JsonArray(list.map { c ->
            buildJsonObject {
                put("key", c.key); put("op", c.op.name); put("id", c.id); put("body", c.body); put("label", c.label); put("sent", c.sent)
            }
        }))
    }

    companion object {
        fun parse(o: JsonObject) = CalendarChanges(o.long("next"), (o["changes"] as JsonArray).map { it as JsonObject }.map { c ->
            CalendarChange(c.str("key"), CalendarChange.Op.valueOf(c.str("op")), c.long("id"), c["body"] as JsonObject, c.str("label"), c.bool("sent"))
        }, (o["named"] as? JsonObject).orEmpty().map { (stand, real) -> stand.toLong() to (real as JsonPrimitive).content.toLong() }.toMap(),
            (o["refused"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content })
    }
}

/** Where the copy and the changes are kept on the phone, sealed. */
interface CalendarFiles {
    suspend fun copy(): CalendarCopy?
    suspend fun changes(): CalendarChanges?
    /** Both come back once written, and throw if they couldn't be. */
    suspend fun keepCopy(copy: CalendarCopy)
    suspend fun keepChanges(changes: CalendarChanges)
}

/** The server's side of [OfflineCalendar]. */
interface CalendarServer : CalendarBackend {
    /** The events' version, the calendars, and the events, null when they are still [have]'s. Null from a server too old to send a copy. */
    suspend fun copy(from: LocalDate, to: LocalDate, have: String?): Triple<String, List<Cal>, List<KeptEvent>?>?
    /** Makes an event or calendar and says its id; sent again with the same [key], it isn't made twice. */
    suspend fun sendEvent(key: String, body: JsonObject): Long
    suspend fun sendCalendar(key: String, name: String, tint: String): Long
    suspend fun sendChange(id: Long, patch: JsonObject)
}

/**
 * The calendar on the phone itself: a copy of the server's from
 * [YearsKept] years back to as many ahead, and the changes made here since.
 * Everything is read from the two together and every change is kept here
 * first, so the calendar works the same with the server away; [sync] sends
 * the changes in the order they were made and takes a new copy.
 *
 * A change sends only the fields it touched, so what changed on the server
 * meanwhile stays unless it's the same field, where the last to arrive wins.
 *
 * Until there is a copy (the first sync, or a server too old to send one),
 * everything goes straight to the server.
 *
 * Used from one thread, the store's.
 */
class OfflineCalendar(
    private val server: CalendarServer,
    private val files: CalendarFiles,
    private val today: () -> LocalDate = LocalDate::now,
    private val home: () -> ZoneId = ZoneId::systemDefault,
    private val describe: (Throwable) -> String = ::describeProblem,
) : CalendarBackend by server {
    private var copy: CalendarCopy? = null
    private var changes: List<CalendarChange> = emptyList()
    private var next = -1L
    /** The server's ids for what was made here, for a form still open on the stand-in. */
    private var named: Map<Long, Long> = emptyMap()
    override var refused: List<String> = emptyList()
        private set

    private var loaded = false
    private val loading = Mutex()
    private val syncing = Mutex()
    /** Goes up at each lock: what was under way before it writes nothing after. */
    private var epoch = 0

    /** The copy with the changes made, worked out again only when either has changed. */
    private var merged: Triple<CalendarCopy, List<CalendarChange>, CalendarContents>? = null

    private fun contents(): CalendarContents? {
        val copy = copy ?: return null
        val list = changes
        merged?.let { (c, l, made) -> if (c === copy && l === list) return made }
        return list.fold(copy.contents, CalendarContents::with).also { merged = Triple(copy, list, it) }
    }

    private suspend fun load() = loading.withLock {
        if (loaded) return@withLock
        val e = epoch
        val kept = files.copy()
        val waiting = files.changes()
        still(e)
        copy = kept
        changes = waiting?.list.orEmpty()
        next = minOf(next, waiting?.next ?: -1L)
        named = waiting?.named.orEmpty() + named
        refused = waiting?.refused.orEmpty()
        loaded = true
    }

    /** Stops what was under way when the app locked. */
    private fun still(e: Int) { if (e != epoch) throw SignedOut() }

    override fun close() {
        epoch++
        loaded = false
        copy = null
        changes = emptyList()
        merged = null
        refused = emptyList()
    }

    override val waiting: Int get() = changes.count { !it.sent }

    override val standIns: Map<Long, Long> get() = named

    override suspend fun refusedRead(count: Int) {
        // Locked meanwhile: there is nothing in memory to write back, and what is kept must stay.
        if (!loaded) return
        refused = refused.drop(count)
        // Not written, it's only said once more.
        runCatching { keepChanges() }
    }

    // Reading.

    private suspend fun shown(from: LocalDate, to: LocalDate): Pair<CalendarCopy, CalendarSnapshot>? {
        load()
        val c = copy ?: return null
        val all = contents() ?: return null
        val zone = home()
        return c to CalendarSnapshot(all.calendars, withContext(Dispatchers.Default) { all.occurrences(from, to, zone) }, c.savedAt)
    }

    override suspend fun kept(from: LocalDate, to: LocalDate): CalendarSnapshot? = shown(from, to)?.second

    override suspend fun calendars(): List<Cal> { load(); return contents()?.calendars ?: server.calendars() }

    override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?): List<Occurrence> {
        load()
        // Further off than what is kept: only the server has it all.
        val here = copy?.let { from >= it.from && to <= it.to } == true
        return if (here) shown(from, to)!!.second.occurrences else server.occurrences(from, to, tints)
    }

    // Changing.

    private fun real(id: Long) = named[id] ?: id

    private suspend fun add(op: CalendarChange.Op, id: Long, label: String, body: JsonObject = JsonObject(emptyMap())) {
        val calendar = body.longOrNull("calendar")
        val change = CalendarChange(UUID.randomUUID().toString(), op, real(id), if (calendar == null) body else JsonObject(body + ("calendar" to JsonPrimitive(real(calendar)))), label)
        changes = changes + change
        try {
            keepChanges()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not on the phone's storage, it would be gone with the app: better said now than lost later.
            changes = changes.filter { it.key != change.key }
            throw IllegalStateException("${ThisDevice.replaceFirstChar { it.uppercase() }} couldn't keep that change. Check it has free space, then try again.")
        }
    }

    private suspend fun keepChanges() = files.keepChanges(CalendarChanges(next, changes, named, refused))

    private fun titleOf(id: Long) = contents()?.events?.firstOrNull { it.id == real(id) }?.json?.strOrNull("title") ?: "An event"
    private fun nameOf(id: Long) = contents()?.calendars?.firstOrNull { it.id == real(id) }?.name ?: "A calendar"

    override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?): Long {
        load()
        if (copy == null) return server.createEvent(e, calendarTint)
        val body = CalendarJson.eventJson(e, calendarTint)
        check(body)
        val id = next--
        add(CalendarChange.Op.CreateEvent, id, e.title, body)
        return id
    }

    override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) {
        load()
        if (copy == null) return server.changeEvent(id, was, now, calendarTint, moved)
        val patch = CalendarJson.patch(was, now, calendarTint, moved)
        check(patch)
        if (patch.isNotEmpty()) add(CalendarChange.Op.ChangeEvent, id, now.title, patch)
    }

    override suspend fun deleteEvent(id: Long) {
        load()
        if (copy == null) server.deleteEvent(id) else add(CalendarChange.Op.DeleteEvent, id, titleOf(id))
    }

    override suspend fun createCalendar(name: String, tint: EventTint): Cal {
        load()
        if (copy == null) return server.createCalendar(name, tint)
        val id = next--
        add(CalendarChange.Op.CreateCalendar, id, name, buildJsonObject { put("name", name); put("tint", CalendarJson.tintName(tint)) })
        return Cal(id, name, tint)
    }

    override suspend fun changeCalendar(id: Long, name: String?, tint: EventTint?, hidden: Boolean?): Cal {
        load()
        if (copy == null) return server.changeCalendar(id, name, tint, hidden)
        add(CalendarChange.Op.ChangeCalendar, id, name ?: nameOf(id), buildJsonObject {
            name?.let { put("name", it) }; tint?.let { put("tint", CalendarJson.tintName(it)) }; hidden?.let { put("hidden", it) }
        })
        return contents()?.calendars?.firstOrNull { it.id == real(id) } ?: Cal(id, name.orEmpty(), tint ?: EventTint.Stone)
    }

    override suspend fun deleteCalendar(id: Long) {
        load()
        if (copy == null) server.deleteCalendar(id) else add(CalendarChange.Op.DeleteCalendar, id, nameOf(id))
    }

    /** The server's limits on what the form leaves free, told while the words are still at hand rather than at the next sync. */
    private fun check(body: JsonObject) {
        fun long(field: String, max: Int) = body.strOrNull(field)?.let { it.codePointCount(0, it.length) > max } == true
        val why = when {
            long("title", 300) -> "The title is too long: up to 300 characters."
            long("place", 300) -> "The place is too long: up to 300 characters."
            long("notes", 8_000) -> "The notes are too long: up to 8000 characters."
            (body["reminders"] as? JsonArray).orEmpty().size > 10 -> "That's too many notifications: up to 10."
            (body["reminders"] as? JsonArray).orEmpty().any { (it as JsonPrimitive).content.toInt() > 40 * 24 * 60 } -> "A notification can be up to 40 days before."
            days(body) > (if (body.strOrNull("all_day") == "true") 366 * 5 else 366) -> "That's too long: an event lasts up to a year, or five when it's all day."
            else -> return
        }
        throw IllegalStateException(why)
    }

    /** How many whole days an event lasts; 0 when its times don't change. */
    private fun days(body: JsonObject): Long {
        fun at(field: String) = body.strOrNull(field)?.let { if (it.length == 10) LocalDate.parse(it).atStartOfDay() else java.time.LocalDateTime.parse(it) }
        return java.time.temporal.ChronoUnit.DAYS.between(at("start") ?: return 0, at("end") ?: return 0)
    }

    // What only the server can do, after the changes before it.

    override suspend fun refreshCalendar(id: Long): Cal { send(); return server.refreshCalendar(real(id)) }
    override suspend fun mergeCalendar(from: Long, into: Long): Cal { send(); return server.mergeCalendar(real(from), real(into)) }
    override suspend fun subscribe(url: String, name: String, tint: EventTint): Cal { send(); return server.subscribe(url, name, tint) }
    override suspend fun import(text: String, into: Long?, name: String, tint: EventTint): Cal { send(); return server.import(text, into?.let(::real), name, tint) }

    // Syncing.

    override suspend fun sync() {
        load()
        syncing.withLock { sendAll(); fetch() }
    }

    private suspend fun send() {
        load()
        syncing.withLock { sendAll() }
    }

    /** Not to be cut short: an answer dropped would only have its change sent again. */
    private suspend fun sendAll() = withContext(NonCancellable) {
        val e = epoch
        while (true) {
            still(e)
            val c = changes.firstOrNull { !it.sent } ?: break
            val id = try {
                send(c)
            } catch (x: ServerError) {
                still(e)
                if (x.code !in Refusals) throw x
                // Deleted there already: that's what was asked.
                if (x.code == "calendar_not_found" && (c.op == CalendarChange.Op.DeleteEvent || c.op == CalendarChange.Op.DeleteCalendar)) c.id
                else { refuse(c, x); continue }
            }
            still(e)
            if (id != c.id) named = (named + (c.id to id)).entries.toList().takeLast(NamesKept).associate { it.key to it.value }
            changes = changes.map { (if (it.key == c.key) it.copy(sent = true) else it).let { k -> if (id != c.id) k.naming(c.id, id) else k } }
            // Not written, it's sent again next time, which does no harm.
            runCatching { keepChanges() }
        }
    }

    /** Sends one change; the id of what it changed. */
    private suspend fun send(c: CalendarChange): Long {
        when (c.op) {
            CalendarChange.Op.CreateEvent -> return server.sendEvent(c.key, c.body)
            CalendarChange.Op.CreateCalendar -> return server.sendCalendar(c.key, c.body.str("name"), c.body.str("tint"))
            CalendarChange.Op.ChangeEvent -> server.sendChange(c.id, c.body)
            CalendarChange.Op.DeleteEvent -> server.deleteEvent(c.id)
            CalendarChange.Op.ChangeCalendar -> server.changeCalendar(c.id, c.body.strOrNull("name"), CalendarJson.tint(c.body.strOrNull("tint")), c.body.strOrNull("hidden")?.toBoolean())
            CalendarChange.Op.DeleteCalendar -> server.deleteCalendar(c.id)
        }
        return c.id
    }

    /** The server won't have [c], now or later: it's dropped, with what was done to something it would have made. */
    private suspend fun refuse(c: CalendarChange, why: ServerError) {
        val gone = mutableSetOf<Long>()
        val left = ArrayList<CalendarChange>()
        for (it in changes) {
            val drop = it.key == c.key || it.id in gone || it.body.longOrNull("calendar") in gone
            if (!drop) left += it
            else if (it.id < 0 && (it.op == CalendarChange.Op.CreateEvent || it.op == CalendarChange.Op.CreateCalendar)) gone += it.id
        }
        changes = left
        refused = refused + "“${c.label}”: ${describe(why)}"
        runCatching { keepChanges() }
    }

    private suspend fun fetch() {
        val e = epoch
        // In the copy that comes; one made while it's on its way may not be.
        val sent = changes.filter { it.sent }.map { it.key }.toSet()
        val day = today()
        val (from, to) = day.minusYears(YearsKept) to day.plusYears(YearsKept)
        val had = copy
        val got = server.copy(from, to, had?.version)
        still(e)
        if (got == null) {
            // Too old to send one. With none here either, everything goes straight to it.
            if (had == null) return
            throw ServerError(404, "http_404", null)
        }
        val (version, calendars, events) = got
        val new = CalendarCopy(from, to, version, CalendarContents(calendars, events ?: had!!.contents.events), System.currentTimeMillis())
        copy = new
        changes = changes.filter { it.key !in sent }
        // The copy first: until it's written, the changes that led to it are still needed.
        val written = runCatching { files.keepCopy(new) }.isSuccess
        still(e)
        if (written && sent.isNotEmpty()) runCatching { keepChanges() }
    }

    companion object {
        /** How far back and ahead of today the phone's copy goes. */
        const val YearsKept = 5L
        /** Enough for any form or page still open on a stand-in. */
        private const val NamesKept = 200
        /** Answers that would be the same however often a change is sent. */
        private val Refusals = setOf("invalid_calendar", "calendar_read_only", "calendar_not_found")
    }
}

/** The copy and the changes, sealed each under its own key from the master key (see [Seal]). */
object OfflineCalendarSeal {
    val copy = Seal("nuo calendar copy v1")
    val changes = Seal("nuo calendar changes v1")
}
