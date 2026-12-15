package com.alayshoo.nuo.health

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One thing read from Health Connect, as the server keeps it: a metric on a
 * day, a night or a workout by when it started, or a day of the cycle. The
 * [digest] is this phone's own fingerprint of it: the server hands it back,
 * so the phone can tell what the server is missing or has an older version of.
 */
class BackupRow(val kind: String, val key: String, val date: LocalDate, val data: JsonObject) {
    /** The data as it's sent and kept. */
    val text: String by lazy { data.toString() }
    val size: Int get() = text.toByteArray().size
    val digest: String by lazy {
        val bytes = MessageDigest.getInstance("SHA-256").digest("$kind\n$key\n$date\n$text".toByteArray())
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

    /** One day of a metric, as the server keeps it. */
    fun row(metric: HealthMetric, v: DayValue): BackupRow = BackupRow(
        metric.key, v.date.toString(), v.date,
        buildJsonObject {
            put("value", v.value)
            put("unit", metric.unit)
            v.low?.let { put("low", it) }
            v.high?.let { put("high", it) }
        },
    )

    /** One night, its back-to-back stages merged: kept as the server will have it, so a night rebuilt from it comes out the same. */
    fun row(night: Night): BackupRow {
        val n = night.copy(stages = merged(night.stages))
        return BackupRow(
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

    fun row(w: Workout): BackupRow = BackupRow(
        Workouts, w.start.toString(), w.date,
        buildJsonObject {
            put("start", w.start.toString())
            put("end", w.end.toString())
            put("type", w.type)
            w.title?.let { put("title", it) }
            put("minutes", w.length.toMinutes())
        },
    )

    /**
     * What of [data] is worth keeping among [fields]: a value that says something, not a default
     * (a negative ovulation test says something; no spotting is just the default).
     */
    fun carried(data: JsonObject, fields: Set<String>): Map<String, kotlinx.serialization.json.JsonElement> =
        data.filter { (k, v) -> k in fields && v !is kotlinx.serialization.json.JsonNull && (k == "ovulation" || v != JsonPrimitive(false)) }

    /** A cycle day's fields. */
    val CycleFields = setOf("period", "flow", "spotting", "ovulation", "intimacy")

    /** A cycle day as [mine] says, with what only [theirs] says added: for a day not read whole. */
    fun mergeCycle(mine: JsonObject, theirs: JsonObject): JsonObject {
        val said = carried(mine, CycleFields)
        return JsonObject(mine + carried(theirs, CycleFields).filterKeys { it !in said })
    }

    /** From when the cycle's days are read whole even without the history permission (periods reach back two weeks). */
    fun cycleReach(today: LocalDate): LocalDate = today.minusDays(14)

    fun row(c: CycleDay): BackupRow = BackupRow(
        Cycle, c.date.toString(), c.date,
        buildJsonObject {
            put("period", c.period)
            c.flow?.let { put("flow", it) }
            put("spotting", c.spotting)
            c.ovulation?.let { put("ovulation", JsonPrimitive(it)) }
            put("intimacy", c.intimacy)
        },
    )

    /**
     * Whether the server takes [row]: it turns down a row over [MaxData] bytes of data, and the whole
     * batch with it. A little under the limit: the server may write numbers a few bytes longer than this does.
     */
    fun fits(row: BackupRow): Boolean = row.size <= MaxData - 1024

    /** Everything in [data] inside the window, as rows for the server; [all] keeps rows too big to send. */
    fun rows(data: HealthData, all: Boolean = false): List<BackupRow> {
        val (from, to) = window(data.today)
        fun inside(d: LocalDate) = !d.isBefore(from) && !d.isAfter(to)
        val out = mutableListOf<BackupRow>()
        data.days.forEach { (metric, values) ->
            if (metric in derived) return@forEach
            values.filter { inside(it.date) }.forEach { out += row(metric, it) }
        }
        data.nights.filter { inside(it.date) }.forEach { out += row(it) }
        data.workouts.filter { inside(it.date) }.forEach { out += row(it) }
        data.cycle.filter { inside(it.date) }.forEach { out += row(it) }
        return if (all) out else out.filter(::fits)
    }

    /**
     * What [rows] made, back again: the year as the server keeps it, without a read of Health Connect.
     * Sleep hours and exercise minutes are worked out from the nights and workouts, as a read does.
     * A row that doesn't make sense is skipped rather than failing the lot.
     */
    fun data(today: LocalDate, rows: List<BackupRow>, readAt: Instant = Instant.EPOCH): HealthData {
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
        // Two apps can write the same night or workout: all of them are kept, but each counts once.
        val counted = nights.distinctSpans({ it.start }, { it.end }, { it.asleep }).sortedBy { it.end }
        val sessions = workouts.distinctSpans({ it.start }, { it.end }, { it.length }).sortedBy { it.start }
        val values: MutableMap<HealthMetric, List<DayValue>> = days.mapValues { (_, v) -> v.sortedBy { it.date } }.toMutableMap()
        if (counted.isNotEmpty()) values[HealthMetric.Sleep] = counted.groupBy { it.date }.map { (d, n) -> DayValue(d, n.sumOf { it.asleep.seconds } / 3600.0) }.sortedBy { it.date }
        if (sessions.isNotEmpty()) values[HealthMetric.Exercise] = sessions.groupBy { it.date }.map { (d, w) -> DayValue(d, w.sumOf { it.length.seconds } / 60.0) }.sortedBy { it.date }
        return HealthData(today, values, counted, sessions, cycle.sortedBy { it.date }, readAt = readAt)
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
