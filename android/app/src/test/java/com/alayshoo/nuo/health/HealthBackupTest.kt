package com.alayshoo.nuo.health

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlinx.serialization.json.put
import org.junit.Test

class HealthBackupTest {
    private val today = LocalDate.of(2026, 12, 4)
    private val t0 = Instant.parse("2026-12-03T23:00:00Z")

    @Test
    fun backToBackSpansOfOneStageBecomeOne() {
        val spans = (0 until 960).map { i ->
            val stage = if (i < 480) SleepStage.Light else SleepStage.Deep
            SleepSpan(t0.plusSeconds(i * 30L), t0.plusSeconds(i * 30L + 30), stage)
        }
        val merged = HealthBackup.merged(spans.shuffled())
        assertEquals(2, merged.size)
        assertEquals(t0, merged[0].start)
        assertEquals(t0.plusSeconds(480 * 30L), merged[0].end)
        assertEquals(SleepStage.Deep, merged[1].stage)
    }

    @Test
    fun aNightTooBigForTheServerIsLeftOutNotTheRest() {
        // Alternating stages can't merge: far over the server's limit for one row.
        val spans = (0 until 2000).map { i ->
            SleepSpan(t0.plusSeconds(i * 30L), t0.plusSeconds(i * 30L + 30), if (i % 2 == 0) SleepStage.Light else SleepStage.Deep)
        }
        val night = Night(t0, t0.plusSeconds(60_000), today, spans)
        val data = HealthData(today, mapOf(HealthMetric.Steps to listOf(DayValue(today, 1000.0))), nights = listOf(night))
        val rows = HealthBackup.rows(data)
        assertTrue(rows.none { it.kind == HealthBackup.Nights })
        assertEquals(1, rows.size)
    }

    @Test
    fun uploadsAreCappedByRowsAndBytes() {
        val small = (0 until 1200).map { BackupRow("steps", "k$it", today, kotlinx.serialization.json.buildJsonObject { put("value", it) }) }
        assertEquals(listOf(500, 500, 200), HealthSync.batches(small).map { it.size })
        val big = "x".repeat(40_000)
        val large = (0 until 300).map { BackupRow("nights", "k$it", today, kotlinx.serialization.json.buildJsonObject { put("note", big) }) }
        val batches = HealthSync.batches(large)
        assertEquals(300, batches.sumOf { it.size })
        assertTrue(batches.all { b -> b.sumOf { it.data.toString().length } <= HealthSync.BatchBytes })
    }

    @Test
    fun theYearRebuiltFromTheServerFingerprintsTheSame() {
        // Otherwise every open would send the whole year again.
        val data = DemoHealth.data(cycle = true)
        val rows = HealthBackup.rows(data)
        val back = HealthBackup.data(data.today, rows)
        val again = HealthBackup.rows(back)
        assertEquals(rows.associate { (it.kind to it.key) to it.digest }, again.associate { (it.kind to it.key) to it.digest })
        assertEquals(data.nights.size, back.nights.size)
        assertEquals(data.days[HealthMetric.Sleep]?.size, back.days[HealthMetric.Sleep]?.size)
        assertEquals(data.days[HealthMetric.Exercise]?.size, back.days[HealthMetric.Exercise]?.size)
    }

    @Test
    fun aRecentReadIsLaidOverWhatWasKnown() {
        val known = HealthData(
            today.minusDays(3),
            mapOf(
                HealthMetric.Steps to listOf(DayValue(today.minusDays(400), 1.0), DayValue(today.minusDays(40), 2.0), DayValue(today.minusDays(5), 3.0)),
                HealthMetric.Weight to listOf(DayValue(today.minusDays(100), 70.0)),
            ),
        )
        val from = today.minusDays(30)
        val read = HealthData(today, mapOf(HealthMetric.Steps to listOf(DayValue(today.minusDays(5), 30.0), DayValue(today, 40.0))))
        val merged = known.with(read, from)
        assertEquals(today, merged.today)
        // Older than the year: gone. Before the read: kept. In the read: the read's.
        assertEquals(listOf(2.0, 30.0, 40.0), merged.days[HealthMetric.Steps]!!.map { it.value })
        // A kind the read came back without keeps what was known.
        assertEquals(listOf(70.0), merged.days[HealthMetric.Weight]!!.map { it.value })
    }

