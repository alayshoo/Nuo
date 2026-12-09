package com.alayshoo.nuo.finance

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.DecimalFormat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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

/**
 * The main currency, which totals and charts are in, and which [money] shows
 * unless told otherwise. Set from the server's settings with the ledger; state,
 * so whatever shows money redraws when it changes.
 */
object Money {
    var main: String by mutableStateOf("EUR")
}

/** "€" for EUR and the other well-known signs; any other currency goes by its code, "CHF ". */
fun currencySign(code: String): String = when (code) {
    "EUR" -> "€"
    "USD" -> "$"
    "GBP" -> "£"
    "JPY" -> "¥"
    "INR" -> "₹"
    "KRW" -> "₩"
    "ILS" -> "₪"
    "BRL" -> "R$"
    else -> "$code\u00A0"
}

/** The currency's name, "Euro", "Swiss Franc"; its code when Java doesn't know it. */
fun currencyName(code: String): String =
    runCatching { java.util.Currency.getInstance(code).getDisplayName(Locale.UK) }.getOrNull()?.replaceFirstChar { it.uppercase() } ?: code

/** "€184,320", "−€1,250.40", "−CHF 80". Whole units unless [withCents]. */
fun money(v: Double, withCents: Boolean = false, currency: String = Money.main): String {
    val sign = if (v < 0) "−" else ""
    val a = abs(v)
    return sign + currencySign(currency) + if (withCents) cents.format(a) else whole.format(a.roundToLong())
}

/** "€184k", "€8.4k", "€1.2M": for axes and small tiles. */
fun moneyShort(v: Double, currency: String = Money.main): String {
    val sign = if (v < 0) "−" else ""
    val a = abs(v)
    return sign + currencySign(currency) + when {
        a >= 1_000_000 -> oneDecimal.format(a / 1_000_000) + "M"
        a >= 10_000 -> whole.format(a / 1_000) + "k"
        a >= 1_000 -> oneDecimal.format(a / 1_000) + "k"
        else -> whole.format(a.roundToLong())
    }
}

/** "+€12,480", with an explicit sign either way. */
fun moneyDelta(v: Double, currency: String = Money.main): String = (if (v >= 0) "+" else "") + money(v, currency = currency)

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
