package com.alayshoo.nuo.finance

import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Values products on any date, as Strata did. Recorded balances are anchors
 * and exact on their own dates; transactions fill the gaps between them:
 *
 * - after a balance: that balance plus the flows since;
 * - before the first balance: the next balance minus the flows in between;
 * - before a product's first record of any kind: nothing.
 *
 * Holdings (a snapshot carries units, or there are no snapshots and a trade
 * does) roll on units and are valued at the latest known price per unit: a
 * snapshot's value over its units, or a trade's amount over its units. A
 * product whose balances never carry units is cash, whatever its flows carry.
 *
 * A holding can't go below zero units: one sold before the ledger saw it
 * bought opens with the least that keeps it at or above zero, and is shown
 * from the first transaction at its institution.
 *
 * A transfer between the user's own accounts whose legs land on different
 * days counts once, in the account it left, until the last leg lands; each
 * product's own value stays what its statement says.
 *
 * Values are in each product's own currency. A liability's value is what is
 * owed, as its snapshots record it, so its transactions (signed from the
 * account's side: a purchase negative, a repayment positive) count against it.
 */
class Valuator(
    products: List<Product>,
    snapshots: List<Snapshot>,
    flows: List<Transaction>,
    /** Products whose value is an amount owed. */
    private val liabilities: Set<Long> = emptySet(),
) {
    /** A flow's effect on its product's value: on a liability, money in pays it down. */
    private fun Transaction.effect(): BigDecimal = if (productId in liabilities) amount.negate() else amount

    private val products = products.associateBy { it.id }
    private val history: Map<Long, List<Snapshot>> =
        snapshots.filter { it.productId in this.products }.groupBy { it.productId }.mapValues { (_, l) -> l.sortedBy { it.date } }

    /** Flows of one product, sorted, with running totals for quick range sums. */
    private class Flows(val dates: List<LocalDate>, val cumAmount: List<BigDecimal>, val cumUnits: List<BigDecimal>) {
        private fun indexThrough(date: LocalDate): Int {
            var lo = 0
            var hi = dates.lastIndex
            var found = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (dates[mid] <= date) { found = mid; lo = mid + 1 } else hi = mid - 1
            }
            return found
        }
        fun amountThrough(date: LocalDate): BigDecimal = indexThrough(date).let { if (it < 0) BigDecimal.ZERO else cumAmount[it] }
        fun unitsThrough(date: LocalDate): BigDecimal = indexThrough(date).let { if (it < 0) BigDecimal.ZERO else cumUnits[it] }

        /** The fewest units held at the end of any day, starting from none. */
        fun lowestUnits(): BigDecimal =
            cumUnits.filterIndexed { i, _ -> i == dates.lastIndex || dates[i + 1] != dates[i] }.fold(BigDecimal.ZERO, BigDecimal::min)
    }

    private val flows: Map<Long, Flows> = flows.filter { it.productId in this.products }.groupBy { it.productId }
        .mapValues { (_, list) ->
            val sorted = list.sortedBy { it.date }
            var amount = BigDecimal.ZERO
            var units = BigDecimal.ZERO
            val cumA = ArrayList<BigDecimal>(sorted.size)
            val cumU = ArrayList<BigDecimal>(sorted.size)
            for (f in sorted) {
                amount += f.effect()
                units += f.quantity ?: BigDecimal.ZERO
                cumA += amount
                cumU += units
            }
            Flows(sorted.map { it.date }, cumA, cumU)
        }

    private val unitBased: Set<Long> = buildSet {
        history.forEach { (id, list) -> if (list.any { it.quantity != null }) add(id) }
        flows.forEach { if (it.productId !in history && it.quantity != null && it.quantity.signum() != 0) add(it.productId) }
    }

    /** Units held before the first flow by holdings with no balance in units, where flows alone would go below zero. */
    private val openingUnits: Map<Long, BigDecimal> = buildMap {
        for ((id, f) in this@Valuator.flows) {
            if (id !in unitBased || history[id].orEmpty().any { it.quantity != null }) continue
            val lowest = f.lowestUnits()
            if (lowest.signum() < 0) put(id, lowest.negate())
        }
    }

    /** One leg of a transfer whose legs land on different days, booked on [from] while others land on [until]. */
    private class TransitLeg(val productId: Long, val from: LocalDate, val until: LocalDate, val amount: BigDecimal)

    private val inTransit: List<TransitLeg> = flows
        .filter { it.transferGroup != null && it.productId in this.products && it.productId !in unitBased }
        .groupBy { it.transferGroup }.values
        .flatMap(::transitLegs)

    private fun transitLegs(legs: List<Transaction>): List<TransitLeg> {
        val begin = legs.minOf { it.date }
        val end = legs.maxOf { it.date }
        if (begin == end || ChronoUnit.DAYS.between(begin, end) > MaxTransitDays) return emptyList()
        if (legs.none { it.amount.signum() > 0 } || legs.none { it.amount.signum() < 0 }) return emptyList()
        // Only legs that offset each other are one transfer; a wrong link or a bad leg is left alone.
        val gross = legs.maxOf { it.amount.abs() }
        if (legs.fold(BigDecimal.ZERO) { a, l -> a + l.amount }.abs() > gross.multiply(TransitTolerance)) return emptyList()
        return legs.filter { it.date < end && it.amount.signum() != 0 }.map { TransitLeg(it.productId, it.date, end, it.effect()) }
    }

    private val firstSeen: Map<Long, LocalDate> = buildMap {
        for ((id, list) in history) put(id, list.first().date)
        for ((id, f) in this@Valuator.flows) put(id, minOf(get(id) ?: f.dates.first(), f.dates.first()))
        // A holding that already had units before its first record goes back to its institution's first transaction.
        val institutionStart = HashMap<Long, LocalDate>()
        for ((id, f) in this@Valuator.flows) {
            val inst = this@Valuator.products[id]?.institutionId ?: continue
            institutionStart.merge(inst, f.dates.first()) { a, b -> minOf(a, b) }
        }
        for (id in unitBased) {
            val first = get(id) ?: continue
            val start = this@Valuator.products[id]?.institutionId?.let(institutionStart::get) ?: continue
            if (start >= first) continue
            val before = anchored(id, first.minusDays(1), this@Valuator.flows[id], units = true, opening = openingUnits[id])
            if (before != null && before.signum() > 0) put(id, start)
        }
    }

    /**
     * Known unit prices per product, by date. Within a day, units leaving come first, then units
     * arriving, then the balance: after a split the new units' price applies, and a balance is exact on its date.
     */
    private val prices: Map<Long, List<Pair<LocalDate, BigDecimal>>> by lazy { buildMap {
        val all = HashMap<Long, MutableList<Triple<LocalDate, Int, BigDecimal>>>()
        for (s in history.values.flatten()) {
            // Value over units, never a quoted unit price, which brokers give in the trading currency or unit.
            // A holding's snapshot without units is over the units held that day: its value is exact then too.
            val units = s.quantity ?: if (s.productId in unitBased) unitsAt(s.productId, s.date) else null
            val price = units?.takeIf { it.signum() != 0 }?.let { s.value.divide(it, MathContext.DECIMAL64) }
            if (price != null) all.getOrPut(s.productId) { mutableListOf() } += Triple(s.date, 2, price)
        }
        for (f in flows) {
            val q = f.quantity ?: continue
            if (q.signum() == 0 || f.amount.signum() == 0) continue
            all.getOrPut(f.productId) { mutableListOf() } += Triple(f.date, if (q.signum() < 0) 0 else 1, f.amount.divide(q, MathContext.DECIMAL64).abs())
        }
        all.forEach { (id, list) -> put(id, list.sortedWith(compareBy({ it.first }, { it.second })).map { it.first to it.third }) }
    } }

    /** The first date anything is on record. */
    val earliest: LocalDate? = firstSeen.values.minOrNull()

    /** The latest snapshot on or before [date] that [measure] reads, with what it reads. */
    private fun latestOnOrBefore(productId: Long, date: LocalDate, measure: (Snapshot) -> BigDecimal?): Pair<Snapshot, BigDecimal>? {
        val list = history[productId] ?: return null
        var lo = 0
        var hi = list.lastIndex
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].date <= date) { found = mid; lo = mid + 1 } else hi = mid - 1
        }
        for (i in found downTo 0) measure(list[i])?.let { return list[i] to it }
        return null
    }

    /** The first snapshot after [date] that [measure] reads, with what it reads. */
    private fun firstAfter(productId: Long, date: LocalDate, measure: (Snapshot) -> BigDecimal?): Pair<Snapshot, BigDecimal>? =
        history[productId]?.firstNotNullOfOrNull { s -> if (s.date > date) measure(s)?.let { s to it } else null }

    /** Value in the product's own currency on [date], or null before its first record. */
    fun valueAt(productId: Long, date: LocalDate): BigDecimal? {
        val first = firstSeen[productId] ?: return null
        if (date < first) return null
        val f = flows[productId]
        return if (productId in unitBased) {
            val units = unitsAt(productId, date) ?: return null
            if (units.signum() == 0) return BigDecimal.ZERO
            val price = priceAt(productId, date) ?: return null
            units.multiply(price, MathContext.DECIMAL64)
        } else {
            anchored(productId, date, f, units = false)
        }
    }

    private fun unitsAt(productId: Long, date: LocalDate): BigDecimal? =
        anchored(productId, date, flows[productId], units = true, opening = openingUnits[productId])

    /**
     * What one unit of a holding is worth on [date]: the latest known price,
     * as [valueAt] prices it. Null for a product not counted in units, or
     * with no price above 0.
     */
    fun unitPriceAt(productId: Long, date: LocalDate): BigDecimal? =
        if (productId in unitBased) priceAt(productId, date)?.takeIf { it.signum() > 0 } else null

    private fun anchored(productId: Long, date: LocalDate, f: Flows?, units: Boolean, opening: BigDecimal? = null): BigDecimal? {
        fun through(d: LocalDate) = if (f == null) BigDecimal.ZERO else if (units) f.unitsThrough(d) else f.amountThrough(d)
        fun measure(s: Snapshot): BigDecimal? = if (units) s.quantity else s.value
        // A holding's snapshot without units can't anchor units: the nearest one with them does.
        latestOnOrBefore(productId, date, ::measure)?.let { (s, m) -> return m + through(date) - through(s.date) }
        firstAfter(productId, date, ::measure)?.let { (s, m) -> return m - (through(s.date) - through(date)) }
        return if (f != null) through(date) + (opening ?: BigDecimal.ZERO) else null
    }

    private fun priceAt(productId: Long, date: LocalDate): BigDecimal? {
        val list = prices[productId]?.takeIf { it.isNotEmpty() } ?: return null
        var lo = 0
        var hi = list.lastIndex
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (list[mid].first <= date) { found = mid; lo = mid + 1 } else hi = mid - 1
        }
        return list[found].second
    }

    /** Every product's value on [date], with money between two accounts counted once, where it left, until it lands. */
    fun valuesAt(date: LocalDate): Map<Long, Double> {
        val out = HashMap<Long, Double>()
        for (id in products.keys) valueAt(id, date)?.let { out[id] = it.toDouble() }
        for (leg in inTransit) {
            if (date < leg.from || date >= leg.until) continue
            out.merge(leg.productId, -leg.amount.toDouble(), Double::plus)
        }
        return out
    }

    private companion object {
        /** Longest gap between the legs of one transfer; longer ones are left as recorded. */
        const val MaxTransitDays = 10L
        val TransitTolerance = BigDecimal("0.05")
    }
}
