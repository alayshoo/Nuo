package com.alayshoo.nuo.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/** Whether Health Connect is on this phone. */
enum class HealthAvailability { Available, UpdateNeeded, Missing, Unsupported }

/** Where health data comes from: Health Connect on a phone, a made-up week in the screenshots. */
interface HealthSource {
    /** Every permission Nuo would like: read access to each type it knows, and history past 30 days. */
    suspend fun wanted(): Set<String>
    suspend fun availability(): HealthAvailability
    suspend fun granted(): Set<String>
    /** Reads everything the granted permissions allow, the [days] up to [today], telling [progress] how each kind is going. */
    suspend fun read(granted: Set<String>, today: LocalDate, days: Int = FullDays, progress: (List<KindProgress>) -> Unit = {}): HealthData

    companion object {
        /** A year, which the longest range on the toggle shows. */
        const val FullDays = 366
        /** The first read: enough for the week and month views, quick even with a busy watch. */
        const val FirstDays = 31
    }
}

/** Where one kind of data is in a read. */
enum class KindStatus(val finished: Boolean) { Waiting(false), Reading(false), Done(true), TimedOut(true), Failed(true) }

/**
 * One kind of data in a read, for the screen that shows it happening: [count] of [unit]
 * so far, when it started and how long it took (elapsed-realtime milliseconds).
 */
data class KindProgress(
    val label: String,
    val area: HealthArea,
    val unit: String,
    val status: KindStatus = KindStatus.Waiting,
    val count: Int = 0,
    val startedAt: Long? = null,
    val tookMs: Long? = null,
    val error: String? = null,
)

/**
 * What the last whole-year read was: the permissions it read with and when it finished with every
 * kind in. Kept across starts, so a start that only reads the latest days knows when it shouldn't.
 */
interface HealthReadMemo {
    var granted: Set<String>
    var fullAt: Instant?
    /** The day this install first read the year in full: nothing older is ever taken as gone. */
    var since: LocalDate?
}

class MemoryReadMemo : HealthReadMemo {
    override var granted: Set<String> = emptySet()
    override var fullAt: Instant? = null
    override var since: LocalDate? = null
}

/**
 * [HealthReadMemo] kept on this phone, across starts, in a file Android never backs up or carries
 * to a new phone: a new phone must start with no memo, or it could take the server's days as gone.
 */
class PrefsReadMemo(context: android.content.Context) : HealthReadMemo {
    private val file = android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "health_reads.properties"))
    private val props by lazy { java.util.Properties().apply { runCatching { file.openRead().use { load(it) } } } }
    private fun save() {
        runCatching {
            val out = file.startWrite()
            try { props.store(out, null); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out) }
        }
    }
    private fun put(key: String, value: String?) { if (value == null) props.remove(key) else props.setProperty(key, value); save() }

    override var granted: Set<String>
        get() = props.getProperty("granted").orEmpty().split('\n').filter { it.isNotEmpty() }.toSet()
        set(v) = put("granted", v.joinToString("\n"))
    override var fullAt: Instant?
        get() = props.getProperty("full_at")?.toLongOrNull()?.let(Instant::ofEpochMilli)
        set(v) = put("full_at", v?.toEpochMilli()?.toString())
    override var since: LocalDate?
        get() = props.getProperty("since")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        set(v) = put("since", v?.toString())
}

sealed interface HealthState {
    data object Checking : HealthState
    /** No Health Connect, one too old to talk to, or an Android too old to have it at all. */
    data class Unavailable(val updateNeeded: Boolean, val unsupported: Boolean = false) : HealthState
    /** Health Connect is there, but Nuo may not read anything from it yet. */
    data object NotAllowed : HealthState
    /** Allowed, and reading for the first time: how each kind of data is going. */
    data class Reading(val kinds: List<KindProgress> = emptyList()) : HealthState {
        val done: Int get() = kinds.count { it.status.finished }
        val total: Int get() = kinds.size
        /** Records, nights, workouts and days brought in so far, all kinds together. */
        val points: Int get() = kinds.sumOf { it.count }
    }
    /**
     * Read. [partial]: some types are still not shared, so the menu offers to ask again.
     * [refreshing]: reading again in the background, the old data still on screen.
     */
    data class Loaded(val data: HealthData, val partial: Boolean, val refreshing: Boolean = false) : HealthState
    data class Failed(val message: String) : HealthState
}

/**
 * The Health tab's state: checks for Health Connect, what Nuo may read, and
 * reads it. This only reads and shows; HealthSync backs it up to the user's own server.
 */
