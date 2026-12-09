package com.alayshoo.nuo.health

import com.alayshoo.nuo.ui.health.HealthWidget
import com.alayshoo.nuo.ui.health.HealthWidgetKind
import com.alayshoo.nuo.ui.health.HealthWidgetStore
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HealthRangeTest {
    private val today = LocalDate.of(2026, 12, 4)

    private fun data(vararg pairs: Pair<HealthMetric, List<DayValue>>) = HealthData(today, pairs.toMap())

    @Test
    fun weekGoesDayByDayWithGapsKept() {
        val d = data(HealthMetric.Steps to listOf(DayValue(today.minusDays(6), 1000.0), DayValue(today, 3000.0), DayValue(today.minusDays(30), 9999.0)))
        val r = HealthRange(d, HealthPeriod.Week)
        val b = r.buckets(HealthMetric.Steps)
        assertEquals(7, b.size)
        assertEquals(1000.0, b.first().value!!, 0.0)
        assertNull(b[3].value)
        assertEquals(3000.0, b.last().value!!, 0.0)
        // Only days in range count: the average day and the total.
        assertEquals(2000.0, r.average(HealthMetric.Steps)!!, 0.0)
        assertEquals(4000.0, r.total(HealthMetric.Steps)!!, 0.0)
    }

    @Test
    fun yearGoesByCalendarMonthEndingThisMonth() {
        val r = HealthRange(HealthData.empty(today), HealthPeriod.Year)
        val spans = r.spans()
        assertEquals(12, spans.size)
        assertEquals(LocalDate.of(2026, 1, 1), spans.first().first)
        assertEquals(LocalDate.of(2026, 12, 1) to today, spans.last())
    }

    @Test
    fun halfYearGoesByWeekEndingToday() {
        val spans = HealthRange(HealthData.empty(today), HealthPeriod.HalfYear).spans()
        assertEquals(26, spans.size)
        assertEquals(today, spans.last().second)
        assertEquals(today.minusDays(6), spans.last().first)
        assertEquals(spans[0].second.plusDays(1), spans[1].first)
    }

    @Test
    fun slowMetricsTakeTheLastReadingAndShowTheChange() {
        val d = data(HealthMetric.Weight to listOf(DayValue(today.minusDays(20), 80.0), DayValue(today.minusDays(10), 79.0), DayValue(today.minusDays(9), 78.6)))
        val r = HealthRange(d, HealthPeriod.Month)
        assertEquals(-1.4, r.change(HealthMetric.Weight)!!, 1e-9)
        val year = HealthRange(d, HealthPeriod.Year).buckets(HealthMetric.Weight)
        // Two readings in November's bucket: the later one stands for it.
        assertEquals(78.6, year[10].value!!, 0.0)
    }

    @Test
    fun heartRateKeepsItsSpread() {
        val d = data(HealthMetric.HeartRate to listOf(DayValue(today, 70.0, 50.0, 150.0), DayValue(today.minusDays(1), 74.0, 55.0, 120.0)))
        val r = HealthRange(d, HealthPeriod.HalfYear)
        val last = r.buckets(HealthMetric.HeartRate).last()
        assertEquals(72.0, last.value!!, 0.0)
        assertEquals(50.0, last.low!!, 0.0)
        assertEquals(150.0, last.high!!, 0.0)
        assertEquals(50.0, r.lowest(HealthMetric.HeartRate)!!, 0.0)
    }

    @Test
    fun figuresReadNaturally() {
        assertEquals("8,214 steps", HealthMetric.Steps.format(8214.0))
        assertEquals("7h 32m", HealthMetric.Sleep.format(7 + 32 / 60.0))
        assertEquals("45 min", HealthMetric.Exercise.format(45.0))
        assertEquals("1h 05m", HealthMetric.Exercise.format(65.0))
        assertEquals("97%", HealthMetric.Oxygen.format(97.2))
        assertEquals("+0.3°C", HealthMetric.SkinTemperature.format(0.3))
        assertEquals("−1.4 kg", HealthMetric.Weight.formatChange(-1.4))
    }

    @Test
    fun sleepCountsOnlyTimeAsleep() {
        val t = Instant.parse("2026-12-03T23:00:00Z")
        val night = Night(
            t, t.plus(Duration.ofHours(8)), today,
            listOf(
                SleepSpan(t, t.plus(Duration.ofMinutes(30)), SleepStage.Awake),
                SleepSpan(t.plus(Duration.ofMinutes(30)), t.plus(Duration.ofHours(8)), SleepStage.Light),
            ),
        )
        assertEquals(Duration.ofMinutes(450), night.asleep)
        assertEquals(Duration.ofHours(8), night.copy(stages = emptyList()).asleep)
    }

    @Test
    fun widgetsRoundTripAndUnknownLinesAreSkipped() {
        val ws = listOf(
            HealthWidget("a", HealthWidgetKind.Stat(HealthMetric.Hrv), 2, 1),
            HealthWidget("b", HealthWidgetKind.Trend(HealthMetric.Steps), 4, 2),
            HealthWidget("c", HealthWidgetKind.LastNight, 4, 2),
            HealthWidget("d", HealthWidgetKind.Cycle, 4, 1),
        )
        ws.forEach { assertEquals(it, HealthWidgetStore.decode(HealthWidgetStore.encode(it))) }
        assertNull(HealthWidgetStore.decode("x|2|1|stat:no-such-metric"))
        assertNull(HealthWidgetStore.decode("garbage"))
    }

    @Test
    fun overlappingSessionsCountOnce() {
        val t = java.time.Instant.parse("2026-12-03T23:00:00Z")
        val watch = t to t.plusSeconds(8 * 3600)
        val app = t.plusSeconds(600) to t.plusSeconds(7 * 3600)
        val nap = t.plusSeconds(14 * 3600) to t.plusSeconds(15 * 3600)
        val kept = listOf(app, nap, watch).distinctSpans({ it.first }, { it.second }, { java.time.Duration.between(it.first, it.second) })
        assertEquals(setOf(watch, nap), kept.toSet())
    }

    @Test
    fun yearStartsWithItsFirstMonth() {
        val r = HealthRange(HealthData.empty(today), HealthPeriod.Year)
        assertEquals(r.spans().first().first, r.start)
    }

    @Test
    fun aKindTheYearLostKeepsTheMonths() {
        val month = HealthData(today, mapOf(HealthMetric.Steps to listOf(DayValue(today, 100.0)), HealthMetric.Weight to listOf(DayValue(today, 70.0))))
        val year = HealthData(today, mapOf(HealthMetric.Steps to listOf(DayValue(today.minusDays(200), 50.0), DayValue(today, 120.0))))
        val merged = year.orFrom(month)
        assertEquals(2, merged.days[HealthMetric.Steps]!!.size)
        assertEquals(70.0, merged.days[HealthMetric.Weight]!!.single().value, 0.0)
    }
}
