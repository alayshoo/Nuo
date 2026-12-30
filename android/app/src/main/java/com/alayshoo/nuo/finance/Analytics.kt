package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters

/** The range every Finance chart shows. */
enum class Period(val label: String) {
    All("All"),
    Year("1Y"),
    YearToDate("YTD"),
    SixMonths("6M"),
    ThreeMonths("3M"),
    /** The last whole calendar month. Not on the toggle: a widget can be set to it. */
    LastMonth("Last month"),
    ;

    companion object {
        /** The ranges on the toggle. */
        val choices = listOf(All, Year, YearToDate, SixMonths, ThreeMonths)
    }

    /** Last day in range: today, or the end of last month. */
    fun until(today: LocalDate): LocalDate = when (this) {
        LastMonth -> today.withDayOfMonth(1).minusDays(1)
        else -> today
    }

    /** First day in range, or null for everything. */
    fun from(today: LocalDate): LocalDate? = when (this) {
        All -> null
        Year -> today.minusYears(1)
        YearToDate -> today.withDayOfYear(1)
        SixMonths -> today.minusMonths(6)
        ThreeMonths -> today.minusMonths(3)
        LastMonth -> today.withDayOfMonth(1).minusMonths(1)
    }

    /** How flows are summed: short ranges by week, long ones by quarter, the rest by month. */
    val bucket: Bucket
        get() = when (this) {
            ThreeMonths, LastMonth -> Bucket.Week
            All -> Bucket.Quarter
            else -> Bucket.Month
        }
}

enum class Bucket {
    Week, Month, Quarter;

    fun start(d: LocalDate): LocalDate = when (this) {
        Week -> d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        Month -> d.withDayOfMonth(1)
        Quarter -> d.withMonth((d.get(IsoFields.QUARTER_OF_YEAR) - 1) * 3 + 1).withDayOfMonth(1)
    }

    fun next(d: LocalDate): LocalDate = when (this) {
        Week -> d.plusWeeks(1)
        Month -> d.plusMonths(1)
        Quarter -> d.plusMonths(3)
    }
}

/** A value on a date. [capped] marks one held at a floor rather than its true value, drawn dotted. */
data class Point(val date: LocalDate, val value: Double, val capped: Boolean = false)

/** A savings rate, and whether it is held at the floor. */
data class Rate(val value: Double, val capped: Boolean)

/**
 * Saved over income. On very little income (under [LowIncome]) a small
 * overspend reads as thousands of percent lost, so the rate stops at −100%
 * and says it was capped.
 */
fun savingsRate(income: Double, saved: Double): Rate {
    val raw = when {
        income > 0 -> saved / income
        saved < 0 -> Double.NEGATIVE_INFINITY
        else -> 0.0
    }
    return if (income < LowIncome && raw < -1.0) Rate(-1.0, true) else Rate(raw, false)
}

/** Income under this makes a savings rate meaningless. */
const val LowIncome = 150.0

/** One part of a whole: an asset class, an institution, a category. */
data class Slice(val key: String, val label: String, val series: Series?, val value: Double)

/** Several named series over the same buckets, for stacked and grouped bars. */
data class Stack(val buckets: List<LocalDate>, val layers: List<Layer>) {
    data class Layer(val key: String, val label: String, val series: Series?, val values: List<Double>)
}

/** What a chart can plot over time or show as a single figure. */
sealed interface Metric {
    val key: String

    /** A balance: sampled at points in time. */
    sealed interface Balance : Metric
    /** A flow: summed over each bucket. */
    sealed interface Flow : Metric

    data object NetWorth : Balance { override val key = "net-worth" }
    data class AssetClassValue(val id: Long) : Balance { override val key = "class-$id" }
    data class InstitutionValue(val id: Long) : Balance { override val key = "inst-$id" }
    data class ProductValue(val id: Long) : Balance { override val key = "prod-$id" }
    data object Income : Flow { override val key = "income" }
    data object Spending : Flow { override val key = "spending" }
    data object Saved : Flow { override val key = "saved" }
    data class CategorySpending(val id: Long) : Flow { override val key = "cat-$id" }

    /** A share rather than an amount: never drawn on the same axis as money. */
    sealed interface Ratio : Metric
    /** Saved as a share of income, per period. */
    data object SavingsRate : Ratio { override val key = "savings-rate" }
}

/** How a whole is split, for donuts and stacked bars. */
enum class Breakdown(val label: String) {
    AssetClass("By asset class"),
    Institution("By institution"),
    SpendingCategory("Spending by category"),
    IncomeSource("Income by source"),
}

/** Every figure the Finance tab shows, worked out from a [Ledger] for one [Period]. */
class Analytics(val ledger: Ledger, val period: Period) {
    private val today = ledger.today
    private val from = period.from(today)
    private val until = period.until(today)
    private val products = ledger.products.associateBy { it.id }
    private val classes = ledger.assetClasses.associateBy { it.id }

