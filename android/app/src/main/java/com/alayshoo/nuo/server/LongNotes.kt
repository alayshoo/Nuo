package com.alayshoo.nuo.server

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A file a long note shows: [name] is its path from the note, as the Markdown links to it, and [hash] its SHA-256. */
data class NoteFile(val name: String, val hash: String)

/**
 * A long note: Markdown, in a [folder] (`Work/Ideas`, or empty). [key] is
 * this device's own name for it, which stays the same once it's synced.
 */
data class LongNote(
    val key: String,
    val name: String,
    val folder: String = "",
    val body: String = "",
    val files: List<NoteFile> = emptyList(),
    val trashed: Boolean = false,
    /** When its name or text last changed (epoch ms). */
    val edited: Long = 0,
) {
    val title: String get() = name.ifBlank { "Untitled" }

    companion object {
        const val MaxName = 200
        const val MaxFolder = 500
        const val MaxBody = 1_000_000
        const val MaxFiles = 500
        const val MaxFileBytes = 20 * 1024 * 1024
        const val BinDays = 30

        fun newKey(): String = UUID.randomUUID().toString()

        /** A name on one line, as the server keeps it. */
        fun tidyName(s: String): String =
            s.map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') ' ' else it }.joinToString("").trim().let { it.substring(0, it.offsetByCodePoints(0, minOf(MaxName, it.codePointCount(0, it.length)))) }.trim()

        /** A folder as typed, made one the server takes: names with / between them. */
        fun tidyFolder(s: String): String = s.split('/', '\\').map { p -> p.filterNot { it.isISOControl() || it == ':' }.trim() }
            .filterNot { it.isEmpty() || it == "." || it == ".." }.joinToString("/").take(MaxFolder).trimEnd('/', ' ')
    }
}

/**
 * A long note as this device has it: [base] as the server last sent it, and
 * [mine] with what changed here since, if anything did.
 */
internal data class KeptNote(
    val key: String,
    /** The server's id, once it has it. */
    val id: Long? = null,
    val rev: Long = 0,
    val base: LongNote? = null,
    val mine: LongNote? = null,
    /** Deleted for good here, which the server doesn't know yet. */
    val gone: Boolean = false,
    /** What it's made with on the server, so that one sent twice is made once. */
    val sendKey: String = UUID.randomUUID().toString(),
    /** What making it there was first tried with. Tried again it's sent just so, and what changed since goes after. */
    val tried: LongNote? = null,
    /** The server wouldn't take [mine]: not sent again until it changes. */
    val refused: Boolean = false,
) {
    val shown: LongNote? get() = if (gone) null else mine ?: base
    val waiting: Boolean get() = (gone || mine != null) && !refused
    val files: List<NoteFile> get() = base?.files.orEmpty() + mine?.files.orEmpty() + tried?.files.orEmpty()

    fun json(): JsonObject = buildJsonObject {
        put("key", key); put("id", id); put("rev", rev); put("gone", gone); put("send_key", sendKey); put("refused", refused)
        put("base", base?.let(LongNotesJson::body) ?: JsonNull); put("mine", mine?.let(LongNotesJson::body) ?: JsonNull); put("tried", tried?.let(LongNotesJson::body) ?: JsonNull)
    }

    companion object {
        fun parse(o: JsonObject): KeptNote {
            val key = o.str("key")
            fun note(k: String) = (o[k] as? JsonObject)?.let { LongNotesJson.note(it, key) }
            return KeptNote(key, o.longOrNull("id"), o.long("rev"), note("base"), note("mine"), o.bool("gone"), o.str("send_key"), note("tried"), o.bool("refused"))
        }
    }
}

/** Long notes as the server writes them. */
internal object LongNotesJson {
    fun files(f: List<NoteFile>) = JsonArray(f.map { buildJsonObject { put("name", it.name); put("hash", it.hash) } })

    fun body(n: LongNote): JsonObject = buildJsonObject {
        put("name", n.name); put("folder", n.folder); put("body", n.body); put("files", files(n.files)); put("trashed", n.trashed); put("updated_at", n.edited)
    }

