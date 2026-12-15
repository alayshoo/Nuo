package com.alayshoo.nuo.health

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException

/** Why a run of the engine stopped before it ran out of work. */
sealed interface Stopped {
    /** The app went to the background: Health Connect only answers apps on screen. Carries on next time it's opened. */
    data object Background : Stopped
    /** Health Connect said Nuo had asked too much: nothing more until [until]. */
    data class RateLimited(val until: Instant) : Stopped
    /** Health Connect didn't answer in time and may still be busy: nothing more until [until]. */
    data class TimedOut(val until: Instant) : Stopped
    /** Calls kept failing: nothing more until [until]. */
    data class Failing(val message: String, val until: Instant) : Stopped
    /** Still waiting out an earlier stop. */
    data class Waiting(val until: Instant) : Stopped
}

/**
 * Calls to Health Connect, paced: a burst of [burst] goes at once, then one every [gapMs].
 * Health Connect gives each app so many calls a quarter of an hour, and counts failed ones too.
 */
class Pace(private val burst: Int = 250, private val gapMs: Long = 600) {
    private var tokens = burst.toDouble()
    private var at = System.nanoTime()

    suspend fun take() {
        while (true) {
            val now = System.nanoTime()
            tokens = minOf(burst.toDouble(), tokens + (now - at) / 1e6 / gapMs)
            at = now
            if (tokens >= 1) { tokens -= 1; return }
            delay(((1 - tokens) * gapMs).toLong().coerceAtLeast(1))
        }
    }
}

/**
 * Reads Health Connect into the [store], and keeps it up to date.
 *
 * - The year is read once, a month of one kind at a time, newest first and across every kind
 *   before going further back, one call at a time. Whatever a call brings is written straight
 *   away with how far the read has got, so a read cut short (the app put away, Health Connect
 *   busy) carries on from there, and nothing read is lost or read twice.
 * - Before any of it, Nuo takes a token from Health Connect for what changes from then on. Each
 *   later run asks what changed since and reads only the days that did.
 * - Health Connect's own refusals (too many calls, not on screen) stop the run and wait, rather
 *   than failing kind after kind and using up more calls.
 *
 * Days a read finds empty are taken as emptied in Health Connect, and their rows dropped here and
 * on the server, but only from [trustedFrom] on: Health Connect only promises the last 30 days to
 * an app without the history permission, and a new phone doesn't have the old one's days.
 */
