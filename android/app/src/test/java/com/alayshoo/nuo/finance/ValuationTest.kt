package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

class ValuationTest {
    private fun d(s: String) = LocalDate.parse(s)
    private fun bd(s: String) = BigDecimal(s)
    private fun product(id: Long, cls: Long = 10, inst: Long = 1) = Product(id, inst, cls, "P$id")
    private fun tx(product: Long, date: String, amount: String, quantity: String? = null, group: String? = null, kind: TxKind = TxKind.Transfer) =
        Transaction(0, product, d(date), bd(amount), "", kind, transferGroup = group, quantity = quantity?.let(::bd))
    private fun BigDecimal?.is2(s: String) = assertEquals(bd(s).setScale(2), this!!.setScale(2, RoundingMode.HALF_UP))

    @Test fun carriesLatestSnapshotForward() {
        val v = Valuator(listOf(product(1)), listOf(Snapshot(1, d("2026-01-31"), bd("100")), Snapshot(1, d("2026-03-31"), bd("300"))), emptyList())
        assertNull(v.valueAt(1, d("2026-01-30")))
        v.valueAt(1, d("2026-03-30")).is2("100")
        v.valueAt(1, d("2026-06-01")).is2("300")
    }

    @Test fun rebuildsHistoryAroundBalancesWithTransactions() {
        val v = Valuator(
            listOf(product(1)),
            listOf(Snapshot(1, d("2026-10-01"), bd("1300"))),
            listOf(tx(1, "2025-05-13", "1000"), tx(1, "2025-09-04", "500"), tx(1, "2026-05-02", "-200"), tx(1, "2026-10-05", "50")),
        )
        assertNull(v.valueAt(1, d("2025-05-12")))
        v.valueAt(1, d("2025-06-01")).is2("1000")
        v.valueAt(1, d("2026-01-01")).is2("1500")
        v.valueAt(1, d("2026-10-01")).is2("1300")
        v.valueAt(1, d("2026-10-06")).is2("1350")
    }

    @Test fun valuesUnitHoldingsAtLatestKnownPrice() {
        val v = Valuator(
            listOf(product(2, 20)),
            listOf(Snapshot(2, d("2026-10-01"), bd("973.03"), bd("881.23"))),
            listOf(tx(2, "2025-11-10", "998.88", "879", kind = TxKind.Trade), tx(2, "2025-11-10", "2.53", "2.23", kind = TxKind.Trade)),
        )
        val earlier = v.valueAt(2, d("2026-01-01"))!!
        assertTrue(earlier > bd("995") && earlier < bd("1005"))
        v.valueAt(2, d("2026-10-02")).is2("973.03")
    }

    @Test fun holdingsSoldBeforeTheLedgerSawThemBoughtNeverGoNegative() {
        val v = Valuator(
            listOf(product(1, 1, inst = 3), product(2, 20, inst = 3)),
            listOf(Snapshot(1, d("2025-11-30"), bd("400"))),
            listOf(tx(1, "2025-11-01", "100"), tx(2, "2025-11-07", "-312.97", "-2.8454345"), tx(1, "2025-11-07", "312.97")),
        )
        assertNull(v.valueAt(2, d("2025-10-31")))
        v.valueAt(2, d("2025-11-01")).is2("312.97")
        v.valueAt(2, d("2025-11-07")).is2("0.00")
        assertEquals(v.valuesAt(d("2025-11-06")).values.sum(), v.valuesAt(d("2025-11-07")).values.sum(), 0.01)
    }

    @Test fun moneyInTransitCountsOnceWhereItLeft() {
        val v = Valuator(
            listOf(product(1), product(2)),
            listOf(Snapshot(1, d("2026-01-01"), bd("1000")), Snapshot(2, d("2026-01-01"), bd("0"))),
            listOf(tx(1, "2026-01-05", "-400", group = "t"), tx(2, "2026-01-07", "400", group = "t")),
        )
        assertEquals(1000.0, v.valuesAt(d("2026-01-06")).values.sum(), 0.001)
        assertEquals(600.0, v.valuesAt(d("2026-01-07"))[1]!!, 0.001)
        assertEquals(1000.0, v.valuesAt(d("2026-01-07")).values.sum(), 0.001)
    }

