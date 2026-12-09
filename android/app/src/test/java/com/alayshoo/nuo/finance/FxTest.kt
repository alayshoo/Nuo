package com.alayshoo.nuo.finance

import com.alayshoo.nuo.server.LedgerJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class FxTest {
    private val fx = Fx(
        LocalDate.of(2026, 12, 4),
        mapOf("EUR" to BigDecimal.ONE, "USD" to BigDecimal("1.16"), "GBP" to BigDecimal("0.87")),
        mapOf("USD" to mapOf(LocalDate.of(2026, 1, 2) to BigDecimal("1.10"), LocalDate.of(2026, 1, 5) to BigDecimal("1.20"))),
    )

    @Test
    fun aDayWithoutARateTakesTheLastOneBefore() {
        assertEquals(BigDecimal("1.10"), fx.rate("USD", LocalDate.of(2026, 1, 4)))
        assertEquals(BigDecimal("1.20"), fx.rate("USD", LocalDate.of(2026, 1, 6)))
        // Before the history starts, its first rate; with no history, the latest.
        assertEquals(BigDecimal("1.10"), fx.rate("USD", LocalDate.of(2025, 6, 1)))
        assertEquals(BigDecimal("0.87"), fx.rate("GBP", LocalDate.of(2025, 6, 1)))
        assertNull(fx.rate("BTC"))
    }

    @Test
    fun convertsThroughTheEuro() {
        assertEquals(100.0, fx.convert(110.0, "USD", "EUR", LocalDate.of(2026, 1, 2))!!, 1e-9)
        assertEquals(BigDecimal("75.00"), fx.convert(BigDecimal("100"), "USD", "GBP"))
        assertEquals(BigDecimal("12.34"), fx.convert(BigDecimal("12.34"), "CHF", "CHF"))
        assertNull(fx.convert(1.0, "BTC", "EUR"))
    }

    @Test
    fun goalsSourcesCommitmentsAndRatesAreRead() {
        val o = Json.parseToJsonElement(
            """
            {"goals": [{"id": 1, "name": "Trip", "target": "3000", "saved": "1724.14", "currency": "USD", "series": "violet", "created_at": 0,
               "missing_rates": false,
               "sources": [{"id": 4, "product_id": 2, "amount": "1500", "currency": "EUR", "amount_in_goal_currency": "1740.00", "over_committed": true}]}],
             "commitments": [{"product_id": 2, "currency": "EUR", "committed": "1500", "value": "1200", "value_date": "2026-11-30", "over_by": "300"}],
             "fx": {"base": "EUR", "as_of": "2026-12-04", "latest": {"EUR": "1", "USD": "1.16"}, "history": {"USD": {"2026-12-04": "1.16"}}}}
            """,
        ).jsonObject
        val l = LedgerJson.parse(o, currency = "USD")
        val g = l.goals.single()
        assertEquals("USD", g.currency)
        assertTrue(g.sources.single().overCommitted)
        assertEquals(BigDecimal("1740.00"), g.sources.single().inGoalCurrency)
        assertEquals(BigDecimal("300"), l.commitment(2)?.overBy)
        assertEquals(LocalDate.of(2026, 12, 4), l.fx.asOf)
        assertEquals("USD", l.currency)
        assertEquals(BigDecimal("1.16"), l.fx.rate("USD", LocalDate.of(2026, 12, 7)))
    }

    @Test
    fun aDemoWorksOutGoalsAsTheServerDoes() {
        val l = DemoLedger.ledger
        val house = l.goal(1)!!
        // The dollar account counts in euros; savings is promised more than it holds.
        assertTrue(house.saved.signum() > 0)
        assertTrue(house.sources.single { it.productId == 2L }.overCommitted)
        assertTrue(l.commitment(2)!!.overBy!!.signum() > 0)
        assertTrue(l.commitment(4)!!.overBy == null)
    }
}
