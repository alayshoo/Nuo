package com.alayshoo.nuo.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.cancellation.CancellationException

/**
 * One thing read from Health Connect, as the server keeps it: a metric on a
 * day, a night or a workout by when it started, or a day of the cycle. The
 * [digest] is this phone's own fingerprint of it: the server hands it back,
 * so the phone can tell what the server is missing or has an older version of.
 */
class BackupRow(val kind: String, val key: String, val date: LocalDate, val data: JsonObject) {
    val digest: String by lazy {
        val bytes = MessageDigest.getInstance("SHA-256").digest("$kind\n$key\n$date\n$data".toByteArray())
        bytes.take(8).joinToString("") { "%02x".format(it) }
    }
}

/** What the server holds for a stretch of days: each kind's keys and their digests. */
data class ServerBackup(val kinds: Map<String, Map<String, String>>, val lastReceivedAt: Instant?)

/** The server's side of the backup; the session talks to the real one, screenshots to a stand-in. */
interface HealthBackupServer {
    suspend fun backedUp(from: LocalDate, to: LocalDate): ServerBackup
    /** Rows written, new or changed. */
    suspend fun upload(rows: List<BackupRow>): Int
    /** The rows themselves, data and all, for the phone to rebuild what it read. */
    suspend fun rows(from: LocalDate, to: LocalDate): List<BackupRow>
    /** Deletes the rows named by kind and key, if their day is within [from]..[to]; how many went. */
    suspend fun forget(from: LocalDate, to: LocalDate, rows: List<Pair<String, String>>): Int
}

/** The kinds the sync screen lists: each metric, then nights, workouts and the cycle. */
data class BackupKind(val kind: String, val label: String, val area: HealthArea, val unit: String)

object HealthBackup {
    /** The window the sync screen covers: the year the Health tab reads. */
    fun window(today: LocalDate): Pair<LocalDate, LocalDate> = today.minusDays(HealthSource.FullDays - 1L) to today

    const val Nights = "nights"
    const val Workouts = "workouts"
    const val Cycle = "cycle"

    /** Sleep and exercise minutes are worked out from the nights and workouts, which go up themselves. */
    private val derived = setOf(HealthMetric.Sleep, HealthMetric.Exercise)

    val kinds: List<BackupKind> =
        HealthMetric.entries.filter { it !in derived }.map { BackupKind(it.key, it.label, it.area, "days") } + listOf(
            BackupKind(Nights, "Nights", HealthArea.Sleep, "nights"),
            BackupKind(Workouts, "Workouts", HealthArea.Activity, "workouts"),
            BackupKind(Cycle, "Cycle", HealthArea.Cycle, "days"),
        )

    /** Everything in [data] inside the window, as rows for the server; [all] keeps rows too big to send. */
    fun rows(data: HealthData, all: Boolean = false): List<BackupRow> {
        val (from, to) = window(data.today)
        fun inside(d: LocalDate) = !d.isBefore(from) && !d.isAfter(to)
        val out = mutableListOf<BackupRow>()
        data.days.forEach { (metric, values) ->
            if (metric in derived) return@forEach
            values.filter { inside(it.date) }.forEach { v ->
                out += BackupRow(
                    metric.key, v.date.toString(), v.date,
                    buildJsonObject {
                        put("value", v.value)
                        put("unit", metric.unit)
                        v.low?.let { put("low", it) }
                        v.high?.let { put("high", it) }
                    },
                )
            }
        }
        data.nights.filter { inside(it.date) }.forEach { night ->
            // Kept as the server will have it, so a night rebuilt from the server comes out the same.
            val n = night.copy(stages = merged(night.stages))
            out += BackupRow(
                Nights, n.start.toString(), n.date,
                buildJsonObject {
                    put("start", n.start.toString())
                    put("end", n.end.toString())
                    put("asleep_minutes", n.asleep.toMinutes())
                    put(
                        "stages",
                        JsonArray(
                            n.stages.map { s ->
                                buildJsonObject {
                                    put("stage", s.stage.name.lowercase())
                                    put("start", s.start.toString())
                                    put("end", s.end.toString())
                                }
                            },
                        ),
                    )
                },
            )
        }
        data.workouts.filter { inside(it.date) }.forEach { w ->
            out += BackupRow(
                Workouts, w.start.toString(), w.date,
                buildJsonObject {
                    put("start", w.start.toString())
                    put("end", w.end.toString())
                    put("type", w.type)
                    w.title?.let { put("title", it) }
                    put("minutes", w.length.toMinutes())
                },
            )
        }
        data.cycle.filter { inside(it.date) }.forEach { c ->
            out += BackupRow(
                Cycle, c.date.toString(), c.date,
                buildJsonObject {
                    put("period", c.period)
                    c.flow?.let { put("flow", it) }
                    put("spotting", c.spotting)
                    c.ovulation?.let { put("ovulation", JsonPrimitive(it)) }
                    put("intimacy", c.intimacy)
                },
            )
        }
        // The server takes at most MaxData bytes of data a row and turns the whole batch down
        // otherwise: leave such a row out rather than block the backup of everything else.
        // A little under the limit: the server may write numbers a few bytes longer than this does.
        return if (all) out else out.filter { it.data.toString().toByteArray().size <= MaxData - 1024 }
    }

