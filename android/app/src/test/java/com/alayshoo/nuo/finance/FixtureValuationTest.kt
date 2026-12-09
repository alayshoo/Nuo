package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

/**
 * The valuation cases the server is tested against too
 * (`server/tests/fixtures/valuation.json`): what a product holds today, as
 * goals, net worth and the form all see it, must be what was worked out by hand.
 */
class FixtureValuationTest {
    private val fixture: JsonObject by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "server/tests/fixtures/valuation.json").exists()) dir = dir.parentFile
        Json.parseToJsonElement(File(dir!!, "server/tests/fixtures/valuation.json").readText()).jsonObject
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    private fun ledgerOf(case: JsonObject, today: LocalDate): Ledger {
        fun rows(key: String) = (case[key] as? JsonArray).orEmpty().map { r -> r.jsonArray.map { it.jsonPrimitive.contentOrNull } }
        val debt = case["liability"]?.jsonPrimitive?.booleanOrNull == true
        return Ledger(
            institutions = listOf(Institution(1, "Bank", InstitutionType.Bank)),
            assetClasses = listOf(AssetClass(1, if (debt) "Card" else "Things", Series.Teal, isLiability = debt)),
            categories = emptyList(),
            products = listOf(Product(1, 1, 1, "P")),
            snapshots = rows("snapshots").map { (d, v, q) -> Snapshot(1, LocalDate.parse(d), BigDecimal(v), q?.let(::BigDecimal)) },
            transactions = rows("transactions").mapIndexed { i, (d, a, q) ->
                Transaction(i + 1L, 1, LocalDate.parse(d), BigDecimal(a), "", if (q != null) TxKind.Trade else TxKind.Transfer, quantity = q?.let(::BigDecimal))
            },
            records = emptyList(),
            today = today,
        )
    }

    @Test fun everyCaseIsValuedAsWorkedOutByHand() {
        val today = LocalDate.parse(fixture.str("today"))
        val cases = fixture["cases"]!!.jsonArray.map { it.jsonObject }
        assertTrue(cases.size >= 20)
        for (case in cases) {
            val name = case.str("name")
            val l = ledgerOf(case, today)
            val h = l.holds(1)
            assertEquals("$name: held", case.str("held")?.let(::BigDecimal), h?.value)
            assertEquals("$name: date", case.str("date")?.let(LocalDate::parse), h?.date)
            val price = GoalMath.unitPrice(l, 1)
            val want = case.str("unit_price")?.let(::BigDecimal)
            if (want == null) assertNull("$name: unit price", price)
            else assertTrue("$name: unit price $price, not $want", (price!! - want).abs() <= want.multiply(BigDecimal("1E-12"), MathContext.DECIMAL64))
            // Net worth counts it the same: what goals see is what the dashboard shows.
            val debt = case["liability"]?.jsonPrimitive?.booleanOrNull == true
            val worth = Analytics(l, Period.ThreeMonths).netWorthNow
            val signed = (h?.value?.toDouble() ?: 0.0) * if (debt) -1 else 1
            // Net worth isn't rounded to the cent: a half cent apart at most.
            assertEquals("$name: net worth", signed, worth, 0.0051)
        }
    }
}