class HealthModel(
    private val source: HealthSource,
    private val scope: CoroutineScope,
    private val today: () -> LocalDate = LocalDate::now,
    /** The year as the user's server keeps it, so a fresh start reads only the latest days; null where there's none. */
    private val saved: (suspend (LocalDate) -> HealthData?)? = null,
    private val memo: HealthReadMemo = MemoryReadMemo(),
) {
    var state: HealthState by mutableStateOf(HealthState.Checking)
        private set

    /** What to ask Health Connect for; filled in by the first check. */
    var wanted: Set<String> by mutableStateOf(emptySet())
        private set

    private var job: Job? = null
    private var readAt: Instant? = null
    /** A read asked for while one was running, maybe with other permissions: done once that one ends. */
    private var again = false
    private var againFull = false

    /** The next refresh reads whatever its age: after a trip to Health Connect's settings, say. */
    fun expire() { readAt = null }

    /**
     * Checks and reads again, unless the last read is fresher than [maxAge]. With data already in
     * hand (shown, or kept on the server), only the latest days are read from Health Connect;
     * [full] reads the whole year again, to mend anything an earlier read missed.
     */
    fun refresh(maxAge: Duration = Duration.ZERO, full: Boolean = false) {
        if (job?.isActive == true) {
            // Only an explicit ask (a grant, "Read again") queues another read; a resume mid-read doesn't.
            if (maxAge == Duration.ZERO) { again = true; againFull = againFull || full }
            return
        }
        val last = readAt
        if (last != null && Duration.between(last, Instant.now()) < maxAge && state is HealthState.Loaded) return
        job = scope.launch {
            try {
                when (answer { source.availability() }) {
                    HealthAvailability.Missing -> { state = HealthState.Unavailable(updateNeeded = false); return@launch }
                    HealthAvailability.UpdateNeeded -> { state = HealthState.Unavailable(updateNeeded = true); return@launch }
                    HealthAvailability.Unsupported -> { state = HealthState.Unavailable(updateNeeded = false, unsupported = true); return@launch }
                    HealthAvailability.Available -> {}
                }
                wanted = answer { source.wanted() }
                val granted = answer { source.granted() } intersect wanted
                // History alone reads nothing.
                if (granted.none { it != HistoryPermission }) { state = HealthState.NotAllowed; return@launch }
                val partial = !granted.containsAll(wanted)
                val shown = state as? HealthState.Loaded
                // What's already known: on screen, or else the year the server kept from earlier reads.
                val known = shown?.data ?: fromServer()?.also { state = HealthState.Loaded(it, partial, refreshing = true) }
                val now = today()
                // Whether every kind came in, so the year counts as read.
                var whole = true
                val watch: (List<KindProgress>) -> Unit = { kinds -> if (kinds.any { it.status == KindStatus.TimedOut || it.status == KindStatus.Failed }) whole = false }
                var readYear = false
                // From when a read can be taken as all there is, so what it didn't find is gone: only the
                // last 30 days (all Health Connect is sure to hand over, with or without the history
                // permission, and well inside any auto-delete), and only since this install first read
                // the year (a new phone doesn't have the old one's days). Before that, nothing is dropped.
                val since = memo.since
                fun trusted(readStart: LocalDate): LocalDate =
                    if (since == null) now.plusDays(1) else maxOf(readStart, now.minusDays(29), since)
                val data = if (known == null) {
                    // Nothing yet: a first look at the last month, then the rest of the year behind it.
                    state = HealthState.Reading()
                    val first = source.read(granted, now, HealthSource.FirstDays) { kinds ->
                        scope.launch { if (state is HealthState.Reading) state = HealthState.Reading(kinds) }
                    }
                    // Shown while the year comes in, and backed up if it never does: trusted no more than the year's read.
                    state = HealthState.Loaded(first.copy(readFrom = first.readFrom?.let(::trusted)), partial, refreshing = true)
                    readYear = true
                    // A kind the year's read lost (a timeout, say) keeps what the month's read found.
                    source.read(granted, now, HealthSource.FullDays, watch).also { if (it.missed) whole = false }.orFrom(first).let { d ->
                        d.copy(readFrom = d.readFrom?.let(::trusted))
                    }
                } else {
                    if (shown != null) state = shown.copy(refreshing = true)
                    // The whole year when asked, when a permission is new (history, say, or a kind never read),
                    // and once a week, to mend what a short read can't see.
                    val lastFull = memo.fullAt
                    readYear = full || !memo.granted.containsAll(granted) || lastFull == null ||
                        Duration.between(lastFull, Instant.now()) > Duration.ofDays(7)
                    val days = if (readYear) HealthSource.FullDays else recentDays(known, now)
                    val readStart = now.minusDays(days - 1L)
                    known.with(source.read(granted, now, days, watch).also { if (it.missed) whole = false }, readStart, trusted(readStart))
                }
                if (readYear) {
                    memo.granted = granted
                    memo.fullAt = if (whole) Instant.now() else null
                    if (whole && memo.since == null) memo.since = now
                }
                readAt = Instant.now()
                state = HealthState.Loaded(data, partial)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val loaded = state as? HealthState.Loaded
                state = loaded?.copy(refreshing = false) ?: HealthState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
        job?.invokeOnCompletion { cause ->
            if (cause == null && again) { val f = againFull; again = false; againFull = false; refresh(full = f) }
        }
    }

    /** The server's year, if it has anything; a server that's away, slow or locked just means reading it all. */
    private suspend fun fromServer(): HealthData? {
        val load = saved ?: return null
        val now = today()
        // On its own job: a blocking call can't be cut short, so stop waiting for it rather than wait it out.
        val pending = scope.async(kotlinx.coroutines.Dispatchers.IO) {
            try { load(now) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        }
        val got = withTimeoutOrNull(15_000) { pending.await() }
        if (got == null) pending.cancel()
        return got?.takeIf { it.hasAny }
    }

    /** Health Connect lives in another process: one that doesn't answer is a failure, not a wait. */
    private suspend fun <T> answer(call: suspend () -> T): T =
        withTimeoutOrNull(15_000) { call() } ?: throw IllegalStateException("Health Connect didn't answer. Try again in a moment.")

    companion object {
        const val HistoryPermission = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    }
}

/**
 * How many days to read when [known] is already in hand: from a week before the newest thing it
 * has (a watch can sync late) up to today, never less than the quick first read nor more than the year.
 */
internal fun recentDays(known: HealthData, today: LocalDate): Int {
    val newest = listOfNotNull(
        known.days.values.mapNotNull { it.lastOrNull()?.date }.maxOrNull(),
        known.nights.maxOfOrNull { it.date },
        known.workouts.maxOfOrNull { it.date },
        known.cycle.maxOfOrNull { it.date },
    ).maxOrNull() ?: return HealthSource.FullDays
    val days = java.time.temporal.ChronoUnit.DAYS.between(newest.minusDays(7), today) + 1
    return days.toInt().coerceIn(HealthSource.FirstDays, HealthSource.FullDays)
}

/**
 * [recent], read from [from] on, laid over what was known: for each kind, the known days before
 * [from] and the read's from then on. From [trusted] on, a kind the read finished is taken as it
 * came, even empty (deleted in Health Connect); between [from] and [trusted], and for a kind the
 * read didn't finish (a timeout, say), whatever was known and the read didn't replace is kept.
 * Anything older than the year is dropped.
 */
internal fun HealthData.with(recent: HealthData, from: LocalDate, trusted: LocalDate = from): HealthData {
    val oldest = recent.today.minusDays(HealthSource.FullDays - 1L)
    fun <T> lay(
        kind: String?, known: List<T>, read: List<T>, date: (T) -> LocalDate, key: (T) -> Any,
        span: ((T) -> Pair<Instant, Instant>)? = null,
    ): List<T> {
        val finished = kind != null && recent.complete?.contains(kind) == true
        val fresh = read.filter { !date(it).isBefore(from) }
        val replaced = fresh.mapTo(HashSet(), key)
        // A night or workout the read has again, moved or rewritten: the read's one stands, not both.
        fun overlapsFresh(k: T): Boolean = span != null && span(k).let { (s, e) -> fresh.any { f -> span(f).let { (fs, fe) -> s < fe && fs < e } } }
        val dropFrom = if (finished) trusted else recent.today.plusDays(1)
        val kept = known.filter { k ->
            val d = date(k)
            !d.isBefore(oldest) && (d.isBefore(from) || (key(k) !in replaced && !overlapsFresh(k) && d.isBefore(dropFrom)))
        }
        return (kept + fresh).sortedWith(compareBy(date).thenBy { span?.invoke(it)?.second })
    }
    fun kindOf(m: HealthMetric): String? = when (m) {
        HealthMetric.Sleep -> HealthBackup.Nights
        HealthMetric.Exercise -> HealthBackup.Workouts
        else -> m.key
    }
    val metrics = days.keys + recent.days.keys - HealthMetric.Sleep - HealthMetric.Exercise
    val mergedNights = lay(HealthBackup.Nights, nights, recent.nights, { it.date }, { it.start }) { it.start to it.end }
    val mergedWorkouts = lay(HealthBackup.Workouts, workouts, recent.workouts, { it.date }, { it.start }) { it.start to it.end }
    val merged = metrics.associateWith { m -> lay(kindOf(m), days[m].orEmpty(), recent.days[m].orEmpty(), { it.date }, { it.date }) }.toMutableMap()
    // Sleep hours and exercise minutes worked out again from the merged nights and workouts, as a read does.
    merged[HealthMetric.Sleep] = mergedNights.groupBy { it.date }.map { (d, n) -> DayValue(d, n.sumOf { it.asleep.seconds } / 3600.0) }.sortedBy { it.date }
    merged[HealthMetric.Exercise] = mergedWorkouts.groupBy { it.date }.map { (d, w) -> DayValue(d, w.sumOf { it.length.seconds } / 60.0) }.sortedBy { it.date }
    return HealthData(
        today = recent.today,
        days = merged.filterValues { it.isNotEmpty() },
        nights = mergedNights,
        workouts = mergedWorkouts,
        cycle = lay(HealthBackup.Cycle, cycle, recent.cycle, { it.date }, { it.date }),
        readAt = recent.readAt,
        complete = recent.complete,
        readFrom = recent.complete?.let { trusted },
    )
}

/** This read, with what [earlier] had for any kind this one came back without. */
internal fun HealthData.orFrom(earlier: HealthData): HealthData = copy(
    days = earlier.days + days,
    nights = nights.ifEmpty { earlier.nights },
    workouts = workouts.ifEmpty { earlier.workouts },
    cycle = cycle.ifEmpty { earlier.cycle },
)
