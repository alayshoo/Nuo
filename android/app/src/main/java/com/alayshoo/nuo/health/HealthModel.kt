package com.alayshoo.nuo.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
class HealthModel(private val source: HealthSource, private val scope: CoroutineScope, private val today: () -> LocalDate = LocalDate::now) {
    var state: HealthState by mutableStateOf(HealthState.Checking)
        private set

    /** What to ask Health Connect for; filled in by the first check. */
    var wanted: Set<String> by mutableStateOf(emptySet())
        private set

    private var job: Job? = null
    private var readAt: Instant? = null
    /** A read asked for while one was running, maybe with other permissions: done once that one ends. */
    private var again = false

    /** The next refresh reads whatever its age: after a trip to Health Connect's settings, say. */
    fun expire() { readAt = null }

    /** Checks and reads again, unless the last read is fresher than [maxAge]. */
    fun refresh(maxAge: Duration = Duration.ZERO) {
        if (job?.isActive == true) {
            // Only an explicit ask (a grant, "Read again") queues another read; a resume mid-read doesn't.
            if (maxAge == Duration.ZERO) again = true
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
                var first: HealthData? = null
                if (shown == null) {
                    // A first look at the last month, then the rest of the year behind it.
                    state = HealthState.Reading()
                    first = source.read(granted, today(), HealthSource.FirstDays) { kinds ->
                        scope.launch { if (state is HealthState.Reading) state = HealthState.Reading(kinds) }
                    }
                    state = HealthState.Loaded(first, partial, refreshing = true)
                } else state = shown.copy(refreshing = true)
                // A kind the year's read lost (a timeout, say) keeps what the month's read found.
                val data = source.read(granted, today(), HealthSource.FullDays).let { full -> first?.let(full::orFrom) ?: full }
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
            if (cause == null && again) { again = false; refresh() }
        }
    }

    /** Health Connect lives in another process: one that doesn't answer is a failure, not a wait. */
    private suspend fun <T> answer(call: suspend () -> T): T =
        withTimeoutOrNull(15_000) { call() } ?: throw IllegalStateException("Health Connect didn't answer. Try again in a moment.")

    companion object {
        const val HistoryPermission = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    }
}

/** This read, with what [earlier] had for any kind this one came back without. */
internal fun HealthData.orFrom(earlier: HealthData): HealthData = copy(
    days = earlier.days + days,
    nights = nights.ifEmpty { earlier.nights },
    workouts = workouts.ifEmpty { earlier.workouts },
    cycle = cycle.ifEmpty { earlier.cycle },
)
