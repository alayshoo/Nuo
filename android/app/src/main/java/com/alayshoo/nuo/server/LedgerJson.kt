package com.alayshoo.nuo.server

import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Category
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
    fun parse(o: JsonObject, today: LocalDate = LocalDate.now(), zone: ZoneId = ZoneId.systemDefault()): Ledger {
        fun list(key: String) = o[key]?.jsonArray?.map { it.jsonObject }.orEmpty()
        return Ledger(
            institutions = list("institutions").map {
                Institution(it.long("id"), it.str("name"), enumOf(it.str("type"), InstitutionType.Other), it.strOrNull("notes").orEmpty())
            },
            assetClasses = list("asset_classes").map {
                AssetClass(it.long("id"), it.str("name"), series(it.str("series")), it.bool("is_liability"), it.long("sort_order").toInt())
            },
            categories = list("categories").map {
                Category(it.long("id"), it.str("name"), enumOf(it.str("kind"), FlowKind.Expense), series(it.str("series")), it.longOrNull("parent_id"))
            },
            products = list("products").map {
                Product(
                    it.long("id"), it.long("institution_id"), it.long("asset_class_id"), it.str("name"),
                    currency = it.str("currency"), identifier = it.strOrNull("identifier").orEmpty(), archived = it.bool("archived"),
                )
            },
            snapshots = list("snapshots").map {
                Snapshot(it.long("product_id"), LocalDate.parse(it.str("date")), BigDecimal(it.str("value")), it.strOrNull("quantity")?.let(::BigDecimal))
            },
            transactions = list("transactions").map {
                Transaction(
                    it.long("id"), it.long("product_id"), LocalDate.parse(it.str("date")), BigDecimal(it.str("amount")),
                    it.str("description"), enumOf(it.str("kind"), TxKind.Expense), it.strOrNull("counterparty").orEmpty(),
                    it.longOrNull("category_id"), it.strOrNull("transfer_group"),
                    quantity = it.strOrNull("quantity")?.let(::BigDecimal),
                )
            },
            records = list("records").map {
                Record(
                    it.long("id"), LocalDateTime.ofInstant(Instant.ofEpochMilli(it.long("at")), zone), it.str("summary"),
                    added = it.long("added").toInt(), edited = it.long("edited").toInt(), removed = it.long("removed").toInt(),
                    reverted = it.longOrNull("reverted_at") != null, source = it.strOrNull("source").orEmpty(),
                )
            },
            today = today,
            goals = list("goals").map(::goal),
        )
    }

    fun goal(o: JsonObject) = Goal(o.long("id"), o.str("name"), BigDecimal(o.str("target")), BigDecimal(o.str("saved")), series(o.str("series")))

    /** `teal` → [Series.Teal]; an unknown name falls back to the first hue rather than failing the whole ledger. */
    fun series(name: String): Series = enumOf(name, Series.Teal)

    private inline fun <reified E : Enum<E>> enumOf(name: String, fallback: E): E =
        enumValues<E>().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: fallback
}