    fun note(o: JsonObject, key: String) = LongNote(
        key, o.str("name"), o.str("folder"), o.str("body"),
        (o["files"] as? JsonArray).orEmpty().map { it.jsonObject }.map { NoteFile(it.str("name"), it.str("hash")) },
        o.bool("trashed"), o.longOrNull("updated_at") ?: 0,
    )

    /** What to make it with. */
    fun sent(n: LongNote) = JsonObject(body(n) - "updated_at")

    /** What changed from [was] to [now], with what the text was made from, so the server can tell when another device changed it meanwhile. */
    fun patch(was: LongNote, now: LongNote): JsonObject = buildJsonObject {
        if (now.name != was.name) put("name", now.name)
        if (now.folder != was.folder) put("folder", now.folder)
        if (now.files != was.files) put("files", files(now.files))
        if (now.trashed != was.trashed) put("trashed", now.trashed)
        if (now.body != was.body) { put("body", now.body); put("was", sha256(was.body.toByteArray())) }
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Where long notes are kept on this device, sealed. What can't be written throws. */
interface LongNotesFiles {
    /** The server's epoch and how far this device has read. */
    suspend fun place(): JsonObject?
    suspend fun keepPlace(place: JsonObject)
    suspend fun notes(): List<JsonObject>
    suspend fun keep(key: String, note: JsonObject)
    suspend fun drop(key: String)
    suspend fun file(hash: String): ByteArray?
    suspend fun keepFile(hash: String, bytes: ByteArray)
    /** Deletes the kept files that aren't among [hashes]. */
    suspend fun dropFilesBut(hashes: Set<String>)
}

/** The long notes on the server. */
interface LongNotesServer {
    /** What changed after [rev] of the vault [epoch]: see server/src/documents.rs. */
    suspend fun changes(epoch: String?, rev: Long): JsonObject
    suspend fun create(key: String, body: JsonObject): JsonObject
    suspend fun change(id: Long, patch: JsonObject): JsonObject
    suspend fun delete(id: Long)
    suspend fun putFile(hash: String, bytes: ByteArray)
    suspend fun file(hash: String): ByteArray
}

abstract class ServerLongNotes : LongNotesServer {
    protected abstract suspend fun <T> call(block: suspend (DeviceApi) -> T): T

    override suspend fun changes(epoch: String?, rev: Long) = call { it.longNotes(epoch, rev) }
    override suspend fun create(key: String, body: JsonObject) = call { it.createLongNote(body, key) }
    override suspend fun change(id: Long, patch: JsonObject) = call { it.changeLongNote(id, patch) }
    override suspend fun delete(id: Long) = call { it.deleteLongNote(id) }
    override suspend fun putFile(hash: String, bytes: ByteArray) = call { it.putNoteFile(hash, bytes) }
    override suspend fun file(hash: String) = call { it.noteFile(hash) }
}

/**
 * The long notes on this device: each as the server last sent it, with what
 * changed here since. A change is kept here first, so they work the same with
 * the server away. [sync] sends what changed, however many edits it took, and
 * then fetches only what changed on the server.
 *
 * Text is never lost to another change of the same note: where two meet, on
 * the server or here, one takes the note and the other becomes a note of its
 * own beside it.
 *
 * Used from one thread, the store's.
 */
class OfflineLongNotes(
    private val server: LongNotesServer,
    private val files: LongNotesFiles,
    private val describe: (Throwable) -> String = ::describeProblem,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val kept = LinkedHashMap<String, KeptNote>()
    private var epoch: String? = null
    private var rev = 0L
    /** Why the server wouldn't take a change, until it's been read. */
    var refused: List<String> = emptyList()
        private set
    var savedAt: Long? = null
        private set

    private var loaded = false
    private val loading = Mutex()
    private val syncing = Mutex()
    private var signedOut = 0

    private fun still(s: Int) { if (s != signedOut) throw SignedOut() }

    private suspend fun load() = loading.withLock {
        if (loaded) return@withLock
        val s = signedOut
        val notes = files.notes().mapNotNull { runCatching { KeptNote.parse(it) }.getOrNull() }
        val place = files.place()
        still(s)
        kept.clear()
        notes.forEach { kept[it.key] = it }
        epoch = place?.strOrNull("epoch")
        rev = place?.longOrNull("rev") ?: 0
        savedAt = place?.longOrNull("saved_at")
        loaded = true
        runCatching { files.dropFilesBut(notes.flatMap { it.files }.map { it.hash }.toSet()) }
    }

    /** Forgets what it has in memory, as when the app locks. */
    fun close() {
        signedOut++
        loaded = false
        kept.clear()
        epoch = null; rev = 0; savedAt = null
        refused = emptyList()
    }

    val waiting: Int get() = kept.values.count { it.waiting }

    fun refusedRead() { refused = emptyList() }

    /** Every long note, the bin's too; null until there is one or the server said there's none. */
    suspend fun notes(): List<LongNote>? {
        load()
        if (epoch == null && kept.isEmpty()) return null
        return kept.values.mapNotNull { it.shown }
    }

    private suspend fun put(k: KeptNote) {
        val before = kept[k.key]
        kept[k.key] = k
        try {
            files.keep(k.key, k.json())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignedOut) {
            throw e
        } catch (e: Exception) {
            if (kept[k.key] === k) { if (before == null) kept.remove(k.key) else kept[k.key] = before }
            throw IllegalStateException("${ThisDevice.replaceFirstChar { it.uppercase() }} couldn't keep that change. Check it has free space, then try again.")
        }
    }

    private suspend fun drop(key: String) { kept.remove(key); files.drop(key) }

    /**
     * Keeps [n], changed from [from], the note as whoever changed it had it:
     * only what differs between the two changes. A text changed here
     * meanwhile, as by a sync the page hadn't shown, is kept beside it.
     */
    suspend fun save(n: LongNote, from: LongNote?) {
        load()
        check(n)
        val k = kept[n.key]
        val at = k?.shown
        if (k == null || at == null) {
            put(KeptNote(n.key, mine = n.copy(edited = now())))
            return
        }
        val was = from ?: at
        if (n.body != was.body && at.body != was.body && at.body != n.body) putBeside(at)
        val next = at.copy(
            name = if (n.name != was.name) n.name else at.name,
            folder = if (n.folder != was.folder) n.folder else at.folder,
            body = if (n.body != was.body) n.body else at.body,
            files = if (n.files != was.files) n.files else at.files,
            trashed = if (n.trashed != was.trashed) n.trashed else at.trashed,
        )
        if (next == at) return
        val edited = if (next.name != at.name || next.body != at.body) now() else at.edited
        put(k.copy(mine = differs(next.copy(edited = edited), k.base), refused = false))
    }

    private suspend fun putBeside(n: LongNote) {
        val key = LongNote.newKey()
        put(KeptNote(key, mine = n.copy(key = key, name = LongNote.tidyName(n.name.take(LongNote.MaxName - Other.length) + Other), edited = now())))
    }

    /** [n], if it isn't what the server has. */
    private fun differs(n: LongNote, base: LongNote?) = n.takeIf { base == null || it.copy(edited = base.edited) != base }

    private fun check(n: LongNote) {
        fun long(s: String, max: Int) = s.length > max && s.codePointCount(0, s.length) > max
        val why = when {
            long(n.name, LongNote.MaxName) -> "The name is too long: up to ${LongNote.MaxName} characters."
            long(n.folder, LongNote.MaxFolder) -> "The folder's name is too long: up to ${LongNote.MaxFolder} characters."
            long(n.body, LongNote.MaxBody) -> "The note is too long: up to a million characters."
            n.files.size > LongNote.MaxFiles -> "That's too many files in one note: up to ${LongNote.MaxFiles}."
            else -> return
        }
        throw IllegalStateException(why)
    }

    /** Deletes a note for good. */
    suspend fun delete(key: String) {
        load()
        val k = kept[key] ?: return
        if (k.id == null) drop(key) else put(k.copy(gone = true, mine = null, refused = false))
    }

    /** Keeps a file for a note to show: its hash. It goes to the server with the note. */
    suspend fun addFile(bytes: ByteArray): String {
        load()
        if (bytes.isEmpty() || bytes.size > LongNote.MaxFileBytes) throw IllegalStateException("That file is too large: up to ${LongNote.MaxFileBytes / (1024 * 1024)} MB.")
        return sha256(bytes).also { files.keepFile(it, bytes) }
    }

    /** A note's file: this device's own, or fetched and kept. */
    suspend fun file(hash: String): ByteArray {
        files.file(hash)?.let { return it }
        val got = server.file(hash)
        // The server's word isn't enough for what's opened as a picture and kept under this name.
        if (sha256(got) != hash) throw Unreachable(IOException("that file came damaged"))
        runCatching { files.keepFile(hash, got) }
        return got
    }

    /** Takes what changed on the server, then sends what changed here, and takes what came of that. */
    suspend fun sync() {
        load()
        syncing.withLock {
            // First, as it also tells whether it's the same vault, still with what's changed here in it.
            fetch()
            if (waiting > 0) { sendAll(); fetch() }
        }
    }

    /** Not to be cut short: an answer dropped would only have its change sent again. */
    private suspend fun sendAll() = withContext(NonCancellable) {
        val s = signedOut
        for (key in kept.values.filter { it.waiting }.map { it.key }) {
            // Twice at most again: once for a file the server lacks, once for a note deleted there.
            for (attempt in 0..3) {
                val k = kept[key]?.takeIf { it.waiting } ?: break
                if (send(k, s)) break
            }
        }
    }

    /** False if there's more to do before it's sent. */
    private suspend fun send(k: KeptNote, s: Int): Boolean {
        try {
            if (k.gone) {
                try { server.delete(k.id!!) } catch (e: ServerError) { if (e.code != "document_not_found") throw e }
                still(s)
                drop(k.key)
                return true
            }
            // To be made there, it's made as it was first tried: the answer to that may have been lost.
            val sent = if (k.id == null) k.tried ?: k.mine!! else k.mine!!
            if (k.id == null && k.tried == null) put(k.copy(tried = sent))
            still(s)
            val there = k.base?.files.orEmpty().map { it.hash }.toSet()
            for (hash in sent.files.map { it.hash }.distinct()) if (hash !in there) {
                files.file(hash)?.let { server.putFile(hash, it) }
                still(s)
            }
            val answer = if (k.id == null) server.create(k.sendKey, LongNotesJson.sent(sent)) else server.change(k.id, LongNotesJson.patch(k.base!!, sent))
            still(s)
            val made = LongNotesJson.note(answer, k.key)
            // With what was changed here while it was on its way.
            val now = kept[k.key] ?: return true
            // Made earlier and changed there since: what's here still starts from what it was made with, and the next fetch brings the rest.
            val known = k.id != null || made.copy(edited = sent.edited) == sent
            val base = if (known) made else sent
            val mine = now.mine?.let { differs(onto(it, sent, base), base) }
            put(now.copy(id = answer.long("id"), rev = if (known) answer.long("rev") else 0, base = base, mine = mine, tried = null))
            // Changed since it was first tried: that goes now.
            return k.id != null || mine == null
        } catch (e: ServerError) {
            still(s)
            when (e.code) {
                // Deleted there while it was changed here: the change wins, as a new note.
                "document_not_found" -> put((kept[k.key] ?: return true).copy(id = null, rev = 0, base = null, sendKey = LongNote.newKey()))
                "document_file_missing" -> {
                    val hash = e.detail.orEmpty()
                    val own = files.file(hash)
                    val now = kept[k.key] ?: return true
                    if (own != null) server.putFile(hash, own)
                    // Neither has it: the note goes without it.
                    else {
                        fun LongNote.without() = copy(files = files.filter { it.hash != hash })
                        put(now.copy(mine = now.mine?.without(), tried = now.tried?.without()))
                    }
                }
                "invalid_document" -> {
                    val now = kept[k.key] ?: return true
                    // It stays here, as it is: only a change to it sends it again.
                    put(now.copy(refused = true, tried = null))
                    refused = refused + "“${now.shown?.title}”: ${describe(e)}"
                    return true
                }
                else -> throw e
            }
            return false
        }
    }

    /** [now], changed here from [sent] while that was being sent, on top of [base], what it made of it. */
    private fun onto(now: LongNote, sent: LongNote, base: LongNote) = base.copy(
        name = if (now.name != sent.name) now.name else base.name,
        folder = if (now.folder != sent.folder) now.folder else base.folder,
        body = if (now.body != sent.body) now.body else base.body,
        files = if (now.files != sent.files) now.files else base.files,
        trashed = if (now.trashed != sent.trashed) now.trashed else base.trashed,
        edited = if (now.body != sent.body || now.name != sent.name) now.edited else base.edited,
    )

    private suspend fun fetch() {
        val s = signedOut
        var fresh = false
        val seen = HashSet<Long>()
        while (true) {
            val r = server.changes(epoch, rev)
            still(s)
            val from = r.str("epoch")
            if (r.bool("fresh")) {
                fresh = true
                // Another vault, as on a server set up again: its ids aren't the ones known here.
                val had = epoch
                if (had != null && had != from) {
                    kept.values.toList().forEach { if (it.id != null) again(it, had) }
                    epoch = from; rev = 0
                    files.keepPlace(place())
                    sendAll()
                    still(s)
                    continue
                }
            }
            for (d in (r["documents"] as JsonArray).map { it.jsonObject }) {
                val id = d.long("id")
                val at = d.long("rev")
                seen += id
                val made = d.strOrNull("key")
                // One the server lost, made there again by another device: the same note, though its id is new.
                val k = kept.values.firstOrNull { it.id == id }
                    ?: made?.let { m -> kept.values.firstOrNull { it.sendKey == m || it.id != null && againKey(from, it.id) == m } }
                        ?.let { n ->
                            // Made by this device, which never heard: what's here starts from what it was made with.
                            val had = n.base ?: n.tried ?: n.mine
                            n.copy(id = id, rev = 0, base = had, mine = n.mine?.let { differs(it, had) }, tried = null).also { put(it) }
                        }
                val key = k?.key ?: LongNote.newKey()
                val base = LongNotesJson.note(d, key)
                when {
                    k == null -> put(KeptNote(key, id, at, base))
                    // Changed here since: it goes as the change is sent, which says what it was made from.
                    k.gone || k.mine != null || k.rev == at -> {}
                    // The server went back in time, as restored from a backup: what's here is the later one.
                    k.rev > at -> put(k.copy(rev = at, base = base, mine = differs(k.base!!, base)))
                    else -> put(k.copy(rev = at, base = base))
                }
            }
            for (id in (r["gone"] as JsonArray).map { (it as JsonPrimitive).content.toLong() }) {
                val k = kept.values.firstOrNull { it.id == id } ?: continue
                if (k.mine == null) drop(k.key) else put(k.copy(id = null, rev = 0, base = null, sendKey = LongNote.newKey()))
            }
            still(s)
            epoch = from
            rev = r.long("rev")
            savedAt = now()
            val more = r.bool("more")
            // Everything was sent, and these neither came nor were said to be deleted: the server lost them.
            val lost = if (fresh && !more) kept.values.filter { it.id != null && it.id !in seen } else emptyList()
            lost.forEach { again(it, from) }
            files.keepPlace(place())
            if (!more) return
        }
    }

    /** A note the server no longer has, to be made there again: once, though every device has it. */
    private suspend fun again(k: KeptNote, epoch: String) {
        val n = k.shown
        if (n == null) drop(k.key)
        // Made as the server last had it, as another device would: what changed here since goes after, as a change.
        else put(k.copy(id = null, rev = 0, base = null, mine = n, tried = k.base, sendKey = againKey(epoch, k.id!!)))
    }

    private fun againKey(epoch: String, id: Long) = "again-${epoch.take(16)}-$id"

    private fun place() = buildJsonObject { put("epoch", epoch); put("rev", rev); put("saved_at", savedAt) }

    private companion object {
        const val Other = " (other version)"
    }
}

/** The long notes sealed on the disk, each and every file of theirs on its own: a change writes only what it changes. */
class SealedLongNotes(
    private val dir: File,
    private val on: (File) -> SealedFile,
    /** Runs what it's given off the main thread, one at a time, with the key, which it then puts away. */
    private val withKey: suspend (use: (ByteArray) -> Any?) -> Any?,
) : LongNotesFiles {
    private val notes = File(dir, "notes")
    private val files = File(dir, "files")
    private val place get() = File(dir, "place.sealed")

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> key(use: (ByteArray) -> T): T = withKey(use) as T

    private fun open(f: File, seal: Seal, k: ByteArray): ByteArray? = on(f).read()?.let { seal.open(k, it) }
    private fun json(f: File, k: ByteArray): JsonObject? = open(f, Notes, k)?.let { runCatching { Json.parseToJsonElement(it.decodeToString()).jsonObject }.getOrNull() }
    private fun write(f: File, seal: Seal, k: ByteArray, plain: ByteArray) {
        f.parentFile.mkdirs()
        on(f).write(seal.seal(k, plain))
    }

    override suspend fun place() = key { json(place, it) }
    override suspend fun keepPlace(place: JsonObject) = key { write(this.place, Notes, it, place.toString().toByteArray()) }
    override suspend fun notes() = key { k ->
        val all = sealed(notes).map { it to json(it, k) }
        // One that can't be made out is fetched again, with the rest, from the start.
        if (all.any { it.second == null }) on(place).clear()
        all.mapNotNull { it.second }
    }
    override suspend fun keep(key: String, note: JsonObject) = key { write(File(notes, "$key.sealed"), Notes, it, note.toString().toByteArray()) }
    override suspend fun drop(key: String) = key { on(File(notes, "$key.sealed")).clear() }
    override suspend fun file(hash: String) = key { open(named(hash, it), Files, it)?.takeIf { b -> sha256(b) == hash } }
    override suspend fun keepFile(hash: String, bytes: ByteArray) = key { k -> named(hash, k).let { if (!it.exists()) write(it, Files, k, bytes) } }
    override suspend fun dropFilesBut(hashes: Set<String>) = key { k ->
        val keep = hashes.map { named(it, k).name }.toSet()
        sealed(files).forEach { if (it.name !in keep) on(it).clear() }
    }

    private fun sealed(d: File) = d.listFiles { f -> f.name.endsWith(".sealed") }.orEmpty().toList()

    /** Under a keyed name: its plain hash would tell anyone with the same picture that it's here. */
    private fun named(hash: String, k: ByteArray): File {
        val name = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal("nuo long note file name v1 $hash".toByteArray()) }
        return File(files, name.joinToString("") { "%02x".format(it) } + ".sealed")
    }

    /** Deletes it all; no key needed. */
    fun clear() {
        val left = (sealed(notes) + sealed(files) + place).mapNotNull { runCatching { on(it).clear() }.exceptionOrNull() }
        dir.deleteRecursively()
        left.firstOrNull()?.let { throw it }
    }

    private companion object {
        val Notes = Seal("nuo long notes v1")
        val Files = Seal("nuo long note files v1")
    }
}

/** Long notes in memory, for a demo and for tests. */
class MemoryLongNotesFiles : LongNotesFiles {
    var place: JsonObject? = null
    val notes = LinkedHashMap<String, JsonObject>()
    val files = HashMap<String, ByteArray>()
    override suspend fun place() = place
    override suspend fun keepPlace(place: JsonObject) { this.place = place }
    override suspend fun notes() = notes.values.toList()
    override suspend fun keep(key: String, note: JsonObject) { notes[key] = note }
    override suspend fun drop(key: String) { notes.remove(key) }
    override suspend fun file(hash: String) = files[hash]
    override suspend fun keepFile(hash: String, bytes: ByteArray) { files[hash] = bytes }
    override suspend fun dropFilesBut(hashes: Set<String>) { files.keys.retainAll(hashes) }
}

/** The server's part, in memory and as it does it (server/src/documents.rs). */
class MemoryLongNotesServer(seed: List<LongNote> = emptyList(), private val now: () -> Long = System::currentTimeMillis) : LongNotesServer {
    class Doc(val id: Long, val key: String?, var note: LongNote, var rev: Long)

