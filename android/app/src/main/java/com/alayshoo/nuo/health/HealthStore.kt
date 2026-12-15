package com.alayshoo.nuo.health

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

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

/** A store in memory: for the screenshots, demos and tests. */
class MemoryHealthStore : HealthStore {
    private class Kept(val row: BackupRow, var sent: String?)
    private val rows = sortedMapOf<Pair<String, String>, Kept>(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
    private val gone = linkedMapOf<Pair<String, String>, GoneRow>()
    private val meta = mutableMapOf<String, String>()

    @Synchronized override fun write(w: StoreWrite) {
        w.rows.forEach { r ->
            val k = r.kind to r.key
            rows[k] = Kept(r, rows[k]?.sent)
            gone.remove(k)
        }
        val written = w.rows.mapTo(HashSet()) { it.kind to it.key } + w.keep
        w.cleared.forEach { c ->
            rows.entries.filter { (k, v) -> k.first in c.kinds && k !in written && !v.row.date.isBefore(c.from) && !v.row.date.isAfter(c.to) }.forEach { (k, v) ->
                rows.remove(k)
                // Even if it was never sent: its first upload may be on its way.
                gone[k] = GoneRow(k.first, k.second, v.row.date)
            }
        }
        w.meta.forEach { (k, v) -> if (v == null) meta.remove(k) else meta[k] = v }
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
        rows.forEach { r -> this.rows[r.kind to r.key]?.takeIf { it.row.digest == r.digest }?.sent = r.digest }
    }

    @Synchronized override fun serverHas(from: LocalDate, to: LocalDate, kinds: Map<String, Map<String, String>>) {
        rows.forEach { (k, v) ->
            if (v.sent != null && !v.row.date.isBefore(from) && !v.row.date.isAfter(to) && kinds[k.first]?.get(k.second) != v.sent) v.sent = null
        }
    }

    @Synchronized override fun pulled(rows: List<BackupRow>, mergeBefore: LocalDate?) {
        val reach = mergeBefore ?: LocalDate.MIN
        rows.forEach { r ->
            val k = r.kind to r.key
            val mine = this.rows[k]
            if (mine == null && k !in gone) this.rows[k] = Kept(r, r.digest)
            // A cycle day this phone couldn't read whole and hasn't sent yet: what the server knows is added.
            else if (mine != null && mine.sent == null && r.kind == HealthBackup.Cycle && r.date.isBefore(reach)) {
                this.rows[k] = Kept(BackupRow(r.kind, r.key, r.date, HealthBackup.mergeCycle(mine.row.data, r.data)), null)
            }
        }
    }

    @Synchronized override fun gone(limit: Int) = gone.values.take(limit)

    @Synchronized override fun forgotten(rows: List<GoneRow>) { rows.forEach { gone.remove(it.kind to it.key) } }

    @Synchronized override fun counts(from: LocalDate, to: LocalDate): Map<String, KindCount> =
        rows.values.filter { !it.row.date.isBefore(from) && !it.row.date.isAfter(to) }.groupBy { it.row.kind }
            .mapValues { (_, v) -> KindCount(v.size, v.count { it.sent == it.row.digest || !HealthBackup.fits(it.row) }) }

    @Synchronized override fun prune(before: LocalDate) {
        rows.entries.removeIf { (_, v) -> v.row.date.isBefore(before) && (v.sent == v.row.digest || !HealthBackup.fits(v.row)) }
    }

    @Synchronized override fun meta(key: String) = meta[key]
}

/**
 * The store in a database of the app's own, which Android never backs up or carries to another
 * phone: Health Connect stays on this phone, and so does what Nuo read from it.
 */
class SqliteHealthStore(context: Context) : HealthStore {
    private val helper = object : SQLiteOpenHelper(context, "health.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE row (
                    kind TEXT NOT NULL, key TEXT NOT NULL, date TEXT NOT NULL,
                    data TEXT NOT NULL, digest TEXT NOT NULL,
                    sent TEXT,
                    PRIMARY KEY (kind, key))""",
            )
            db.execSQL("CREATE INDEX row_date ON row (date)")
            db.execSQL("CREATE TABLE gone (kind TEXT NOT NULL, key TEXT NOT NULL, date TEXT NOT NULL, PRIMARY KEY (kind, key))")
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}
    }
    private val db: SQLiteDatabase by lazy { helper.writableDatabase }

    private fun <T> tx(block: SQLiteDatabase.() -> T): T = synchronized(this) {
        db.beginTransaction()
        try { db.block().also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    override fun write(w: StoreWrite) = tx {
        w.rows.forEach { r ->
            // Not an upsert: older Androids' SQLite doesn't have one. What the server took stays as it was.
            execSQL("UPDATE row SET date = ?, data = ?, digest = ? WHERE kind = ? AND key = ?", arrayOf(r.date.toString(), r.text, r.digest, r.kind, r.key))
            execSQL("INSERT OR IGNORE INTO row (kind, key, date, data, digest) VALUES (?, ?, ?, ?, ?)", arrayOf(r.kind, r.key, r.date.toString(), r.text, r.digest))
            delete("gone", "kind = ? AND key = ?", arrayOf(r.kind, r.key))
        }
        val written = w.rows.mapTo(HashSet()) { it.kind to it.key } + w.keep
        w.cleared.forEach { c ->
            c.kinds.forEach { kind ->
                val stale = mutableListOf<Pair<String, String>>()
                query("row", arrayOf("key", "date"), "kind = ? AND date >= ? AND date <= ?", arrayOf(kind, c.from.toString(), c.to.toString()), null, null, null).use { q ->
                    while (q.moveToNext()) if ((kind to q.getString(0)) !in written) stale += q.getString(0) to q.getString(1)
                }
                stale.forEach { (key, date) ->
                    delete("row", "kind = ? AND key = ?", arrayOf(kind, key))
                    // Even if it was never sent: its first upload may be on its way.
                    insertWithOnConflict("gone", null, ContentValues().apply { put("kind", kind); put("key", key); put("date", date) }, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
        }
        w.meta.forEach { (k, v) ->
            if (v == null) delete("meta", "key = ?", arrayOf(k))
            else insertWithOnConflict("meta", null, ContentValues().apply { put("key", k); put("value", v) }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun row(kind: String, key: String, date: String, data: String): BackupRow? =
        runCatching { BackupRow(kind, key, LocalDate.parse(date), Json.parseToJsonElement(data).jsonObject) }.getOrNull()

    override fun rows(from: LocalDate, to: LocalDate): List<BackupRow> = tx {
        val out = mutableListOf<BackupRow>()
        query("row", arrayOf("kind", "key", "date", "data"), "date >= ? AND date <= ?", arrayOf(from.toString(), to.toString()), null, null, "date").use { q ->
            while (q.moveToNext()) row(q.getString(0), q.getString(1), q.getString(2), q.getString(3))?.let { out += it }
        }
        out
    }

    override fun isEmpty(): Boolean = tx { query("row", arrayOf("kind"), null, null, null, null, null, "1").use { it.count == 0 } }

    override fun unsent(limit: Int, bytes: Int): List<BackupRow> = tx {
        val out = mutableListOf<BackupRow>()
        var size = 0
        query("row", arrayOf("kind", "key", "date", "data"), "sent IS NULL OR sent != digest", null, null, null, "date").use { q ->
            while (q.moveToNext()) {
                val r = row(q.getString(0), q.getString(1), q.getString(2), q.getString(3)) ?: continue
                if (!HealthBackup.fits(r)) continue
                if (out.isNotEmpty() && (out.size >= limit || size + r.size > bytes)) break
                out += r
                size += r.size
            }
        }
        out
    }

    override fun sent(rows: List<BackupRow>) = tx {
        rows.forEach { r -> execSQL("UPDATE row SET sent = digest WHERE kind = ? AND key = ? AND digest = ?", arrayOf(r.kind, r.key, r.digest)) }
    }

    override fun serverHas(from: LocalDate, to: LocalDate, kinds: Map<String, Map<String, String>>) = tx {
        val lost = mutableListOf<Pair<String, String>>()
        query("row", arrayOf("kind", "key", "sent"), "sent IS NOT NULL AND date >= ? AND date <= ?", arrayOf(from.toString(), to.toString()), null, null, null).use { q ->
            while (q.moveToNext()) if (kinds[q.getString(0)]?.get(q.getString(1)) != q.getString(2)) lost += q.getString(0) to q.getString(1)
        }
        lost.forEach { (kind, key) -> execSQL("UPDATE row SET sent = NULL WHERE kind = ? AND key = ?", arrayOf(kind, key)) }
    }

    override fun pulled(rows: List<BackupRow>, mergeBefore: LocalDate?) = tx {
        rows.forEach { r ->
            // Not one this phone found gone and has yet to tell the server about.
            execSQL(
                "INSERT OR IGNORE INTO row (kind, key, date, data, digest, sent) " +
                    "SELECT ?, ?, ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM gone WHERE kind = ? AND key = ?)",
                arrayOf(r.kind, r.key, r.date.toString(), r.text, r.digest, r.digest, r.kind, r.key),
            )
        }
        // A cycle day this phone couldn't read whole and hasn't sent yet: what the server knows is added.
        val reach = mergeBefore ?: return@tx
        rows.filter { it.kind == HealthBackup.Cycle && it.date.isBefore(reach) }.forEach { r ->
            val mine = query("row", arrayOf("data"), "kind = ? AND key = ? AND sent IS NULL", arrayOf(r.kind, r.key), null, null, null).use { q ->
                if (q.moveToFirst()) q.getString(0) else null
            } ?: return@forEach
            val merged = BackupRow(r.kind, r.key, r.date, HealthBackup.mergeCycle(kotlinx.serialization.json.Json.parseToJsonElement(mine).jsonObject, r.data))
            execSQL("UPDATE row SET data = ?, digest = ? WHERE kind = ? AND key = ?", arrayOf(merged.text, merged.digest, r.kind, r.key))
        }
    }

    override fun gone(limit: Int): List<GoneRow> = tx {
        val out = mutableListOf<GoneRow>()
        query("gone", arrayOf("kind", "key", "date"), null, null, null, null, null, limit.toString()).use { q ->
            while (q.moveToNext()) runCatching { out += GoneRow(q.getString(0), q.getString(1), LocalDate.parse(q.getString(2))) }
        }
        out
    }

    override fun forgotten(rows: List<GoneRow>) = tx { rows.forEach { delete("gone", "kind = ? AND key = ?", arrayOf(it.kind, it.key)) } }

    override fun counts(from: LocalDate, to: LocalDate): Map<String, KindCount> = tx {
        val out = mutableMapOf<String, KindCount>()
        rawQuery(
            // A row too big for the server never goes: it counts as done, not as waiting forever.
            "SELECT kind, COUNT(*), SUM((sent IS NOT NULL AND sent = digest) OR length(CAST(data AS BLOB)) > CAST(? AS INTEGER)) FROM row WHERE date >= ? AND date <= ? GROUP BY kind",
            arrayOf((HealthBackup.MaxData - 1024).toString(), from.toString(), to.toString()),
        ).use { q -> while (q.moveToNext()) out[q.getString(0)] = KindCount(q.getInt(1), q.getInt(2)) }
        out
    }

    // Only what the server has (or never will): an older day is out of Health Connect's reach, so the phone's copy is the last.
    override fun prune(before: LocalDate) = tx {
        delete(
            "row",
            "date < ? AND ((sent IS NOT NULL AND sent = digest) OR length(CAST(data AS BLOB)) > CAST(? AS INTEGER))",
            arrayOf(before.toString(), (HealthBackup.MaxData - 1024).toString()),
        )
        Unit
    }

    override fun meta(key: String): String? = tx {
        query("meta", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }
    }
}

