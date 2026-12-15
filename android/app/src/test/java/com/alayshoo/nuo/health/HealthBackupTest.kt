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
        val store = MemoryHealthStore()
        store.write(StoreWrite(small))
        fun drain(): List<Int> {
            val sizes = mutableListOf<Int>()
            while (true) {
                val b = store.unsent(HealthSync.Batch, HealthSync.BatchBytes)
                if (b.isEmpty()) return sizes
                assertTrue(b.sumOf { it.size } <= HealthSync.BatchBytes)
                sizes += b.size
                store.sent(b)
            }
        }
        assertEquals(listOf(500, 500, 200), drain())
        val big = "x".repeat(40_000)
        store.write(StoreWrite((0 until 300).map { BackupRow("nights", "k$it", today, kotlinx.serialization.json.buildJsonObject { put("note", big) }) }))
        assertEquals(300, drain().sum())
        // Too big for the server: never sent, and not counted as waiting.
        store.write(StoreWrite(listOf(BackupRow("nights", "huge", today, kotlinx.serialization.json.buildJsonObject { put("note", "x".repeat(70_000)) }))))
        assertTrue(store.unsent(HealthSync.Batch, HealthSync.BatchBytes).isEmpty())
        assertEquals(301, store.counts(today, today)["nights"]!!.sent)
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
    fun overlappingNightsFromTwoAppsCountOnceWhenRebuilt() {
        val watch = Night(t0, t0.plusSeconds(8 * 3600), today, emptyList())
        val app = Night(t0.plusSeconds(600), t0.plusSeconds(7 * 3600), today, emptyList())
        val rows = listOf(HealthBackup.row(watch), HealthBackup.row(app))
        val data = HealthBackup.data(today, rows)
        assertEquals(listOf(watch.start), data.nights.map { it.start })
        assertEquals(8.0, data.days[HealthMetric.Sleep]!!.single().value, 0.001)
    }

    @Test
    fun theDaysLastReadingIsTheLatestNotTheFirstRead() {
        // Health Connect hands records over newest first.
        val morning = t0.plusSeconds(8 * 3600)
        val evening = t0.plusSeconds(20 * 3600)
        val day = foldDay(HealthMetric.Weight, today, listOf(evening to 71.0, morning to 70.0))
        assertEquals(71.0, day.value, 0.0)
        assertEquals(70.0, day.low!!, 0.0)
        assertEquals(70.5, foldDay(HealthMetric.HeartRate, today, listOf(evening to 71.0, morning to 70.0)).value, 0.0)
    }
}
