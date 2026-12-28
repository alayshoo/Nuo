package com.alayshoo.nuo.health

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.alayshoo.nuo.server.Seal
import java.io.File
import java.time.LocalDate
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A row the server should no longer have: read again and found gone from Health Connect. */
data class GoneRow(val kind: String, val key: String, val date: LocalDate)

/** One kind in the store: rows in the window, and how many of them the server has as they are now (or never will: too big). */
data class KindCount(val rows: Int, val sent: Int)

/**
 * What one read of Health Connect found, written all at once. [rows] replace any with the same kind
 * and key. For each of [cleared], rows of its kinds dated in its range that aren't among [keep] are
 * gone from Health Connect: removed here, and queued for the server to forget if it had them.
 * [meta] is the read's progress, saved with what it found.
 */
class StoreWrite(
    val rows: List<BackupRow> = emptyList(),
    val cleared: List<Cleared> = emptyList(),
    val keep: Set<Pair<String, String>> = emptySet(),
    val meta: Map<String, String?> = emptyMap(),
)

class Cleared(val kinds: Set<String>, val from: LocalDate, val to: LocalDate)

/**
 * Everything Nuo has read from Health Connect, kept on this phone: what the Health tab shows, and
 * what's still to go up to the server (a row's digest against the one the server last took).
 * Every read is written here the moment it comes in, so nothing read is ever read twice for want
 * of somewhere to put it. Also keeps the reads' own progress, beside what they found.
 */
interface HealthStore {
    fun write(w: StoreWrite)
    fun rows(from: LocalDate, to: LocalDate): List<BackupRow>
    fun isEmpty(): Boolean
    /** Rows the server doesn't have as they are, oldest first, up to [limit] rows or about [bytes] of data; never one too big for it. */
    fun unsent(limit: Int, bytes: Int): List<BackupRow>
    /** The server took these: unless a row changed since, it's backed up. */
    fun sent(rows: List<BackupRow>)
    /** Rows the server holds as these digests: any the store thought it had, but it doesn't, go up again. */
    fun serverHas(from: LocalDate, to: LocalDate, kinds: Map<String, Map<String, String>>)
    /** Rows brought down from the server: kept as backed up, unless this phone has its own, or found it gone. */
    /**
     * Rows brought down from the server. A cycle day dated before [mergeBefore] that this phone read
     * short (without the history permission) and hasn't sent gets what only the server knew; null
     * when the phone reads every day whole.
     */
    fun pulled(rows: List<BackupRow>, mergeBefore: LocalDate? = null)
    fun gone(limit: Int): List<GoneRow>
    fun forgotten(rows: List<GoneRow>)
    fun counts(from: LocalDate, to: LocalDate): Map<String, KindCount>
    /** Rows older than [before], which the Health tab no longer shows, once the server has them. */
    fun prune(before: LocalDate)
    fun meta(key: String): String?
}

/** Which thing in a store: a row or a row gone, by kind and key, or a read's progress, by its key alone. */
internal data class ItemId(val type: String, val kind: String, val key: String)

