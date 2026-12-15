package com.alayshoo.nuo.health

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthEngineTest {
    private val today = LocalDate.of(2026, 12, 15)
    private var clock = Instant.parse("2026-12-15T12:00:00Z")
    private val steps = "android.permission.health.READ_STEPS"
    private val sleep = "android.permission.health.READ_SLEEP"

    private fun day(kind: String, d: LocalDate, v: Int) = BackupRow(kind, d.toString(), d, buildJsonObject { put("value", v.toDouble()) })

    /**
     * A Health Connect for the engine: [truth] is what it holds, handed over a day per call, newest
     * first. [refuse] can turn down a read; [changes] are handed out once each.
     */
    private inner class Fake(val truth: MutableList<BackupRow>) : HealthSource {
        val reads = mutableListOf<Dirty>()
        var calls = 0
        var refuse: (Dirty, Int) -> Exception? = { _, _ -> null }
        val changes = ArrayDeque<Changes>()
        var tokens = 0

        override suspend fun wanted() = setOf(steps, sleep)
        override suspend fun availability() = HealthAvailability.Available
        override suspend fun granted() = wanted()

        /** Like Health Connect without the history permission: older days come back empty, without a word. */
        var hides: LocalDate? = null

        override suspend fun read(source: Source, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
            val r = Dirty(source.id, from, to)
            reads += r
            var d = to
            var n = 0
            while (!d.isBefore(from)) {
                calls++
                refuse(r, n++)?.let { throw it }
                val day = d
                page(Page(truth.filter { it.kind in source.kinds && it.date == day && hides?.let { h -> !day.isBefore(h) } != false }, day))
                d = d.minusDays(1)
            }
        }

        override suspend fun changesToken(sources: List<Source>): String = "t${++tokens}"
        override suspend fun changes(token: String, sources: List<Source>): Changes = changes.removeFirstOrNull() ?: Changes(emptyList(), false, token, false)
    }

    private fun year(kind: String, days: Int = 366) = (0 until days).map { day(kind, today.minusDays(it.toLong()), it) }.toMutableList()

    private fun engine(source: HealthSource, store: HealthStore) = HealthEngine(source, store, { today }, { clock }, pace = null, clockMs = { 0L })

    @Test
    fun theLatestMonthOfEveryKindComesFirstThenTheRestOfTheYear() = runBlocking {
        val fake = Fake((year("steps") + year("nights")).toMutableList())
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps, sleep)))
        // Each kind's latest month before either goes further back.
        assertEquals(setOf("steps", "nights"), fake.reads.take(2).map { it.source }.toSet())
        assertTrue(fake.reads.take(2).all { it.to == today && it.from == today.minusDays(30) })
        assertEquals(today.minusDays(61), fake.reads[2].from)
        assertEquals(366 * 2, store.rows(today.minusDays(365), today).size)
        assertFalse(e.pending(setOf(steps, sleep)))
        assertEquals(1.0, e.coverage(setOf(steps, sleep)), 0.0)
        // The next run only asks what changed.
        fake.reads.clear()
        assertNull(e.run(setOf(steps, sleep)))
        assertTrue(fake.reads.isEmpty())
    }

    @Test
    fun aReadCutShortKeepsEveryDayItGotAndCarriesOnFromThere() = runBlocking {
        val fake = Fake(year("steps"))
        fake.refuse = { _, n -> if (fake.calls > 40 && n > 0) SecurityException("Caller must be in foreground") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertEquals(Stopped.Background, e.run(setOf(steps)))
        // The first month, and the newer part of the next, are kept: nothing read is lost.
        val kept = store.rows(today.minusDays(365), today)
        assertEquals(40, kept.size)
        fake.refuse = { _, _ -> null }
        fake.reads.clear()
        assertNull(e.run(setOf(steps)))
        // It picks up the day after the last one it kept, not from today.
        assertEquals(today.minusDays(40), fake.reads.first().to)
        assertEquals(366, store.rows(today.minusDays(365), today).size)
    }

    @Test
    fun tooManyCallsStopsTheRunAndWaitsItOut() = runBlocking {
        val fake = Fake(year("steps"))
        fake.refuse = { _, _ -> if (fake.calls == 5) IllegalStateException("Request rejected: API call quota exceeded") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        val stopped = e.run(setOf(steps))
        assertTrue("$stopped", stopped is Stopped.RateLimited)
        val calls = fake.calls
        // Nothing more is asked until the wait is over: a refused call counts against the quota too.
        assertTrue(e.run(setOf(steps)) is Stopped.Waiting)
        assertEquals(calls, fake.calls)
        clock = clock.plus(Duration.ofMinutes(16))
        assertNull(e.run(setOf(steps)))
        assertEquals(366, store.rows(today.minusDays(365), today).size)
    }

    @Test
    fun onlyTheDaysThatChangedAreReadAgain() = runBlocking {
        val fake = Fake(year("steps"))
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        fake.reads.clear()
        fake.truth.removeAll { it.date == today.minusDays(3) }
        fake.truth += day("steps", today.minusDays(3), 999)
        fake.changes += Changes(listOf(Dirty("steps", today.minusDays(3), today.minusDays(3))), deletions = false, next = "t9", more = false)
        assertNull(e.run(setOf(steps)))
        assertEquals(listOf(Dirty("steps", today.minusDays(3), today.minusDays(3))), fake.reads)
        assertEquals("999.0", store.rows(today.minusDays(3), today.minusDays(3)).single().data["value"].toString())
    }

    @Test
    fun deletionsReadTheLastMonthAgainAndDropWhatsGoneOnlyWhereTrusted() = runBlocking {
        val fake = Fake(year("steps"))
        val store = MemoryHealthStore()
        // This install has read Health Connect for two months: older days may be the old phone's.
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString())))
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        store.sent(store.rows(today.minusDays(365), today))
        fake.truth.removeAll { it.date == today.minusDays(5) || it.date == today.minusDays(100) }
        fake.changes += Changes(emptyList(), deletions = true, next = "t9", more = false)
        assertNull(e.run(setOf(steps)))
        val left = store.rows(today.minusDays(365), today).map { it.date }.toSet()
        assertFalse(today.minusDays(5) in left)
        // Not read again, and older than 30 days anyway: kept.
        assertTrue(today.minusDays(100) in left)
        assertEquals(listOf(today.minusDays(5)), store.gone(10).map { it.date })
    }

    @Test
    fun aDeletionTooSoonAfterASweepIsSweptLaterNotLost() = runBlocking {
        val fake = Fake(year("steps"))
        val store = MemoryHealthStore()
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString())))
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        fake.changes += Changes(emptyList(), deletions = true, next = "t8", more = false)
        assertNull(e.run(setOf(steps)))
        // Ten minutes on, another deletion: too soon to sweep, but not forgotten.
        clock = clock.plus(Duration.ofMinutes(10))
        fake.truth.removeAll { it.date == today.minusDays(3) }
        fake.changes += Changes(emptyList(), deletions = true, next = "t9", more = false)
        assertNull(e.run(setOf(steps)))
        assertTrue(today.minusDays(3) in store.rows(today.minusDays(365), today).map { it.date })
        assertTrue(e.pending(setOf(steps)))
        clock = clock.plus(Duration.ofMinutes(25))
        assertNull(e.run(setOf(steps)))
        assertFalse(today.minusDays(3) in store.rows(today.minusDays(365), today).map { it.date })
        assertFalse(e.pending(setOf(steps)))
    }

    @Test
    fun daysOlderThanTheYearStayUntilTheServerHasThem() = runBlocking {
        val fake = Fake(year("steps"))
        val store = MemoryHealthStore()
        val old = day("steps", today.minusDays(400), 1)
        store.write(StoreWrite(rows = listOf(old)))
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        assertEquals(listOf(old), store.rows(today.minusDays(400), today.minusDays(400)))
        store.sent(listOf(old))
        assertNull(e.run(setOf(steps)))
        assertTrue(store.rows(today.minusDays(400), today.minusDays(400)).isEmpty())
    }

    @Test
    fun aCycleTypeNoLongerAllowedKeepsWhatWasReadOfIt() = runBlocking {
        val p = "android.permission.health."
        val all = setOf(p + "READ_MENSTRUATION", p + "READ_INTERMENSTRUAL_BLEEDING", p + "READ_OVULATION_TEST", p + "READ_SEXUAL_ACTIVITY")
        val d2 = today.minusDays(2)
        val d3 = today.minusDays(3)
        val fake = Fake(mutableListOf(HealthBackup.row(CycleDay(d2, period = true, ovulation = true)), HealthBackup.row(CycleDay(d3, ovulation = false))))
        val store = MemoryHealthStore()
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString())))
        val e = engine(fake, store)
        assertNull(e.run(all))
        // Ovulation tests no longer allowed: Health Connect hands over the days without them.
        fake.truth.clear()
        fake.truth += HealthBackup.row(CycleDay(d2, period = true))
        assertNull(e.run(all - (p + "READ_OVULATION_TEST")))
        val days = HealthBackup.data(today, store.rows(today.minusDays(365), today)).cycle.associateBy { it.date }
        assertEquals(CycleDay(d2, period = true, ovulation = true), days[d2])
        assertEquals(CycleDay(d3, ovulation = false), days[d3])
        assertTrue(store.gone(10).isEmpty())
    }

    @Test
    fun historyAllowedLaterReadsTheMonthsThatCameBackEmpty() = runBlocking {
        val fake = Fake(year("steps"))
        fake.hides = today.minusDays(29)
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        assertEquals(30, store.rows(today.minusDays(365), today).size)
        fake.hides = null
        assertNull(e.run(setOf(steps, HealthSource.HistoryPermission)))
        assertEquals(366, store.rows(today.minusDays(365), today).size)
    }

    @Test
    fun aNewInstallNeverDropsTheServersDays() = runBlocking {
        val fake = Fake(mutableListOf())
        val store = MemoryHealthStore()
        // Brought down from the server: this phone's Health Connect has none of it.
        store.pulled(listOf(day("steps", today.minusDays(2), 1), day("steps", today.minusDays(200), 2)))
        assertNull(engine(fake, store).run(setOf(steps)))
        assertEquals(2, store.rows(today.minusDays(365), today).size)
        assertTrue(store.gone(10).isEmpty())
    }

    @Test
    fun aLostTokenReadsAgainEverythingSinceTheLastLook() = runBlocking {
        val fake = Fake(year("steps"))
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        fake.reads.clear()
        fake.changes += Changes(emptyList(), deletions = false, next = "x", more = false, expired = true)
        assertNull(e.run(setOf(steps)))
        assertEquals(listOf(Dirty("steps", today.minusDays(1), today)), fake.reads)
        assertEquals(2, fake.tokens)
    }

    @Test
    fun withoutTheHistoryPermissionTheYearStopsWhereHealthConnectDoes() = runBlocking {
        val fake = Fake(year("steps"))
        val limit = today.minusDays(100)
        fake.refuse = { r, _ -> if (r.from.isBefore(limit)) SecurityException("Not allowed to read data older than 30 days") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        assertNull(e.run(setOf(steps)))
        assertFalse(e.pending(setOf(steps)))
        assertEquals(1.0, e.coverage(setOf(steps)), 0.0)
        val kept = store.rows(today.minusDays(365), today)
        assertEquals(limit, kept.minOf { it.date })
        // Allowed later: the rest of the year is read.
        fake.refuse = { _, _ -> null }
        assertNull(e.run(setOf(steps, HealthSource.HistoryPermission)))
        assertEquals(366, store.rows(today.minusDays(365), today).size)
    }

    @Test
    fun aDayThatAlwaysTimesOutNarrowsItsKindThenLetsTheOthersOn() = runBlocking {
        val fake = Fake((year("steps") + year("nights")).toMutableList())
        val stuck = today.minusDays(40)
        fake.refuse = { r, n -> if (r.source == "nights" && r.to.minusDays(n.toLong()) == stuck) HealthTimeout("no answer") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        var runs = 0
        while (e.run(setOf(steps, sleep)) != null) {
            clock = clock.plus(Duration.ofMinutes(3))
            assertTrue(++runs < 12)
        }
        assertEquals(366, store.rows(today.minusDays(365), today).count { it.kind == "steps" })
        // Every night up to the one that won't come.
        assertTrue(store.rows(stuck.plusDays(1), today).count { it.kind == "nights" } == 40)
    }

    @Test
    fun aStretchTooWideToReadInTimeSettlesInsteadOfTimingOutOverAndOver() = runBlocking {
        val fake = Fake(year("steps"))
        var timeouts = 0
        fake.refuse = { r, n ->
            val wide = java.time.temporal.ChronoUnit.DAYS.between(r.from, r.to) + 1 > 20
            if (wide && n == 0) { timeouts++; HealthTimeout("no answer") } else null
        }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        var runs = 0
        while (e.run(setOf(steps)) != null) {
            clock = clock.plus(Duration.ofMinutes(3))
            // A change today between runs: a narrow read that goes through says nothing of a wide one.
            fake.changes += Changes(listOf(Dirty("steps", today, today)), deletions = false, next = "t${runs + 50}", more = false)
            assertTrue(++runs < 10)
        }
        assertEquals(366, store.rows(today.minusDays(365), today).size)
        assertTrue("timed out $timeouts times", timeouts <= 2)
    }

    @Test
    fun threeKindsThatAlwaysFailDontStopTheOthersYearRuns() = runBlocking {
        val p = "android.permission.health."
        val broken = setOf(HealthMetric.Distance.key, HealthMetric.Floors.key, HealthMetric.HeartRate.key)
        val fake = Fake(year("steps"))
        fake.refuse = { r, _ -> if (r.source in broken) java.io.IOException("Binder died") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        var runs = 0
        while (e.run(setOf(steps, p + "READ_DISTANCE", p + "READ_FLOORS_CLIMBED", p + "READ_HEART_RATE")) != null) {
            clock = clock.plus(Duration.ofMinutes(31))
            assertTrue(++runs < 5)
        }
        assertEquals(366, store.rows(today.minusDays(365), today).size)
    }

    @Test
    fun twoKindsStuckOnADayDontStarveTheRest() = runBlocking {
        val p = "android.permission.health."
        val fake = Fake((year("steps") + year("nights") + year(HealthMetric.Distance.key)).toMutableList())
        val stuck = today.minusDays(3)
        fake.refuse = { r, n -> if (r.source != "steps" && r.to.minusDays(n.toLong()) == stuck) HealthTimeout("no answer") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        var runs = 0
        while (e.run(setOf(steps, sleep, p + "READ_DISTANCE")) != null) {
            clock = clock.plus(Duration.ofMinutes(3))
            assertTrue(++runs < 12)
        }
        assertEquals(366, store.rows(today.minusDays(365), today).count { it.kind == "steps" })
    }

    @Test
    fun withoutHistoryANightAtTheEdgeOfTheLast30DaysIsntTakenAsGone() = runBlocking {
        val fake = Fake(year("nights"))
        val store = MemoryHealthStore()
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString())))
        val e = engine(fake, store)
        assertNull(e.run(setOf(sleep)))
        // Health Connect can't reach back for the night that ended on the 30th day: it's missing there.
        fake.truth.removeAll { it.date == today.minusDays(29) }
        fake.changes += Changes(emptyList(), deletions = true, next = "t9", more = false)
        assertNull(e.run(setOf(sleep)))
        assertTrue(today.minusDays(29) in store.rows(today.minusDays(365), today).map { it.date })
        assertTrue(store.gone(10).isEmpty())
    }

    @Test
    fun withoutHistoryAPeriodBegunOutOfReachIsntTakenAway() = runBlocking {
        val p = "android.permission.health."
        val all = setOf(p + "READ_MENSTRUATION", p + "READ_INTERMENSTRUAL_BLEEDING", p + "READ_OVULATION_TEST", p + "READ_SEXUAL_ACTIVITY")
        val d = today.minusDays(25)
        val fake = Fake(mutableListOf(HealthBackup.row(CycleDay(d, period = true, intimacy = true))))
        val store = MemoryHealthStore()
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString())))
        val e = engine(fake, store)
        assertNull(e.run(all))
        // The period began before the last 30 days: read again, the day only has the rest.
        fake.truth.clear()
        fake.truth += HealthBackup.row(CycleDay(d, intimacy = true))
        fake.changes += Changes(emptyList(), deletions = true, next = "t9", more = false)
        assertNull(e.run(all))
        assertEquals(CycleDay(d, period = true, intimacy = true), HealthBackup.data(today, store.rows(d, d)).cycle.single())
    }

    @Test
    fun aNewInstallDoesntTakeAPeriodFromTheServersCopy() = runBlocking {
        val p = "android.permission.health."
        val all = setOf(p + "READ_MENSTRUATION", p + "READ_INTERMENSTRUAL_BLEEDING", p + "READ_OVULATION_TEST", p + "READ_SEXUAL_ACTIVITY")
        val d = today.minusDays(20)
        val store = MemoryHealthStore()
        store.pulled(listOf(HealthBackup.row(CycleDay(d, period = true, flow = 3, intimacy = true, ovulation = false))))
        // The period began before the last 30 days; a positive test came in since.
        val fake = Fake(mutableListOf(HealthBackup.row(CycleDay(d, intimacy = true, ovulation = true))))
        assertNull(engine(fake, store).run(all))
        assertEquals(CycleDay(d, period = true, flow = 3, intimacy = true, ovulation = true), HealthBackup.data(today, store.rows(d, d)).cycle.single())
    }

    @Test
    fun aLatePullAddsWhatTheServerKnewToACycleDayReadShort() {
        val d = LocalDate.now().minusDays(20)
        val store = MemoryHealthStore()
        // Read before the server's copy came down: the period began out of reach.
        store.write(StoreWrite(listOf(HealthBackup.row(CycleDay(d, intimacy = true)))))
        store.pulled(listOf(HealthBackup.row(CycleDay(d, period = true, flow = 3, ovulation = false))), HealthBackup.cycleReach(LocalDate.now()))
        assertEquals(CycleDay(d, period = true, flow = 3, intimacy = true, ovulation = false), HealthBackup.data(d, store.rows(d, d)).cycle.single())
        // And it goes up like that.
        assertEquals(1, store.unsent(10, 1 shl 20).size)
    }

    @Test
    fun aKindThatKeepsFailingDoesntHoldUpTheRest() = runBlocking {
        val fake = Fake((year("steps") + year("nights")).toMutableList())
        fake.refuse = { r, _ -> if (r.source == "nights") java.io.IOException("Binder died") else null }
        val store = MemoryHealthStore()
        val e = engine(fake, store)
        val progress = mutableListOf<List<KindProgress>>()
        e.onProgress = { progress += it }
        assertNull(e.run(setOf(steps, sleep)))
        assertEquals(366, store.rows(today.minusDays(365), today).count { it.kind == "steps" })
        assertEquals(KindStatus.Failed, progress.last().first { it.label == "Sleep" }.status)
        assertTrue(e.pending(setOf(steps, sleep)))
    }

    @Test
    fun dirtyRangesMergeAndRoundTrip() {
        val a = Dirty("steps", today.minusDays(10), today.minusDays(5))
        val b = Dirty("steps", today.minusDays(4), today)
        val c = Dirty("nights", today, today)
        val merged = HealthEngine.merge(listOf(b, c, a))
        assertEquals(setOf(Dirty("steps", today.minusDays(10), today), c), merged.toSet())
        assertEquals(merged, HealthEngine.decode(HealthEngine.encode(merged)))
    }

    @Test
    fun everythingReadIsBackedUpAndWhatsGoneIsForgotten() = runBlocking {
        val fake = Fake(year("steps", 40))
        val store = MemoryHealthStore()
        // The server's copy came down already (it had none): sending can start.
        store.write(StoreWrite(meta = mapOf("since" to today.minusDays(60).toString(), HealthModel.Pulled to "true")))
        val server = MemoryHealthBackup()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val sync = HealthSync(server, store, scope, { today })
        val e = engine(fake, store)
        e.onWrite = { sync.push() }
        assertNull(e.run(setOf(steps)))
        settle(sync)
        sync.sync(); settle(sync)
        assertEquals(40, server.rows(today.minusDays(365), today).size)
        assertEquals(0, sync.pending)
        // Gone from Health Connect: gone from the server too.
        fake.truth.removeAll { it.date == today.minusDays(1) }
        fake.changes += Changes(emptyList(), deletions = true, next = "t9", more = false)
        assertNull(e.run(setOf(steps)))
        settle(sync)
        sync.sync(); settle(sync)
        assertEquals(39, server.rows(today.minusDays(365), today).size)
        // The server lost a row: the next comparison sends it again.
        server.forget(today, today, listOf("steps" to today.toString()))
        sync.sync(); settle(sync)
        assertEquals(39, server.rows(today.minusDays(365), today).size)
    }

    private fun settle(sync: HealthSync) {
        repeat(1000) {
            if (!sync.busy) return
            Thread.sleep(10)
        }
        error("never settled: ${sync.state}")
    }
}
