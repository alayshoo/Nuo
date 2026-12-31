package com.alayshoo.nuo.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The long notes on screen, kept on this device (see [OfflineLongNotes]): a
 * change shows at once, is kept here, and goes to the server a few seconds
 * after the last one, or once it can be reached.
 */
class LongNotesStore(
    private val backend: OfflineLongNotes,
    private val scope: CoroutineScope,
    private val describe: (Throwable) -> String = { it.message ?: "Something went wrong." },
    private val unlocked: () -> Boolean = { true },
    private val sendAfterMs: Long = 3_000,
) {
    /** All of them, the bin's too. */
    var notes: List<LongNote> by mutableStateOf(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var sync by mutableStateOf(LedgerSync.Syncing)
        private set
    var syncProblem: String? by mutableStateOf(null)
        private set
    var asOf: Long? by mutableStateOf(null)
        private set
    /** Why a change wasn't kept or taken, until it's been read. */
    var unsaved: String? by mutableStateOf(null)
        private set
    var waiting by mutableIntStateOf(0)
        private set

    private var opened = false
    private var generation = 0
    private var pending = 0
    /** A change made here is still being written down: [reset] now would lose it. */
    val saving: Boolean get() = pending > 0
    private val writes = Mutex()
    private var fetch: Job? = null
    private var soon: Job? = null
    private var retry: Job? = null
    private var retries = 0

    /** Shows what's kept here, then syncs. Once per unlock; later calls do nothing. */
    fun open() {
        if (opened || !unlocked()) return
        opened = true
        reload()
    }

    /** Keeps [n], changed from [from] (see [OfflineLongNotes.save]). [onKept] hears whether it was. */
    fun save(n: LongNote, from: LongNote? = notes.firstOrNull { it.key == n.key }, onKept: (Boolean) -> Unit = {}) {
        if (!opened) return onKept(false)
        // What's on screen follows at once; the backend's own list, once it's kept, is what counts.
        notes = if (notes.any { it.key == n.key }) notes.map { if (it.key == n.key) n else it } else notes + n
        write(onKept) { backend.save(n, from) }
    }

    /** Several at once, as when a folder is renamed. */
    fun saveAll(list: List<LongNote>) {
        val was = notes.associateBy { it.key }
        val new = list.associateBy { it.key }
        notes = notes.map { new[it.key] ?: it }
        write { list.forEach { backend.save(it, was[it.key]) } }
    }

    fun delete(keys: Collection<String>) {
        notes = notes.filter { it.key !in keys }
        write { keys.forEach { backend.delete(it) } }
    }

    private fun write(onKept: (Boolean) -> Unit = {}, what: suspend () -> Unit) {
        if (!opened) return onKept(false)
        val gen = generation
        pending++
        scope.launch {
            var ok = false
            try {
                writes.withLock { if (gen == generation) { what(); ok = true } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) unsaved = describe(e)
            } finally {
                if (gen == generation) pending--
                onKept(ok)
            }
            if (gen == generation) { if (pending == 0) showOwn(gen); sendSoon() }
        }
    }

    /** Keeps a file for a note to show: its hash, or null if it couldn't be, and [unsaved] says why. */
    suspend fun addFile(bytes: ByteArray): String? = try {
        backend.addFile(bytes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e !is SignedOut) unsaved = describe(e)
        null
    }

    /** A note's file, or null if it isn't here and can't be fetched. */
    suspend fun file(hash: String): ByteArray? = try {
        backend.file(hash)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun showOwn(gen: Int): Boolean {
        val own = try { backend.notes() } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return false
        if (gen != generation || pending > 0) return true
        if (own != notes) notes = own
        loaded = true
        waiting = backend.waiting
        asOf = backend.savedAt
        tellRefused()
        return true
    }

    private fun tellRefused() {
        if (backend.refused.isEmpty()) return
        unsaved = "The server didn't take this. It's kept here, and is sent again once you change it:\n" + backend.refused.joinToString("\n")
        backend.refusedRead()
    }

    fun clearUnsaved() { unsaved = null }

    private fun sendSoon() {
        soon?.cancel()
        soon = scope.launch { delay(sendAfterMs); reload(quiet = true) }
    }

    fun reload() = reload(quiet = false)

    private fun reload(quiet: Boolean) {
        if (!opened || !unlocked()) return
        // One at a time: what's asked for during a sync comes right after it.
        if (fetch?.isActive == true) { if (quiet) sendSoon(); return }
        val gen = generation
        retry?.cancel()
        soon?.cancel()
        if (!quiet) sync = LedgerSync.Syncing
        fetch = scope.launch {
            try {
                if (!loaded) showOwn(gen)
                // After the changes still being kept, so none is left behind.
                writes.withLock { }
                backend.sync()
                if (gen != generation) return@launch
                showOwn(gen)
                loaded = true
                sync = LedgerSync.Synced
                syncProblem = null
                retries = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) {
                    showOwn(gen)
                    loaded = true
                    sync = LedgerSync.Failed
                    val n = backend.waiting
                    syncProblem = describe(e) + when (n) {
                        0 -> ""
                        1 -> " 1 long note you changed is kept on $ThisDevice, and is sent once it can be."
                        else -> " $n long notes you changed are kept on $ThisDevice, and are sent once they can be."
                    }
                    if (n > 0) retry = scope.launch {
                        delay(minOf(30_000L shl minOf(retries, 5), 600_000L))
                        retries++
                        reload(quiet = true)
                    }
                }
            }
        }
    }

    fun refreshIfStale() {
        if (opened && fetch?.isActive != true && (System.currentTimeMillis() - (asOf ?: 0L) > 5 * 60_000L || backend.waiting > 0)) reload(quiet = true)
    }

    /** The device is on a network again: what couldn't be synced may be now. */
    fun reconnected() {
        if (!opened || sync != LedgerSync.Failed) return
        retries = 0
        reload()
    }

    /** Forgets everything in memory, as when the app locks; what's kept on the device stays. */
    fun reset() {
        generation++
        fetch?.cancel(); soon?.cancel(); retry?.cancel()
        retries = 0
        backend.close()
        opened = false
        notes = emptyList()
        loaded = false
        sync = LedgerSync.Syncing
        syncProblem = null
        asOf = null
        unsaved = null
        waiting = 0
        pending = 0
    }
}