/** A store in memory: for the screenshots, demos and tests, and what [SealedHealthStore] works on while the app is open. */
class MemoryHealthStore : HealthStore {
    /** A row, and the digest the server last took it as. */
    private class Kept(val row: BackupRow, val sent: String?)
    private val rows = sortedMapOf<Pair<String, String>, Kept>(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
    private val gone = linkedMapOf<Pair<String, String>, GoneRow>()
    private val meta = mutableMapOf<String, String>()
    /** What changed since [changes] was last asked. */
    private val touched = linkedSetOf<ItemId>()

    private fun put(k: Pair<String, String>, v: Kept) { rows[k] = v; touched += ItemId(Row, k.first, k.second) }
    private fun putGone(k: Pair<String, String>, date: LocalDate) { gone[k] = GoneRow(k.first, k.second, date); touched += ItemId(Gone, k.first, k.second) }
    private fun dropGone(k: Pair<String, String>) { if (gone.remove(k) != null) touched += ItemId(Gone, k.first, k.second) }

    @Synchronized override fun write(w: StoreWrite) {
        w.rows.forEach { r ->
            val k = r.kind to r.key
            put(k, Kept(r, rows[k]?.sent))
            dropGone(k)
        }
        val written = w.rows.mapTo(HashSet()) { it.kind to it.key } + w.keep
        w.cleared.forEach { c ->
            rows.entries.filter { (k, v) -> k.first in c.kinds && k !in written && !v.row.date.isBefore(c.from) && !v.row.date.isAfter(c.to) }.map { it.key to it.value.row.date }.forEach { (k, date) ->
                rows.remove(k)
                touched += ItemId(Row, k.first, k.second)
                // Even if it was never sent: its first upload may be on its way.
                putGone(k, date)
            }
        }
        w.meta.forEach { (k, v) ->
            if (v == null) meta.remove(k) else meta[k] = v
            touched += ItemId(Meta, "", k)
        }
    }

    @Synchronized override fun rows(from: LocalDate, to: LocalDate) =
        rows.values.map { it.row }.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }.sortedBy { it.date }

    @Synchronized override fun isEmpty() = rows.isEmpty()

    @Synchronized override fun unsent(limit: Int, bytes: Int): List<BackupRow> {
        val out = mutableListOf<BackupRow>()
        var size = 0
        for (k in rows.values.sortedBy { it.row.date }) {
            if (k.sent == k.row.digest || !HealthBackup.fits(k.row)) continue
            if (out.isNotEmpty() && (out.size >= limit || size + k.row.size > bytes)) break
            out += k.row
            size += k.row.size
        }
        return out
    }

    @Synchronized override fun sent(rows: List<BackupRow>) {
        rows.forEach { r -> this.rows[r.kind to r.key]?.takeIf { it.row.digest == r.digest }?.let { put(r.kind to r.key, Kept(it.row, r.digest)) } }
    }

    @Synchronized override fun serverHas(from: LocalDate, to: LocalDate, kinds: Map<String, Map<String, String>>) {
        rows.entries.filter { (k, v) ->
            v.sent != null && !v.row.date.isBefore(from) && !v.row.date.isAfter(to) && kinds[k.first]?.get(k.second) != v.sent
        }.map { it.key to it.value.row }.forEach { (k, row) -> put(k, Kept(row, null)) }
    }

    @Synchronized override fun pulled(rows: List<BackupRow>, mergeBefore: LocalDate?) {
        val reach = mergeBefore ?: LocalDate.MIN
        rows.forEach { r ->
            val k = r.kind to r.key
            val mine = this.rows[k]
            if (mine == null && k !in gone) put(k, Kept(r, r.digest))
            // A cycle day this phone couldn't read whole and hasn't sent yet: what the server knows is added.
            else if (mine != null && mine.sent == null && r.kind == HealthBackup.Cycle && r.date.isBefore(reach)) {
                put(k, Kept(BackupRow(r.kind, r.key, r.date, HealthBackup.mergeCycle(mine.row.data, r.data)), null))
            }
        }
    }

    @Synchronized override fun gone(limit: Int) = gone.values.take(limit)

    @Synchronized override fun forgotten(rows: List<GoneRow>) { rows.forEach { dropGone(it.kind to it.key) } }

    @Synchronized override fun counts(from: LocalDate, to: LocalDate): Map<String, KindCount> =
        rows.values.filter { !it.row.date.isBefore(from) && !it.row.date.isAfter(to) }.groupBy { it.row.kind }
            .mapValues { (_, v) -> KindCount(v.size, v.count { it.sent == it.row.digest || !HealthBackup.fits(it.row) }) }

    // Only what the server has (or never will): an older day is out of Health Connect's reach, so the phone's copy is the last.
    @Synchronized override fun prune(before: LocalDate) {
        rows.entries.filter { (_, v) -> v.row.date.isBefore(before) && (v.sent == v.row.digest || !HealthBackup.fits(v.row)) }.map { it.key }.forEach { k ->
            rows.remove(k)
            touched += ItemId(Row, k.first, k.second)
        }
    }

