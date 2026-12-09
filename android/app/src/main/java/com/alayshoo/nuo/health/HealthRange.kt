package com.alayshoo.nuo.health

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Duration
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** The range every Health chart shows. Short ranges go day by day, longer ones by week or month. */
enum class HealthPeriod(val label: String, val days: Long) {
    Week("1W", 7),
    Month("1M", 30),
    HalfYear("6M", 182),
    Year("1Y", 365),
}

/** One mark on a chart: a day, a week or a month. [value] is null where nothing was recorded. */
data class Bucket(val start: LocalDate, val end: LocalDate, val value: Double?, val low: Double? = null, val high: Double? = null)

/** What a range of days says about each metric. */
class HealthRange(val data: HealthData, val period: HealthPeriod) {
    val end: LocalDate = data.today
    /** A year starts on the 1st, eleven months back, so its total and its twelve months agree. */
    val start: LocalDate = if (period == HealthPeriod.Year) end.withDayOfMonth(1).minusMonths(11) else end.minusDays(period.days - 1)

    fun days(metric: HealthMetric): List<DayValue> =
        data.days[metric].orEmpty().filter { !it.date.isBefore(start) && !it.date.isAfter(end) }

    /** The range cut into chart marks, oldest first, every mark present even when empty. */
    fun buckets(metric: HealthMetric): List<Bucket> {
        val values = days(metric).associateBy { it.date }
        return spans().map { (from, to) ->
            val inside = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.mapNotNull { values[it] }.toList()
            Bucket(
                from, to,
                combine(metric, inside),
                inside.mapNotNull { it.low }.minOrNull(),
                inside.mapNotNull { it.high }.maxOrNull(),
            )
        }
    }

    /** Day by day for a week or a month, week by week for six months, month by month for a year. */
    fun spans(): List<Pair<LocalDate, LocalDate>> = when (period) {
        HealthPeriod.Week, HealthPeriod.Month -> (0 until period.days).map { start.plusDays(it).let { d -> d to d } }
        HealthPeriod.HalfYear -> (0 until 26).map { i -> end.minusDays(7L * (25 - i) + 6) to end.minusDays(7L * (25 - i)) }
        HealthPeriod.Year -> (11 downTo 0).map { i ->
            val first = end.withDayOfMonth(1).minusMonths(i.toLong())
            first to minOf(first.plusMonths(1).minusDays(1), end)
        }
    }

    /**
     * The range in one number: a day on average for what adds up (steps a day),
     * the average for what is measured, the latest for what only changes slowly.
     */
    fun average(metric: HealthMetric): Double? = days(metric).takeIf { it.isNotEmpty() }?.map { it.value }?.average()

    fun total(metric: HealthMetric): Double? = days(metric).takeIf { it.isNotEmpty() }?.sumOf { it.value }

    fun lowest(metric: HealthMetric): Double? = days(metric).minOfOrNull { it.low ?: it.value }
    fun highest(metric: HealthMetric): Double? = days(metric).maxOfOrNull { it.high ?: it.value }

    /** How far it moved across the range: the last reading against the first. */
    fun change(metric: HealthMetric): Double? {
        val d = days(metric)
        return if (d.size < 2) null else d.last().value - d.first().value
    }

    val nights: List<Night> get() = data.nights.filter { !it.date.isBefore(start) && !it.date.isAfter(end) }
    val workouts: List<Workout> get() = data.workouts.filter { !it.date.isBefore(start) && !it.date.isAfter(end) }
    val cycle: List<CycleDay> get() = data.cycle.filter { !it.date.isBefore(start) && !it.date.isAfter(end) }

    companion object {
        /** A mark's value from its days: the average day for sums and means, the last reading otherwise. */
        fun combine(metric: HealthMetric, days: List<DayValue>): Double? = when {
            days.isEmpty() -> null
            metric.daily == Daily.Last -> days.last().value
            else -> days.map { it.value }.average()
        }
    }
}

private val symbols = DecimalFormatSymbols(Locale.UK)
private val formats = (0..2).map { d -> DecimalFormat(if (d == 0) "#,##0" else "#,##0." + "0".repeat(d), symbols) }

/** The number alone, as this metric is usually written: "8,214", "72.4", "7h 32m". */
fun HealthMetric.figure(v: Double): String = when (this) {
    HealthMetric.Sleep -> hoursMinutes(Duration.ofSeconds((v * 3600).roundToLong()))
    HealthMetric.Exercise, HealthMetric.Mindfulness -> if (v >= 60) hoursMinutes(Duration.ofSeconds((v * 60).roundToLong())) else formats[0].format(v.roundToLong())
    else -> {
        val text = formats[decimals].format(abs(v))
        when {
            v < 0 -> "−$text"
            signed && v > 0 -> "+$text"
            else -> text
        }
    }
}

/** The unit after the figure, or nothing when the figure already says it ("7h 32m"). */
fun HealthMetric.unitAfter(v: Double): String = when {
    this == HealthMetric.Sleep -> ""
    (this == HealthMetric.Exercise || this == HealthMetric.Mindfulness) && v >= 60 -> ""
    else -> unit
}

/** Figure and unit together: "8,214 steps", "58 bpm", "7h 32m". */
fun HealthMetric.format(v: Double): String = unitAfter(v).let { u -> if (u.isEmpty()) figure(v) else if (u == "%" || u == "°C") figure(v) + u else figure(v) + " " + u }

/** A change, always signed: "+0.4 kg", "−3 bpm". */
fun HealthMetric.formatChange(v: Double): String {
    val text = format(abs(v))
    return if (v < 0) "−$text" else "+$text"
}

/** "7h 32m", "45m". */
fun hoursMinutes(d: Duration): String {
    val m = (d.seconds + 30) / 60
    return if (m >= 60) "${m / 60}h ${"%02d".format(m % 60)}m" else "${m}m"
}
