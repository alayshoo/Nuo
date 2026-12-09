package com.alayshoo.nuo.finance

import com.alayshoo.nuo.server.LedgerJson
import com.alayshoo.nuo.ui.finance.Pricing
import com.alayshoo.nuo.ui.finance.Room
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Goals against what accounts really hold, end to end: what the commit form
 * offers, what goals count as saved, which warn, and what the goals widget
 * shows. Every figure is worked out by hand.
 */
class GoalScenariosTest {
    private fun d(s: String) = LocalDate.parse(s)
    private fun bd(s: String) = BigDecimal(s)
    private fun same(want: String, got: BigDecimal?) = assertEquals(0, bd(want).compareTo(got!!))
    private val today = d("2026-12-09")

    /**
     * 1 Savings: 3000 on its snapshot. 5 ETF: 3 units for 300, then 0.44 sold
     * at 105, so 2.56 left, worth 268.80. 6 Fund: 4 units for 343.64, all sold
     * since. 7 Shares: bought by trades alone, 5 units at 110 last. 8 New:
     * nothing on record.
     */
    private fun ledger(goals: List<Goal> = emptyList(), extra: List<Transaction> = emptyList()) = GoalMath.recompute(
        Ledger(
            institutions = listOf(Institution(1, "Broker", InstitutionType.Broker)),
            assetClasses = listOf(AssetClass(1, "Cash", Series.Teal), AssetClass(2, "Funds", Series.Jade)),
            categories = emptyList(),
            products = listOf(Product(1, 1, 1, "Savings"), Product(5, 1, 2, "ETF"), Product(6, 1, 2, "Fund"), Product(7, 1, 2, "Shares"), Product(8, 1, 1, "New")),
            snapshots = listOf(
                Snapshot(1, d("2026-12-01"), bd("3000")),
                Snapshot(5, d("2026-11-01"), bd("300"), bd("3")),
                Snapshot(6, d("2026-11-01"), bd("343.64"), bd("4")),
            ),
            transactions = listOf(
                Transaction(1, 5, d("2026-11-15"), bd("-46.20"), "Sell", TxKind.Trade, quantity = bd("-0.44")),
                Transaction(2, 6, d("2026-11-20"), bd("-350"), "Sell", TxKind.Trade, quantity = bd("-4")),
                Transaction(3, 7, d("2026-10-01"), bd("200"), "Buy", TxKind.Trade, quantity = bd("2")),
                Transaction(4, 7, d("2026-11-01"), bd("330"), "Buy", TxKind.Trade, quantity = bd("3")),
            ) + extra,
            records = emptyList(),
            today = today,
            goals = goals,
        ),
    )

    private fun goal(id: Long, vararg sources: GoalSource) =
        Goal(id, "Goal $id", bd("10000"), BigDecimal.ZERO, Series.Teal, sources = sources.toList())

    private fun amount(product: Long, a: String) = GoalSource(product * 10, product, bd(a), "EUR", null)
    private fun units(product: Long, u: String) = GoalSource(product * 10, product, BigDecimal.ZERO, "EUR", null, units = bd(u))

    @Test fun theFormOffersWhatIsLeftAfterASale() {
        val l = ledger()
        val room = Room(l, goalId = 1, productId = 5)
        same("268.80", room.held!!.value)
        assertEquals(d("2026-11-15"), room.held!!.date)
        same("268.80", room.free)
        val p = Pricing(l, 5)
        same("105", p.price)
        // Units come in hundredths here: a trade's 0.44 says so, though the snapshot's 3 doesn't.
        assertEquals(2, p.scale)
        same("2.56", p.unitsIn(room))
        same("268.80", p.worth(bd("2.56")))
    }

    @Test fun aHoldingSoldInFullOffersNothing() {
        val room = Room(ledger(), goalId = 1, productId = 6)
        same("0.00", room.held!!.value)
        same("0", room.free)
    }

    @Test fun anAccountWithNothingOnRecordOffersNoFigure() {
        val room = Room(ledger(), goalId = 1, productId = 8)
        assertNull(room.held)
        assertNull(room.free)
    }

    @Test fun threeUnitsOfTwoPointFiveSixAreOverByWhatTheExtraIsWorth() {
        val l = ledger(listOf(goal(1, units(5, "3"))))
        val g = l.goal(1)!!
        same("315.00", g.saved)
        same("46.20", l.commitment(5)!!.overBy)
        assertTrue(g.sources.single().overCommitted)
    }

    @Test fun allTheUnitsLeftAreExactlyEnough() {
        val l = ledger(listOf(goal(1, units(5, "2.56"))))
        same("268.80", l.goal(1)!!.saved)
        assertNull(l.commitment(5)!!.overBy)
        assertFalse(l.goal(1)!!.sources.single().overCommitted)
    }