    /**
     * What [rows] made, back again: the year as the server keeps it, without a read of Health Connect.
     * Sleep hours and exercise minutes are worked out from the nights and workouts, as a read does.
     * A row that doesn't make sense is skipped rather than failing the lot.
     */
    fun data(today: LocalDate, rows: List<BackupRow>): HealthData {
        val days = mutableMapOf<HealthMetric, MutableList<DayValue>>()
        val nights = mutableListOf<Night>()
        val workouts = mutableListOf<Workout>()
        val cycle = mutableListOf<CycleDay>()
        fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
        fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
        rows.forEach { r ->
            val d = r.data
            runCatching {
                when (r.kind) {
                    Nights -> nights += Night(
                        Instant.parse(d.str("start")!!), Instant.parse(d.str("end")!!), r.date,
                        (d["stages"] as? JsonArray).orEmpty().mapNotNull { e ->
                            val o = e as? JsonObject ?: return@mapNotNull null
                            val stage = SleepStage.entries.firstOrNull { it.name.lowercase() == o.str("stage") } ?: return@mapNotNull null
                            SleepSpan(Instant.parse(o.str("start")!!), Instant.parse(o.str("end")!!), stage)
                        },
                    )
                    Workouts -> workouts += Workout(Instant.parse(d.str("start")!!), Instant.parse(d.str("end")!!), r.date, d.str("type")!!, d.str("title"))
                    Cycle -> cycle += CycleDay(
                        r.date, d.bool("period") ?: false, d.num("flow")?.toInt(), d.bool("spotting") ?: false, d.bool("ovulation"), d.bool("intimacy") ?: false,
                    )
                    else -> {
                        val metric = HealthMetric.of(r.kind)?.takeIf { it !in derived } ?: return@runCatching
                        days.getOrPut(metric) { mutableListOf() } += DayValue(r.date, d.num("value")!!, d.num("low"), d.num("high"))
                    }
                }
            }
        }
        val values: MutableMap<HealthMetric, List<DayValue>> = days.mapValues { (_, v) -> v.sortedBy { it.date } }.toMutableMap()
        if (nights.isNotEmpty()) values[HealthMetric.Sleep] = nights.groupBy { it.date }.map { (d, n) -> DayValue(d, n.sumOf { it.asleep.seconds } / 3600.0) }.sortedBy { it.date }
        if (workouts.isNotEmpty()) values[HealthMetric.Exercise] = workouts.groupBy { it.date }.map { (d, w) -> DayValue(d, w.sumOf { it.length.seconds } / 60.0) }.sortedBy { it.date }
        return HealthData(today, values, nights.sortedBy { it.end }, workouts.sortedBy { it.start }, cycle.sortedBy { it.date }, readAt = Instant.EPOCH)
    }

