package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import java.math.BigDecimal
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** Figures kept from one ask to the next are the ones worked out afresh, whatever was asked before. */
class AnalyticsTest {
    private val ledger = DemoLedger.ledger

    private fun figures(a: Analytics): List<Pair<String, Any>> = buildList {
        val flows = listOf(Metric.Income, Metric.Spending, Metric.Saved) + ledger.categories.map { Metric.CategorySpending(it.id) }
        for (m in flows) { add("flow ${m.key}" to a.flow(m)); add("total ${m.key}" to a.total(m)) }
        for (b in Breakdown.entries) { add("slices $b" to a.slices(b)); add("stack $b" to a.stack(b)) }
        for (n in listOf(3, 5)) { add("latest $n" to a.latest(n)); add("largest $n" to a.largestExpenses(n)) }
        add("rate" to a.series(Metric.SavingsRate)); add("net worth" to a.netWorth)
    }

    @Test
    fun askedAgainOrInAnotherOrderTheFiguresAreTheSame() {
        for (p in Period.entries) {
            val kept = ledger.analytics(p)
            val first = figures(kept)
            assertEquals(first, figures(kept))
            // Each figure alone on an Analytics of its own, with nothing kept from another.
            first.forEachIndexed { i, (what, value) -> if (i % 4 == 0) assertEquals("$p, $what", value, figures(Analytics(ledger, p))[i].second) }
        }
    }

    /** The spending in each category's stack, added up here the plain way. */
    @Test
    fun aCategorysBarsAreItsTransactions() {
        val a = Analytics(ledger, Period.All)
        val stack = a.stack(Breakdown.SpendingCategory)
        for (layer in stack.layers) {
            val id = layer.key.removePrefix("cat-").toLong()
            val plain = stack.buckets.map { b ->
                ledger.transactions.filter { ledger.topCategory(it.categoryId)?.id == id && it.date <= ledger.today && Period.All.bucket.start(it.date) == b }
                    .sumOf { -(ledger.fx.convert(it.amount.toDouble(), ledger.products.first { p -> p.id == it.productId }.currency, ledger.currency, it.date) ?: 0.0) }
            }
            layer.values.zip(plain).forEach { (x, y) -> assertEquals(layer.label, y, x, 1e-6) }
        }
    }

    @Test
    fun aChangedLedgerStartsAfresh() {
        val before = ledger.analytics(Period.All)
        assertSame(before, ledger.analytics(Period.All))
        val spent = before.total(Metric.Spending)
        val t = ledger.transactions.first { it.kind == TxKind.Expense && ledger.products.first { p -> p.id == it.productId }.currency == ledger.currency }
        val changed = ledger.copy(transactions = ledger.transactions.map { if (it === t) it.copy(amount = it.amount - BigDecimal(100)) else it })
        assertNotSame(before, changed.analytics(Period.All))
        assertEquals(spent + 100, changed.analytics(Period.All).total(Metric.Spending), 1e-6)
    }

    /** A return in a range without the purchase: the category got money back, so it is no part of what was spent. */
    @Test
    fun moneyBackIsNotShownAsSpending() {
        val food = Category(1, "Food", FlowKind.Expense, Series.Teal)
        val tech = Category(2, "Tech", FlowKind.Expense, Series.Magenta)
        fun spent(id: Long, date: String, amount: String, category: Long) =
            Transaction(id, 1, LocalDate.parse(date), BigDecimal(amount), "Row $id", TxKind.Expense, categoryId = category)
        val a = Analytics(
            Ledger(
                institutions = listOf(Institution(1, "Bank", InstitutionType.Bank)),
                assetClasses = listOf(AssetClass(1, "Cash", Series.Teal)),
                categories = listOf(food, tech),
                products = listOf(Product(1, 1, 1, "Account")),
                snapshots = emptyList(),
                transactions = listOf(spent(1, "2026-10-20", "-900", 2), spent(2, "2026-11-03", "900", 2), spent(3, "2026-11-10", "-100", 1)),
                records = emptyList(),
                today = LocalDate.parse("2026-12-09"),
            ),
            Period.LastMonth,
        )
        assertEquals(listOf("Food" to 100.0), a.slices(Breakdown.SpendingCategory).map { it.label to it.value })
        // The bars still have both, each week with its own.
        assertEquals(listOf(100.0, -900.0), a.stack(Breakdown.SpendingCategory).layers.map { it.values.sum() })
    }
}
