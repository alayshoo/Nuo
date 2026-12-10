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
}