    @Synchronized override fun meta(key: String) = meta[key]

    /** What changed since this was last asked, as it is now; null for what went. */
    @Synchronized internal fun changes(): Map<ItemId, JsonObject?> = touched.associateWith { id ->
        when (id.type) {
            Row -> rows[id.kind to id.key]?.let { k ->
                buildJsonObject { named(id); put("date", k.row.date.toString()); put("data", k.row.data); k.sent?.let { put("sent", it) } }
            }
            Gone -> gone[id.kind to id.key]?.let { buildJsonObject { named(id); put("date", it.date.toString()) } }
            else -> meta[id.key]?.let { buildJsonObject { named(id); put("value", it) } }
        }
    }.also { touched.clear() }

    private fun JsonObjectBuilder.named(id: ItemId) { put("type", id.type); put("kind", id.kind); put("key", id.key) }

    /** Takes back one of [changes]. */
    @Synchronized internal fun restore(o: JsonObject) {
        fun text(k: String) = o.getValue(k).jsonPrimitive.content
        val k = text("kind") to text("key")
        when (text("type")) {
            Row -> rows[k] = Kept(BackupRow(k.first, k.second, LocalDate.parse(text("date")), o.getValue("data").jsonObject), o["sent"]?.jsonPrimitive?.content)
            Gone -> gone[k] = GoneRow(k.first, k.second, LocalDate.parse(text("date")))
            Meta -> meta[k.second] = text("value")
        }
    }

    /** Everything counts as changed, to be written whole. */
    @Synchronized internal fun touchAll() {
        rows.keys.forEach { touched += ItemId(Row, it.first, it.second) }
        gone.keys.forEach { touched += ItemId(Gone, it.first, it.second) }
        meta.keys.forEach { touched += ItemId(Meta, "", it) }
    }

    internal companion object {
        const val Row = "row"
        const val Gone = "gone"
        const val Meta = "meta"
    }
}

/**
 * The store kept on the phone: Health Connect stays on this phone, and so does what Nuo read from
 * it. Each row is sealed under a key of its own from the master key (see [Seal]), as every copy the
 * phone keeps is, so files taken off the phone don't say even which kinds or days there are. The
 * whole of it is opened into memory at first use, and each change is written through at once.
 * Made on another server's master key it can't be read: it starts empty, and the year is read again.
 */
class SealedHealthStore(private val context: Context, masterKey: ByteArray) : HealthStore {
    private val seal = Seal("nuo health store v1").under(masterKey)
    /** Names the rows without saying what they are. */
    private val names = Mac.getInstance("HmacSHA256").apply {
        init(SecretKeySpec(masterKey, "HmacSHA256"))
        val key = doFinal("nuo health store names v1".toByteArray())
        init(SecretKeySpec(key, "HmacSHA256"))
        key.fill(0)
    }

