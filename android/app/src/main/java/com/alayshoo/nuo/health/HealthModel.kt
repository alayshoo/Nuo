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
import kotlin.coroutines.cancellation.CancellationException

/** Whether Health Connect is on this phone. */
enum class HealthAvailability { Available, UpdateNeeded, Missing, Unsupported }

/** Where health data comes from: Health Connect on a phone, a made-up week in the screenshots. */
interface HealthSource {
    /** Every permission Nuo would like: read access to each type it knows, and history past 30 days. */
    suspend fun wanted(): Set<String>
    suspend fun availability(): HealthAvailability
    suspend fun granted(): Set<String>
    /** Reads everything the granted permissions allow, the [days] up to [today], telling [progress] as each kind is read. */
    suspend fun read(granted: Set<String>, today: LocalDate, days: Int = FullDays, progress: (done: Int, total: Int) -> Unit = { _, _ -> }): HealthData

    companion object {
        /** A year, which the longest range on the toggle shows. */
        const val FullDays = 366
        /** The first read: enough for the week and month views, quick even with a busy watch. */
        const val FirstDays = 31
    }
}

sealed interface HealthState {
    data object Checking : HealthState
    /** No Health Connect, one too old to talk to, or an Android too old to have it at all. */
    data class Unavailable(val updateNeeded: Boolean, val unsupported: Boolean = false) : HealthState
    /** Health Connect is there, but Nuo may not read anything from it yet. */
    data object NotAllowed : HealthState
    /** Allowed, and reading for the first time: [done] of [total] kinds of data read so far. */
    data class Reading(val done: Int = 0, val total: Int = 0) : HealthState
    /**
     * Read. [partial]: some types are still not shared, so the menu offers to ask again.
     * [refreshing]: reading again in the background, the old data still on screen.
     */
    data class Loaded(val data: HealthData, val partial: Boolean, val refreshing: Boolean = false) : HealthState
    data class Failed(val message: String) : HealthState
}

/**
 * The Health tab's state: checks for Health Connect, what Nuo may read, and
 * reads it. Nothing leaves the phone; this only reads and shows.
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
            if (maxAge == Duration.ZERO || readAt == null) again = true
            return
        }
        val last = readAt
        if (last != null && Duration.between(last, Instant.now()) < maxAge && state is HealthState.Loaded) return
        job = scope.launch {
            try {
                when (source.availability()) {
                    HealthAvailability.Missing -> { state = HealthState.Unavailable(updateNeeded = false); return@launch }
                    HealthAvailability.UpdateNeeded -> { state = HealthState.Unavailable(updateNeeded = true); return@launch }
                    HealthAvailability.Unsupported -> { state = HealthState.Unavailable(updateNeeded = false, unsupported = true); return@launch }
                    HealthAvailability.Available -> {}
                }
                wanted = source.wanted()
                val granted = source.granted() intersect wanted
                // History alone reads nothing.
                if (granted.none { it != HistoryPermission }) { state = HealthState.NotAllowed; return@launch }
                val partial = !granted.containsAll(wanted)
                val shown = state as? HealthState.Loaded
                if (shown == null) {
                    // A first look at the last month, then the rest of the year behind it.
                    state = HealthState.Reading()
                    val first = source.read(granted, today(), HealthSource.FirstDays) { done, total ->
                        scope.launch { if (state is HealthState.Reading) state = HealthState.Reading(done, total) }
                    }
                    state = HealthState.Loaded(first, partial, refreshing = true)
                } else state = shown.copy(refreshing = true)
                val data = source.read(granted, today(), HealthSource.FullDays)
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

    companion object {
        const val HistoryPermission = "android.permission.health.READ_HEALTH_DATA_HISTORY"
    }
}
