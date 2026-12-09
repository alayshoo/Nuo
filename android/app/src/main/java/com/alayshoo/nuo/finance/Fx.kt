package com.alayshoo.nuo.finance

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.util.TreeMap

/**
 * Exchange rates as the server keeps them: the European Central Bank's daily
 * reference rates, as units of a currency per 1 EUR. A day without a rate (a
 * weekend, a holiday) takes the last one before it; a day before the history
 * starts takes its first rate, and a currency with no history its latest.
 */
class Fx(
    /** The newest rate's date. */
    val asOf: LocalDate?,
    /** Every currency there is a rate for, EUR included: what can be converted. */
    val latest: Map<String, BigDecimal>,
    history: Map<String, Map<LocalDate, BigDecimal>>,
) {
    private val history: Map<String, TreeMap<LocalDate, BigDecimal>> = history.mapValues { (_, m) -> TreeMap(m) }

    /** Units of [currency] per 1 EUR on [date], or null if there is no rate for it at all. */
    fun rate(currency: String, date: LocalDate? = null): BigDecimal? {
        if (currency == Base) return BigDecimal.ONE
        val days = history[currency]
        if (date != null && days != null && days.isNotEmpty()) return (days.floorEntry(date) ?: days.firstEntry())?.value
        return latest[currency] ?: days?.lastEntry()?.value
    }

    fun canConvert(currency: String): Boolean = rate(currency) != null

    /** [v] in [from] as [to], at the rates on [date] (the latest if null); null without a rate. */
    fun convert(v: Double, from: String, to: String, date: LocalDate? = null): Double? {
        if (from == to) return v
        val a = rate(from, date) ?: return null
        val b = rate(to, date) ?: return null
        return v / a.toDouble() * b.toDouble()
    }

    /** As [convert], exactly, to the cent: half away from zero, as the server rounds. */
    fun convert(v: BigDecimal, from: String, to: String, date: LocalDate? = null, rounding: RoundingMode = RoundingMode.HALF_UP): BigDecimal? {
        if (from == to) return v.setScale(2, rounding)
        val a = rate(from, date) ?: return null
        val b = rate(to, date) ?: return null
        return v.divide(a, MathContext.DECIMAL64).multiply(b).setScale(2, rounding)
    }

    companion object {
        const val Base = "EUR"
        /** No rates yet: only EUR converts (to itself), as does anything to its own currency. */
        val None = Fx(null, mapOf(Base to BigDecimal.ONE), emptyMap())
    }
}