class HealthEngine(
    private val source: HealthSource,
    private val store: HealthStore,
    private val today: () -> LocalDate,
    private val now: () -> Instant = Instant::now,
    private val pace: Pace? = Pace(),
    /** Elapsed-realtime milliseconds, which the reading screen counts in. */
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    /** Each kind as the run goes, for the screen that shows a first read. */
    var onProgress: (List<KindProgress>) -> Unit = {}
    /** After each write to the store. */
    var onWrite: () -> Unit = {}

    private val progress = LinkedHashMap<String, KindProgress>()

    private fun meta(key: String) = store.meta(key)
    private fun date(key: String) = meta(key)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    private fun put(vararg values: Pair<String, String?>) = store.write(StoreWrite(meta = values.toMap()))

    /** The oldest day Nuo reads: the start of the year the Health tab shows. */
    private fun windowStart(day: LocalDate) = day.minusDays(HealthSource.FullDays - 1L)

    /** From when an empty day is taken as emptied in Health Connect. */
    fun trustedFrom(day: LocalDate): LocalDate = maxOf(date(Since) ?: day.plusDays(1), day.minusDays(29))

    /** Oldest day still to read for [s] in the first read of the year, or null once it's all read. */
    private fun importTo(s: Source, day: LocalDate): LocalDate? {
        val cursor = date(Cursor + s.id) ?: return day
        val floor = maxOf(windowStart(day), date(Floor + s.id) ?: windowStart(day))
        return cursor.minusDays(1).takeIf { !it.isBefore(floor) }
    }

    /** Whether [s] has its latest month in. */
    private fun recentIn(s: Source, day: LocalDate): Boolean = importTo(s, day)?.isBefore(day.minusDays(Span - 1L)) ?: true

    /** Whether every kind has its latest month in (or can't be read), so the Health tab has something to show for each. */
    fun recentRead(granted: Set<String>): Boolean {
        val day = today()
        return HealthSources.granted(granted).all { s -> recentIn(s, day) || progress[s.id]?.status == KindStatus.Failed }
    }

    /** Whether anything is left to read: the rest of the year, or days that changed. */
    fun pending(granted: Set<String>): Boolean {
        val day = today()
        val sources = HealthSources.granted(granted)
        val ids = sources.map { it.id }.toSet()
        return dirty().any { it.source in ids } || sources.any { importTo(it, day) != null } || meta(SweepDue) != null
    }

    /** Whether a kind failed in the last run: reading again at once would most likely fail again. */
    val failing: Boolean get() = progress.values.any { it.status == KindStatus.Failed }

    /** The kinds that failed in the last run, and why. */
    val failed: List<KindProgress> get() = progress.values.filter { it.status == KindStatus.Failed }

    /** How much of the year is in, across the kinds [granted] allows, from 0 to 1. */
    fun coverage(granted: Set<String>): Double {
        val day = today()
        val sources = HealthSources.granted(granted)
        if (sources.isEmpty()) return 1.0
        return sources.map { s ->
            val floor = maxOf(windowStart(day), date(Floor + s.id) ?: windowStart(day))
            val total = java.time.temporal.ChronoUnit.DAYS.between(floor, day) + 1
            val cursor = date(Cursor + s.id) ?: day.plusDays(1)
            java.time.temporal.ChronoUnit.DAYS.between(maxOf(cursor, floor), day.plusDays(1)).coerceIn(0, total).toDouble() / total
        }.average()
    }

    /** When the engine may call Health Connect again, if it's waiting out a refusal. */
    fun waitingUntil(): Instant? = meta(Backoff)?.toLongOrNull()?.let(Instant::ofEpochMilli)?.takeIf { it.isAfter(now()) }

    /**
     * Reads what there is to read, with what [granted] allows; [full] reads the whole year again.
     * Returns why it stopped early, or null once there's nothing left.
     */
    suspend fun run(granted: Set<String>, full: Boolean = false): Stopped? {
        waitingUntil()?.let { return Stopped.Waiting(it) }
        val day = today()
        val sources = HealthSources.granted(granted)
        progress.clear()
        sources.forEach { s -> progress[s.id] = KindProgress(s.label, s.area, s.unit, status = if (recentIn(s, day)) KindStatus.Done else KindStatus.Waiting) }
        report()
        if (sources.isEmpty()) return null
        val history = HealthSource.HistoryPermission in granted
        val start = mutableMapOf<String, String?>()
        // Only from tomorrow: today may have records of another phone this one's Health Connect hasn't.
        if (meta(Since) == null) start[Since] = day.plusDays(1).toString()
        // The history permission newly granted: what was out of reach before is worth trying again.
        val marks = dirty().toMutableList()
        // Cycle days read short before: read again whole, and no longer put together with the server's.
        if (history && meta(History) != "true" && meta(ShortCycle) != null && sources.any { it.fields.isNotEmpty() }) {
            start[ShortCycle] = null
            marks += sources.filter { it.fields.isNotEmpty() }.map { Dirty(it.id, day.minusDays(29), day) }
        }
        // Health Connect may well have answered the older reads with nothing rather than refuse them, so
        // the import past the last 30 days is read again.
        if (history && meta(History) != "true") sources.forEach { s ->
            start[Floor + s.id] = null
            start[SpanOf + s.id] = null
            start[Cap + s.id] = null
            date(Cursor + s.id)?.let { start[Cursor + s.id] = maxOf(it, day.minusDays(29)).toString() }
        }
        start[History] = history.toString()
        // Changed days that have since aged out of the year: nothing to read there any more.
        start[DirtyKey] = encode(merge(marks).mapNotNull { clip(it, day) })
        if (full) sources.forEach { start[Cursor + it.id] = null; start[Floor + it.id] = null; start[SpanOf + it.id] = null; start[Cap + it.id] = null }
        put(*start.toList().toTypedArray())

        return try {
            follow(sources, granted, day)
            work(sources, granted, day, history)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stop(e)
        }
    }

    /** What changed since the last run, marked for reading again; and a token that covers every kind read. */
    private suspend fun follow(sources: List<Source>, granted: Set<String>, day: LocalDate) {
        // Each kind with what it's allowed: one granted more (a type of the cycle, say) is a kind the token didn't cover.
        fun sig(s: Source) = s.id + "+" + s.permissions.filter { it in granted }.sorted().joinToString("+")
        val ids = sources.map(::sig).sorted().joinToString(",")
        var token = meta(Token)
        val covered = meta(TokenSources)?.split(',')?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        val since = date(ChangesOn) ?: day
        if (token != null && sources.none { sig(it) in covered }) token = null
        if (token != null) {
            val theirs = sources.filter { sig(it) in covered }
            var swept = false
            try {
                while (true) {
                    pace?.take()
                    val c = source.changes(token!!, theirs)
                    if (c.expired) { token = null; break }
                    val marks = c.dirty.mapNotNull { d -> clip(d, day) }.toMutableList()
                    // One sweep covers every deletion of this look.
                    if (c.deletions && !swept) { marks += sweep(sources, day); swept = true }
                    store.write(StoreWrite(meta = mapOf(Token to c.next, DirtyKey to encode(merge(dirty() + marks)), ChangesOn to day.toString())))
                    token = c.next
                    if (!c.more) break
                }
            } catch (e: SecurityException) {
                if (foreground(e)) throw e
                // A permission taken back: the token no longer reads. A new one below.
                token = null
            }
            if (token == null) {
                // Changes since the last look are lost with the token: read those days again.
                val marks = sources.filter { sig(it) in covered }.map { Dirty(it.id, maxOf(since.minusDays(1), windowStart(day)), day) }
                put(Token to null, DirtyKey to encode(merge(dirty() + marks)))
            }
        }
        if (token == null || ids != meta(TokenSources)) {
            pace?.take()
            val fresh = source.changesToken(sources)
            // A kind the last token didn't cover: its whole year, from now.
            val reset = sources.filter { sig(it) !in covered }.flatMap { listOf(Cursor + it.id to null, Floor + it.id to null, SpanOf + it.id to null, Cap + it.id to null) }
            put(Token to fresh, TokenSources to ids, ChangesOn to day.toString(), *reset.toTypedArray())
        }
        if (meta(SweepDue) != null && sweepAllowed()) put(DirtyKey to encode(merge(dirty() + sweep(sources, day))))
    }

    /**
     * After deletions, which don't say what they were: the last month of everything, at most every
     * half hour. One too soon after the last is kept due, for a later run, rather than let go.
     */
    private fun sweep(sources: List<Source>, day: LocalDate): List<Dirty> {
        if (!sweepAllowed()) { put(SweepDue to "true"); return emptyList() }
        put(SweepAt to now().toEpochMilli().toString(), SweepDue to null)
        return sources.map { Dirty(it.id, day.minusDays(29), day) }
    }

    private fun sweepAllowed(): Boolean {
        val last = meta(SweepAt)?.toLongOrNull()?.let(Instant::ofEpochMilli) ?: return true
        return Duration.between(last, now()) >= Duration.ofMinutes(30)
    }

    private fun clip(d: Dirty, day: LocalDate): Dirty? {
        val from = maxOf(d.from, windowStart(day))
        val to = minOf(d.to, day)
        return if (from.isAfter(to)) null else Dirty(d.source, from, to)
    }

    private fun dirty(): List<Dirty> = decode(meta(DirtyKey))

    /** The next read: changed days first, newest first; then the year, the kind furthest behind first. */
    private fun next(sources: List<Source>, day: LocalDate, skip: Set<String>): Pair<Dirty, Boolean>? {
        val ids = sources.map { it.id }.toSet()
        // A range marked on an earlier day can reach past today's year: that part isn't read.
        dirty().filter { it.source in ids && it.source !in skip }.mapNotNull { clip(it, day) }.maxByOrNull { it.to }?.let { d ->
            // No more at once than the kind manages in time.
            val span = meta(SpanOf + d.source)?.toLongOrNull() ?: Span.toLong()
            return Dirty(d.source, maxOf(d.from, d.to.minusDays(span - 1)), d.to) to false
        }
        return sources.filter { it.id !in skip }.mapNotNull { s -> importTo(s, day)?.let { s to it } }.maxByOrNull { it.second }?.let { (s, to) ->
            val span = meta(SpanOf + s.id)?.toLongOrNull() ?: Span.toLong()
            val floor = maxOf(windowStart(day), date(Floor + s.id) ?: windowStart(day))
            Dirty(s.id, maxOf(floor, to.minusDays(span - 1)), to) to true
        }
    }

    private suspend fun work(sources: List<Source>, granted: Set<String>, day: LocalDate, history: Boolean): Stopped? {
        val skip = mutableSetOf<String>()
        val trustedAll = trustedFrom(day)
        // Kinds a single day of which timed out last time: read after the others, and their timing
        // out again doesn't end the run, so they can't hold up the rest.
        val stuck = sources.map { it.id }.filter { meta(Stuck + it) != null }.toSet()
        // A kind that fails is left for the rest of the run; the run fails only if nothing went through.
        var succeeded = false
        var failed: Exception? = null
        var timeouts = 0
        var stuckTimeouts = 0
        while (true) {
            val (read, importing) = next(sources, day, skip + stuck) ?: next(sources, day, skip) ?: break
            val s = sources.first { it.id == read.source }
            val began = clockMs()
            progress[s.id] = progress.getValue(s.id).let { it.copy(status = KindStatus.Reading, startedAt = it.startedAt ?: began) }
            report()
            val kept = HashSet<Pair<String, String>>()
            var reached: LocalDate? = null
            // Fields of the kind no longer allowed: what's kept of them stays, rather than read as gone.
            val hidden = s.fields.filterValues { it !in granted }.keys
            // A kind that reaches back before its read: without the history permission it can't past
            // the last 30 days, so its first days there aren't known whole.
            // (A day more, for a run that goes on past midnight while the source counts from the new day.)
            val reach = if (history || s.lookBack == 0L) null else day.minusDays(28 - s.lookBack)
            val trusted = reach?.let { maxOf(trustedAll, it) } ?: trustedAll
            suspend fun take(read0: Page) {
                val done = read0.doneFrom?.let { maxOf(it, read.from) }
                val carried = if (hidden.isEmpty()) read0 else Page(carry(s, hidden, read0.rows, kept, done?.let { maxOf(it, trusted) }, read.to), read0.doneFrom)
                // Whenever there's a reach line, however new the install: the server's copy may know more.
                val page = if (reach == null) carried else Page(partial(s, carried.rows, reach), carried.doneFrom)
                page.rows.forEach { kept += it.kind to it.key }
                val meta = mutableMapOf<String, String?>(ReadAt to now().toEpochMilli().toString())
                // Cycle days read short are kept that way until the server's copy is put with them.
                if (reach != null && s.fields.isNotEmpty() && page.rows.isNotEmpty()) meta[ShortCycle] = "true"
                if (done != null) {
                    reached = done
                    if (importing) meta[Cursor + s.id] = minOf(done, date(Cursor + s.id) ?: done).toString()
                    else meta[DirtyKey] = encode(dirty().flatMap { d -> if (d.source == s.id) minus(d, done, read.to) else listOf(d) })
                }
                val clearFrom = done?.let { maxOf(it, trusted) }
                val cleared = if (clearFrom != null && !clearFrom.isAfter(read.to)) listOf(Cleared(s.kinds, clearFrom, read.to)) else emptyList()
                store.write(StoreWrite(page.rows, cleared, kept, meta))
                progress[s.id] = progress.getValue(s.id).let { it.copy(count = it.count + page.rows.size) }
                report()
                onWrite()
            }
            try {
                pace?.take()
                source.read(s, read.from, read.to) { page ->
                    take(page)
                    pace?.take()
                }
                // A read that ended without saying the stretch was whole: it was, as it ended.
                if (reached != read.from) take(Page(emptyList(), read.from))
                succeeded = true
                put(Failures to null, Stuck + s.id to null)
                // A stretch cut down after a timeout grows back once a read of its whole width goes
                // through, from the next day on (a day tries a width that timed out once at most);
                // not while looking for where Health Connect's history stops, which it finds.
                val narrowed = meta(SpanOf + s.id)?.toLongOrNull()
                val width = Duration.between(read.from.atStartOfDay(), read.to.atStartOfDay()).toDays() + 1
                if (narrowed != null && width >= narrowed && (history || !read.from.isBefore(day.minusDays(29)))) {
                    val cap = meta(Cap + s.id)?.split('@')?.takeIf { it.getOrNull(1) == day.toString() }?.first()?.toLongOrNull() ?: Span.toLong()
                    put(SpanOf + s.id to minOf(narrowed * 2, cap).takeIf { it < Span }?.toString())
                }
                val finished = recentIn(s, day)
                progress[s.id] = progress.getValue(s.id).let { it.copy(status = if (finished) KindStatus.Done else KindStatus.Waiting, tookMs = clockMs() - began) }
                report()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val span = Duration.between(read.from.atStartOfDay(), read.to.atStartOfDay()).toDays() + 1
                // Too much for one call in time: a shorter stretch next time. A single day that still
                // times out is a failure of its own, below, so it can't hold up the other kinds.
                // Too much for one call in time: a shorter stretch next time. Held narrow for the day
                // only when the kind's whole width timed out; after a shorter read it grows straight back.
                if (e is HealthTimeout && span > 1) {
                    val current = meta(SpanOf + s.id)?.toLongOrNull() ?: Span.toLong()
                    val narrower = minOf(current, span / 2)
                    put(SpanOf + s.id to narrower.toString(), *(if (span >= current) arrayOf(Cap + s.id to "$narrower@$day") else emptyArray()))
                }
                // A second timeout in a run: Health Connect is busy, leave it be for now.
                // A second timeout in a run says Health Connect is busy, not that the day is stuck.
                // Stuck kinds come last, so their timing out again only cuts short what's left of them.
                val ends = e is HealthTimeout && span == 1L && (if (s.id in stuck) ++stuckTimeouts >= 2 else ++timeouts >= 2)
                if (e is HealthTimeout && span == 1L && !ends && s.id !in stuck) put(Stuck + s.id to read.to.toString())
                if (ends) {
                    progress[s.id] = progress.getValue(s.id).copy(status = KindStatus.TimedOut)
                    report()
                    throw e
                }
                if (foreground(e) || limited(e) || (e is HealthTimeout && span > 1)) {
                    progress[s.id] = progress.getValue(s.id).copy(status = if (e is HealthTimeout) KindStatus.TimedOut else KindStatus.Waiting)
                    report()
                    throw e
                }
                if (e is SecurityException && !history && read.from.isBefore(day.minusDays(29))) {
                    // Older than Health Connect lets Nuo see: narrow down to where it stops, then stop there.
                    if (importing) {
                        if (span > 1) put(SpanOf + s.id to (span / 2).toString())
                        else put(Floor + s.id to read.to.plusDays(1).toString(), SpanOf + s.id to null)
                    } else {
                        // Changed days out of reach: let go of all of them past the last 30.
                        put(DirtyKey to encode(dirty().flatMap { d -> if (d.source == s.id) minus(d, minOf(d.from, windowStart(day)), day.minusDays(30)) else listOf(d) }))
                    }
                    continue
                }
                progress[s.id] = progress.getValue(s.id).copy(status = KindStatus.Failed, error = e.message ?: e.javaClass.simpleName)
                report()
                skip += s.id
                failed = e
            }
        }
        // Rows older than the year: the server keeps them, the phone has no use for them.
        store.prune(windowStart(day))
        return failed?.takeIf { !succeeded }?.let(::stop)
    }

    /**
     * [rows] with the [hidden] fields their days had before; and, for days from [clearFrom] to [to]
     * that the read didn't bring (on this page or [kept] from earlier ones), a row of just those
     * fields where they say anything.
     */
    private fun carry(s: Source, hidden: Set<String>, rows: List<BackupRow>, kept: Set<Pair<String, String>>, clearFrom: LocalDate?, to: LocalDate): List<BackupRow> {
        val from = listOfNotNull(clearFrom, rows.minOfOrNull { it.date }).minOrNull() ?: return rows
        val last = maxOf(to, rows.maxOfOrNull { it.date } ?: to)
        val before = store.rows(from, last).filter { it.kind in s.kinds }.associateBy { it.kind to it.key }
        val out = rows.map { r ->
            val keep = before[r.kind to r.key]?.let { HealthBackup.carried(it.data, hidden) }.orEmpty()
            if (keep.isEmpty()) r else BackupRow(r.kind, r.key, r.date, kotlinx.serialization.json.JsonObject(r.data + keep))
        }.toMutableList()
        if (clearFrom != null) {
            // Not the days this read already brought, on an earlier page.
            val got = rows.mapTo(HashSet()) { it.kind to it.key } + kept
            before.values.filter { (it.kind to it.key) !in got && !it.date.isBefore(clearFrom) && !it.date.isAfter(to) }.forEach { old ->
                val keep = HealthBackup.carried(old.data, hidden)
                if (keep.isNotEmpty()) out += BackupRow(old.kind, old.key, old.date, kotlinx.serialization.json.JsonObject(keep))
            }
        }
        return out
    }

    /**
     * [rows] dated before [trusted], where the read couldn't reach back far enough to know them
     * whole, never take anything away from what's kept: the cycle's days add to what they had (a
     * period begun out of reach stays), and other kinds keep the row they had.
     */
    private fun partial(s: Source, rows: List<BackupRow>, trusted: LocalDate): List<BackupRow> {
        val early = rows.filter { it.date.isBefore(trusted) }
        if (early.isEmpty()) return rows
        val before = store.rows(early.minOf { it.date }, early.maxOf { it.date }).associateBy { it.kind to it.key }
        return rows.mapNotNull { r ->
            val old = before[r.kind to r.key]
            when {
                !r.date.isBefore(trusted) || old == null -> r
                s.fields.isEmpty() -> null
                // What the read says wins; what it doesn't say (a period begun out of reach) is kept.
                else -> BackupRow(r.kind, r.key, r.date, HealthBackup.mergeCycle(r.data, old.data))
            }
        }
    }

    /** [d] without the days [from]..[to]. */
    private fun minus(d: Dirty, from: LocalDate, to: LocalDate): List<Dirty> = listOfNotNull(
        Dirty(d.source, d.from, minOf(d.to, from.minusDays(1))).takeIf { !it.from.isAfter(it.to) },
        Dirty(d.source, maxOf(d.from, to.plusDays(1)), d.to).takeIf { !it.from.isAfter(it.to) },
    )

    private fun stop(e: Exception): Stopped {
        val at = now()
        return when {
            foreground(e) -> Stopped.Background
            limited(e) -> Stopped.RateLimited(at.plus(Duration.ofMinutes(15))).also { put(Backoff to it.until.toEpochMilli().toString()) }
            e is HealthTimeout -> Stopped.TimedOut(at.plus(Duration.ofMinutes(2))).also { put(Backoff to it.until.toEpochMilli().toString()) }
            else -> {
                val n = (meta(Failures)?.toIntOrNull() ?: 0) + 1
                val wait = Duration.ofMinutes(minOf(30L, 1L shl minOf(n - 1, 5)))
                Stopped.Failing(e.message ?: e.javaClass.simpleName, at.plus(wait)).also {
                    put(Failures to n.toString(), Backoff to it.until.toEpochMilli().toString())
                }
            }
        }
    }

    private fun report() = onProgress(progress.values.toList())

    companion object {
        /** Days in one read: a month. */
        const val Span = 31

        private const val Since = "since"
        /** Set once a cycle day was read short (without the history permission): the pull puts the server's with it. */
        const val ShortCycle = "cycle.short"
        private const val History = "history"
        private const val Cursor = "cursor."
        private const val Floor = "floor."
        private const val SpanOf = "span."
        private const val Stuck = "stuck."
        /** How wide a narrowed stretch may grow back, and the day that holds for ("15@2026-12-15"). */
        private const val Cap = "cap."
        private const val Token = "token"
        private const val TokenSources = "token.sources"
        private const val ChangesOn = "changes.on"
        private const val DirtyKey = "dirty"
        private const val SweepAt = "sweep.at"
        private const val SweepDue = "sweep.due"
        private const val Backoff = "backoff.until"
        private const val Failures = "failures"
        const val ReadAt = "read.at"

        /** Health Connect only serves apps on screen, unless they hold the background permission. */
        fun foreground(e: Throwable) = e is SecurityException && e.message.orEmpty().contains("foreground", ignoreCase = true)

        /** Too many calls: Health Connect's own wording, which varies by version. */
        fun limited(e: Throwable): Boolean {
            val m = e.message.orEmpty().lowercase()
            return "quota" in m || "rate limit" in m || "ratelimit" in m || "rate-limit" in m
        }

        internal fun merge(ranges: List<Dirty>): List<Dirty> = ranges.groupBy { it.source }.flatMap { (_, rs) ->
            val out = mutableListOf<Dirty>()
            rs.sortedBy { it.from }.forEach { r ->
                val last = out.lastOrNull()
                if (last != null && !r.from.isAfter(last.to.plusDays(1))) out[out.lastIndex] = last.copy(to = maxOf(last.to, r.to)) else out += r
            }
            out
        }

        internal fun encode(ranges: List<Dirty>): String? = ranges.takeIf { it.isNotEmpty() }?.joinToString(";") { "${it.source}|${it.from}|${it.to}" }

        internal fun decode(text: String?): List<Dirty> = text.orEmpty().split(';').mapNotNull { part ->
            val p = part.split('|')
            if (p.size != 3) null else runCatching { Dirty(p[0], LocalDate.parse(p[1]), LocalDate.parse(p[2])) }.getOrNull()
        }
    }
}