    /** The server's limit on a row's data. */
    const val MaxData = 64 * 1024

    /** Back-to-back spans of the same stage as one: some apps write a span every 30 seconds. */
    internal fun merged(stages: List<SleepSpan>): List<SleepSpan> {
        val out = mutableListOf<SleepSpan>()
        stages.sortedBy { it.start }.forEach { s ->
            val last = out.lastOrNull()
            if (last != null && last.stage == s.stage && !s.start.isAfter(last.end)) {
                out[out.lastIndex] = last.copy(end = maxOf(last.end, s.end))
            } else {
                out += s
            }
        }
        return out
    }
}

/** One kind on the sync screen: how much the phone read in the window, and how much of it the server has as it is now. */
data class KindSync(val kind: BackupKind, val read: Int, val backedUp: Int, val onServer: Int) {
    val pending: Int get() = read - backedUp
}

sealed interface SyncState {
    /** Not compared with the server yet. */
    data object Idle : SyncState
    data object Checking : SyncState
    data class Sending(val sent: Int, val total: Int) : SyncState
    /** Compared, and sent whatever was missing. */
    data class Synced(val at: Instant) : SyncState
    data class Failed(val message: String) : SyncState
}

/**
 * Backs the year the Health tab read up to the server, and keeps the
 * comparison the sync screen shows: per kind, what the phone read and what
 * the server already has. Only what's new or changed is sent, in batches.
 */
class HealthSync(private val server: HealthBackupServer, private val scope: CoroutineScope, private val now: () -> Instant = Instant::now) {
    var state: SyncState by mutableStateOf(SyncState.Idle)
        private set
    var kinds: List<KindSync> by mutableStateOf(emptyList())
        private set
    /** The window last compared, for the screen to say which year it is. */
    var window: Pair<LocalDate, LocalDate>? by mutableStateOf(null)
        private set
    /** When the server last took a row from this window, as it says. */
    var lastReceivedAt: Instant? by mutableStateOf(null)
        private set

    private var job: Job? = null
    /** A request that came while one was running: the latest data, and whether any of them wanted to send. */
    private var queued: Pair<HealthData, Boolean>? = null

    val pending: Int get() = kinds.sumOf { it.pending }
    val read: Int get() = kinds.sumOf { it.read }
    val backedUp: Int get() = kinds.sumOf { it.backedUp }

    /**
     * Compares [data] with the server and, if [send], sends what the server is missing.
     * A request made while one runs isn't lost: it runs right after, with the newest data.
     */
    fun sync(data: HealthData, send: Boolean = true) {
        if (job?.isActive == true) {
            queued = data to (send || queued?.second == true)
            return
        }
        job = scope.launch {
            run(data, send)
            while (true) {
                val (next, wants) = queued ?: break
                queued = null
                run(next, wants)
            }
        }
    }