    private val db: SQLiteDatabase by lazy {
        SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, FileName), null).apply {
            execSQL("CREATE TABLE IF NOT EXISTS item (name BLOB PRIMARY KEY, sealed BLOB NOT NULL)")
        }
    }

    /** What the file holds, once read. */
    private var memory: MemoryHealthStore? = null

    private fun <T> use(block: MemoryHealthStore.() -> T): T = synchronized(this) {
        val m = memory ?: load().also { memory = it }
        try {
            m.block().also { save(m.changes()) }
        } catch (e: Throwable) {
            // Not written: read again from what was, so a later write can't say this one landed.
            memory = null
            throw e
        }
    }

    private fun name(id: ItemId): ByteArray = names.doFinal(listOf(id.type, id.kind, id.key).joinToString("\u0000").toByteArray())

    private fun save(changes: Map<ItemId, JsonObject?>): Unit = synchronized(OnFile) {
        if (changes.isEmpty()) return
        db.beginTransaction()
        try {
            changes.forEach { (id, o) ->
                if (o == null) db.execSQL("DELETE FROM item WHERE name = ?", arrayOf(name(id)))
                else db.execSQL("INSERT OR REPLACE INTO item (name, sealed) VALUES (?, ?)", arrayOf(name(id), seal.seal(o.toString().toByteArray())))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // Another store may still be busy with the file: one from before the app was locked, say.
    // Without the lock, one could empty it just after the other took the old rows over.
    private fun load(): MemoryHealthStore = synchronized(OnFile) {
        val m = MemoryHealthStore()
        db.query("item", arrayOf("sealed"), null, null, null, null, null).use { q ->
            while (q.moveToNext()) {
                val plain = seal.open(q.getBlob(0)) ?: continue
                runCatching { m.restore(Json.parseToJsonElement(plain.decodeToString()).jsonObject) }
            }
        }
        if (m.meta(Ours) == null) {
            // Never used, or another master key's.
            val fresh = MemoryHealthStore()
            fresh.write(StoreWrite(meta = mapOf(Ours to "true")))
            db.execSQL("DELETE FROM item")
            // An older Nuo kept all this unsealed: taken over in one go, and then deleted.
            val old = context.getDatabasePath(OldName)
            if (old.exists()) takeOver(old, fresh)
            save(fresh.changes())
            SQLiteDatabase.deleteDatabase(old)
            return fresh
        }
        // Taken over already, but Nuo was stopped before it could delete it.
        SQLiteDatabase.deleteDatabase(context.getDatabasePath(OldName))
        return m
    }

    private fun takeOver(old: File, into: MemoryHealthStore) {
        SQLiteDatabase.openDatabase(old.path, null, SQLiteDatabase.OPEN_READWRITE).use { from ->
            val tables = from.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { q -> buildSet { while (q.moveToNext()) add(q.getString(0)) } }
            fun each(table: String, vararg columns: String, take: (List<String?>) -> JsonObject) {
                if (table !in tables) return
                from.query(table, columns, null, null, null, null, null).use { q ->
                    while (q.moveToNext()) runCatching { into.restore(take(columns.indices.map(q::getString))) }
                }
            }
            each("row", "kind", "key", "date", "data", "sent") { (kind, key, date, data, sent) ->
                buildJsonObject {
                    put("type", MemoryHealthStore.Row); put("kind", kind); put("key", key); put("date", date)
                    put("data", Json.parseToJsonElement(data!!)); sent?.let { put("sent", it) }
                }
            }
            each("gone", "kind", "key", "date") { (kind, key, date) ->
                buildJsonObject { put("type", MemoryHealthStore.Gone); put("kind", kind); put("key", key); put("date", date) }
            }
            each("meta", "key", "value") { (key, value) ->
                buildJsonObject { put("type", MemoryHealthStore.Meta); put("kind", ""); put("key", key); put("value", value) }
            }
        }
        into.touchAll()
    }

    override fun write(w: StoreWrite) = use { write(w) }
    override fun rows(from: LocalDate, to: LocalDate) = use { rows(from, to) }
    override fun isEmpty() = use { isEmpty() }
    override fun unsent(limit: Int, bytes: Int) = use { unsent(limit, bytes) }
    override fun sent(rows: List<BackupRow>) = use { sent(rows) }
    override fun serverHas(from: LocalDate, to: LocalDate, kinds: Map<String, Map<String, String>>) = use { serverHas(from, to, kinds) }
    override fun pulled(rows: List<BackupRow>, mergeBefore: LocalDate?) = use { pulled(rows, mergeBefore) }
    override fun gone(limit: Int) = use { gone(limit) }
    override fun forgotten(rows: List<GoneRow>) = use { forgotten(rows) }
    override fun counts(from: LocalDate, to: LocalDate) = use { counts(from, to) }
    override fun prune(before: LocalDate) = use { prune(before) }
    override fun meta(key: String) = use { meta(key) }

    companion object {
        /** Held by whichever store is reading or writing the file. */
        private val OnFile = Any()
        const val FileName = "health.sealed"
        /** The unsealed database of Nuos before this. */
        const val OldName = "health.db"
        /** Always there once the store has been used: without it, what's in the file is another master key's. */
        private const val Ours = "sealed"
    }
}