    private val valuator get() = ledger.valuator
    private val fx = ledger.fx
    private val mainCurrency = ledger.currency

    /**
     * What [metric] is counted in: one product's own value stays in its own
     * currency; every other figure is in the main currency, each product and
     * transaction converted at the rate on its day.
     */
    fun currency(metric: Metric): String = (metric as? Metric.ProductValue)?.let { products[it.id]?.currency } ?: mainCurrency

    /** [v], in [productId]'s currency, in the main currency on [date]; nothing if there is no rate for it. */
    private fun toMain(productId: Long, v: Double, date: LocalDate): Double {
        val c = products[productId]?.currency ?: return v
        return if (c == mainCurrency) v else fx.convert(v, c, mainCurrency, date) ?: 0.0
    }

    private fun Map<Long, Double>.toMain(date: LocalDate): Map<Long, Double> =
        if (products.values.all { it.currency == mainCurrency }) this else mapValues { (id, v) -> toMain(id, v, date) }

    /** A transaction's amount in the main currency, at the rate on its day. */
    private val Transaction.inMain: Double get() = toMain(productId, amount.toDouble(), date)

    /**
     * The days balances are drawn at: every day of the range, or every week once
     * it runs past 400 days, from the first day anything is on record. Values
     * between recorded balances come from the transactions, as in Strata, so the
     * line follows the money rather than jumping from one statement to the next.
     */
    val days: List<LocalDate> by lazy {
        val earliest = valuator.earliest ?: return@lazy emptyList()
        val start = maxOf(from ?: earliest, earliest)
        if (start.isAfter(until)) return@lazy emptyList()
        if (ChronoUnit.DAYS.between(start, until) <= DailyUpTo) {
            generateSequence(start) { it.plusDays(1) }.takeWhile { !it.isAfter(until) }.toList()
        } else {
            val weeks = generateSequence(until) { it.minusWeeks(1) }.takeWhile { !it.isBefore(start) }.toList().reversed()
            if (weeks.first() == start) weeks else listOf(start) + weeks
        }
    }

    /** Every product's value on each of [days], in its own currency. */
    private val ownValues: List<Map<Long, Double>> by lazy { days.map(valuator::valuesAt) }

    /** Every product's value on each of [days], in the main currency. */
    private val values: List<Map<Long, Double>> by lazy { ownValues.mapIndexed { i, m -> m.toMain(days[i]) } }

    /** Every product's value at the end of the range, in the main currency. */
    private val latest: Map<Long, Double> by lazy { valuator.valuesAt(until).toMain(until) }

    private fun signed(productId: Long, value: Double): Double =
        if (classes[products[productId]?.assetClassId]?.isLiability == true) -value else value

    private fun Metric.Balance.includes(p: Product): Boolean = when (this) {
        Metric.NetWorth -> true
        is Metric.AssetClassValue -> p.assetClassId == id
        is Metric.InstitutionValue -> p.institutionId == id
        is Metric.ProductValue -> p.id == id
    }

    private fun Map<Long, Double>.total(metric: Metric.Balance): Double =
        entries.sumOf { (id, v) -> if (products[id]?.let { with(metric) { includes(it) } } == true) signed(id, v) else 0.0 }

    private val balances = HashMap<Metric.Balance, List<Point>>()

    /** A balance metric on each of [days]. */
    fun balance(metric: Metric.Balance): List<Point> = balances.getOrPut(metric) {
        // One product goes in its own currency; anything wider adds up in the main one.
        val source = if (metric is Metric.ProductValue) ownValues else values
        days.mapIndexed { i, d -> Point(d, source[i].total(metric)) }
    }

    val netWorth: List<Point> by lazy { balance(Metric.NetWorth) }
    val netWorthNow: Double get() = netWorth.lastOrNull()?.value ?: 0.0
    val netWorthChange: Double get() = netWorthNow - (netWorth.firstOrNull()?.value ?: 0.0)

    // Flows.

    /** Flows count whole buckets, so the first bar is never a sliver of a month. */
    private val flowFrom = from?.let { period.bucket.start(it) }
    // Last month counts from its first day, not from the Monday before it.
    private val countFrom = if (period == Period.LastMonth) from else flowFrom
    private val inRange = ledger.transactions.filter { (countFrom == null || !it.date.isBefore(countFrom)) && !it.date.isAfter(until) }

