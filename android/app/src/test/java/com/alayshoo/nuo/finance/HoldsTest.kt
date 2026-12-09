package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

/** Goals count what a product holds today, not only its latest snapshot. */
class HoldsTest {
    private fun d(s: String) = LocalDate.parse(s)
    private fun bd(s: String) = BigDecimal(s)

    private fun ledger(goals: List<Goal> = emptyList()) = Ledger(
        institutions = listOf(Institution(1, "Broker", InstitutionType.Other)),
        assetClasses = listOf(AssetClass(20, "Stocks", Series.Teal, false, 0)),
        categories = emptyList(),
        products = listOf(Product(2, 1, 20, "Fund")),
        snapshots = listOf(Snapshot(2, d("2026-11-01"), bd("343.64"), bd("4"))),
        // The whole holding sold after the snapshot.
        transactions = listOf(Transaction(1, 2, d("2026-11-20"), bd("-350.00"), "Sell", TxKind.Trade, quantity = bd("-4"))),
        records = emptyList(),
        today = d("2026-12-09"),
        goals = goals,
    )

    @Test fun aFullSaleAfterTheSnapshotLeavesNothingToCommit() {
        val h = ledger().holds(2)!!
        assertEquals(0, h.value.signum())
        assertEquals(d("2026-11-20"), h.date)
    }

    @Test fun commitmentsCountTheSale() {
        val goal = Goal(1, "Trip", bd("1000"), BigDecimal.ZERO, Series.Teal, sources = listOf(GoalSource(1, 2, bd("100"), "EUR", null)))
        val l = GoalMath.recompute(ledger(listOf(goal)))
        val c = l.commitment(2)!!
        assertEquals(0, c.value!!.signum())
        assertEquals(0, c.overBy!!.compareTo(bd("100")))
        assertTrue(l.goals.single().sources.single().overCommitted)
    }

    @Test fun withoutTheSaleTheSnapshotStands() {
        val l = ledger().copy(transactions = emptyList())
        assertEquals(0, l.holds(2)!!.value.compareTo(bd("343.64")))
        assertFalse(GoalMath.recompute(l).commitments.any { it.overBy != null })
    }
}
