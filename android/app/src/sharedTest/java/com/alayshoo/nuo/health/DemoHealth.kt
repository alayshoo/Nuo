package com.alayshoo.nuo.health

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * A made-up year of health data for screenshots: a watch worn every night,
 * three runs a week, a slow walk down in weight and resting heart rate.
 * Deterministic, so the pictures don't move between runs.
 */
object DemoHealth {
    val today: LocalDate = LocalDate.of(2026, 12, 4)
    private val zone: ZoneId get() = ZoneId.systemDefault()

    fun data(cycle: Boolean = false): HealthData {
        val r = Random(11)
        val days = (364 downTo 0).map { today.minusDays(it.toLong()) }
        val out = mutableMapOf<HealthMetric, MutableList<DayValue>>()
        fun put(m: HealthMetric, d: LocalDate, v: Double, low: Double? = null, high: Double? = null) {
            out.getOrPut(m) { mutableListOf() } += DayValue(d, v, low, high)
        }
        fun at(d: LocalDate, h: Int, m: Int) = d.atTime(LocalTime.of(h, m)).atZone(zone).toInstant()

        val workouts = mutableListOf<Workout>()
        val nights = mutableListOf<Night>()
        days.forEachIndexed { i, d ->
            val t = i / 364.0
            val weekend = d.dayOfWeek == DayOfWeek.SATURDAY || d.dayOfWeek == DayOfWeek.SUNDAY
            // Workouts: runs on Tuesday, Thursday and Saturday; strength on Monday; yoga some Sundays.
            val session = when (d.dayOfWeek) {
                DayOfWeek.TUESDAY, DayOfWeek.THURSDAY -> Triple("Run", 18 to 30, 32 + r.nextInt(16))
                DayOfWeek.SATURDAY -> Triple("Run", 9 to 15, 48 + r.nextInt(25))
                DayOfWeek.MONDAY -> if (r.nextFloat() < 0.75f) Triple("Strength", 19 to 0, 40 + r.nextInt(15)) else null
                DayOfWeek.SUNDAY -> if (r.nextFloat() < 0.4f) Triple("Yoga", 10 to 0, 30 + r.nextInt(15)) else null
                else -> null
            }?.takeIf { r.nextFloat() < 0.88f && d != today }
            session?.let { (type, start, mins) ->
                val s = at(d, start.first, start.second)
                workouts += Workout(s, s.plus(Duration.ofMinutes(mins.toLong())), d, type, if (type == "Run" && d.dayOfWeek == DayOfWeek.SATURDAY) "Long run by the river" else null)
                put(HealthMetric.Exercise, d, mins.toDouble())
            }
            val run = session?.first == "Run"
            val base = if (weekend) 9800.0 else 7600.0
            var steps = base + r.nextDouble(-2200.0, 2600.0) + if (run) 5200.0 else 0.0
            if (d == today) steps = 6214.0
            put(HealthMetric.Steps, d, steps.roundToInt().toDouble())
            put(HealthMetric.Distance, d, steps * 0.00074)
            val active = steps * 0.041 + (session?.third ?: 0) * if (run) 9.5 else 5.0
            put(HealthMetric.ActiveEnergy, d, active)
            put(HealthMetric.TotalEnergy, d, 1690 + active)
            put(HealthMetric.Floors, d, (4 + r.nextInt(12)).toDouble())

            val resting = 61.5 - 4.5 * t + r.nextDouble(-1.6, 1.6)
            put(HealthMetric.RestingHeartRate, d, resting.roundToInt().toDouble())
            put(HealthMetric.HeartRate, d, resting + 14 + r.nextDouble(-2.0, 3.0), resting - 6 + r.nextDouble(-2.0, 1.0), if (run) 158 + r.nextDouble(0.0, 18.0) else 112 + r.nextDouble(0.0, 22.0))
            put(HealthMetric.Hrv, d, 41 + 8 * t + r.nextDouble(-6.0, 6.0))
            put(HealthMetric.Oxygen, d, 96.4 + r.nextDouble(0.0, 1.8))
            put(HealthMetric.Respiratory, d, 14.2 + r.nextDouble(0.0, 1.4))
            put(HealthMetric.SkinTemperature, d, r.nextDouble(-0.4, 0.4))
            if (i % 3 == 0 || d == today) put(HealthMetric.Weight, d, 78.6 - 2.7 * t + r.nextDouble(-0.35, 0.35))
            if (i % 7 == 0) put(HealthMetric.BodyFat, d, 21.4 - 2.1 * t + r.nextDouble(-0.3, 0.3))
            if (i % 5 == 0 || d == today.minusDays(1)) {
                val sys = 121 - 4 * t + r.nextDouble(-5.0, 5.0)
                put(HealthMetric.Systolic, d, sys)
                put(HealthMetric.Diastolic, d, sys - 42 + r.nextDouble(-3.0, 3.0))
            }
            if (r.nextFloat() < 0.8f) put(HealthMetric.Water, d, if (d == today) 1.1 else 1.4 + r.nextDouble(0.0, 1.2))
            if (r.nextFloat() < 0.3f) put(HealthMetric.Mindfulness, d, (5 + r.nextInt(3) * 5).toDouble())

            // The night that ends this morning.
            val bed = at(d.minusDays(1), 22, 50).plus(Duration.ofMinutes(r.nextLong(0, 75)))
            val stages = night(bed, r)
            nights += Night(bed, stages.last().end, d, stages)
        }
        out[HealthMetric.Height] = mutableListOf(DayValue(today.minusDays(200), 179.0))
        val sleep = nights.map { DayValue(it.date, it.asleep.seconds / 3600.0) }
        out[HealthMetric.Sleep] = sleep.toMutableList()

        val cycleDays = if (!cycle) emptyList() else buildList {
            var start = today.minusDays(340)
            while (!start.isAfter(today)) {
                (0 until 5).forEach { k -> add(CycleDay(start.plusDays(k.toLong()), period = true, flow = if (k in 1..2) 3 else if (k == 0) 2 else 1)) }
                add(CycleDay(start.plusDays(14), ovulation = true))
                start = start.plusDays(28 + (start.dayOfYear % 3).toLong())
            }
        }.filter { !it.date.isAfter(today) }

        return HealthData(today, out.mapValues { (_, v) -> v.sortedBy { it.date } }, nights, workouts, cycleDays, readAt = at(today, 8, 42))
    }

