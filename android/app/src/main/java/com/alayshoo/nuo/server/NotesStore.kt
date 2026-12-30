package com.alayshoo.nuo.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * The Notes tab's notes. They're kept on the phone (see [OfflineNotes]):
 * a change shows at once, is kept there, and goes to the server when it
 * can be reached, a few seconds after the last one, on reconnecting, and
 * whenever the app comes back to the front.
 *
 * The screens hand back the whole list as they'd have it ([update]); what
 * differs from what's shown is what changed.
 */
class NotesStore(
    private val backend: OfflineNotes,
    private val scope: CoroutineScope,
    private val describe: (Throwable) -> String = { it.message ?: "Something went wrong." },
    /** Whether the app is unlocked: until then nothing is read or shown. */
    private val unlocked: () -> Boolean = { true },
    /** What's shown, each time it changes, for the widget. */
    private val onShown: (List<Note>) -> Unit = {},
    /** How long after a change it's sent, so a burst of them goes together. */
    private val sendAfterMs: Long = SendAfterMs,
) {
    var notes: List<Note> by mutableStateOf(emptyList())
        private set
    /** Whether there's something to show: what the phone kept, or what the server sent. */
    var loaded by mutableStateOf(false)
        private set
    var sync by mutableStateOf(LedgerSync.Syncing)
        private set
    var syncProblem: String? by mutableStateOf(null)
        private set
    /** When what is on screen came from the server (epoch ms), if known. */
    var asOf: Long? by mutableStateOf(null)
        private set
    /** Why a change wasn't saved, until it's been read. */
    var unsaved: String? by mutableStateOf(null)
        private set

    val waiting: Int get() = backend.waiting

    private var opened = false
    private var generation = 0
    private var pending = 0
    /** A change made here is still being written down: [reset] now would lose it. */
    val saving: Boolean get() = pending > 0
    /** What was shown before the changes being kept, and whether one of them couldn't be. */
    private var before: List<Note> = emptyList()
    private var failed = false
    private val writes = Mutex()
    private var fetch: Job? = null
    private var soon: Job? = null
    private var retry: Job? = null
    private var retries = 0
    private var told = 0

    /** Shows what the phone kept, then syncs. Once per unlock; later calls do nothing. */
    fun open() {
        if (opened || !unlocked()) return
        opened = true
        reload()
    }

    /** A new note's id until the server gives it one: negative, and never the same twice. */
    fun newId(): Long = -(System.currentTimeMillis() * 1000 + (counter.incrementAndGet() % 1000))

    /** The id the app knows the server's note [real] by. */
    fun shownId(real: Long): Long = backend.shown(real)

    /**
     * Takes [list] as the notes now: what differs from what's shown is kept,
     * then sent. [base] is the note as the page that changed it had it, when
     * it's one note written on a page. [onKept] hears whether it was kept.
     */
    fun update(list: List<Note>, base: Note? = null, onKept: (Boolean) -> Unit = {}) {
        if (!opened) return onKept(false)
        val was = notes.associateBy { it.id }
        if (list.any { n -> n.parcel != null && n.parcel.asked != was[n.id]?.parcel?.asked }) parcelTries = 0
        val now = list.associateBy { it.id }
        val made = list.filter { it.id !in was }
        val changed = list.mapNotNull { n -> was[n.id]?.takeIf { !same(it, n) }?.let { it to n } }
        val gone = notes.filter { it.id !in now }
        if (made.isEmpty() && changed.isEmpty() && gone.isEmpty()) {
            notes = list
            return onKept(true)
        }
        if (pending == 0) { before = notes; failed = false }
        notes = list
        onShown(list)
        val gen = generation
        pending++
        scope.launch {
            var kept = false
            try {
                writes.withLock {
                    if (gen != generation) return@withLock
                    made.forEach { backend.create(it) }
                    changed.forEach { (a, b) -> backend.change(a, b, base ?: a) }
                    gone.forEach { backend.delete(it) }
                    kept = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) { unsaved = describe(e); failed = true }
            } finally {
                onKept(kept)
                if (gen == generation) {
                    pending--
                    // Kept or not, what the phone has is what's shown.
                    if (pending == 0 && !showOwn(gen) && failed && pending == 0 && gen == generation) {
                        // It can't be told what it has: at least what wasn't kept doesn't look as if it was.
                        notes = before
                        onShown(before)
                    }
                    sendSoon()
                }
            }
        }
    }

    fun save(n: Note, base: Note? = null, onKept: (Boolean) -> Unit = {}) =
        update(if (notes.any { it.id == n.id }) notes.map { if (it.id == n.id) n else it } else notes + n, base, onKept)
    fun delete(id: Long) = update(notes.filter { it.id != id })
    fun emptyBin() = update(notes.filter { it.shelf != NoteShelf.Trash })

    /** The same note, but for what only the phone tracks: which line is which. */
    private fun same(a: Note, b: Note) = a.copy(items = emptyList()) == b.copy(items = emptyList()) &&
        a.items.map { it.text to it.done } == b.items.map { it.text to it.done }

    private fun sendSoon() {
        soon?.cancel()
        soon = scope.launch { delay(sendAfterMs); reload(quiet = true) }
    }

    /** False if there's nothing kept to show, or it can't be read. */
    private suspend fun showOwn(gen: Int): Boolean {
        val own = try { backend.notes() } catch (e: CancellationException) { throw e } catch (e: Exception) { null } ?: return false
        if (gen != generation || pending > 0) return true
        show(own)
        tellRefused()
        asOf = backend.savedAt
        return true
    }

    /** Lines that stay the same keep their ids, so a sync moves nothing on screen. */
    private fun show(list: List<Note>) {
        val was = notes.associateBy { it.id }
        val next = list.map { n ->
            val old = was[n.id] ?: return@map n
            val items = n.items.mapIndexed { i, item -> old.items.getOrNull(i)?.takeIf { it.text == item.text && it.done == item.done } ?: item }
            n.copy(items = items).let { if (same(it, old) && it.items == old.items) old else it }
        }
        loaded = true
        if (next != notes) {
            notes = next
            onShown(next)
        }
    }

    /** Hands what's shown to [onShown] again, as when a widget has just been placed. */
    fun republish() { if (loaded) onShown(notes) }

    private fun tellRefused() {
        val refused = backend.refused
        if (refused.size <= told) return
        val more = refused.drop(told).joinToString("\n")
        unsaved = listOfNotNull(unsaved, if (told == 0) "The server didn't take this:\n$more" else more).joinToString("\n")
        told = refused.size
    }

    fun clearUnsaved() {
        unsaved = null
        val n = told
        told = 0
        scope.launch { runCatching { backend.refusedRead(n) } }
    }

    /** Sends what waits and fetches again. */
    fun reload() = reload(quiet = false)

    private fun reload(quiet: Boolean) {
        if (!opened || !unlocked()) return
        val gen = generation
        fetch?.cancel()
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
                tellRefused()
                if (pending == 0) backend.notes()?.let(::show)
                loaded = true
                asOf = backend.savedAt
                sync = LedgerSync.Synced
                syncProblem = null
                retries = 0
                // Waiting on the calendar to send an event a note links to: soon again.
                if (backend.heldBack) {
                    val wait = minOf(HeldBackMs shl minOf(heldTries++, 6), LastRetryMs)
                    retry = scope.launch { delay(wait); reload(quiet = true) }
                } else heldTries = 0
                // A parcel just added: the server is asking its carrier, and will know in a moment.
                if (!backend.heldBack && notes.any { it.parcel?.unknown == true && it.shelf != NoteShelf.Trash } && parcelTries < ParcelWaitsMs.size) {
                    val wait = ParcelWaitsMs[parcelTries++]
                    retry = scope.launch { delay(wait); reload(quiet = true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) {
                    tellRefused()
                    loaded = true
                    sync = LedgerSync.Failed
                    val n = backend.waiting
                    syncProblem = describe(e) + when (n) {
                        0 -> ""
                        1 -> " 1 change you made is kept on $ThisDevice, and is sent once it can be."
                        else -> " $n changes you made are kept on $ThisDevice, and are sent once they can be."
                    }
                    if (n > 0) retryLater()
                }
            }
        }
    }

    /** Syncs in a row that waited on the calendar, to wait longer each time it's still busy. */
    private var heldTries = 0

    /** Fetches made since a parcel was added, to see what its carrier says. */
    private var parcelTries = 0

    private fun retryLater() {
        retry?.cancel()
        retry = scope.launch {
            delay(minOf(FirstRetryMs shl minOf(retries, 5), LastRetryMs))
            retries++
            reload(quiet = true)
        }
    }

    /** Fetches again if the last fetch is a few minutes old or changes wait to be sent, as when the app comes back. */
    fun refreshIfStale() {
        if (opened && fetch?.isActive != true && (System.currentTimeMillis() - (asOf ?: 0L) > StaleAfterMs || backend.waiting > 0)) reload()
    }

    /** The phone is on a network again: what couldn't be synced may be now. */
    fun reconnected() {
        if (!opened || sync != LedgerSync.Failed) return
        retries = 0
        reload()
    }

    /** Forgets everything in memory, as when the app locks; what's kept on the phone stays. */
    fun reset() {
        generation++
        fetch?.cancel()
        soon?.cancel()
        retry?.cancel()
        retries = 0
        heldTries = 0
        backend.close()
        opened = false
        notes = emptyList()
        loaded = false
        sync = LedgerSync.Syncing
        syncProblem = null
        asOf = null
        unsaved = null
        told = 0
        pending = 0
    }

    companion object {
        private val counter = AtomicLong()
        private const val SendAfterMs = 2_000L
        private const val StaleAfterMs = 5 * 60_000L
        private const val FirstRetryMs = 30_000L
        private val ParcelWaitsMs = longArrayOf(3_000, 8_000, 20_000, 60_000, 120_000)
        private const val HeldBackMs = 5_000L
        private const val LastRetryMs = 10 * 60_000L
    }
}

/** The notes' part of the open bucket: filled by the app, read by the widget. */
interface SharedNotes {
    fun publish(notes: List<Note>)
    /** Whether the last [publish] couldn't be written, as when the phone was locked meanwhile: it's to be done again. */
    val owed: Boolean get() = false
    fun clear()
}
