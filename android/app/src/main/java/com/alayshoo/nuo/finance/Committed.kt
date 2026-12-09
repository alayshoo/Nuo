package com.alayshoo.nuo.finance

import java.math.BigDecimal

/**
 * What goals hold of the net worth, in the main currency: one slice per goal
 * that holds something, largest first, and what's left free to put towards
 * one. A product promised past what it holds counts only for what it holds,
 * shared between its goals in proportion.
 */
data class Committed(val netWorth: Double, val goals: List<Slice>, val free: Double) {
    val held: Double get() = goals.sumOf { it.value }
    /** Of the net worth, what goals hold; 0 with none. */
    val share: Double get() = if (netWorth > 0) (held / netWorth).coerceAtMost(1.0) else if (held > 0) 1.0 else 0.0
    /** The goals, then what's free, as one whole. */
    val slices: List<Slice> get() = goals + Slice("free", "Free", null, free)
}

fun Analytics.committed(): Committed {
    val l = ledger
    // Past what a product holds, each of its sources counts for its share of what's there.
    val scale = l.commitments.associate { c ->
        val v = c.value
        c.productId to when {
            v == null || c.committed.signum() <= 0 || c.committed <= v -> 1.0
            v.signum() <= 0 -> 0.0
            else -> v.toDouble() / c.committed.toDouble()
        }
    }
    val goals = l.goals.mapNotNull { g ->
        val held = g.sources.sumOf { s ->
            val main = l.fx.convert(s.amount, s.currency, l.currency) ?: BigDecimal.ZERO
            main.toDouble() * (scale[s.productId] ?: 1.0)
        }
        Slice("goal-${g.id}", g.name, g.series, held).takeIf { held > 0 }
    }.sortedByDescending { it.value }
    val worth = value(Metric.NetWorth)
    return Committed(worth, goals, (worth - goals.sumOf { it.value }).coerceAtLeast(0.0))
}
