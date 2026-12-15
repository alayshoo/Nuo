package com.alayshoo.nuo.health

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The same story told to the store kept on the phone and to the one in memory: they must agree. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class HealthStoreTest {
    private val today = LocalDate.of(2026, 12, 15)

    private fun row(kind: String, d: LocalDate, v: Double) = BackupRow(kind, d.toString(), d, buildJsonObject { put("value", v) })

    @Test
    fun theDatabaseAgreesWithMemory() {
        story(MemoryHealthStore())
        story(SqliteHealthStore(ApplicationProvider.getApplicationContext()))
    }

    private fun story(store: HealthStore) {
        val d1 = today.minusDays(1)
        val d2 = today.minusDays(2)
        assertTrue(store.isEmpty())
        store.write(StoreWrite(listOf(row("steps", today, 1.0), row("steps", d1, 2.0), row("weight", d1, 70.5)), meta = mapOf("cursor.steps" to d1.toString())))
        assertFalse(store.isEmpty())
        assertEquals(d1.toString(), store.meta("cursor.steps"))
        assertEquals(3, store.unsent(10, 1 shl 20).size)

        // Sent, then one changes: only that one waits again.
        store.sent(store.rows(d2, today))
        assertTrue(store.unsent(10, 1 shl 20).isEmpty())
        store.write(StoreWrite(listOf(row("steps", today, 5.0))))
        assertEquals(listOf(today), store.unsent(10, 1 shl 20).map { it.date })
        assertEquals(KindCount(2, 1), store.counts(d2, today)["steps"])

        // A read of yesterday found no steps: gone here, and queued for the server, which had it.
        store.write(StoreWrite(emptyList(), listOf(Cleared(setOf("steps"), d1, d1))))
        assertEquals(listOf(today), store.rows(d2, today).filter { it.kind == "steps" }.map { it.date })
        assertEquals(listOf(GoneRow("steps", d1.toString(), d1)), store.gone(10))
        // The server's copy can't bring it back while that's waiting.
        store.pulled(listOf(row("steps", d1, 2.0), row("steps", d2, 3.0)))
        assertEquals(setOf(today, d2), store.rows(d2, today).filter { it.kind == "steps" }.map { it.date }.toSet())
        // Pulled rows are the server's: already backed up.
        assertEquals(KindCount(2, 1), store.counts(d2, today)["steps"])
        store.forgotten(store.gone(10))
        assertTrue(store.gone(10).isEmpty())

        // Rows kept in [keep] survive a clear, like those from earlier pages of the same read.
        store.write(StoreWrite(emptyList(), listOf(Cleared(setOf("steps"), d2, today)), keep = setOf("steps" to d2.toString())))
        assertEquals(listOf(d2), store.rows(d2, today).filter { it.kind == "steps" }.map { it.date })
        // Today's older version went up: the server forgets it.
        assertEquals(listOf(today), store.gone(10).map { it.date })
        store.forgotten(store.gone(10))

        // The server lost the weight: it goes up again.
        store.serverHas(d2, today, mapOf("steps" to mapOf(d2.toString() to row("steps", d2, 3.0).digest)))
        assertEquals(listOf("weight"), store.unsent(10, 1 shl 20).map { it.kind })

        store.write(StoreWrite(meta = mapOf("cursor.steps" to null)))
        assertNull(store.meta("cursor.steps"))
        // Pruning lets go of what the server has; a day it hasn't got yet stays until it has.
        store.write(StoreWrite(listOf(row("weight", d2, 71.0))))
        store.prune(d1)
        assertEquals(listOf("weight" to d2, "weight" to d1), store.rows(d2, today).map { it.kind to it.date }.sortedBy { it.second })

        // A cycle day read short, then the server's copy: what only the server knew is added, to go up again.
        val c = java.time.LocalDate.now().minusDays(20)
        store.write(StoreWrite(listOf(HealthBackup.row(CycleDay(c, intimacy = true)))))
        store.pulled(listOf(HealthBackup.row(CycleDay(c, period = true, flow = 3))), HealthBackup.cycleReach(java.time.LocalDate.now()))
        assertEquals(CycleDay(c, period = true, flow = 3, intimacy = true), HealthBackup.data(c, store.rows(c, c)).cycle.single())
        assertTrue(store.unsent(10, 1 shl 20).any { it.date == c })
    }
}
