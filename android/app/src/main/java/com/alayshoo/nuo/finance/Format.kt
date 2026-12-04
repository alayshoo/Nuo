package com.alayshoo.nuo.finance

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private val symbols = DecimalFormatSymbols(Locale.UK)
private val whole = DecimalFormat("#,##0", symbols)
private val cents = DecimalFormat("#,##0.00", symbols)
private val oneDecimal = DecimalFormat("0.#", symbols)

/** "€184,320", "−€1,250.40". Whole euros unless [withCents]. */
fun money(v: Double, withCents: Boolean = false): String {
    val sign = if (v < 0) "−" else ""
    val a = abs(v)
    return sign + "€" + if (withCents) cents.format(a) else whole.format(a.roundToLong())
}

/** "€184k", "€8.4k", "€1.2M": for axes and small tiles. */
fun moneyShort(v: Double): String {
    val sign = if (v < 0) "−" else ""
    val a = abs(v)
    return sign + "€" + when {
        a >= 1_000_000 -> oneDecimal.format(a / 1_000_000) + "M"
        a >= 10_000 -> whole.format(a / 1_000) + "k"
        a >= 1_000 -> oneDecimal.format(a / 1_000) + "k"
        else -> whole.format(a.roundToLong())
    }
}

/** "+€12,480", with an explicit sign either way. */
fun moneyDelta(v: Double): String = (if (v >= 0) "+" else "") + money(v)

/** "34%", "−2.5%". */
fun percent(v: Double): String {
    val p = v * 100
    val s = if (abs(p) < 10) oneDecimal.format(abs(p)) else whole.format(abs(p).roundToLong())
    return (if (p < 0) "−" else "") + s + "%"
}

private val dayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val monthYear = DateTimeFormatter.ofPattern("MMM yyyy", Locale.UK)

fun shortDate(d: LocalDate): String = dayMonth.format(d)
fun monthLabel(d: LocalDate): String = monthYear.format(d)
