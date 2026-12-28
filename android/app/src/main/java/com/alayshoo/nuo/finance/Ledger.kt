package com.alayshoo.nuo.finance

import com.alayshoo.nuo.ui.theme.Series
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/*
 * The finance data model, carried over from Strata:
 *
 *   Institution ──┐
 *                 ├── Product (an account or holding, one currency) ──┬── Snapshot (its value on a date)
 *   AssetClass ───┘                                                   └── Transaction (a signed flow)
 *   Category ── Category (sub-categories) ────────────────────────────────┘ (expenses and income only)
 *   Record ── every change the model made, so it can be looked at and reverted
 *
 * Recorded values are anchors: exact on their own dates. Amounts are exact
 * decimals in the product's own currency.
 */

enum class InstitutionType(val label: String) {
    Bank("Bank"),
    Broker("Broker"),
    Exchange("Exchange"),
    Wallet("Wallet"),
    Employer("Employer"),
    Pension("Pension fund"),
    Insurance("Insurance"),
    Other("Other"),
}

/** Where products are held: a bank, broker, exchange, employer… */
data class Institution(
    val id: Long,
    val name: String,
    val type: InstitutionType,
    val notes: String = "",
)

/** How holdings are grouped in charts. Liabilities (a mortgage, a card balance) count against net worth. */
data class AssetClass(
    val id: Long,
    val name: String,
    val series: Series,
    val isLiability: Boolean = false,
    val sortOrder: Int = 0,
)

enum class FlowKind(val label: String) { Expense("Expense"), Income("Income") }

/**
 * Where money comes from or goes. A category with a [parentId] is a
 * sub-category and takes its parent's kind; colours belong to top-level
 * categories, so sub-categories share their parent's hue.
 */
data class Category(
    val id: Long,
    val name: String,
    val kind: FlowKind,
    val series: Series,
    val parentId: Long? = null,
)

/** An account or holding at one institution, in one currency. */
data class Product(
    val id: Long,
    val institutionId: Long,
    val assetClassId: Long,
    val name: String,
    /** ISO 4217 code; every snapshot and transaction of this product is in it. */
    val currency: String = "EUR",
    /** IBAN tail, ISIN, ticker: whatever identifies it on statements. */
    val identifier: String = "",
    val archived: Boolean = false,
)

/** A product's value on a date. Liabilities store what is owed as a positive number. */
data class Snapshot(
    val productId: Long,
    val date: LocalDate,
    val value: BigDecimal,
    val quantity: BigDecimal? = null,
    /** The server's id, for editing; 0 for one made up in a demo. */
    val id: Long = 0,
    val note: String = "",
)

/**
 * What a transaction means. Only expenses and income take a category and
 * count as spending or earning; transfers and trades move money between the
 * user's own products.
 */
enum class TxKind(val label: String) {
    Expense("Expense"),
    Income("Income"),
    Transfer("Transfer"),
    Trade("Trade"),
    Dividend("Dividend"),
    Interest("Interest"),
    Fee("Fee"),
}

data class Transaction(
    val id: Long,
    val productId: Long,
    val date: LocalDate,
    /** Signed, in the product's currency, from the product's point of view. */
    val amount: BigDecimal,
    val description: String,
    val kind: TxKind,
    val counterparty: String = "",
    /** The most specific category: a sub-category where one fits. */
    val categoryId: Long? = null,
    /** Shared by the legs of one transfer or trade. */
    val transferGroup: String? = null,
    /** Units bought (positive) or sold (negative), for a trade in a holding. */
    val quantity: BigDecimal? = null,
)

/** One change the model made to the ledger, kept so it can be reviewed and reverted. */
data class Record(
    val id: Long,
    val at: java.time.LocalDateTime,
    val summary: String,
    val added: Int = 0,
    val edited: Int = 0,
    val removed: Int = 0,
    val reverted: Boolean = false,
    /** What the change did, one line per row it touched (or a sample of them). */
    val details: List<String> = emptyList(),
    /** Where it came from: the chat or the document Nuo was working from. */
    val source: String = "",
)

/**
 * Something the user is saving for, from retirement to a jacket: a price in
 * its own currency, fed by the products set aside for it.
 */
data class Goal(
    val id: Long,
    val name: String,
    val target: BigDecimal,
    /** The sources' amounts in the goal's currency, at the latest rates. */
    val saved: BigDecimal,
    val series: Series,
    val currency: String = "EUR",
    val sources: List<GoalSource> = emptyList(),
    /** A source (or the goal) is in a currency with no rate yet, so [saved] leaves it out. */
    val missingRates: Boolean = false,
) {
    /** How far along, from 0 to 1. */
    val progress: Double get() = if (target.signum() <= 0) 1.0 else (saved.toDouble() / target.toDouble()).coerceIn(0.0, 1.0)

    fun source(productId: Long): GoalSource? = sources.firstOrNull { it.productId == productId }
}

