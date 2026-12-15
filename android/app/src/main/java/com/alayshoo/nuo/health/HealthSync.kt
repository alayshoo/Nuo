package com.alayshoo.nuo.health

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** One kind on the sync screen: how much the phone has in the window, and how much of it the server has as it is now. */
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
 * Backs up what the phone read to the server: whatever in the [store] the server doesn't have as
 * it is, in batches, and what was found gone, for the server to forget. Asked to [push] after
 * every read, so the server is never far behind; [sync] also compares with what the server holds,
 * and sends again anything it lost. Keeps the comparison the sync screen shows.
 */
class HealthSync(
    private val server: HealthBackupServer,
    private val store: HealthStore,
    private val scope: CoroutineScope,
    private val today: () -> LocalDate = LocalDate::now,
    private val now: () -> Instant = Instant::now,
) {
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

    val pending: Int get() = kinds.sumOf { it.pending }
    /** Whether a comparison or a backup is under way. */
    val busy: Boolean get() = job?.isActive == true
    val read: Int get() = kinds.sumOf { it.read }
    val backedUp: Int get() = kinds.sumOf { it.backedUp }

    private var job: Job? = null
    /** Asked for while a run went: whether any of the asks wanted a comparison. */
    private var queued: Boolean? = null
    /** What the server said it holds per kind, at the last comparison. */
    private var onServer: Map<String, Int> = emptyMap()
    /** After a failure, pushes wait this long before trying the server again. */
    private var quietUntil: Instant? = null
    /** A push held back by the quiet, for when it's over. */
    private var retry: Job? = null
    /** Failures in a row: each doubles the quiet, up to half an hour. */
    private var failed = 0
    /** The last comparison with the server. */
    private var comparedAt: Instant? = null

    /** Compares with the server, and if [send], sends what it's missing. */
    fun sync(send: Boolean = true) = start(compare = true, send = send)

    /**
     * Sends what the server doesn't have yet; unless it just failed, then once the quiet is over.
     * Now and then it compares with the server first, in case the server lost what it was sent.
     */
    fun push() {
        val quiet = quietUntil
        if (quiet != null && quiet.isAfter(now())) { later(quiet); return }
        val compared = comparedAt
        start(compare = compared == null || Duration.between(compared, now()) > Duration.ofDays(1), send = true)
    }

    /** The app went to the background: no retries until it's back. */
    fun pause() { retry?.cancel(); retry = null }

    /** A push once [quiet] is over, unless one is already waiting. */
    private fun later(quiet: Instant) {
        if (retry?.isActive == true) return
        retry = scope.launch {
            delay(Duration.between(now(), quiet).toMillis().coerceAtLeast(0) + 1_000)
            retry = null
            push()
        }
    }

    /** The counts again, from the store, after it changed. */
    fun recount() { scope.launch { show() } }

    private fun start(compare: Boolean, send: Boolean) {
        if (job?.isActive == true) {
            queued = (queued ?: false) || compare
            return
        }
        job = scope.launch {
            run(compare, send)
            while (true) {
                val again = queued ?: break
                queued = null
                run(again, true)
            }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private suspend fun run(compare: Boolean, send: Boolean) {
        try {
            val (from, to) = HealthBackup.window(today())
            window = from to to
            if (compare) {
                state = SyncState.Checking
                val held = server.backedUp(from, to)
                io { store.serverHas(from, to, held.kinds) }
                onServer = held.kinds.mapValues { it.value.size }
                lastReceivedAt = held.lastReceivedAt
                comparedAt = now()
            }
            show()
            // Nothing goes up before the server's copy has come down: a day this phone reads short
            // could otherwise replace a fuller one there before the two are put together.
            if (send && io { store.meta(HealthModel.Pulled) } == null) {
                state = SyncState.Failed("Waiting for the server's copy to come down first.")
                return
            }
            if (send) {
                // Gone first: a row found gone and then back again is the newer word.
                while (true) {
                    val gone = io { store.gone(Forget) }
                    if (gone.isEmpty()) break
                    server.forget(gone.minOf { it.date }, gone.maxOf { it.date }, gone.map { it.kind to it.key })
                    io { store.forgotten(gone) }
                }
                val total = pending
                var sent = 0
                while (true) {
                    val batch = io { store.unsent(Batch, BatchBytes) }
                    if (batch.isEmpty()) break
                    state = SyncState.Sending(minOf(sent, total), maxOf(total, sent + batch.size))
                    server.upload(batch)
                    io { store.sent(batch) }
                    sent += batch.size
                    lastReceivedAt = now()
                    show()
                }
            }
            // Only a send says the server takes what it's sent.
            if (send) { quietUntil = null; failed = 0 }
            state = SyncState.Synced(now())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val quiet = now().plus(Duration.ofMinutes(1L shl minOf(failed++, 5)).coerceAtMost(Duration.ofMinutes(30)))
            quietUntil = quiet
            // Tried again by itself: no more reads may come to push it.
            later(quiet)
            state = SyncState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun show() {
        val (from, to) = HealthBackup.window(today())
        val counts = io { store.counts(from, to) }
        kinds = HealthBackup.kinds.mapNotNull { k ->
            val c = counts[k.kind]
            val theirs = maxOf(onServer[k.kind] ?: 0, c?.sent ?: 0)
            if ((c?.rows ?: 0) == 0 && theirs == 0) null else KindSync(k, c?.rows ?: 0, c?.sent ?: 0, theirs)
        }
    }

    companion object {
        /** Rows forgotten per call, at most: the server's limit. */
        const val Forget = 2000
        /** Rows per upload, at most. */
        const val Batch = 500
        /** Bytes of data per upload, at most: well under the server's 16 MiB a request. */
        const val BatchBytes = 4 * 1024 * 1024

    }
}
