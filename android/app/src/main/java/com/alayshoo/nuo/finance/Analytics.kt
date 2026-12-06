package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import java.time.DayOfWeek
import java.time.LocalDate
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

/** A value on a date. */
data class Point(val date: LocalDate, val value: Double)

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

    /**
     * Every product's value on each snapshot date: recorded values are anchors,
     * so a product not recorded on a date still holds its latest value from before.
     */
    private val byDate: Map<LocalDate, List<Snapshot>> = run {
        val latest = LinkedHashMap<Long, Snapshot>()
        ledger.snapshots.groupBy { it.date }.toSortedMap().mapValuesTo(sortedMapOf()) { (_, recorded) ->
            recorded.forEach { latest[it.productId] = it }
            latest.values.toList()
        }
    }

    private val dates: List<LocalDate> = byDate.keys.toList().let { all ->
        // Keep the last date before the range too, so a line starts at the range's left edge.
        val inRange = all.filter { (from == null || !it.isBefore(from)) && !it.isAfter(until) }
        val before = all.lastOrNull { from != null && it.isBefore(from) }
        listOfNotNull(before) + inRange
    }

    private fun signed(s: Snapshot): Double {
        val v = s.value.toDouble()
        val liability = classes[products[s.productId]?.assetClassId]?.isLiability == true
        return if (liability) -v else v
    }

    private fun Metric.Balance.includes(p: Product): Boolean = when (this) {
        Metric.NetWorth -> true
        is Metric.AssetClassValue -> p.assetClassId == id
        is Metric.InstitutionValue -> p.institutionId == id
    }

    /** A balance metric at every snapshot date in range. */
    fun balance(metric: Metric.Balance): List<Point> = dates.map { d ->
        Point(d, byDate.getValue(d).filter { products[it.productId]?.let { p -> metric.includes(p) } == true }.sumOf(::signed))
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
        val a = amount.toDouble()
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

    /** A flow metric summed per bucket. */
    fun flow(metric: Metric.Flow): List<Point> {
        val sums = inRange.groupBy { bucketOf(it.date) }.mapValues { (_, t) -> t.sumOf { it.counts(metric) } }
        return buckets.map { Point(it, sums[it] ?: 0.0) }
    }

    fun total(metric: Metric.Flow): Double = inRange.sumOf { it.counts(metric) }

    /** Any metric over time: balances at each snapshot, flows and ratios per bucket. */
    fun series(metric: Metric): List<Point> = when (metric) {
        is Metric.Balance -> balance(metric)
        is Metric.Flow -> flow(metric)
        Metric.SavingsRate -> {
            val income = flow(Metric.Income)
            val saved = flow(Metric.Saved)
            // A bucket whose income has not arrived yet (the month just begun) has no rate; it is left off the end.
            val last = income.indexOfLast { it.value > 0 }
            (0..last).map { i -> Point(income[i].date, if (income[i].value > 0) saved[i].value / income[i].value else 0.0) }
        }
    }

    /** A metric as one figure: a balance now, a flow's total over the range, a ratio over the range. */
    fun value(metric: Metric): Double = when (metric) {
        is Metric.Balance -> balance(metric).lastOrNull()?.value ?: 0.0
        is Metric.Flow -> total(metric)
        Metric.SavingsRate -> savingsRate
    }

    /** The most recent expenses and income, newest first. */
    fun latest(n: Int): List<Transaction> =
        ledger.transactions.filter { it.kind == TxKind.Expense || it.kind == TxKind.Income }.sortedByDescending { it.date }.take(n)

    /** Share of income kept over the range. */
    val savingsRate: Double
        get() = total(Metric.Income).let { income -> if (income <= 0) 0.0 else total(Metric.Saved) / income }

    // Breakdowns.

    /** How the whole splits up today (balances) or over the range (flows), largest first. */
    fun slices(breakdown: Breakdown): List<Slice> = when (breakdown) {
        Breakdown.AssetClass -> {
            val last = byDate.values.lastOrNull().orEmpty()
            ledger.assetClasses.filter { !it.isLiability }.sortedBy { it.sortOrder }.map { c ->
                Slice("class-${c.id}", c.name, c.series, last.filter { products[it.productId]?.assetClassId == c.id }.sumOf { it.value.toDouble() })
            }.filter { it.value > 0 }
        }
        Breakdown.Institution -> {
            val last = byDate.values.lastOrNull().orEmpty()
            ledger.institutions.mapIndexed { i, inst ->
                Slice("inst-${inst.id}", inst.name, Series.entries.getOrNull(i), last.filter { products[it.productId]?.institutionId == inst.id }.sumOf(::signed))
            }.filter { it.value > 0 }.sortedByDescending { it.value }
        }
        Breakdown.SpendingCategory -> categorySlices(TxKind.Expense)
        Breakdown.IncomeSource -> categorySlices(TxKind.Income)
    }

    private fun categorySlices(kind: TxKind): List<Slice> =
        inRange.filter { it.kind == kind }
            .groupBy { ledger.topCategory(it.categoryId) }
            .mapNotNull { (c, t) -> c?.let { Slice("cat-${it.id}", it.name, it.series, kotlin.math.abs(t.sumOf { x -> x.amount.toDouble() })) } }
            .sortedBy { s -> ledger.categories.indexOfFirst { "cat-${it.id}" == s.key } }

    /** The breakdown per bucket: balances at each bucket's end, flows summed within it. */
    fun stack(breakdown: Breakdown): Stack = when (breakdown) {
        Breakdown.AssetClass, Breakdown.Institution -> {
            val keys = slices(breakdown)
            val ends = buckets.map { b -> dates.lastOrNull { it.isBefore(period.bucket.next(b)) } }
            Stack(
                buckets,
                keys.map { s ->
                    val metric = if (breakdown == Breakdown.AssetClass) Metric.AssetClassValue(s.key.removePrefix("class-").toLong())
                    else Metric.InstitutionValue(s.key.removePrefix("inst-").toLong())
                    val series = balance(metric).associate { it.date to it.value }
                    Stack.Layer(s.key, s.label, s.series, ends.map { d -> d?.let { series[it] } ?: 0.0 })
                },
            )
        }
        Breakdown.SpendingCategory, Breakdown.IncomeSource -> {
            val keys = slices(breakdown)
            Stack(
                buckets,
                keys.map { s ->
                    val id = s.key.removePrefix("cat-").toLong()
                    val sign = if (breakdown == Breakdown.IncomeSource) -1 else 1
                    val sums = inRange.filter { ledger.topCategory(it.categoryId)?.id == id }
                        .groupBy { bucketOf(it.date) }.mapValues { (_, t) -> -sign * t.sumOf { x -> x.amount.toDouble() } }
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
        val last = byDate.values.lastOrNull().orEmpty()
        return ledger.products.filter { metric.includes(it) }
            .map { p -> p to last.filter { it.productId == p.id }.sumOf(::signed) }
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
            .map { (c, t) -> Slice("cat-${c?.id}", if (c == null || c.id == categoryId) "Other ${top?.name?.lowercase() ?: ""}".trim() else c.name, null, -t.sumOf { it.amount.toDouble() }) }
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
    fun largestExpenses(n: Int): List<Transaction> =
        inRange.filter { it.kind == TxKind.Expense && it.description !in recurring }.sortedBy { it.amount }.take(n)
}