/** A fixed amount of one product put towards a goal, in the product's currency. */
data class GoalSource(
    val id: Long,
    val productId: Long,
    val amount: BigDecimal,
    val currency: String,
    /** [amount] in the goal's currency; null without a rate. */
    val inGoalCurrency: BigDecimal?,
    /** The product holds less than its sources ask for, across every goal. */
    val overCommitted: Boolean = false,
    /** Units of the product committed (shares, fund units): [amount] is what they're worth at its latest price. Null for a fixed amount. */
    val units: BigDecimal? = null,
)

/** What to put towards a goal from one product: an [amount] in its currency, or [units] whose worth floats with its price. */
data class SourceSet(val productId: Long, val amount: BigDecimal, val units: BigDecimal? = null)

/** What one product has promised to goals, against what it holds. */
data class Commitment(
    val productId: Long,
    val currency: String,
    val committed: BigDecimal,
    /** What it holds today, its latest snapshot rolled on by the transactions since; null if nothing values it. */
    val value: BigDecimal?,
    /** The last day on record behind [value]: its latest snapshot or a later transaction. */
    val valueDate: LocalDate?,
    /** How much more is promised than it holds; null unless over-committed. */
    val overBy: BigDecimal?,
)

/** What a product holds: its [value] today, and the last day on record behind it. */
data class Held(val value: BigDecimal, val date: LocalDate)

/** Everything in the ledger at once. Plain lists for now; Room comes later. */
data class Ledger(
    val institutions: List<Institution>,
    val assetClasses: List<AssetClass>,
    val categories: List<Category>,
    val products: List<Product>,
    val snapshots: List<Snapshot>,
    val transactions: List<Transaction>,
    val records: List<Record>,
    /** The day the figures are as of. */
    val today: LocalDate,
    /** What the user is saving towards. */
    val goals: List<Goal> = emptyList(),
    /** Per product that feeds goals: how much it has promised against what it holds. */
    val commitments: List<Commitment> = emptyList(),
    /** Exchange rates, for showing everything in [currency]. */
    val fx: Fx = Fx.None,
    /** The main currency: totals and charts are shown in it. */
    val currency: String = "EUR",
) {
    private val categoryById = categories.associateBy { it.id }

    /** Values every product on any day; built once per ledger, on first use, and shared by every range. */
    val valuator: Valuator by lazy {
        val owed = assetClasses.filter { it.isLiability }.map { it.id }.toSet()
        Valuator(products, snapshots, transactions, products.filter { it.assetClassId in owed }.map { it.id }.toSet())
    }

    private val analytics = HashMap<Period, Analytics>()

    /**
     * Every figure for one range, worked out as it is first asked for and kept with the ledger: coming back to
     * the Finance tab or opening a widget doesn't start over. For the main thread, like the screens that ask.
     */
    fun analytics(period: Period): Analytics = analytics.getOrPut(period) { Analytics(this, period) }

    fun category(id: Long?): Category? = id?.let { categoryById[it] }

    /** The top-level category a category belongs to (itself, if it is top-level). */
    fun topCategory(id: Long?): Category? {
        var c = category(id) ?: return null
        while (c.parentId != null) c = categoryById[c.parentId] ?: break
        return c
    }

    fun goal(id: Long): Goal? = goals.firstOrNull { it.id == id }

    fun commitment(productId: Long): Commitment? = commitments.firstOrNull { it.productId == productId }

    /**
     * What [productId] holds today, to the cent, as the rest of the app values
     * it: its latest snapshot plus the transactions since, so a sale after the
     * snapshot counts. Null when nothing on record values it.
     */
    fun holds(productId: Long): Held? {
        // Nothing of its own on record yet (all of it still to come): nothing to go by, as on the server.
        val last = listOfNotNull(
            snapshots.filter { it.productId == productId && it.date <= today }.maxOfOrNull { it.date },
            transactions.filter { it.productId == productId && it.date <= today }.maxOfOrNull { it.date },
        ).maxOrNull() ?: return null
        val value = valuator.valueAt(productId, today)?.setScale(2, RoundingMode.HALF_UP) ?: return null
        return Held(value, last)
    }

    /**
     * Commitments and their sources' warnings measured against what each
     * product [holds] on this ledger's [today], as the server measures them on
     * its own day: so they stay right across midnight, after a change made
     * here before the next fetch, and against an older server that read the
     * latest snapshot alone.
     */
    fun valued(): Ledger {
        if (commitments.isEmpty()) return this
        val cs = commitments.map { c ->
            // Nothing here values it: the server's figures stand.
            val h = holds(c.productId) ?: return@map c
            c.copy(value = h.value, valueDate = h.date, overBy = (c.committed - h.value).takeIf { it.signum() > 0 })
        }
        val over = cs.filter { it.overBy != null }.map { it.productId }.toSet()
        return copy(
            commitments = cs,
            goals = goals.map { g -> g.copy(sources = g.sources.map { s -> s.copy(overCommitted = s.productId in over) }) },
        )
    }

    /** Every goal [productId] feeds, with how much of it each takes. */
    fun goalsFedBy(productId: Long): List<Pair<Goal, GoalSource>> =
        goals.mapNotNull { g -> g.source(productId)?.let { g to it } }

    fun subcategories(parentId: Long): List<Category> = categories.filter { it.parentId == parentId }
}
