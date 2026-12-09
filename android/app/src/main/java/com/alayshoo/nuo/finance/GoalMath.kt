package com.alayshoo.nuo.finance

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * What the server works out for goals, done in memory for a demo: each
 * source in its goal's currency, each goal's saved total, and which products
 * have promised goals more than they hold.
 */
object GoalMath {
    /**
     * The product's price per unit today, as the server and the rest of the
     * app work it out: the latest of its snapshots' and trades' prices. Null
     * for a product not counted in units.
     */
    fun unitPrice(l: Ledger, productId: Long): BigDecimal? = l.valuator.unitPriceAt(productId, l.today)

    /** [units] at [price] each, to the cent. */
    fun worth(units: BigDecimal, price: BigDecimal): BigDecimal = units.multiply(price).setScale(2, RoundingMode.HALF_UP)

    fun recompute(l0: Ledger): Ledger {
        // Units float with the price.
        val l = l0.copy(
            goals = l0.goals.map { g ->
                g.copy(sources = g.sources.map { s -> s.units?.let { u -> unitPrice(l0, s.productId)?.let { s.copy(amount = worth(u, it)) } } ?: s })
            },
        )
        // Summed before rounding and rounded once, as the server does: units split between goals add up to what's held.
        val committed = l.goals.flatMap { it.sources }.groupBy { it.productId }.mapValues { (id, s) ->
            val price = unitPrice(l, id)
            s.fold(BigDecimal.ZERO) { a, x -> a + (x.units?.let { u -> price?.let { u.multiply(it) } } ?: x.amount) }.setScale(2, RoundingMode.HALF_UP)
        }
        val commitments = committed.mapNotNull { (id, total) ->
            val p = l.products.firstOrNull { it.id == id } ?: return@mapNotNull null
            Commitment(id, p.currency, total, null, null, null)
        }.sortedBy { it.productId }
        val goals = l.goals.map { g ->
            val sources = g.sources.map { s -> s.copy(inGoalCurrency = l.fx.convert(s.amount, s.currency, g.currency)) }
            g.copy(
                sources = sources,
                saved = sources.mapNotNull { it.inGoalCurrency }.fold(BigDecimal.ZERO, BigDecimal::add),
                missingRates = sources.any { it.inGoalCurrency == null },
            )
        }
        // What each holds, and so what's over-committed, as the app values it.
        return l.copy(goals = goals, commitments = commitments).valued()
    }
}