    @Test fun amountsAreOverByTheCent() {
        assertNull(ledger(listOf(goal(1, amount(5, "268.80")))).commitment(5)!!.overBy)
        same("0.01", ledger(listOf(goal(1, amount(5, "268.81")))).commitment(5)!!.overBy)
    }

    @Test fun goalsSharingAnAccountSeeWhatTheOthersTake() {
        val l = ledger(listOf(goal(1, units(5, "1.56")), goal(2, units(5, "1"))))
        // Goal 2's form: goal 1 already takes 1.56 units, 163.80.
        val room = Room(l, goalId = 2, productId = 5)
        same("163.80", room.elsewhere)
        same("105.00", room.free)
        assertNull(l.commitment(5)!!.overBy)
        val over = ledger(listOf(goal(1, units(5, "1.56")), goal(2, units(5, "1.01"))))
        same("1.05", over.commitment(5)!!.overBy)
        assertTrue(over.goals.all { g -> g.sources.all { it.overCommitted } })
    }

    @Test fun aCommitmentFromASoldHoldingWarns() {
        val l = ledger(listOf(goal(1, amount(6, "100"))))
        val c = l.commitment(6)!!
        same("0.00", c.value)
        same("100", c.overBy)
        assertTrue(l.goal(1)!!.sources.single().overCommitted)
    }

    @Test fun aDepositAfterTheSnapshotMakesRoomAndOneStillToComeDoesnt() {
        val goals = listOf(goal(1, amount(1, "3500")))
        same("500", ledger(goals).commitment(1)!!.overBy)
        val paid = ledger(goals, listOf(Transaction(9, 1, d("2026-12-05"), bd("600"), "Salary", TxKind.Income)))
        assertNull(paid.commitment(1)!!.overBy)
        same("3600.00", Room(paid, 2, 1).held!!.value)
        val later = ledger(goals, listOf(Transaction(9, 1, d("2026-12-20"), bd("600"), "Salary", TxKind.Income)))
        same("500", later.commitment(1)!!.overBy)
    }

    @Test fun unitsBoughtByTradesAloneArePricedAtTheLastTrade() {
        val l = ledger(listOf(goal(1, units(7, "5"))))
        same("550.00", l.goal(1)!!.saved)
        assertNull(l.commitment(7)!!.overBy)
        same("55.00", ledger(listOf(goal(1, units(7, "5.5")))).commitment(7)!!.overBy)
    }

    @Test fun theGoalsWidgetCountsOnlyWhatIsThere() {
        // 3 units promised, 2.56 there: the goal holds the 268.80, not 315.
        val l = ledger(listOf(goal(1, units(5, "3")), goal(2, amount(6, "100"))))
        val c = Analytics(l, Period.ThreeMonths).committed()
        assertEquals(listOf("goal-1"), c.goals.map { it.key })
        assertEquals(268.80, c.held, 0.005)
        // Net worth: 3000 + 268.80 + 0 + 550; the rest is free.
        assertEquals(3818.80, c.netWorth, 0.005)
        assertEquals(3550.00, c.free, 0.005)
    }

    @Test fun aStaleServerAnswerIsCorrectedOnLoad() {
        // The server's commitments as an older server sent them: by the fund's snapshot alone.
        val o = Json.parseToJsonElement(
            """
            {"institutions": [{"id": 1, "name": "Broker", "type": "broker"}],
             "asset_classes": [{"id": 2, "name": "Funds", "series": "jade", "is_liability": false, "sort_order": 0}],
             "products": [{"id": 6, "institution_id": 1, "asset_class_id": 2, "name": "Fund", "currency": "EUR", "archived": false}],
             "snapshots": [{"id": 1, "product_id": 6, "date": "2026-11-01", "value": "343.64", "quantity": "4"}],
             "transactions": [{"id": 2, "product_id": 6, "date": "2026-11-20", "amount": "-350", "description": "Sell", "kind": "trade", "quantity": "-4"}],
             "goals": [{"id": 1, "name": "Trip", "target": "1000", "saved": "100", "currency": "EUR", "series": "teal", "created_at": 0,
               "sources": [{"id": 1, "product_id": 6, "amount": "100", "currency": "EUR", "amount_in_goal_currency": "100", "over_committed": false}]}],
             "commitments": [{"product_id": 6, "currency": "EUR", "committed": "100", "value": "343.64", "value_date": "2026-11-01", "over_by": null}]}
            """,
        ).jsonObject
        val l = LedgerJson.parse(o, today = today)
        val c = l.commitment(6)!!
        same("0.00", c.value)
        assertEquals(d("2026-11-20"), c.valueDate)
        same("100", c.overBy)
        assertTrue(l.goal(1)!!.sources.single().overCommitted)
    }

