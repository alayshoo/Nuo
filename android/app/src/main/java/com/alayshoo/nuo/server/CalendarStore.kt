package com.alayshoo.nuo.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.CalendarActions
import com.alayshoo.nuo.ui.calendar.DemoCalendar
import com.alayshoo.nuo.ui.calendar.EventTint
import com.alayshoo.nuo.ui.calendar.HolidayCountry
import com.alayshoo.nuo.ui.calendar.IcsImport
import com.alayshoo.nuo.ui.calendar.PickedIcs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.LocalDate

/** Where the calendar's data lives: the server's calendar vault, or memory for a demo. */
interface CalendarBackend {
    suspend fun calendars(): List<Cal>
    suspend fun createCalendar(name: String, tint: EventTint): Cal
    /** A null field stays as it is. */
    suspend fun changeCalendar(id: Long, name: String?, tint: EventTint?, hidden: Boolean?): Cal
    suspend fun deleteCalendar(id: Long)
    /** Moves every event of calendar [from] into [into] and removes [from]; the one they went to. */
    suspend fun mergeCalendar(from: Long, into: Long): Cal
    suspend fun refreshCalendar(id: Long): Cal
    suspend fun subscribe(url: String, name: String, tint: EventTint): Cal
    /** The countries whose public holidays can be added, by name. */
    suspend fun holidayCountries(): List<HolidayCountry>
    suspend fun import(text: String, into: Long?, name: String, tint: EventTint): Cal
    /** Every occurrence from [from] to [to], both included; [tints] colours those with no colour of their own. */
    suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?): List<Occurrence>
    suspend fun createEvent(e: CalEvent, calendarTint: EventTint?): Long
    /** Changes event [id] from [was] to [now]: only what differs is sent, but its times and zone always when it was [moved]. */
    suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean)
    suspend fun deleteEvent(id: Long)

    // For one that keeps the calendar on the phone too (see OfflineCalendar); the rest have nothing to add.

    /** What the phone has for those days, with the changes made here; null when it keeps none. */
    suspend fun kept(from: LocalDate, to: LocalDate): CalendarSnapshot? = null
    /** Sends the changes waiting here, then gets what changed on the server. */
    suspend fun sync() {}
    /** How many changes made here the server doesn't have yet. */
    val waiting: Int get() = 0
    /** The changes the server wouldn't have, each named, with why, until the user has read of them. */
    val refused: List<String> get() = emptyList()
    /** The first [count] of [refused] have been read. */
    suspend fun refusedRead(count: Int) {}
    /** The server's ids for what was made here under another. */
    val standIns: Map<Long, Long> get() = emptyMap()
    /** Forgets what it has in memory, as when the app locks. */
    fun close() {}
}

/** The calendars and the events around today, as the server sent them at [savedAt] (epoch ms). */
data class CalendarSnapshot(val calendars: List<Cal>, val occurrences: List<Occurrence>, val savedAt: Long)

/** Keeps the last snapshot on the phone, sealed, for the next time the app opens. */
interface CalendarKeeper {
    suspend fun read(): CalendarSnapshot?
    fun keep(snapshot: CalendarSnapshot)
    /** A calendar was hidden or removed on the server: what is kept shows it no more, even if the fetch after it fails. */
    fun leaveOut(calendar: Long) {}
}

/**
 * The Calendar tab's data: the calendars, and the events in a window of
 * days around what the views show, fetched again as they move past it.
 * Changes show at once and go to the backend in order; a change that
 * fails goes back to what the server last had, and [unsaved] says why.
 * With a backend that keeps the calendar on the phone, changes are saved
 * there and sent when the server can be reached: only one the server won't
 * have fails.
 *
 * What the server sends for the days around today is also handed to
 * [keeper], and shows at once the next time the app opens, or while the
 * server can't be reached: [sync] says which of the two is on screen.
 *
 * A repeating event comes as one entry per occurrence. Changing one
 * changes them all, but for ticking a task off: a move shifts the whole series by the same amount,
 * and deleting one deletes the event.
 */