    var epoch = "epoch-one-0123456789"
    var rev = 0L
    val docs = LinkedHashMap<Long, Doc>()
    val gone = LinkedHashMap<Long, Long>()
    val files = HashMap<String, ByteArray>()
    private var next = 1L
    /** Goes on when the rest is put back in time, as the real one's clock does. */
    private var clock = 0L
    private fun nextRev(): Long { rev = maxOf(rev + 1, ++clock); return rev }
    /** Set to make every call fail as if the server were away. */
    var away = false
    /** Set to lose the answers of calls that change something, after the change is made. */
    var deaf = false

    init { seed.forEach { add(it, null) } }

    private fun add(n: LongNote, key: String?) = Doc(next++, key, n, nextRev()).also { docs[it.id] = it }
    private fun reach() { if (away) throw Unreachable(IOException("away")) }
    private fun heard() { if (deaf) throw Unreachable(IOException("lost")) }
    private fun json(d: Doc) = JsonObject(LongNotesJson.body(d.note) + mapOf("id" to JsonPrimitive(d.id), "rev" to JsonPrimitive(d.rev), "key" to JsonPrimitive(d.key)))
    private fun has(n: LongNote) { n.files.firstOrNull { it.hash !in files }?.let { throw ServerError(409, "document_file_missing", it.hash) } }