    /** About four sleep cycles: deep early, more REM towards morning, a few short wakes. */
    private fun night(bed: Instant, r: Random): List<SleepSpan> {
        val spans = mutableListOf<SleepSpan>()
        var t = bed
        fun add(stage: SleepStage, minutes: Int) {
            val end = t.plus(Duration.ofMinutes(minutes.toLong()))
            spans += SleepSpan(t, end, stage)
            t = end
        }
        add(SleepStage.Awake, 6 + r.nextInt(10))
        val cycles = 4 + if (r.nextFloat() < 0.5f) 1 else 0
        repeat(cycles) { c ->
            add(SleepStage.Light, 22 + r.nextInt(18))
            val deep = (38 - c * 9 + r.nextInt(8)).coerceAtLeast(0)
            if (deep > 4) add(SleepStage.Deep, deep)
            add(SleepStage.Light, 10 + r.nextInt(12))
            add(SleepStage.Rem, 12 + c * 7 + r.nextInt(8))
            if (r.nextFloat() < 0.45f) add(SleepStage.Awake, 2 + r.nextInt(5))
        }
        add(SleepStage.Light, 8 + r.nextInt(14))
        add(SleepStage.Awake, 3)
        return spans
    }
}

/**
 * A Health Connect that already said yes, with the demo year in it, read a month at a time as the
 * real one is. With [stuck], every read waits forever, for the screen that shows a first read.
 */
class DemoHealthSource(
    private val data: HealthData = DemoHealth.data(),
    private val state: HealthAvailability = HealthAvailability.Available,
    private val allowed: Boolean = true,
    private val stuck: Boolean = false,
) : HealthSource {
    private val rows by lazy { HealthBackup.rows(data, all = true) }
    override val today: LocalDate get() = data.today
    override suspend fun wanted() = HealthSources.all.flatMap { it.permissions }.toSet()
    override suspend fun availability() = state
    override suspend fun granted() = if (allowed) wanted() else emptySet()
    override suspend fun read(source: Source, from: LocalDate, to: LocalDate, page: suspend (Page) -> Unit) {
        if (stuck) kotlinx.coroutines.awaitCancellation()
        page(Page(rows.filter { it.kind in source.kinds && !it.date.isBefore(from) && !it.date.isAfter(to) }, from))
    }
    override suspend fun changesToken(sources: List<Source>) = "demo"
    override suspend fun changes(token: String, sources: List<Source>) = Changes(emptyList(), deletions = false, next = token, more = false)
}
