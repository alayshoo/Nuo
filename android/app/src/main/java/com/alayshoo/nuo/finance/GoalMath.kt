package com.alayshoo.nuo.finance

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/**
 * What the server works out for goals, done in memory for a demo: each
 * source in its goal's currency, each goal's saved total, and which products
 * have promised goals more than they hold.
 */
object GoalMath {
    /**
     * The product's latest price per unit: the value over the quantity of its
     * latest snapshot that has one, as the server works it out. Null without.
     */
    fun unitPrice(l: Ledger, productId: Long): BigDecimal? =
        l.snapshots.filter { it.productId == productId && it.quantity != null && it.quantity.signum() != 0 }
            .maxByOrNull { it.date }?.let { it.value.divide(it.quantity, MathContext.DECIMAL128) }
            ?.takeIf { it.signum() > 0 }

    /** [units] at [price] each, to the cent. */
    fun worth(units: BigDecimal, price: BigDecimal): BigDecimal = units.multiply(price).setScale(2, RoundingMode.HALF_UP)

    fun recompute(l0: Ledger): Ledger {
        // Units float with the price.
        val l = l0.copy(
            goals = l0.goals.map { g ->
                g.copy(sources = g.sources.map { s -> s.units?.let { u -> unitPrice(l0, s.productId)?.let { s.copy(amount = worth(u, it)) } } ?: s })
            },
        )
        val committed = l.goals.flatMap { it.sources }.groupBy { it.productId }.mapValues { (_, s) -> s.fold(BigDecimal.ZERO) { a, x -> a + x.amount } }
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