    override suspend fun changes(epoch: String?, rev: Long): JsonObject {
        reach()
        val fresh = epoch != this.epoch || rev > this.rev || rev <= 0
        val from = if (fresh) 0 else rev
        return buildJsonObject {
            put("epoch", this@MemoryLongNotesServer.epoch); put("rev", this@MemoryLongNotesServer.rev); put("fresh", fresh); put("more", false)
            put("documents", JsonArray(docs.values.filter { it.rev > from }.map(::json)))
            put("gone", JsonArray(gone.filterValues { it > from }.keys.map(::JsonPrimitive)))
        }
    }

    override suspend fun create(key: String, body: JsonObject): JsonObject {
        reach()
        val d = docs.values.firstOrNull { it.key == key } ?: run {
            val n = LongNotesJson.note(body, "").copy(edited = now())
            has(n)
            add(n, key)
        }
        heard()
        return json(d)
    }

    override suspend fun change(id: Long, patch: JsonObject): JsonObject {
        reach()
        val d = docs[id] ?: throw ServerError(404, "document_not_found", null)
        val text = patch.strOrNull("body")
        if (text != null && text != d.note.body && patch.strOrNull("was") != sha256(d.note.body.toByteArray())) add(d.note.copy(name = d.note.name + " (other version)"), null)
        val n = LongNotesJson.note(JsonObject(LongNotesJson.body(d.note) + (patch - "was")), "")
        has(n)
        if (n != d.note) { d.note = n.copy(edited = if (n.body != d.note.body || n.name != d.note.name) now() else d.note.edited); d.rev = nextRev() }
        heard()
        return json(d)
    }

    override suspend fun delete(id: Long) {
        reach()
        docs.remove(id) ?: throw ServerError(404, "document_not_found", null)
        gone[id] = nextRev()
        heard()
    }

    override suspend fun putFile(hash: String, bytes: ByteArray) { reach(); files[hash] = bytes }
    override suspend fun file(hash: String): ByteArray { reach(); return files[hash] ?: throw ServerError(404, "file_not_found", null) }
}