    @Test
    fun withTheYearKeptOnlyTheLatestDaysAreRead() {
        val data = DemoHealth.data()
        val asked = java.util.Collections.synchronizedList(mutableListOf<Int>())
        var allowed = setOf("android.permission.health.READ_STEPS")
        val source = object : HealthSource {
            override suspend fun wanted() = setOf("android.permission.health.READ_STEPS", "android.permission.health.READ_SLEEP")
            override suspend fun availability() = HealthAvailability.Available
            override suspend fun granted() = allowed
            override suspend fun read(granted: Set<String>, today: LocalDate, days: Int, progress: (List<KindProgress>) -> Unit): HealthData {
                asked += days
                return data
            }
        }
        val server = MemoryHealthBackup()
        kotlinx.coroutines.runBlocking { server.upload(HealthBackup.rows(data)) }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val memo = MemoryReadMemo().apply { granted = allowed; fullAt = Instant.now() }
        fun model() = HealthModel(source, scope, { data.today }, saved = { t ->
            val (from, to) = HealthBackup.window(t)
            HealthBackup.data(t, server.rows(from, to))
        }, memo = memo)
        fun HealthModel.settle(reads: Int) {
            var waited = 0
            while (asked.size < reads && waited++ < 500) Thread.sleep(10)
            repeat(500) {
                val s = state
                if (s is HealthState.Loaded && !s.refreshing) return
                Thread.sleep(10)
            }
            error("never settled: $state")
        }

        // The year read in full lately, with these permissions: only the latest days.
        val m = model()
        m.refresh(); m.settle(1)
        assertEquals(listOf(HealthSource.FirstDays), asked.toList())
        // "Read again" in the menu still reads the whole year.
        m.refresh(full = true); m.settle(2)
        assertEquals(listOf(HealthSource.FirstDays, HealthSource.FullDays), asked.toList())

        // A new permission: the whole year, since that kind was never read.
        asked.clear()
        allowed = allowed + "android.permission.health.READ_SLEEP"
        model().apply { refresh(); settle(1) }
        assertEquals(listOf(HealthSource.FullDays), asked.toList())

        // A week since the year was last read in full: the whole year again.
        asked.clear()
        memo.fullAt = Instant.now().minus(java.time.Duration.ofDays(8))
        model().apply { refresh(); settle(1) }
        assertEquals(listOf(HealthSource.FullDays), asked.toList())

        // With nothing kept, the first read is the month and then the year, as before.
        asked.clear()
        HealthModel(source, scope, { data.today }, saved = { null }, memo = memo).apply { refresh(); settle(2) }
        assertEquals(listOf(HealthSource.FirstDays, HealthSource.FullDays), asked.toList())
    }

    @Test
    fun aKindReadInFullDropsWhatHealthConnectNoLongerHas() {
        val known = HealthData(
            today, mapOf(HealthMetric.Steps to listOf(DayValue(today.minusDays(40), 1.0), DayValue(today.minusDays(3), 2.0))),
            workouts = listOf(Workout(t0, t0.plusSeconds(600), today.minusDays(2), "Run")),
        )
        // Workouts finished reading and found none; steps timed out.
        val read = HealthData(today, emptyMap(), complete = setOf(HealthBackup.Workouts), readFrom = today.minusDays(30))
        val merged = known.with(read, today.minusDays(30))
        assertTrue(merged.workouts.isEmpty())
        assertEquals(2, merged.days[HealthMetric.Steps]!!.size)
    }

    @Test
    fun beforeTheTrustedStretchWhatTheReadDidntFindIsKept() {
        // Without the history permission, Health Connect only hands over the last 30 days.
        val known = HealthData(today, emptyMap(), workouts = listOf(
            Workout(t0.minus(java.time.Duration.ofDays(200)), t0.minus(java.time.Duration.ofDays(200)).plusSeconds(600), today.minusDays(200), "Run"),
            Workout(t0.minus(java.time.Duration.ofDays(5)), t0.minus(java.time.Duration.ofDays(5)).plusSeconds(600), today.minusDays(5), "Swim"),
        ))
        val read = HealthData(today, emptyMap(), complete = setOf(HealthBackup.Workouts), readFrom = today.minusDays(365))
        val merged = known.with(read, today.minusDays(365), today.minusDays(29))
        assertEquals(listOf("Run"), merged.workouts.map { it.type })
        assertEquals(today.minusDays(29), merged.readFrom)
    }

