package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteItem
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NoteTint
import com.alayshoo.nuo.ui.notes.oneLine
import com.alayshoo.nuo.ui.parcels.Parcel
import com.alayshoo.nuo.ui.parcels.ParcelEvent
import com.alayshoo.nuo.ui.parcels.untracked
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * One change to a note made on the phone, on its way to the server. [id] is
 * the note; one made here has a negative stand-in until the server gives it
 * its own. [key] is the server's way to tell a note sent twice from two.
 */
data class NoteChange(
    val key: String,
    val op: Op,
    val id: Long,
    /** The new note, or the fields that change, as the server takes them. */
    val body: JsonObject,
    /** The note's title or first words, to name it if the server refuses it. */
    val label: String,
    /** When it was made (epoch ms): the note's last change until the server says. */
    val at: Long,
    /** The server has it, but the copy kept here is from before. */
    val sent: Boolean = false,
) {
    enum class Op { Create, Change, Delete }

    fun naming(stand: Long, real: Long) = if (id == stand) copy(id = real) else this
}

/** The changes not in the copy yet, oldest first; the server's ids for the latest stand-ins; and what it refused, until read. */
class NoteChanges(val list: List<NoteChange>, val named: Map<Long, Long> = emptyMap(), val refused: List<String> = emptyList()) {
    fun json(): JsonObject = buildJsonObject {
        put("named", JsonObject(named.entries.associate { (stand, real) -> "$stand" to JsonPrimitive(real) }))
        put("refused", JsonArray(refused.map(::JsonPrimitive)))
        put("changes", JsonArray(list.map { c ->
            buildJsonObject {
                put("key", c.key); put("op", c.op.name); put("id", c.id); put("body", c.body); put("label", c.label); put("at", c.at); put("sent", c.sent)
            }
        }))
    }

    companion object {
        fun parse(o: JsonObject) = NoteChanges(
            (o["changes"] as JsonArray).map { it as JsonObject }.map { c ->
                NoteChange(c.str("key"), NoteChange.Op.valueOf(c.str("op")), c.long("id"), c["body"] as JsonObject, c.str("label"), c.long("at"), c.bool("sent"))
            },
            (o["named"] as? JsonObject).orEmpty().map { (stand, real) -> stand.toLong() to (real as JsonPrimitive).content.toLong() }.toMap(),
            (o["refused"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content },
        )
    }
}

/** Every note as the server last sent them, at [savedAt] (epoch ms). */
class NotesCopy(val notes: List<JsonObject>, val savedAt: Long) {
    fun json(): JsonObject = buildJsonObject { put("notes", JsonArray(notes)); put("saved_at", savedAt) }

    companion object {
        fun parse(o: JsonObject) = NotesCopy((o["notes"] as JsonArray).map { it as JsonObject }, o.long("saved_at"))
    }
}

/** Where the copy and the changes are kept on the phone, sealed. */
interface NotesFiles {
    suspend fun copy(): NotesCopy?
    suspend fun changes(): NoteChanges?
    /** Both come back once written, and throw if they couldn't be. */
    suspend fun keepCopy(copy: NotesCopy)
    suspend fun keepChanges(changes: NoteChanges)
}

/** The notes on the server. */
interface NotesServer {
    suspend fun notes(): List<JsonObject>
    /** Makes a note and says its id; sent again with the same [key], it isn't made twice. */
    suspend fun create(key: String, body: JsonObject): Long
    suspend fun change(id: Long, patch: JsonObject)
    suspend fun delete(id: Long)
}

/** Notes as the server writes them. */
object NotesJson {
    fun tintName(t: NoteTint) = t.name.lowercase()
    fun tint(name: String?) = NoteTint.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    fun shelfName(s: NoteShelf) = when (s) { NoteShelf.Notes -> "notes"; NoteShelf.Archive -> "archive"; NoteShelf.Trash -> "trash" }
    fun shelf(name: String?) = when (name) { "archive" -> NoteShelf.Archive; "trash" -> NoteShelf.Trash; else -> NoteShelf.Notes }

    private fun items(items: List<NoteItem>) = JsonArray(items.map { buildJsonObject { put("text", it.text); put("done", it.done) } })