class CalendarStore(
    private val backend: CalendarBackend,
    private val scope: CoroutineScope,
    private val describe: (Throwable) -> String = { it.message ?: "Something went wrong." },
    private val keeper: CalendarKeeper? = null,
    /** Whether the app is unlocked: until then nothing is fetched or shown. */
    private val unlocked: () -> Boolean = { true },
) : CalendarActions {
    val calendars = mutableStateListOf<Cal>()
    var events: List<CalEvent> by mutableStateOf(emptyList())
        private set
    /** What went wrong with the last fetch or change, for the menu to say. Cleared by the next one that works. */
    var notice: String? by mutableStateOf(null)
        private set
    /** Whether a fetch has come back since the app was opened. */
    var loaded by mutableStateOf(false)
        private set

    /** How what is on screen stands against the server's. */
    var sync by mutableStateOf(LedgerSync.Syncing)
        internal set
    /** Why the last fetch failed, in words for the user. */
    var syncProblem: String? by mutableStateOf(null)
        internal set
    /** When what is on screen came from the server (epoch ms), if known. */
    var asOf: Long? by mutableStateOf(null)
        internal set
    /** Why the last change to an event wasn't saved, until it's been read. */
    var unsaved: String? by mutableStateOf(null)
        internal set

    /** How many changes made here the server doesn't have yet. */
    val waiting: Int get() = backend.waiting

    /** Opens the phone's file picker; set by the screen, which has one. */
    var chooser: ((PickedIcs?) -> Unit) -> Unit = { it(null) }

    /** An .ics file another app opened, while its import page is up: here, so a rotation loses none of it. */
    var openedIcs: IcsImport? by mutableStateOf(null)

    private var today: LocalDate? = null
    private var range: ClosedRange<LocalDate>? = null
    /** What the server last sent for [range]: a change that fails goes back to it. */
    private var confirmed: Pair<List<Cal>, List<Occurrence>>? = null
    /** Each entry's occurrence: the event it belongs to and where its series starts. */
    private var sources: Map<Long, Occurrence> = emptyMap()
    /** Every occurrence shown since the app was opened: a form may still be changing one that a fetch has moved. */
    private val seen = HashMap<Long, Occurrence>()
    private var generation = 0
    private var fetch: Job? = null
    private val writes = Mutex()
    /** What only the server can do can take minutes: changes don't wait behind it. */
    private val errands = Mutex()
    /** How many of the backend's refused changes [unsaved] tells of. */
    private var told = 0
    /** Tries again by itself while changes wait to be sent, less often each time. */
    private var retry: Job? = null
    private var retries = 0
    private var pending = 0
    /** A change made here is still being written down: [reset] now would lose it. */
    val saving: Boolean get() = pending > 0

    /**
     * Opens the calendar on [today]: shows what the phone kept, then fetches
     * the calendars and the events around it. Called again when the day turns.
     */
    fun open(today: LocalDate, now: Long) {
        if (!unlocked()) return
        (backend as? MemoryCalendarBackend)?.open(today, now)
        val was = this.today
        this.today = today
        if (was == null) showKept()
        // A view may have asked for its days first (see near): then this only adds today's to what is kept.
        if (range == null) load(today) else if (was != today) reload()
    }

    /** Shows what the phone kept, unless the server's came first. */
    private fun showKept() {
        val keeper = keeper ?: return
        val gen = generation
        scope.launch {
            val kept = keeper.read() ?: return@launch
            if (gen != generation || loaded || pending > 0 || confirmed != null) return@launch
            confirmed = kept.calendars to kept.occurrences
            show(kept.calendars, kept.occurrences)
            asOf = kept.savedAt.takeIf { it > 0 }
        }
    }

    /** Fetches again if the last fetch is more than a few minutes old or changes wait to be sent, as when the app comes back. */
    fun refreshIfStale() {
        if (range != null && fetch?.isActive != true && (System.currentTimeMillis() - (asOf ?: 0L) > StaleAfterMs || backend.waiting > 0)) reload()
    }

    /** The phone is on a network again: what couldn't be synced may be now. */
    fun reconnected() {
        if (range == null || sync != LedgerSync.Failed) return
        retries = 0
        reload()
    }

    private fun retryLater() {
        retry?.cancel()
        retry = scope.launch {
            delay(minOf(FirstRetryMs shl minOf(retries, 5), LastRetryMs))
            retries++
            reload(quiet = true)
        }
    }

    /** Says which changes made here the server wouldn't have: they've just gone from the screen. */
    private fun tellRefused() {
        val refused = backend.refused
        if (refused.size <= told) return
        // After what is still to be read, never in its place.
        val more = refused.drop(told).joinToString("\n")
        unsaved = listOfNotNull(unsaved, if (told == 0) "The server didn't take this:\n$more" else more).joinToString("\n")
        told = refused.size
    }

    /** What is shown and kept is what the phone has, with the changes made here. */
    private suspend fun showOwn(r: ClosedRange<LocalDate>, gen: Int) {
        val own = backend.kept(r.start, r.endInclusive) ?: return
        if (gen != generation) return
        // Refused before the app was closed or locked, and not read of yet.
        tellRefused()
        if (pending > 0) return
        confirmed = own.calendars to own.occurrences
        show(own.calendars, own.occurrences)
        asOf = own.savedAt.takeIf { it > 0 }
        // The widget shows them too, without waiting on the server.
        if (backend.waiting > 0) keep(own.calendars, own.occurrences, r, own.savedAt) { from, to -> backend.kept(from, to)?.occurrences.orEmpty() }
    }

    /** Fetches the calendars and the events around [day]. */
    fun load(day: LocalDate) {
        if (!unlocked()) return
        range = around(day)
        reload()
    }

    private fun around(day: LocalDate) = day.minusDays(Before)..day.plusDays(After)

    /** The views moved to [day]: fetches a new window once it nears the edge of this one. */
    fun near(day: LocalDate) {
        val r = range
        if (r == null || day < r.start.plusDays(Margin) || day > r.endInclusive.minusDays(Margin)) load(day)
    }

    /** Shows what the phone has, then syncs with the server, as after Nuo changed something. [quiet]: nobody asked, so it isn't shown to be trying. */
    fun reload() = reload(quiet = false)

    private fun reload(quiet: Boolean) {
        val r = range ?: return
        if (!unlocked()) return
        val gen = generation
        fetch?.cancel()
        retry?.cancel()
        if (!quiet) sync = LedgerSync.Syncing
        fetch = scope.launch {
            try {
                showOwn(r, gen)
                backend.sync()
                if (gen == generation) tellRefused()
                val cals = backend.calendars()
                val tints = cals.associate { it.id to it.tint }
                val occ = backend.occurrences(r.start, r.endInclusive) { tints[it] }
                // A change still on its way would be undone on screen: the fetch after it shows it.
                if (gen != generation || pending > 0) return@launch
                confirmed = cals to occ
                show(cals, occ)
                notice = null
                loaded = true
                val at = System.currentTimeMillis()
                asOf = at
                sync = LedgerSync.Synced
                syncProblem = null
                retries = 0
                keep(cals, occ, r, at) { from, to -> backend.occurrences(from, to) { tints[it] } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) {
                    tellRefused()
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

    /** Hands the days around today to [keeper]; with the views off elsewhere, those are fetched for it. */
    private suspend fun keep(cals: List<Cal>, occ: List<Occurrence>, shown: ClosedRange<LocalDate>, at: Long, occurrences: suspend (LocalDate, LocalDate) -> List<Occurrence>) {
        val keeper = keeper ?: return
        val home = around(today ?: return)
        val gen = generation
        val near = if (shown == home) occ else try {
            occurrences(home.start, home.endInclusive)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // What is on screen came through; the copy waits for the next fetch.
            return
        }
        if (gen == generation && pending == 0) keeper.keep(CalendarSnapshot(cals, near, at))
    }

    /** An id for one occurrence of a repeating event, the same at every fetch, and for a form restored after the app was closed. */
    private fun entryId(o: Occurrence, eventId: Long = o.eventId): Long =
        (1L shl 60) or ((eventId and 0xFFFFFFFFL) shl 28) or (o.event.start.toEpochSecond(java.time.ZoneOffset.UTC) / 60 and 0xFFFFFFFL)

    private fun shownId(o: Occurrence, eventId: Long = o.eventId): Long =
        if (o.event.rule == null && o.event.repeat == com.alayshoo.nuo.ui.calendar.Repeat.Never) eventId else entryId(o, eventId)

    /**
     * What a note keeps to stay linked to the event shown as [shown]: the
     * event itself, so a link to a repeating one covers every occurrence and
     * outlives a change to the series, and its own id once the server has
     * given it one.
     */
    fun linkKey(shown: Long): Long = settled(sources[shown]?.eventId ?: shown)

    /** [id] as the server knows it, if it was a stand-in made while offline. */
    fun settled(id: Long): Long = backend.standIns[id] ?: id

    /** What was shown as [id] before the server gave it an id of its own, for a form brought back after the app was closed. */
    private fun renamed(id: Long): Occurrence? = backend.standIns.firstNotNullOfOrNull { (stand, real) ->
        sources.values.firstOrNull { it.eventId == real && shownId(it, stand) == id }
    }

    private fun show(cals: List<Cal>, occ: List<Occurrence>) {
        val src = HashMap<Long, Occurrence>()
        events = occ.map { o ->
            val id = shownId(o)
            src[id] = o
            o.event.copy(id = id)
        }
        sources = src
        seen += src
        calendars.clear()
        calendars.addAll(cals)
    }

    /** Forgets everything, as when the app locks. */
    fun reset() {
        openedIcs = null
        generation++
        fetch?.cancel()
        retry?.cancel()
        retries = 0
        backend.close()
        events = emptyList()
        sources = emptyMap()
        seen.clear()
        calendars.clear()
        range = null
        today = null
        confirmed = null
        sync = LedgerSync.Syncing
        syncProblem = null
        asOf = null
        unsaved = null
        told = 0
        notice = null
        loaded = false
        pending = 0
    }

    private fun tintOf(calendar: Long) = calendars.firstOrNull { it.id == calendar }?.tint

    /** Runs [block] after the changes before it, then fetches again. A failure undoes what was shown and goes to [notice] and [onError]. */
    private fun write(onError: (String) -> Unit = {}, onDone: () -> Unit = {}, block: suspend () -> Unit) {
        val gen = generation
        pending++
        scope.launch {
            try {
                writes.withLock { if (gen == generation) block() }
                if (gen == generation) { notice = null; onDone() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) {
                    // The fetch after this may fail too, as when the server is away: go back to what it had now.
                    (confirmed ?: (calendars.toList() to emptyList())).let { (cals, occ) -> show(cals, occ) }
                    describe(e).let { notice = it; onError(it) }
                }
            } finally {
                // A lock since zeroed the count: this change was of the session before.
                if (gen == generation) { pending--; reload() }
            }
        }
    }

    private fun notSaved(why: String) { unsaved = if (told > 0) "$unsaved\n$why" else why }

    /** The message about the change that wasn't saved has been read. */
    fun clearUnsaved() {
        unsaved = null
        val read = told
        told = 0
        if (read > 0) scope.launch { backend.refusedRead(read) }
    }

    // Events.

    /**
     * Saves [e]: a new event, or the one with its id changed. [opened] is what
     * the form would have saved had nothing been changed on it: only what was changed on it since is sent, so
     * a fetch that came meanwhile isn't undone. A new one is shown under a
     * stand-in id until the server gives it its own: [onCreated] hears that
     * id, for whatever held on to the stand-in (a note linked to it, say).
     */
    fun save(e: CalEvent, opened: CalEvent? = null, onCreated: (Long) -> Unit = {}) {
        val src = sources[e.id] ?: opened?.let { seen[it.id] ?: renamed(it.id) }
        val was = opened ?: src?.event
        val tint = tintOf(e.calendar)
        // A form brought back after Android closed the app, its event not fetched since: made anew, there would be two.
        if (opened != null && src == null) { notSaved(NotHere); return }
        if (was == null || src == null) {
            events = events + e
            write(::notSaved) { onCreated(backend.createEvent(e, tint)) }
            return
        }
        // Its times and their zone go together: left alone on the form none are sent, and changed they all
        // are, as the form may say them in another zone (a task's in the phone's).
        val has = src.event
        val moved = e.start != was.start || e.end != was.end || e.allDay != was.allDay || e.zone != was.zone
        val from = was.copy(start = has.start, end = has.end, allDay = has.allDay, zone = has.zone)
        val to = if (moved) e else e.copy(start = has.start, end = has.end, allDay = has.allDay, zone = has.zone)
        // A later occurrence moved: the series moves from its first start by as much.
        val first = src.firstStart
        val (before, after) = if (first == null) from to to else {
            val shift = Duration.between(from.start, to.start)
            from.copy(start = first, end = first.plus(Duration.between(from.start, from.end))) to
                to.copy(start = first.plus(shift), end = first.plus(shift).plus(Duration.between(to.start, to.end)))
        }
        // Shown where it is now, which a change still on its way may have moved from where the server had it.
        val now = events.firstOrNull { it.id == e.id }
        val shown = if (moved || now == null) to else to.copy(start = now.start, end = now.end, allDay = now.allDay, zone = now.zone)
        events = events.map { if (it.id == e.id) shown else if (sources[it.id]?.eventId == src.eventId) it.copy(title = e.title, tint = e.tint, place = e.place, notes = e.notes, calendar = e.calendar) else it }
        write(::notSaved) { backend.changeEvent(src.eventId, before, after, tint, moved) }
    }

    /** Deletes [e]'s event: every occurrence of it. */
    fun delete(e: CalEvent) {
        val src = sources[e.id] ?: seen[e.id] ?: renamed(e.id)
        if (src == null) {
            if (events.none { it.id == e.id }) notSaved(NotHere)
            events = events.filter { it.id != e.id }
            return
        }
        events = events.filter { sources[it.id]?.eventId != src.eventId }
        write(::notSaved) { backend.deleteEvent(src.eventId) }
    }

    /** Ticks a task off, or back on; of a repeating one, only this occurrence. */
    fun toggle(e: CalEvent) {
        val src = sources[e.id] ?: return
        val now = !e.done
        events = events.map { if (it.id == e.id) it.copy(done = now) else it }
        // As the server has it, whose start names the occurrence: [e]'s may be on the phone's clock.
        val was = src.event.copy(done = e.done)
        write(::notSaved) { backend.changeEvent(src.eventId, was, was.copy(done = now), tintOf(e.calendar), moved = false) }
    }

    /** Shows or hides a calendar's events. */
    fun toggleHidden(c: Cal) {
        val i = calendars.indexOfFirst { it.id == c.id }.takeIf { it >= 0 } ?: return
        val hidden = !calendars[i].hidden
        calendars[i] = calendars[i].copy(hidden = hidden)
        write { backend.changeCalendar(c.id, null, null, hidden); if (hidden) keeper?.leaveOut(c.id) }
    }

    // Calendars, from the calendars page.

    private fun act(done: (String?) -> Unit, block: suspend () -> Unit) = write(onError = { done(it) }, onDone = { done(null) }, block = block)

    /** Runs what only the server can do, one at a time, then fetches again. Nothing was shown ahead of it, so what is shown goes on changing meanwhile. */
    private fun errand(done: (String?) -> Unit, block: suspend () -> Unit) {
        val gen = generation
        scope.launch {
            try {
                errands.withLock { if (gen == generation) block() }
                if (gen == generation) { notice = null; done(null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) describe(e).let { notice = it; done(it) }
            } finally {
                if (gen == generation) reload()
            }
        }
    }

    override fun create(name: String, tint: EventTint, done: (String?) -> Unit) = act(done) { backend.createCalendar(name, tint) }

    override fun subscribe(url: String, name: String, tint: EventTint, done: (String?) -> Unit) = errand(done) { backend.subscribe(url, name, tint) }

    override fun holidayCountries(done: (List<HolidayCountry>?, String?) -> Unit) {
        val gen = generation
        scope.launch {
            try {
                val list = backend.holidayCountries()
                if (gen == generation) done(list, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) done(null, describe(e))
            }
        }
    }

    override fun import(file: PickedIcs, into: Long?, name: String, tint: EventTint, done: (String?) -> Unit) =
        errand(done) { backend.import(file.text, into, name, tint) }

    override fun change(cal: Cal, done: (String?) -> Unit) {
        val was = calendars.firstOrNull { it.id == cal.id }
        act(done) {
            backend.changeCalendar(cal.id, cal.name.takeIf { it != was?.name }, cal.tint.takeIf { it != was?.tint }, cal.hidden.takeIf { it != was?.hidden })
            if (cal.hidden) keeper?.leaveOut(cal.id)
        }
    }

    override fun refresh(id: Long, done: (String?) -> Unit) = errand(done) {
        // A fetch that failed comes back on the calendar: say so on the page too.
        backend.refreshCalendar(id).error?.let { throw IllegalStateException(it) }
    }

    override fun remove(id: Long, done: (String?) -> Unit) = act(done) { backend.deleteCalendar(id); keeper?.leaveOut(id) }

    override fun merge(from: Long, into: Long, done: (String?) -> Unit) = errand(done) {
        // Hidden from now on, and so from the widget too, even if the fetch after this fails.
        if (backend.mergeCalendar(from, into).hidden) keeper?.leaveOut(from)
    }

    override fun chooseFile(picked: (PickedIcs?) -> Unit) = chooser(picked)

    companion object {
        /** The window fetched: from this many days before the day in view to this many after. */
        private const val Before = 60L
        internal const val After = 120L
        /** How close to the window's edge a view gets before the next is fetched. */
        private const val Margin = 30L
        private const val NotHere = "The event hasn't loaded on $ThisDevice. Go to its day in the calendar and try again."
        private const val StaleAfterMs = 5 * 60_000L
        private const val FirstRetryMs = 30_000L
        private const val LastRetryMs = 10 * 60_000L
    }
}

/** The calendar on the server; [call] reaches it, unlocking it first if it has to. */
abstract class ServerCalendarBackend : CalendarServer {
    protected abstract suspend fun <T> call(block: suspend (DeviceApi) -> T): T

    override suspend fun calendars() = call { it.calendars() }
    override suspend fun createCalendar(name: String, tint: EventTint) = call { it.createCalendar(name, CalendarJson.tintName(tint)) }
    override suspend fun changeCalendar(id: Long, name: String?, tint: EventTint?, hidden: Boolean?) =
        call { it.changeCalendar(id, name, tint?.let(CalendarJson::tintName), hidden) }
    override suspend fun deleteCalendar(id: Long) = call { it.deleteCalendar(id) }
    override suspend fun mergeCalendar(from: Long, into: Long) = call { it.mergeCalendar(from, into) }
    override suspend fun refreshCalendar(id: Long) = call { it.refreshCalendar(id) }
    override suspend fun subscribe(url: String, name: String, tint: EventTint) = call { it.subscribeCalendar(url, name, CalendarJson.tintName(tint)) }
    override suspend fun holidayCountries() = call { it.holidayCountries() }
    override suspend fun import(text: String, into: Long?, name: String, tint: EventTint) = call { it.importCalendar(text, into, name, CalendarJson.tintName(tint)) }
    override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) =
        call { it.calendarEvents(from, to) }.second.mapNotNull { CalendarJson.occurrence(it, tints) }
    override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?) = call { it.createEvent(CalendarJson.eventJson(e, calendarTint)) }
    override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) {
        val patch = CalendarJson.patch(was, now, calendarTint, moved)
        if (patch.isNotEmpty()) call { it.changeEvent(id, patch) }
    }
    override suspend fun deleteEvent(id: Long) = call { it.deleteEvent(id) }

    override suspend fun copy(from: LocalDate, to: LocalDate, have: String?) = try {
        call { it.calendarCopy(from, to, have) }
    } catch (e: ServerError) {
        // No such route: a server from before copies.
        if (e.code == "http_404") null else throw e
    }
    override suspend fun sendEvent(key: String, body: JsonObject) = call { it.createEvent(body, key) }
    override suspend fun sendCalendar(key: String, name: String, tint: String) = call { it.createCalendar(name, tint, key) }.id
    override suspend fun sendChange(id: Long, patch: JsonObject) = call { it.changeEvent(id, patch) }
}

/**
 * A calendar kept in memory, for a demo and for tests: repeats aren't
 * expanded. [seed] fills it the first time it's opened, around that day.
 */
class MemoryCalendarBackend(private val seed: (today: LocalDate, now: Long) -> Pair<List<Cal>, List<CalEvent>> = { _, _ -> emptyList<Cal>() to emptyList() }) : CalendarBackend {
    private val cals = mutableListOf<Cal>()
    private val all = mutableListOf<CalEvent>()
    private var next = 1L
    private var seeded = false

    /** Fills the calendar the first time, with events around [today]. */
    fun open(today: LocalDate, now: Long) {
        if (seeded) return
        seeded = true
        val (c, e) = seed(today, now)
        cals += c
        all += e
        next = maxOf(e.maxOfOrNull { it.id } ?: 0L, c.maxOfOrNull { it.id } ?: 0L) + 1
    }

    private fun counted(c: Cal) = c.copy(count = all.count { it.calendar == c.id }.takeIf { it > 0 } ?: c.count)

    override suspend fun calendars() = cals.map(::counted)
    override suspend fun createCalendar(name: String, tint: EventTint) = Cal(next++, name, tint).also { cals += it }
    override suspend fun changeCalendar(id: Long, name: String?, tint: EventTint?, hidden: Boolean?): Cal {
        val i = cals.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw ServerError(404, "calendar_not_found", null)
        cals[i] = cals[i].copy(name = name ?: cals[i].name, tint = tint ?: cals[i].tint, hidden = hidden ?: cals[i].hidden)
        return cals[i]
    }
    override suspend fun deleteCalendar(id: Long) { cals.removeAll { it.id == id }; all.removeAll { it.calendar == id } }
    override suspend fun mergeCalendar(from: Long, into: Long): Cal {
        val gone = cals.firstOrNull { it.id == from }?.let(::counted) ?: throw ServerError(404, "calendar_not_found", null)
        val i = cals.indexOfFirst { it.id == into }.takeIf { it >= 0 } ?: throw ServerError(404, "calendar_not_found", null)
        cals[i] = cals[i].copy(count = counted(cals[i]).count + gone.count)
        all.replaceAll { if (it.calendar == from) it.copy(calendar = into) else it }
        return counted(cals[i]).also { cals.removeAll { it.id == from } }
    }
    override suspend fun refreshCalendar(id: Long): Cal {
        val i = cals.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw ServerError(404, "calendar_not_found", null)
        cals[i] = cals[i].copy(refreshedAt = System.currentTimeMillis(), error = null)
        return cals[i]
    }
    override suspend fun holidayCountries() = DemoCalendar.holidayCountries
    override suspend fun subscribe(url: String, name: String, tint: EventTint) =
        Cal(next++, name.ifBlank { url.substringAfterLast('/').substringBeforeLast('.').ifEmpty { "Calendar" } }, tint, Cal.Kind.Link, url, System.currentTimeMillis()).also { c ->
            cals += c
            c.holidaysOf?.let { code -> all += DemoCalendar.holidays(code).map { (day, title) -> CalEvent(next++, title, day.atStartOfDay(), day.atStartOfDay(), allDay = true, tint = tint, calendar = c.id) } }
        }
    override suspend fun import(text: String, into: Long?, name: String, tint: EventTint): Cal {
        val n = PickedIcs("calendar.ics", text).events
        if (into != null) {
            val i = cals.indexOfFirst { it.id == into }.takeIf { it >= 0 } ?: throw ServerError(404, "calendar_not_found", null)
            cals[i] = cals[i].copy(count = cals[i].count + n)
            return cals[i]
        }
        return Cal(next++, name.ifBlank { "Imported" }, tint, count = n).also { cals += it }
    }
    override suspend fun occurrences(from: LocalDate, to: LocalDate, tints: (Long) -> EventTint?) =
        all.filter { it.lastDay >= from && it.firstDay <= to }.map { Occurrence(it, it.id, null) }
    override suspend fun createEvent(e: CalEvent, calendarTint: EventTint?): Long = next++.also { all += e.copy(id = it) }
    override suspend fun changeEvent(id: Long, was: CalEvent, now: CalEvent, calendarTint: EventTint?, moved: Boolean) {
        val i = all.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw ServerError(404, "calendar_not_found", null)
        all[i] = now.copy(id = id)
    }
    override suspend fun deleteEvent(id: Long) { all.removeAll { it.id == id } }
}