    private fun Transaction.counts(metric: Metric.Flow): Double {
        val a = inMain
        return when (metric) {
            Metric.Income -> if (kind == TxKind.Income) a else 0.0
            Metric.Spending -> if (kind == TxKind.Expense) -a else 0.0
            Metric.Saved -> when (kind) { TxKind.Income -> a; TxKind.Expense -> a; else -> 0.0 }
            is Metric.CategorySpending ->
                if (kind == TxKind.Expense && (categoryId == metric.id || ledger.topCategory(categoryId)?.id == metric.id)) -a else 0.0
        }
    }

    /** Bucket starts covering the range. */
    val buckets: List<LocalDate> by lazy {
        val b = period.bucket
        val first = flowFrom ?: b.start(ledger.transactions.minOfOrNull { it.date } ?: today)
        generateSequence(first) { b.next(it) }.takeWhile { !it.isAfter(until) }.toList()
    }

    private fun bucketOf(d: LocalDate) = period.bucket.start(d)

    private val byBucket: Map<LocalDate, List<Transaction>> by lazy { inRange.groupBy { bucketOf(it.date) } }

    /** What was worked out so far. The ledger never changes, and the widgets ask again each time they are composed. */
    private val kept = HashMap<Any, Any>()

    @Suppress("UNCHECKED_CAST")
    private inline fun <T : Any> once(vararg key: Any, work: () -> T): T = kept.getOrPut(key.asList()) { work() } as T

    /** A flow metric summed per bucket. */
    fun flow(metric: Metric.Flow): List<Point> = once("flow", metric) {
        val sums = byBucket.mapValues { (_, t) -> t.sumOf { it.counts(metric) } }
        buckets.map { Point(it, sums[it] ?: 0.0) }
    }

    fun total(metric: Metric.Flow): Double = once("total", metric) { inRange.sumOf { it.counts(metric) } }

    /** Any metric over time: balances at each snapshot, flows and ratios per bucket. */
    fun series(metric: Metric): List<Point> = when (metric) {
        is Metric.Balance -> balance(metric)
        is Metric.Flow -> flow(metric)
        Metric.SavingsRate -> {
            val income = flow(Metric.Income)
            val saved = flow(Metric.Saved)
            // A bucket whose income has not arrived yet (the month just begun) has no rate; it is left off the end.
            val last = income.indexOfLast { it.value > 0 }
            (0..last).map { i -> savingsRate(income[i].value, saved[i].value).let { r -> Point(income[i].date, r.value, r.capped) } }
        }
    }

    /** A metric as one figure: a balance now, a flow's total over the range, a ratio over the range. */
    fun value(metric: Metric): Double = when (metric) {
        is Metric.Balance -> balance(metric).lastOrNull()?.value ?: 0.0
        is Metric.Flow -> total(metric)
        Metric.SavingsRate -> savingsRate
    }

    /** The most recent expenses and income, newest first. */
    fun latest(n: Int): List<Transaction> = once("latest", n) {
        ledger.transactions.filter { it.kind == TxKind.Expense || it.kind == TxKind.Income }.sortedByDescending { it.date }.take(n)
    }

    /** Share of income kept over the range, capped at −100% on very little income. */
    val rate: Rate get() = savingsRate(total(Metric.Income), total(Metric.Saved))
    val savingsRate: Double get() = rate.value

    // Breakdowns.

    /** How the whole splits up today (balances) or over the range (flows), largest first. */
    fun slices(breakdown: Breakdown): List<Slice> = once("slices", breakdown) { slicesOf(breakdown) }

    private fun slicesOf(breakdown: Breakdown): List<Slice> = when (breakdown) {
        Breakdown.AssetClass -> {
            ledger.assetClasses.filter { !it.isLiability }.sortedBy { it.sortOrder }.map { c ->
                Slice("class-${c.id}", c.name, c.series, latest.entries.sumOf { (id, v) -> if (products[id]?.assetClassId == c.id) v else 0.0 })
            }.filter { it.value > 0 }
        }
        Breakdown.Institution -> {
            ledger.institutions.mapIndexed { i, inst ->
                Slice("inst-${inst.id}", inst.name, Series.entries.getOrNull(i), latest.total(Metric.InstitutionValue(inst.id)))
            }.filter { it.value > 0 }.sortedByDescending { it.value }
        }
        // A category that got back more than it spent is no part of the spending.
        Breakdown.SpendingCategory -> categorySlices(TxKind.Expense).filter { it.value > 0 }
        Breakdown.IncomeSource -> categorySlices(TxKind.Income).filter { it.value > 0 }
    }

    private fun categorySlices(kind: TxKind): List<Slice> {
        val sign = if (kind == TxKind.Expense) -1 else 1
        return inRange.filter { it.kind == kind }
            .groupBy { ledger.topCategory(it.categoryId) }
            .mapNotNull { (c, t) -> c?.let { Slice("cat-${it.id}", it.name, it.series, sign * t.sumOf { x -> x.inMain }) } }
            .sortedBy { s -> ledger.categories.indexOfFirst { "cat-${it.id}" == s.key } }
    }

