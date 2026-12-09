package com.alayshoo.nuo.finance

import java.math.BigDecimal

/**
 * What the server works out for goals, done in memory for a demo: each
 * source in its goal's currency, each goal's saved total, and which products
 * have promised goals more than their latest snapshot holds.
 */
object GoalMath {
    fun recompute(l: Ledger): Ledger {
        val committed = l.goals.flatMap { it.sources }.groupBy { it.productId }.mapValues { (_, s) -> s.fold(BigDecimal.ZERO) { a, x -> a + x.amount } }
        val commitments = committed.mapNotNull { (id, total) ->
            val p = l.products.firstOrNull { it.id == id } ?: return@mapNotNull null
            val last = l.snapshots.filter { it.productId == id }.maxByOrNull { it.date }
            val over = last?.value?.let { v -> (total - v).takeIf { it.signum() > 0 } }
            Commitment(id, p.currency, total, last?.value, last?.date, over)
        }.sortedBy { it.productId }
        val overIds = commitments.filter { it.overBy != null }.map { it.productId }.toSet()
        val goals = l.goals.map { g ->
            val sources = g.sources.map { s -> s.copy(inGoalCurrency = l.fx.convert(s.amount, s.currency, g.currency), overCommitted = s.productId in overIds) }
            g.copy(
                sources = sources,
                saved = sources.mapNotNull { it.inGoalCurrency }.fold(BigDecimal.ZERO, BigDecimal::add),
                missingRates = sources.any { it.inGoalCurrency == null },
            )
        }
        return l.copy(goals = goals, commitments = commitments)
    }
}
