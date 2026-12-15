package com.alayshoo.nuo.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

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
 * The Health tab's state: checks for Health Connect and what Nuo may read, then has the
 * [HealthEngine] read it into the [store], showing what the store holds as it fills. With
 * [backup], each write is sent on to the user's server straight away.
 */
class HealthModel(
    private val source: HealthSource,
    private val store: HealthStore,
    private val scope: CoroutineScope,
    private val today: () -> LocalDate = LocalDate::now,
    private val backup: HealthSync? = null,
    /** The server's copy, for a phone that has nothing yet; null where there's none. */
    private val server: HealthBackupServer? = null,
    pace: Pace? = Pace(),
    clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    var state: HealthState by mutableStateOf(HealthState.Checking)
        private set

    /** What to ask Health Connect for; filled in by the first check. */
    var wanted: Set<String> by mutableStateOf(emptySet())
        private set

    /** How reading stands, in a sentence for the menu; null when there's nothing to say. */
    var note: String? by mutableStateOf(null)
        private set

    private val engine = HealthEngine(source, store, today, pace = pace, clockMs = clockMs)
    private var job: Job? = null
    private var resume: Job? = null
    private var lastRun: Instant? = null
    private var granted: Set<String> = emptySet()
    /** A read asked for while one was running: done once that one ends. */
    private var again = false
    private var againFull = false
    /** A new look at the store, due while a run reads; cancelled once the run shows its end. */
    private var showing: Job? = null
    /** Whether the engine is reading: only then does a look at the store keep the reading mark. */
    private var running = false
    /** The server's copy coming down, which a slow link needn't hold the screen up for. */
    private var pulling: Deferred<Unit>? = null
    /** Pulls that failed in a row: each waits longer before the next. */
    @Volatile private var pullFailures = 0
    private var pullRetry: Job? = null
    /** In the background: no new tries at the server until Nuo is back. */
    @Volatile private var paused = false

    /** The next refresh reads whatever its age: after a trip to Health Connect's settings, say. */
    fun expire() { lastRun = null }

    /** The app went to the background: Health Connect won't answer it there, so stop asking. */
    fun pause() {
        resume?.cancel()
        job?.cancel()
        showing?.cancel()
        pullRetry?.cancel()
        paused = true
        settle()
    }

    /** Not reading any more: what's on screen stays, without the reading mark. */
    private fun settle() {
        (state as? HealthState.Loaded)?.let { if (it.refreshing) state = it.copy(refreshing = false) }
    }

    /**
     * Checks and reads, unless the last run is fresher than [maxAge] and there's nothing left to
     * read (or what's left just failed). [full] reads the whole year again, to mend anything an
     * earlier read missed.
     */
    fun refresh(maxAge: Duration = Duration.ZERO, full: Boolean = false) {
        paused = false
        // Back from the background with the server's copy still to come: try for it, read or not.
        if (server != null && pulling?.isActive != true && pullRetry?.isActive != true && job?.isActive != true) {
            scope.launch { if (io { store.meta(Pulled) } == null && !io { store.isEmpty() }) pull() }
        }
        if (job?.isActive == true) {
            // Only an explicit ask (a grant, "Read again") queues another run; a resume mid-run doesn't.
            if (maxAge == Duration.ZERO) { again = true; againFull = againFull || full }
            return
        }
        val last = lastRun
        if (!full && last != null && Duration.between(last, Instant.now()) < maxAge && state is HealthState.Loaded && (!engine.pending(granted) || engine.failing)) return
        // A cancelled run can still be finishing a call to Health Connect: the next waits for it.
        val before = job
        val run = scope.launch { before?.join(); go(full) }
        job = run
        run.invokeOnCompletion { cause ->
            if (cause == null && again) { val f = againFull; again = false; againFull = false; refresh(full = f) }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private suspend fun go(full: Boolean) {
        try {
            // What's kept goes up only once the server's copy is down, Health Connect or not; a try
            // already waiting out a failure isn't jumped.
            if (server != null && pullRetry?.isActive != true && !io { store.isEmpty() }) scope.launch { pull() }
            when (answer { source.availability() }) {
                HealthAvailability.Missing -> { state = HealthState.Unavailable(updateNeeded = false); return }
                HealthAvailability.UpdateNeeded -> { state = HealthState.Unavailable(updateNeeded = true); return }
                HealthAvailability.Unsupported -> { state = HealthState.Unavailable(updateNeeded = false, unsupported = true); return }
                HealthAvailability.Available -> {}
            }
            wanted = answer { source.wanted() }
            val allowed = answer { source.granted() } intersect wanted
            granted = allowed
            // History alone reads nothing.
            if (allowed.none { it != HealthSource.HistoryPermission }) { state = HealthState.NotAllowed; return }
            val partial = !allowed.containsAll(wanted)
            if (io { store.isEmpty() }) {
                state = HealthState.Reading()
                pull()
                if (!io { store.isEmpty() }) show(partial, refreshing = true)
            } else {
                show(partial, refreshing = true)
            }
            engine.onProgress = { kinds -> scope.launch { if (state is HealthState.Reading) state = HealthState.Reading(kinds) } }
            engine.onWrite = {
                // Called on the engine's thread: the sync and the screen are looked after on the main one.
                scope.launch {
                    backup?.push()
                    if (running && showing?.isActive != true) showing = scope.launch { delay(750); if (running) show(partial, refreshing = true) }
                }
            }
            running = true
            val stopped = try {
                withContext(Dispatchers.Default) { engine.run(allowed, full) }
            } finally {
                // A look at the store still on its way would put the reading mark back.
                running = false
                showing?.cancel()
            }
            lastRun = Instant.now()
            note = describe(stopped)
            if (stopped is Stopped.Background) { settle(); return }
            if (io { store.isEmpty() } && stopped != null) {
                state = HealthState.Failed(note ?: "Couldn't read Health Connect.")
            } else {
                show(partial, refreshing = false)
            }
            backup?.push()
            // Waiting out Health Connect: carry on by itself once it's over, while Nuo is open.
            val until = when (stopped) {
                is Stopped.RateLimited -> stopped.until
                is Stopped.TimedOut -> stopped.until
                is Stopped.Failing -> stopped.until
                is Stopped.Waiting -> stopped.until
                else -> null
            }
            resume?.cancel()
            if (until != null) resume = scope.launch {
                delay(Duration.between(Instant.now(), until).toMillis().coerceAtLeast(1_000) + 1_000)
                refresh()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val loaded = state as? HealthState.Loaded
            state = loaded?.copy(refreshing = false) ?: HealthState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** A phone with nothing kept starts from the server's copy, if it can get it; once is enough. */
    private suspend fun pull() {
        val server = server ?: return
        if (io { store.meta(Pulled) } != null) return
        // On its own job, left to finish however long a slow link takes; the screen only waits for it a while.
        val pending = pulling?.takeIf { it.isActive } ?: scope.async(Dispatchers.IO) {
            val (from, to) = HealthBackup.window(today())
            val rows = try { server.rows(from, to) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            // Kept with what's here, or tried again like a failed call.
            val landed = rows != null && try {
                store.pulled(rows, if (store.meta(HealthEngine.ShortCycle) != null) HealthBackup.cycleReach(today()) else null)
                store.write(StoreWrite(meta = mapOf(Pulled to "true")))
                true
            } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
            if (!landed) {
                // Tried again by itself while Nuo is open: nothing goes up until it's down.
                pullFailures++
                scope.launch {
                    if (paused || pullRetry?.isActive == true) return@launch
                    pullRetry = scope.launch {
                        delay(Duration.ofMinutes(minOf(30L, 1L shl minOf(pullFailures - 1, 5))).toMillis())
                        // Not waiting any more: the pull below can set up the next try if it fails too.
                        pullRetry = null
                        pull()
                    }
                }
            } else {
                pullFailures = 0
                // What waited for the server's copy can go up now.
                scope.launch { backup?.push() }
            }
            Unit
        }.also { pulling = it }
        withTimeoutOrNull(10_000) { pending.await() }
    }

    /** What the store holds, on screen. */
    private suspend fun show(partial: Boolean, refreshing: Boolean) {
        // The first read stays on its own screen until every kind has its latest month in.
        if (state is HealthState.Reading && refreshing && !engine.recentRead(granted)) return
        val day = today()
        val (from, to) = HealthBackup.window(day)
        val data = withContext(Dispatchers.Default) {
            val readAt = store.meta(HealthEngine.ReadAt)?.toLongOrNull()?.let(Instant::ofEpochMilli) ?: Instant.EPOCH
            HealthBackup.data(day, store.rows(from, to), readAt)
        }
        if (state is HealthState.Reading && refreshing && !engine.recentRead(granted)) return
        state = HealthState.Loaded(data, partial, refreshing)
        if (refreshing) {
            val share = engine.coverage(granted)
            if (share < 1) note = "Reading the last year from Health Connect: ${(share * 100).toInt()}% in."
        }
        backup?.recount()
    }

    private fun describe(stopped: Stopped?): String? {
        val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        fun at(i: Instant) = clock.format(i.atZone(java.time.ZoneId.systemDefault()))
        val share = engine.coverage(granted)
        val history = HealthSource.HistoryPermission in granted || HealthSource.HistoryPermission !in wanted
        return when (stopped) {
            null -> listOfNotNull(
                engine.failed.takeIf { it.isNotEmpty() }?.let { f -> "Couldn't read ${f.joinToString { it.label.lowercase() }}: ${f.first().error}. Nuo tries again next time." },
                "Health Connect only shares the last 30 days with Nuo, unless you allow it to read older data.".takeIf { !history },
            ).joinToString(" ").ifEmpty { null }
            Stopped.Background -> null
            is Stopped.RateLimited -> "Health Connect asked Nuo to slow down. It carries on at ${at(stopped.until)}."
            is Stopped.TimedOut -> "Health Connect didn't answer in time. Nuo tries again at ${at(stopped.until)}."
            is Stopped.Failing -> "Couldn't read Health Connect: ${stopped.message}. Nuo tries again at ${at(stopped.until)}."
            is Stopped.Waiting -> "Waiting for Health Connect until ${at(stopped.until)}."
        }?.let { if (share < 1 && stopped != null) "$it ${(share * 100).toInt()}% of the year is in." else it }
    }

    /** Health Connect lives in another process: one that doesn't answer is a failure, not a wait. */
    private suspend fun <T> answer(call: suspend () -> T): T =
        withTimeoutOrNull(15_000) { call() } ?: throw IllegalStateException("Health Connect didn't answer. Try again in a moment.")

    companion object {
        /** In the store's meta once the server's copy has come down; the sync sends nothing before. */
        const val Pulled = "pulled"
    }
}