    private suspend fun run(data: HealthData, send: Boolean) {
        try {
            val (from, to) = HealthBackup.window(data.today)
            window = from to to
            state = SyncState.Checking
            // A year of rows and their fingerprints is real work: keep it off the main thread.
            val rows = withContext(Dispatchers.Default) { HealthBackup.rows(data).onEach { it.digest } }
            var held = server.backedUp(from, to)
            show(rows, held)
            val missing = rows.filter { held.kinds[it.kind]?.get(it.key) != it.digest }
            if (send && missing.isNotEmpty()) {
                var sent = 0
                state = SyncState.Sending(0, missing.size)
                batches(missing).forEach { batch ->
                    server.upload(batch)
                    sent += batch.size
                    // What the server now has, without asking again for every batch.
                    val kinds = held.kinds.mapValues { it.value.toMutableMap() }.toMutableMap()
                    batch.forEach { r -> kinds.getOrPut(r.kind) { mutableMapOf() }[r.key] = r.digest }
                    held = held.copy(kinds = kinds)
                    show(rows, held)
                    state = SyncState.Sending(sent, missing.size)
                }
                held = server.backedUp(from, to)
                show(rows, held)
            }
            // What the server has but a read that finished a kind didn't find: gone from Health Connect.
            // Only for the stretch that read covered, which the server checks too.
            val readFrom = data.readFrom
            val complete = data.complete
            if (send && readFrom != null && complete != null && !readFrom.isAfter(to)) {
                // Rows too big to send still count as there: the server may hold an older one of them.
                val mine = withContext(Dispatchers.Default) { HealthBackup.rows(data, all = true).mapTo(HashSet()) { it.kind to it.key } }
                val gone = held.kinds.filterKeys { it in complete }.flatMap { (kind, keys) -> keys.keys.map { kind to it } }.filter { it !in mine }
                if (gone.isNotEmpty()) {
                    gone.chunked(Forget).forEach { server.forget(maxOf(readFrom, from), to, it) }
                    held = server.backedUp(from, to)
                    show(rows, held)
                }
            }
            lastReceivedAt = held.lastReceivedAt
            state = SyncState.Synced(now())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state = SyncState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun show(rows: List<BackupRow>, held: ServerBackup) {
        val byKind = rows.groupBy { it.kind }
        kinds = HealthBackup.kinds.mapNotNull { k ->
            val mine = byKind[k.kind].orEmpty()
            val theirs = held.kinds[k.kind].orEmpty()
            if (mine.isEmpty() && theirs.isEmpty()) null
            else KindSync(k, mine.size, mine.count { theirs[it.key] == it.digest }, theirs.size)
        }
    }

    companion object {
        /** Rows forgotten per call, at most: the server's limit. */
        const val Forget = 2000
        /** Rows per upload, at most. */
        const val Batch = 500
        /** Bytes of data per upload, at most: well under the server's 16 MiB a request. */
        const val BatchBytes = 4 * 1024 * 1024

        /** [rows] in uploads of at most [Batch] rows and about [BatchBytes] of data. */
        internal fun batches(rows: List<BackupRow>): List<List<BackupRow>> {
            val out = mutableListOf<List<BackupRow>>()
            var current = mutableListOf<BackupRow>()
            var bytes = 0
            rows.forEach { r ->
                val size = r.data.toString().toByteArray().size
                if (current.isNotEmpty() && (current.size >= Batch || bytes + size > BatchBytes)) {
                    out += current
                    current = mutableListOf()
                    bytes = 0
                }
                current += r
                bytes += size
            }
            if (current.isNotEmpty()) out += current
            return out
        }
    }
}

/** A health vault in memory: for demos and screenshots. */
class MemoryHealthBackup : HealthBackupServer {
    private val rows = mutableMapOf<Pair<String, String>, BackupRow>()
    private var lastAt: Instant? = null

    override suspend fun backedUp(from: LocalDate, to: LocalDate): ServerBackup = synchronized(rows) {
        val kinds = mutableMapOf<String, MutableMap<String, String>>()
        rows.forEach { (k, v) -> if (!v.date.isBefore(from) && !v.date.isAfter(to)) kinds.getOrPut(k.first) { mutableMapOf() }[k.second] = v.digest }
        ServerBackup(kinds, lastAt)
    }

    override suspend fun upload(rows: List<BackupRow>): Int = synchronized(this.rows) {
        var stored = 0
        rows.forEach { r -> if (this.rows.put(r.kind to r.key, r)?.digest != r.digest) stored++ }
        lastAt = Instant.now()
        stored
    }

    override suspend fun forget(from: LocalDate, to: LocalDate, rows: List<Pair<String, String>>): Int = synchronized(this.rows) {
        rows.count { k -> this.rows[k]?.takeIf { !it.date.isBefore(from) && !it.date.isAfter(to) }?.let { this.rows.remove(k) } != null }
    }

    override suspend fun rows(from: LocalDate, to: LocalDate): List<BackupRow> = synchronized(rows) {
        rows.values.filter { !it.date.isBefore(from) && !it.date.isAfter(to) }.sortedBy { it.date }
    }
}
