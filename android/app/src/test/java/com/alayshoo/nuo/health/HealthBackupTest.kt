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
        val asked = mutableListOf<Int>()
        val source = object : HealthSource {
            override suspend fun wanted() = setOf("android.permission.health.READ_STEPS")
            override suspend fun availability() = HealthAvailability.Available
            override suspend fun granted() = wanted()
            override suspend fun read(granted: Set<String>, today: LocalDate, days: Int, progress: (List<KindProgress>) -> Unit): HealthData {
                asked += days
                return data
            }
        }
        val server = MemoryHealthBackup()
        kotlinx.coroutines.runBlocking { server.upload(HealthBackup.rows(data)) }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val model = HealthModel(source, scope, { data.today }) { t ->
            val (from, to) = HealthBackup.window(t)
            HealthBackup.data(t, server.rows(from, to))
        }
        model.refresh()
        assertEquals(listOf(HealthSource.FirstDays), asked)
        assertTrue(model.state is HealthState.Loaded)
        // "Read again" in the menu still reads the whole year.
        model.refresh(full = true)
        assertEquals(listOf(HealthSource.FirstDays, HealthSource.FullDays), asked)

        // With nothing kept, the first read is the month and then the year, as before.
        asked.clear()
        HealthModel(source, scope, { data.today }) { null }.refresh()
        assertEquals(listOf(HealthSource.FirstDays, HealthSource.FullDays), asked)
    }
}
