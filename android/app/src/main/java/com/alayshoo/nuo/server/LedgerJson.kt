package com.alayshoo.nuo.server

import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.Commitment
import com.alayshoo.nuo.finance.Fx
import com.alayshoo.nuo.finance.GoalSource
import com.alayshoo.nuo.finance.FlowKind
import com.alayshoo.nuo.finance.Goal
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.InstitutionType
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Record
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * `GET /v1/finance/ledger` into the app's [Ledger]. The server names fields as
 * its schema does, in snake_case; amounts are exact decimal strings, dates
 * `YYYY-MM-DD`, timestamps milliseconds, and kinds and colours lowercase names.
 */
object LedgerJson {
    fun parse(o: JsonObject, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault(), currency: String = "EUR"): Ledger {
        fun list(key: String) = o[key]?.jsonArray?.map { it.jsonObject }.orEmpty()
        return Ledger(
            institutions = list("institutions").map(::institution),
            assetClasses = list("asset_classes").map(::assetClass),
            categories = list("categories").map(::category),
            products = list("products").map(::product),
            snapshots = list("snapshots").map(::snapshot),
            transactions = list("transactions").map(::transaction),
            records = list("records").map {
                Record(
                    it.long("id"), LocalDateTime.ofInstant(Instant.ofEpochMilli(it.long("at")), zone), it.str("summary"),
                    added = it.long("added").toInt(), edited = it.long("edited").toInt(), removed = it.long("removed").toInt(),
                    reverted = it.longOrNull("reverted_at") != null, source = it.strOrNull("source").orEmpty(),
                )
            },
            today = today,
            goals = list("goals").map(::goal),
            commitments = list("commitments").map(::commitment),
            fx = (o["fx"] as? JsonObject)?.let(::fx) ?: Fx.None,
            currency = currency,
        ).valued()
    }

    fun institution(o: JsonObject) =
        Institution(o.long("id"), o.str("name"), enumOf(o.str("type"), InstitutionType.Other), o.strOrNull("notes").orEmpty())

    fun category(o: JsonObject) =
        Category(o.long("id"), o.str("name"), enumOf(o.str("kind"), FlowKind.Expense), series(o.str("series")), o.longOrNull("parent_id"))

    fun assetClass(o: JsonObject) =
        AssetClass(o.long("id"), o.str("name"), series(o.str("series")), o.bool("is_liability"), o.long("sort_order").toInt())

    fun product(o: JsonObject) = Product(
        o.long("id"), o.long("institution_id"), o.long("asset_class_id"), o.str("name"),
        currency = o.str("currency"), identifier = o.strOrNull("identifier").orEmpty(), archived = o.bool("archived"),
    )

    fun snapshot(o: JsonObject) = Snapshot(
        o.long("product_id"), LocalDate.parse(o.str("date")), BigDecimal(o.str("value")), o.strOrNull("quantity")?.let(::BigDecimal),
        id = o.longOrNull("id") ?: 0, note = o.strOrNull("note").orEmpty(),
    )

    fun transaction(o: JsonObject) = Transaction(
        o.long("id"), o.long("product_id"), LocalDate.parse(o.str("date")), BigDecimal(o.str("amount")),
        o.str("description"), enumOf(o.str("kind"), TxKind.Expense), o.strOrNull("counterparty").orEmpty(),
        o.longOrNull("category_id"), o.strOrNull("transfer_group"),
        quantity = o.strOrNull("quantity")?.let(::BigDecimal),
    )

    fun goal(o: JsonObject) = Goal(
        o.long("id"), o.str("name"), BigDecimal(o.str("target")), BigDecimal(o.str("saved")), series(o.str("series")),
        currency = o.strOrNull("currency") ?: "EUR",
        sources = o["sources"]?.jsonArray?.map { it.jsonObject }.orEmpty().map(::source),
        missingRates = o["missing_rates"]?.let { o.bool("missing_rates") } ?: false,
    )

    fun source(o: JsonObject) = GoalSource(
        o.long("id"), o.long("product_id"), BigDecimal(o.str("amount")), o.str("currency"),
        o.strOrNull("amount_in_goal_currency")?.let(::BigDecimal), o["over_committed"]?.let { o.bool("over_committed") } ?: false,
        o.strOrNull("units")?.let(::BigDecimal),
    )

    fun commitment(o: JsonObject) = Commitment(
        o.long("product_id"), o.str("currency"), BigDecimal(o.str("committed")),
        o.strOrNull("value")?.let(::BigDecimal), o.strOrNull("value_date")?.let(LocalDate::parse), o.strOrNull("over_by")?.let(::BigDecimal),
    )

    /** `fx`: the latest rates, and each currency in use day by day. */
    fun fx(o: JsonObject): Fx {
        fun rates(e: JsonObject?) = e.orEmpty().mapValues { (_, v) -> BigDecimal(v.jsonPrimitive.content) }
        return Fx(
            o.strOrNull("as_of")?.let(LocalDate::parse),
            rates(o["latest"] as? JsonObject),
            (o["history"] as? JsonObject).orEmpty().mapValues { (_, days) -> rates(days as? JsonObject).mapKeys { LocalDate.parse(it.key) } },
        )
    }

    /** `teal` → [Series.Teal]; an unknown name falls back to the first hue rather than failing the whole ledger. */
    fun series(name: String): Series = enumOf(name, Series.Teal)

    private inline fun <reified E : Enum<E>> enumOf(name: String, fallback: E): E =
        enumValues<E>().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: fallback
}