    @Test fun cardSpendingRaisesWhatIsOwedAndRepaymentsLowerIt() {
        val card = product(9, 30)
        val v = Valuator(
            listOf(product(1), card),
            listOf(Snapshot(1, d("2026-03-01"), bd("2000")), Snapshot(9, d("2026-03-01"), bd("500"))),
            listOf(
                tx(9, "2026-03-03", "-50", kind = TxKind.Expense),
                tx(1, "2026-03-05", "-500", group = "r"), tx(9, "2026-03-07", "500", group = "r"),
            ),
            liabilities = setOf(9),
        )
        v.valueAt(9, d("2026-03-04")).is2("550.00")
        v.valueAt(9, d("2026-03-08")).is2("50.00")
        // While the repayment is on its way, it is still in the current account; the card still owes the same.
        val inTransit = v.valuesAt(d("2026-03-06"))
        assertEquals(2000.0, inTransit[1]!!, 0.001)
        assertEquals(550.0, inTransit[9]!!, 0.001)
        val landed = v.valuesAt(d("2026-03-07"))
        assertEquals(1500.0, landed[1]!!, 0.001)
        assertEquals(50.0, landed[9]!!, 0.001)
    }

    private val classes = listOf(AssetClass(10, "Cash", Series.entries.first()), AssetClass(30, "Loans", Series.entries.first(), isLiability = true))

    @Test fun netWorthFollowsTransactionsDayByDay() {
        // Two statements a month apart; the salary and the rent in between show on their own days.
        val ledger = Ledger(
            emptyList(), classes, emptyList(), listOf(product(1), product(9, 30)),
            listOf(Snapshot(1, d("2026-03-01"), bd("1000")), Snapshot(1, d("2026-04-01"), bd("2500")), Snapshot(9, d("2026-03-01"), bd("200"))),
            listOf(tx(1, "2026-03-10", "2000", kind = TxKind.Income), tx(1, "2026-03-20", "-500", kind = TxKind.Expense)),
            emptyList(), today = d("2026-04-15"),
        )
        val a = Analytics(ledger, Period.ThreeMonths)
        val line = a.netWorth
        assertEquals(d("2026-03-01"), line.first().date)
        assertEquals(d("2026-04-15"), line.last().date)
        assertEquals(46, line.size)
        fun on(s: String) = line.first { it.date == d(s) }.value
        assertEquals(800.0, on("2026-03-09"), 0.001)
        assertEquals(2800.0, on("2026-03-10"), 0.001)
        assertEquals(2300.0, on("2026-03-20"), 0.001)
        assertEquals(2300.0, a.netWorthNow, 0.001)
    }

    @Test fun longRangesGoWeekByWeek() {
        val ledger = Ledger(
            emptyList(), classes, emptyList(), listOf(product(1)),
            listOf(Snapshot(1, d("2020-01-01"), bd("1000"))), emptyList(), emptyList(), today = d("2026-04-15"),
        )
        val line = Analytics(ledger, Period.All).netWorth
        assertEquals(d("2020-01-01"), line.first().date)
        assertEquals(d("2026-04-15"), line.last().date)
        assertEquals(d("2026-04-08"), line[line.size - 2].date)
    }

    @Test fun savingsRateStopsAtMinusOneHundredOnLittleIncome() {
        assertEquals(Rate(-1.0, true), savingsRate(income = 40.0, saved = -900.0))
        assertEquals(Rate(-1.0, true), savingsRate(income = 0.0, saved = -900.0))
        assertEquals(Rate(0.5, false), savingsRate(income = 80.0, saved = 40.0))
        assertEquals(Rate(-3.0, false), savingsRate(income = 1000.0, saved = -3000.0))
        assertEquals(Rate(-1.0, true), savingsRate(income = 140.0, saved = -900.0))
        assertEquals(Rate(-6.0, false), savingsRate(income = 150.0, saved = -900.0))
        assertFalse(savingsRate(income = 0.0, saved = 0.0).capped)
    }
}