    @Test
    fun rowsGoneFromHealthConnectAreForgottenOnlyInTheStretchRead() {
        val server = MemoryHealthBackup()
        val old = Workout(t0.minus(java.time.Duration.ofDays(100)), t0.minus(java.time.Duration.ofDays(100)).plusSeconds(600), today.minusDays(100), "Run")
        val gone = Workout(t0, t0.plusSeconds(600), today.minusDays(2), "Swim")
        kotlinx.coroutines.runBlocking { server.upload(HealthBackup.rows(HealthData(today, emptyMap(), workouts = listOf(old, gone)))) }
        // A read of the last month that finished workouts and found none; the old one is known from before.
        val data = HealthData(today, emptyMap(), workouts = listOf(old), complete = setOf(HealthBackup.Workouts), readFrom = today.minusDays(30))
        val sync = HealthSync(server, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        sync.sync(data)
        var waited = 0
        while (sync.state !is SyncState.Synced && sync.state !is SyncState.Failed && waited++ < 500) Thread.sleep(10)
        assertTrue("${sync.state}", sync.state is SyncState.Synced)
        val left = kotlinx.coroutines.runBlocking { server.rows(today.minusDays(365), today) }
        assertEquals(listOf(old.start.toString()), left.map { it.key })
    }

    @Test
    fun aNewInstallNeverTakesTheServersDaysAsGone() {
        // The server has a workout from the old phone; this phone's Health Connect has none.
        val swim = Workout(t0.minus(java.time.Duration.ofDays(5)), t0.minus(java.time.Duration.ofDays(5)).plusSeconds(600), today.minusDays(5), "Swim")
        val server = MemoryHealthBackup()
        kotlinx.coroutines.runBlocking { server.upload(HealthBackup.rows(HealthData(today, emptyMap(), workouts = listOf(swim)))) }
        val source = object : HealthSource {
            override suspend fun wanted() = setOf("android.permission.health.READ_EXERCISE")
            override suspend fun availability() = HealthAvailability.Available
            override suspend fun granted() = wanted()
            override suspend fun read(granted: Set<String>, today: LocalDate, days: Int, progress: (List<KindProgress>) -> Unit) =
                HealthData(today, emptyMap(), complete = setOf(HealthBackup.Workouts), readFrom = today.minusDays(days - 1L))
        }
        val memo = MemoryReadMemo()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        fun loaded(full: Boolean): HealthData {
            val m = HealthModel(source, scope, { today }, saved = { t -> HealthBackup.data(t, server.rows(t.minusDays(365), t)) }, memo = memo)
            m.refresh(full = full)
            var waited = 0
            while (((m.state as? HealthState.Loaded)?.refreshing != false) && waited++ < 500) Thread.sleep(10)
            return (m.state as HealthState.Loaded).data
        }
        // First full read on this install: the swim stays, and nothing is marked as gone.
        val first = loaded(full = false)
        assertEquals(listOf("Swim"), first.workouts.map { it.type })
        assertTrue(first.readFrom!!.isAfter(today))
        assertEquals(today, memo.since)
        // Once this install has read the year, a finished read is trusted for the last 30 days since then.
        memo.since = today.minusDays(60)
        val later = loaded(full = true)
        assertTrue(later.workouts.isEmpty())
        assertEquals(today.minusDays(29), later.readFrom)
    }

    @Test
    fun nothingIsForgottenWhenNothingIsTrusted() {
        val server = MemoryHealthBackup()
        val swim = Workout(t0, t0.plusSeconds(600), today.minusDays(2), "Swim")
        kotlinx.coroutines.runBlocking { server.upload(HealthBackup.rows(HealthData(today, emptyMap(), workouts = listOf(swim)))) }
        // A first read on a new install: trusted from tomorrow, so nothing at all.
        val data = HealthData(today, emptyMap(), complete = setOf(HealthBackup.Workouts), readFrom = today.plusDays(1))
        val sync = HealthSync(server, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        sync.sync(data)
        var waited = 0
        while (sync.state !is SyncState.Synced && sync.state !is SyncState.Failed && waited++ < 500) Thread.sleep(10)
        assertTrue("${sync.state}", sync.state is SyncState.Synced)
        assertEquals(1, kotlinx.coroutines.runBlocking { server.rows(today.minusDays(365), today) }.size)
    }

    @Test
    fun aMovedNightReplacesTheOneItOverlaps() {
        val before = Night(t0, t0.plusSeconds(8 * 3600), today.minusDays(60), emptyList())
        val moved = Night(t0.plusSeconds(600), t0.plusSeconds(8 * 3600), today.minusDays(60), emptyList())
        val known = HealthData(today, emptyMap(), nights = listOf(before))
        val read = HealthData(today, emptyMap(), nights = listOf(moved), complete = setOf(HealthBackup.Nights))
        val merged = known.with(read, today.minusDays(365), today.minusDays(29))
        assertEquals(listOf(moved.start), merged.nights.map { it.start })
        assertEquals(1, merged.days[HealthMetric.Sleep]!!.size)
    }
}