    @Test fun theFormRefusesMoreThanAnAccountHolds() {
        val room = Room(ledger(), goalId = 1, productId = 5)
        val p = Pricing(ledger(), 5)
        // 3 units of the 2.56 left: refused, 46.20 too much.
        assertTrue(room.refuses(p.worth(bd("3")), old = null))
        same("46.20", room.over(p.worth(bd("3"))))
        // All 2.56, or 268.80 to the cent: fine; a cent more isn't.
        assertFalse(room.refuses(p.worth(bd("2.56")), old = null))
        assertFalse(room.refuses(bd("268.80"), old = null))
        assertTrue(room.refuses(bd("268.81"), old = null))
    }

    @Test fun theFormCountsWhatOtherGoalsTake() {
        val l = ledger(listOf(goal(1, units(5, "1.56"))))
        val room = Room(l, goalId = 2, productId = 5)
        assertFalse(room.refuses(bd("105.00"), old = null))
        assertTrue(room.refuses(bd("105.01"), old = null))
        // Goal 1's own form doesn't count its own share against it.
        assertFalse(Room(l, goalId = 1, productId = 5).refuses(bd("268.80"), old = bd("163.80")))
    }

    @Test fun aShareAlreadyOverCanComeDownButNotGoUp() {
        // 100 promised from the fund, sold in full since.
        val l = ledger(listOf(goal(1, amount(6, "100"))))
        val room = Room(l, goalId = 1, productId = 6)
        assertFalse(room.refuses(bd("50"), old = bd("100")))
        same("50.00", room.over(bd("50")))
        assertTrue(room.refuses(bd("100.01"), old = bd("100")))
        // Another goal can't start taking from it either.
        assertTrue(Room(l, goalId = 2, productId = 6).refuses(bd("1"), old = null))
    }

    @Test fun anAccountNothingValuesIsNeverRefused() {
        assertFalse(Room(ledger(), goalId = 1, productId = 8).refuses(bd("1000000"), old = null))
    }

    @Test fun whatTheFormSuggestsIsNeverRefused() {
        val p = Pricing(ledger(), 5)
        val room = Room(ledger(), goalId = 1, productId = 5)
        // 105 a unit, in hundredths: 100 needed of 268.80 free is 0.96 units, 100.80.
        same("0.96", p.unitsFor(bd("100"), room))
        // Rounded up past what's free, it takes what's free instead.
        same("2.56", p.unitsFor(bd("268.79"), room))
        same("2.56", p.unitsFor(bd("500"), room))
        for (needs in listOf("1", "100", "268.79", "268.80", "500")) {
            assertFalse(needs, room.refuses(p.unitsFor(bd(needs), room).multiply(p.price), old = null))
        }
    }

    @Test fun unitsSplitBetweenGoalsAddUpToWhatIsHeld() {
        // 3 units worth 100.01: 33.3367 each, so each unit alone rounds to 33.34.
        fun with(goals: List<Goal>) = GoalMath.recompute(
            ledger().copy(
                products = ledger().products + Product(9, 1, 2, "Split"),
                snapshots = ledger().snapshots + Snapshot(9, d("2026-12-01"), bd("100.01"), bd("3")),
                goals = goals,
            ),
        )
        val two = with(listOf(goal(1, units(9, "1")), goal(2, units(9, "1"))))
        val room = Room(two, goalId = 3, productId = 9)
        val p = Pricing(two, 9)
        // The third unit is free and can be committed.
        same("1", p.unitsIn(room))
        same("1", p.unitsFor(bd("40"), room))
        assertFalse(room.refuses(bd("1").multiply(p.price), old = null))
        assertTrue(room.refuses(bd("1.01").multiply(p.price), old = null))
        val three = with(listOf(goal(1, units(9, "1")), goal(2, units(9, "1")), goal(3, units(9, "1"))))
        same("100.01", three.commitment(9)!!.committed)
        assertNull(three.commitment(9)!!.overBy)
    }

    @Test fun aHoldingWithEverythingStillToComeHoldsNothingYet() {
        val l = ledger().copy(
            products = ledger().products + Product(9, 1, 2, "Later"),
            snapshots = ledger().snapshots + Snapshot(9, d("2026-12-10"), bd("1000"), bd("10")),
        )
        assertNull(l.holds(9))
    }

    @Test fun theDemoStillAgreesWithItself() {
        val l = DemoLedger.ledger
        for (c in l.commitments) {
            val h = l.holds(c.productId) ?: continue
            assertEquals(0, h.value.compareTo(c.value))
            assertEquals(c.committed > h.value, c.overBy != null)
        }
    }
}
