package com.alayshoo.nuo.bench

import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.FlowKind
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.InstitutionType
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.ui.theme.Series
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * What the Finance tab's default widgets take to work out, on six made-up
 * years of 16 products and 9,000 transactions. Only prints, and only with
 * NUO_BENCH (see [ChatStreamBench]).
 */
class FinanceBench {
    private val today = LocalDate.of(2026, 12, 15)

    private fun ledger(): Ledger {
        val random = Random(3)
        val first = today.minusYears(6)
        val days = 6 * 365
        val products = List(16) { Product(it + 1L, it % 5 + 1L, it % 4 + 1L, "Product $it") }
        val categories = List(8) { Category(it + 1L, "Category $it", if (it == 0) FlowKind.Income else FlowKind.Expense, Series.entries[it % Series.entries.size]) } +
            List(24) { Category(it + 9L, "Sub $it", if (it % 8 == 0) FlowKind.Income else FlowKind.Expense, Series.entries[it % 8 % Series.entries.size], parentId = it % 8 + 1L) }
        return Ledger(
            List(5) { Institution(it + 1L, "Bank $it", InstitutionType.Bank) },
            List(4) { AssetClass(it + 1L, "Class $it", Series.entries[it], isLiability = it == 3, sortOrder = it) },
            categories, products,
            products.flatMap { p -> List(72) { m -> Snapshot(p.id, first.plusMonths(m.toLong()), BigDecimal(1_000 + random.nextInt(9_000)), if (p.id > 12) BigDecimal(10 + m) else null) } },
            List(9_000) { i ->
                val income = random.nextInt(20) == 0
                Transaction(
                    i + 1L, random.nextLong(1, 13), first.plusDays(random.nextLong(days.toLong())), BigDecimal(if (income) random.nextInt(900, 2_500) else -random.nextInt(1, 120)),
                    "Shop ${random.nextInt(300)}", if (income) TxKind.Income else TxKind.Expense, categoryId = if (income) 1L else random.nextLong(10, 16),
                )
            },
            emptyList(), today,
        )
    }

    /** What FinanceScreen and its default widgets ask for each time they are composed. */
    private fun dashboard(a: Analytics): Int {
        var n = a.netWorthChange.toInt() + a.netWorth.size
        n += a.slices(Breakdown.AssetClass).size
        n += a.value(Metric.SavingsRate).toInt() + a.series(Metric.SavingsRate).size + a.total(Metric.Income).toInt() + a.total(Metric.Saved).toInt()
        n += a.value(Metric.Spending).toInt() + a.series(Metric.Spending).size
        n += a.flow(Metric.Income).size + a.flow(Metric.Spending).size + a.buckets.size
        n += a.stack(Breakdown.SpendingCategory).layers.size + a.stack(Breakdown.AssetClass).layers.size
        return n + a.largestExpenses(5).size + a.latest(5).size
    }

    @Test
    fun widgets() {
        assumeTrue(System.getenv("NUO_BENCH") != null)
        val ledger = ledger()
        fun time(what: String, block: () -> Int) {
            var n = 0
            repeat(40) { n += block() }
            val ms = List(31) { val t = System.nanoTime(); n += block(); (System.nanoTime() - t) / 1e6 }.sorted()
            println("BENCH $what: median %.2f ms (%.2f to %.2f) [$n]".format(ms[15], ms.first(), ms.last()))
        }
        time("a new ledger's valuator") { ledger.copy().valuator.valuesAt(today).size }
        for (p in listOf(Period.Year, Period.All)) {
            time("${p.label}, first time: net worth") { Analytics(ledger, p).netWorth.size }
            time("${p.label}, first time: everything") { dashboard(Analytics(ledger, p)) }
            val a = Analytics(ledger, p)
            time("${p.label}, composed again: everything") { dashboard(a) }
        }
    }
}