    /** The whole note, to make it. */
    fun body(n: Note): JsonObject = buildJsonObject {
        put("title", n.title); put("body", n.body); put("items", items(n.items))
        put("tint", n.tint?.let(::tintName)); put("pinned", n.pinned); put("shelf", shelfName(n.shelf))
        put("events", JsonArray(n.events.map { JsonPrimitive(it) }))
        n.parcel?.let { put("parcel", parcel(it)) }
    }

    /** A parcel whole, as the server writes it. */
    fun parcel(p: Parcel): JsonObject = buildJsonObject {
        put("number", p.number); put("carrier", p.carrier); put("carrier_name", p.carrierName); put("url", p.url)
        put("details", JsonObject(p.details.mapValues { JsonPrimitive(it.value) })); put("was_pinned", p.wasPinned)
        put("stage", p.stage); put("expected", p.expected?.toString())
        put("collect_by", p.collectBy?.toString()); put("collect_at", p.collectAt)
        put("events", JsonArray(p.events.map { e -> buildJsonObject { put("at", e.at); put("what", e.what); put("place", e.place) } }))
        put("needs", p.needs); put("problem", p.problem); put("checked_at", p.checkedAt)
    }

    /** What the server takes of a parcel: what to follow, not what its carrier said. */
    fun asked(p: JsonObject): JsonObject = JsonObject(p.filter { (k, v) -> k in AskedOfParcel && v != JsonNull })

    private val AskedOfParcel = setOf("number", "carrier", "carrier_name", "url", "details", "was_pinned")

    /** A note's changes as the server takes them. */
    fun sent(body: JsonObject): JsonObject = (body["parcel"] as? JsonObject)?.let { JsonObject(body + ("parcel" to asked(it))) } ?: body