    /** The breakdown per bucket: balances at each bucket's end, flows summed within it. */
    fun stack(breakdown: Breakdown): Stack = once("stack", breakdown) { stackOf(breakdown) }

    private val byTopCategory: Map<Long?, List<Transaction>> by lazy { inRange.groupBy { ledger.topCategory(it.categoryId)?.id } }

    private fun stackOf(breakdown: Breakdown): Stack = when (breakdown) {
        Breakdown.AssetClass, Breakdown.Institution -> {
            val keys = slices(breakdown)
            // Each bucket's balances as they stood on its last day.
            val ends = buckets.map { b -> minOf(period.bucket.next(b).minusDays(1), until).let { d -> valuator.valuesAt(d).toMain(d) } }
            Stack(
                buckets,
                keys.map { s ->
                    val metric = if (breakdown == Breakdown.AssetClass) Metric.AssetClassValue(s.key.removePrefix("class-").toLong())
                    else Metric.InstitutionValue(s.key.removePrefix("inst-").toLong())
                    Stack.Layer(s.key, s.label, s.series, ends.map { it.total(metric) })
                },
            )
        }
        Breakdown.SpendingCategory, Breakdown.IncomeSource -> {
            val keys = categorySlices(if (breakdown == Breakdown.SpendingCategory) TxKind.Expense else TxKind.Income)
            Stack(
                buckets,
                keys.map { s ->
                    val id = s.key.removePrefix("cat-").toLong()
                    val sign = if (breakdown == Breakdown.IncomeSource) -1 else 1
                    val sums = byTopCategory[id].orEmpty()
                        .groupBy { bucketOf(it.date) }.mapValues { (_, t) -> -sign * t.sumOf { x -> x.inMain } }
                    Stack.Layer(s.key, s.label, s.series, buckets.map { sums[it] ?: 0.0 })
                },
            )
        }
    }

    // Detail: what sits behind one figure.

    /** How a metric moved over the range: a balance from first to last, a ratio from first bucket to last. */
    fun change(metric: Metric): Double? = when (metric) {
        is Metric.Balance -> balance(metric).let { if (it.size < 2) null else it.last().value - it.first().value }
        else -> null
    }

    /** The products a balance is made of, with today's signed value, largest first. */
    fun holdings(metric: Metric.Balance): List<Pair<Product, Double>> {
        return ledger.products.filter { metric.includes(it) }
            .map { p -> p to signed(p.id, latest[p.id] ?: 0.0) }
            .filter { it.second != 0.0 }
            .sortedByDescending { it.second }
    }

    /** The transactions a flow counts in range, newest first. */
    fun transactions(metric: Metric.Flow): List<Transaction> =
        inRange.filter { it.counts(metric) != 0.0 }.sortedWith(compareByDescending<Transaction> { it.date }.thenByDescending { it.id })

    /** Where a category's spending went: its sub-categories over the range, largest first. */
    fun subcategorySlices(categoryId: Long): List<Slice> {
        val top = ledger.category(categoryId)
        return inRange.filter { it.kind == TxKind.Expense && ledger.topCategory(it.categoryId)?.id == categoryId }
            .groupBy { ledger.category(it.categoryId) }
            .map { (c, t) -> Slice("cat-${c?.id}", if (c == null || c.id == categoryId) "Other ${top?.name?.lowercase() ?: ""}".trim() else c.name, null, -t.sumOf { it.inMain }) }
            .sortedByDescending { it.value }
    }

    /**
     * Regulars, which are not one-offs: paid in at least three months and in most
     * of the months since first seen (rent, bills whose amount moves with the
     * season, subscriptions, the weekly shop), or at about the same amount each
     * time. A trip or a new laptop now and then stays a one-off.
     */
    private val recurring: Set<String> by lazy {
        ledger.transactions.groupBy { it.description }
            .filterValues { t ->
                val months = t.map { it.date.withDayOfMonth(1) }.distinct()
                if (months.size < 3) return@filterValues false
                val span = java.time.temporal.ChronoUnit.MONTHS.between(months.min(), today.withDayOfMonth(1)) + 1
                val steady = t.maxOf { it.amount.abs() }.toDouble() <= 1.25 * t.minOf { it.amount.abs() }.toDouble()
                steady || months.size * 2 >= span
            }
            .keys
    }

    /** The biggest one-off expenses in range; recurring bills are left out, or rent would fill the list. */
    fun largestExpenses(n: Int): List<Transaction> = once("largest", n) {
        inRange.filter { it.kind == TxKind.Expense && it.description !in recurring }.sortedBy { it.amount }.take(n)
    }

    private companion object {
        /** Longest range drawn day by day; longer ones go week by week. */
        const val DailyUpTo = 400L
    }
}
