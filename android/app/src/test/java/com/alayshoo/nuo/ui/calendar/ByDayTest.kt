package com.alayshoo.nuo.ui.calendar

import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Many days' events worked out at once are each day's own, in the same order. */
class ByDayTest {
    private val from = LocalDate.of(2026, 10, 1)

    /** A busy calendar: meetings, tasks, holidays, trips and nights out past midnight. */
    private fun events(n: Int, days: Int, seed: Int): List<CalEvent> {
        val random = Random(seed)
        return List(n) { i ->
            val start: LocalDateTime = from.plusDays(random.nextLong(-20, days + 20L)).atTime(random.nextInt(24), listOf(0, 0, 30).random(random))
            val allDay = random.nextInt(10) == 0
            val end = when (random.nextInt(12)) {
                0 -> start.plusDays(random.nextLong(1, 40))
                1 -> start.toLocalDate().plusDays(1).atStartOfDay()
                2 -> start
                3 -> start.minusDays(1)
                else -> start.plusMinutes(random.nextLong(15, 180))
            }
            CalEvent(i.toLong(), "Event $i", start, end, allDay, EventTint.entries.random(random), task = random.nextInt(5) == 0)
        }
    }

    @Test
    fun eachDayHasWhatItWouldHaveOnItsOwn() {
        repeat(30) { seed ->
            val events = events(120, 60, seed)
            val last = from.plusDays(59)
            val days = events.byDay(from, last)
            generateSequence(from) { it.plusDays(1) }.takeWhile { it <= last }.forEach { d -> assertEquals("seed $seed, $d", events.on(d), days[d].orEmpty()) }
            assertEquals(emptyList<LocalDate>(), days.keys.filter { it < from || it > last || days.getValue(it).isEmpty() })
        }
    }

    /** Prints what it costs, when asked for with NUO_BENCH. */
    @Test
    fun bench() {
        assumeTrue(System.getenv("NUO_BENCH") != null)
        val events = events(1_000, 180, 1)
        fun time(what: String, block: () -> Int) {
            var n = 0
            repeat(200) { n += block() }
            val ms = List(41) { val t = System.nanoTime(); n += block(); (System.nanoTime() - t) / 1e6 }.sorted()
            println("BENCH $what: median %.3f ms (%.3f to %.3f) [$n]".format(ms[20], ms.first(), ms.last()))
        }
        for ((what, count) in listOf("agenda, 241 days" to 241L, "month, 42 days" to 42L)) {
            time("$what, day by day") { (0 until count).sumOf { events.on(from.plusDays(it)).size } }
            time("$what, at once") { events.byDay(from, from.plusDays(count - 1)).values.sumOf { it.size } }
        }
        time("week grid, 21 columns filtered on each step of a pinch") {
            (0L until 21).sumOf { i -> val day = from.plusDays(i); events.count { !it.allDay && !it.multiDay && it.firstDay == day } }
        }
    }
}