    fun parcel(o: JsonObject): Parcel {
        fun day(k: String) = o.strOrNull(k)?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
        return Parcel(
            number = o.str("number"), carrier = o.strOrNull("carrier"), carrierName = o.strOrNull("carrier_name"), url = o.strOrNull("url"),
            details = (o["details"] as? JsonObject).orEmpty().mapValues { (it.value as? JsonPrimitive)?.content.orEmpty() },
            wasPinned = o.strOrNull("was_pinned")?.toBooleanStrictOrNull(),
            stage = o.strOrNull("stage"), expected = day("expected"), collectBy = day("collect_by"), collectAt = o.strOrNull("collect_at"),
            events = (o["events"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { ParcelEvent(it.strOrNull("at"), it.strOrNull("what").orEmpty(), it.strOrNull("place")) },
            needs = o.strOrNull("needs"), problem = o.strOrNull("problem"), checkedAt = o.longOrNull("checked_at"),
        )
    }

    /**
     * What changed from [was] to [now], and only that. Words come with what
     * they were here (`was`), so the server can tell when another device
     * changed them meanwhile, and lose neither. Written on a page, they come
     * with what the page had, [base]: the note here may since have changed by
     * a sync the page never showed.
     */
    fun patch(was: Note, now: Note, base: Note = was): JsonObject {
        val changed = changed(was, now)
        val words = body(base).filterKeys { it in Words && it in changed }
        return if (words.isEmpty()) changed else JsonObject(changed + ("was" to JsonObject(words)))
    }

    private val Words = setOf("title", "body", "items")

    private fun changed(was: Note, now: Note): JsonObject = buildJsonObject {
        if (now.title != was.title) put("title", now.title)
        if (now.body != was.body) put("body", now.body)
        if (now.items.map { it.text to it.done } != was.items.map { it.text to it.done }) put("items", items(now.items))
        if (now.tint != was.tint) put("tint", now.tint?.let(::tintName))
        // Unpinned only because its parcel goes: whoever has the note last says how it was before,
        // as it may have been pinned by hand on another device since.
        val letGo = was.parcel?.wasPinned != null && now.parcel == null && now.shelf == was.shelf && now.pinned == was.untracked().pinned
        if (now.pinned != was.pinned && !letGo) put("pinned", now.pinned)
        if (now.shelf != was.shelf) put("shelf", shelfName(now.shelf))
        if (now.events != was.events) put("events", JsonArray(now.events.map { JsonPrimitive(it) }))
        // What its carrier says of it is the server's to change.
        if (now.parcel?.asked != was.parcel?.asked) put("parcel", now.parcel?.let(::parcel) ?: JsonNull)
    }

    fun note(o: JsonObject, zone: ZoneId, id: Long = o.long("id")): Note = Note(
        id = id,
        title = oneLine(o.strOrNull("title").orEmpty()),
        body = o.strOrNull("body").orEmpty(),
        items = (o["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { NoteItem(it.strOrNull("text").orEmpty(), it.strOrNull("done") == "true") },
        tint = tint(o.strOrNull("tint")),
        pinned = o.strOrNull("pinned") == "true",
        events = (o["events"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() },
        shelf = shelf(o.strOrNull("shelf")),
        edited = LocalDateTime.ofInstant(Instant.ofEpochMilli(o.longOrNull("updated_at") ?: 0L), zone),
        byNuo = o.strOrNull("by_nuo") == "true",
        parcel = (o["parcel"] as? JsonObject)?.takeIf { it.strOrNull("number") != null }?.let(::parcel),
    )

    /** [notes] with [c] made. */
    fun with(notes: List<JsonObject>, c: NoteChange): List<JsonObject> = when (c.op) {
        NoteChange.Op.Create -> notes.filter { it.long("id") != c.id } + JsonObject(
            c.body + mapOf("id" to JsonPrimitive(c.id), "created_at" to JsonPrimitive(c.at), "updated_at" to JsonPrimitive(c.at), "by_nuo" to JsonPrimitive(false)),
        )
        NoteChange.Op.Delete -> notes.filter { it.long("id") != c.id }
        NoteChange.Op.Change -> notes.map { n ->
            if (n.long("id") != c.id) return@map n
            var m = n + (c.body - "was") + ("updated_at" to JsonPrimitive(c.at))
            // As the server does: into the bin, it's unpinned; rewritten, it's no longer Nuo's words.
            if (m["shelf"]?.let { (it as? JsonPrimitive)?.content } == "trash") m = m + ("pinned" to JsonPrimitive(false))
            if (rewrites(n, c.body)) m = m + ("by_nuo" to JsonPrimitive(false))
            // Pinned or not by hand while it tracks a parcel: from then on the pin is the user's.
            val tracked = n["parcel"] as? JsonObject
            if (tracked?.strOrNull("was_pinned") != null && "parcel" !in c.body && "shelf" !in c.body) {
                c.body["pinned"]?.takeIf { it != n["pinned"] }?.let { m = m + ("parcel" to JsonObject(tracked + ("was_pinned" to JsonNull))) }
            }
            // Let go, it's pinned or not as before.
            if (c.body["parcel"] == JsonNull && "pinned" !in c.body && JsonObject(m).strOrNull("shelf") == "notes") {
                tracked?.get("was_pinned")?.takeIf { it != JsonNull }?.let { m = m + ("pinned" to it) }
            }
            // Back on the wall while its parcel is on its way, it's pinned again.
            if (tracked?.strOrNull("was_pinned") != null && n.strOrNull("shelf") != "notes" && c.body.strOrNull("shelf") == "notes" && "pinned" !in c.body) {
                m = m + ("pinned" to JsonPrimitive(true))
            }
            JsonObject(m)
        }
    }

    /** Whether a change rewrites a note's words, as the server reads it: a tick doesn't. */
    private fun rewrites(n: JsonObject, body: JsonObject): Boolean {
        fun lines(o: JsonObject?) = (o?.get("items") as? kotlinx.serialization.json.JsonArray)?.map { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.content }
        return listOf("title", "body").any { body.containsKey(it) && body[it] != n[it] } ||
            (body.containsKey("items") && lines(body) != lines(n))
    }

    /** What a refused change was about, in a few words. */
    fun label(n: Note): String = n.title.ifBlank { n.body.ifBlank { n.items.firstOrNull()?.text.orEmpty() } }
        .lineSequence().firstOrNull().orEmpty().take(40).ifBlank { "A note" }
}

/**
 * The notes on the phone itself: a copy of all of the server's, and the
 * changes made here since. Notes are read from the two together and every
 * change is kept here first, so the Notes tab works the same with the
 * server away; [sync] sends the changes in the order they were made and
 * takes a new copy. A change sends only the fields it touched, so what
 * changed on the server meanwhile stays unless it's the same field; a title
 * or text changed on both is kept twice, and a list is merged, by the server.
 *
 * A note made here keeps its stand-in id for as long as the app is open,
 * and after while the server's id for it is remembered: a note open in the
 * editor doesn't change under it when it's sent.
 *
 * Event links are kept as the calendar's keys; one made offline to an event
 * also made offline is sent with the server's id for it, through [eventId].
 *
 * Used from one thread, the store's.
 */
class OfflineNotes(
    private val server: NotesServer,
    private val files: NotesFiles,
    /** An event's id as the server knows it, if it was made offline. */
    private val eventId: (Long) -> Long = { it },
    /** Whether the calendar still has changes to send, among them maybe an event a note links to. */
    private val eventsWaiting: () -> Boolean = { false },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val describe: (Throwable) -> String = ::describeProblem,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var copy: NotesCopy? = null
    private var changes: List<NoteChange> = emptyList()
    private var named: Map<Long, Long> = emptyMap()
    var refused: List<String> = emptyList()
        private set

    private var loaded = false
    private val loading = Mutex()
    private val syncing = Mutex()
    private var epoch = 0

    private suspend fun load() = loading.withLock {
        if (loaded) return@withLock
        val e = epoch
        val kept = files.copy()
        val waiting = files.changes()
        still(e)
        copy = kept
        changes = waiting?.list.orEmpty()
        named = waiting?.named.orEmpty() + named
        refused = waiting?.refused.orEmpty()
        loaded = true
    }

    private fun still(e: Int) { if (e != epoch) throw SignedOut() }

    /** Forgets what it has in memory, as when the app locks. */
    fun close() {
        epoch++
        loaded = false
        copy = null
        changes = emptyList()
        refused = emptyList()
    }

    /** How many changes made here the server doesn't have yet. */
    val waiting: Int get() = changes.count { !it.sent }

    /** When the copy came from the server (epoch ms), if there is one. */
    val savedAt: Long? get() = copy?.savedAt

    suspend fun refusedRead(count: Int) {
        if (!loaded) return
        refused = refused.drop(count)
        runCatching { keepChanges() }
    }

    private fun real(id: Long) = named[id] ?: id

    /** The id the app knows [real] by: a stand-in it still holds, or the server's. */
    fun shown(real: Long): Long = named.entries.firstOrNull { it.value == real }?.key ?: real

    /** Every note, the bin's too, with the changes made here; null until there is a copy or a change. */
    suspend fun notes(): List<Note>? {
        load()
        if (copy == null && changes.isEmpty()) return null
        val all = changes.fold(copy?.notes.orEmpty(), NotesJson::with)
        val z = zone()
        val stands = named.entries.associate { (stand, real) -> real to stand }
        return all.map { o -> o.long("id").let { NotesJson.note(o, z, stands[it] ?: it) } }
    }

    private suspend fun add(op: NoteChange.Op, id: Long, label: String, body: JsonObject = JsonObject(emptyMap())) {
        load()
        val change = NoteChange(UUID.randomUUID().toString(), op, real(id), body, label, now())
        changes = changes + change
        try {
            keepChanges()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            changes = changes.filter { it.key != change.key }
            throw IllegalStateException("${ThisDevice.replaceFirstChar { it.uppercase() }} couldn't keep that change. Check it has free space, then try again.")
        }
    }

    private suspend fun keepChanges() = files.keepChanges(NoteChanges(changes, named, refused))

    /** Keeps [n], made here under its stand-in id. */
    suspend fun create(n: Note) {
        check(n)
        add(NoteChange.Op.Create, n.id, NotesJson.label(n), NotesJson.body(n))
    }

    suspend fun change(was: Note, now: Note, base: Note = was) {
        check(now)
        val patch = NotesJson.patch(was, now, base)
        if (patch.isNotEmpty()) add(NoteChange.Op.Change, now.id, NotesJson.label(now), patch)
    }

    suspend fun delete(n: Note) = add(NoteChange.Op.Delete, n.id, NotesJson.label(n))

    /** The server's limits, told while the words are still at hand rather than at the next sync. */
    private fun check(n: Note) {
        fun long(s: String, max: Int) = s.codePointCount(0, s.length) > max
        val why = when {
            long(n.title, 1_000) -> "The title is too long: up to 1000 characters."
            long(n.body, 20_000) -> "The note is too long: up to 20000 characters."
            n.items.size > 1_000 -> "That list is too long: up to 1000 lines."
            n.items.any { long(it.text, 1_000) } -> "A line is too long: up to 1000 characters."
            n.events.distinct().size > 100 -> "That's too many links: up to 100."
            else -> return
        }
        throw IllegalStateException(why)
    }

    /** Sends the changes waiting here, then takes a new copy. */
    suspend fun sync() {
        load()
        syncing.withLock { heldBack = false; sendAll(); fetch() }
    }

    /** Not to be cut short: an answer dropped would only have its change sent again. */
    private suspend fun sendAll() = withContext(NonCancellable) {
        val e = epoch
        while (true) {
            still(e)
            val c = changes.firstOrNull { !it.sent } ?: break
            // Linked to an event made here that the server doesn't have yet: it waits for the
            // calendar, the changes after it too, to keep their order. The calendar done, a
            // link to an event it never sent can't be kept.
            if (unsettled(c.body) && eventsWaiting()) { heldBack = true; break }
            val id = try {
                send(c)
            } catch (x: ServerError) {
                still(e)
                if (x.code !in Refusals) throw x
                // Deleted there already: that's what was asked.
                if (x.code == "note_not_found" && c.op == NoteChange.Op.Delete) c.id
                else { refuse(c, x); continue }
            }
            still(e)
            if (id != c.id) named = (named + (c.id to id)).entries.toList().takeLast(NamesKept).associate { it.key to it.value }
            changes = changes.map { (if (it.key == c.key) it.copy(sent = true) else it).let { k -> if (id != c.id) k.naming(c.id, id) else k } }
            runCatching { keepChanges() }
        }
    }

    /** Whether the last sync left changes waiting for the calendar to send an event they link to. */
    var heldBack = false
        private set

    private fun serverEvents(body: JsonObject): List<Long>? =
        (body["events"] as? JsonArray)?.map { eventId((it as JsonPrimitive).content.toLong()) }

    private fun unsettled(body: JsonObject) = serverEvents(body).orEmpty().any { it < 0 }

    /** With the server's ids for events made offline; one the server never had is left out. */
    private fun linked(body: JsonObject): JsonObject {
        val events = serverEvents(body) ?: return body
        return JsonObject(body + ("events" to JsonArray(events.filter { it >= 0 }.map(::JsonPrimitive))))
    }

    private suspend fun send(c: NoteChange): Long {
        when (c.op) {
            NoteChange.Op.Create -> return server.create(c.key, linked(c.body))
            NoteChange.Op.Change -> try {
                server.change(c.id, linked(c.body))
            } catch (x: ServerError) {
                // A server from before it could tell what changed meanwhile: it takes the change alone.
                if ("was" !in c.body || x.code != "invalid_note" || x.detail?.contains("unknown field `was`") != true) throw x
                server.change(c.id, linked(JsonObject(c.body - "was")))
            }
            NoteChange.Op.Delete -> server.delete(c.id)
        }
        return c.id
    }

    /** The server won't have [c]: it's dropped, with what was done to a note it would have made. */
    private suspend fun refuse(c: NoteChange, why: ServerError) {
        val gone = if (c.op == NoteChange.Op.Create && c.id < 0) setOf(c.id) else emptySet()
        changes = changes.filter { it.key != c.key && it.id !in gone }
        refused = refused + "“${c.label}”: ${describe(why)}"
        runCatching { keepChanges() }
    }

    private suspend fun fetch() {
        val e = epoch
        val sent = changes.filter { it.sent }.map { it.key }.toSet()
        val got = server.notes()
        still(e)
        val new = NotesCopy(got, now())
        copy = new
        changes = changes.filter { it.key !in sent }
        // The copy first: until it's written, the changes that led to it are still needed.
        val written = runCatching { files.keepCopy(new) }.isSuccess
        still(e)
        if (written && sent.isNotEmpty()) runCatching { keepChanges() }
    }

    companion object {
        private const val NamesKept = 200
        /** Answers that would be the same however often a change is sent. */
        private val Refusals = setOf("invalid_note", "note_not_found")
    }
}

/** The copy and the changes, sealed each under its own key from the master key (see [Seal]). */
object OfflineNotesSeal {
    val copy = Seal("nuo notes copy v1")
    val changes = Seal("nuo notes changes v1")
}

/** The notes on the server; [call] reaches it, unlocking it first if it has to. */
abstract class ServerNotesBackend : NotesServer {
    protected abstract suspend fun <T> call(block: suspend (DeviceApi) -> T): T

    override suspend fun notes() = call { it.notes() }
    override suspend fun create(key: String, body: JsonObject) = call { it.createNote(NotesJson.sent(body), key) }
    override suspend fun change(id: Long, patch: JsonObject) = call { it.changeNote(id, NotesJson.sent(patch)) }
    override suspend fun delete(id: Long) = call { it.deleteNote(id) }
}

/** Parcels looked up by the server. */
abstract class ServerParcels : com.alayshoo.nuo.ui.parcels.ParcelLookup {
    protected abstract suspend fun <T> call(block: suspend (DeviceApi) -> T): T

    override suspend fun find(text: String) = call { it.findParcel(text) }
    override suspend fun look(p: Parcel) = call { it.lookAtParcel(NotesJson.asked(NotesJson.parcel(p))) }.let(NotesJson::parcel)
}

/** A demo's parcels: any number is CTT's, and arrives in five days. */
object DemoParcelLookup : com.alayshoo.nuo.ui.parcels.ParcelLookup {
    override suspend fun find(text: String) = com.alayshoo.nuo.ui.parcels.FoundParcel(
        com.alayshoo.nuo.ui.parcels.plainNumber(text) ?: throw ServerError(422, "invalid_parcel", "There's no tracking number in that."), "ctt", "CTT", null,
    )

    override suspend fun look(p: Parcel) = java.time.LocalDate.now().let { today ->
        p.copy(
            carrier = "ctt", carrierName = "CTT", stage = "in_transit", expected = today.plusDays(5), checkedAt = 1,
            events = listOf(ParcelEvent(today.atTime(9, 24).toString(), "Left the sorting centre", "Madrid")),
        )
    }
}

/** Notes in memory, for a demo and for tests, as the server would keep them. */
class MemoryNotesServer(seed: List<Note> = emptyList(), private val now: () -> Long = System::currentTimeMillis) : NotesServer {
    private val all = seed.map { n ->
        val at = n.edited.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        JsonObject(NotesJson.body(n) + mapOf("id" to JsonPrimitive(n.id), "updated_at" to JsonPrimitive(at), "created_at" to JsonPrimitive(at), "by_nuo" to JsonPrimitive(n.byNuo)))
    }.toMutableList()
    private val keys = HashMap<String, Long>()
    private var next = (seed.maxOfOrNull { it.id } ?: 0L) + 1

    /** Set to make every call fail as if the server were away. */
    var away = false

    private fun reach() { if (away) throw Unreachable(java.io.IOException("away")) }

    override suspend fun notes(): List<JsonObject> { reach(); return all.sortedByDescending { it.long("updated_at") } }

    override suspend fun create(key: String, body: JsonObject): Long {
        reach()
        keys[key]?.let { return it }
        val id = next++
        val at = now()
        all += JsonObject(body + mapOf("id" to JsonPrimitive(id), "updated_at" to JsonPrimitive(at), "created_at" to JsonPrimitive(at), "by_nuo" to JsonPrimitive(false)))
        keys[key] = id
        return id
    }

    override suspend fun change(id: Long, patch: JsonObject) {
        reach()
        val i = all.indexOfFirst { it.long("id") == id }.takeIf { it >= 0 } ?: throw ServerError(404, "note_not_found", null)
        all[i] = NotesJson.with(listOf(all[i]), NoteChange("", NoteChange.Op.Change, id, patch, "", now())).single()
    }

    override suspend fun delete(id: Long) {
        reach()
        if (!all.removeAll { it.long("id") == id }) throw ServerError(404, "note_not_found", null)
    }
}

/** Files kept in memory, for a demo and for tests. */
class MemoryNotesFiles : NotesFiles {
    var copy: NotesCopy? = null
    var changes: NoteChanges? = null
    override suspend fun copy() = copy
    override suspend fun changes() = changes
    override suspend fun keepCopy(copy: NotesCopy) { this.copy = copy }
    override suspend fun keepChanges(changes: NoteChanges) { this.changes = changes }
}

