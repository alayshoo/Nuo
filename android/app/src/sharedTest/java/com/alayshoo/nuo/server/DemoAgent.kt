package com.alayshoo.nuo.server

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal

/**
 * Nuo's memories and proposals for screenshots: kept in memory, changed as
 * the server would change them.
 */
class DemoAgent(private val now: Long) {
    private fun ago(days: Int, hours: Int = 0) = now - days * 86_400_000L - hours * 3_600_000L

    private val versions = mutableListOf<MemoryVersion>()
    private var nextVersion = 1L

    private fun add(id: Long, text: String, summary: String, pinned: Boolean, at: Long, author: String = "agent", conversation: Long? = null, turn: Long? = null, deleted: Boolean = false): MemoryVersion =
        MemoryVersion(nextVersion++, id, text, summary, pinned, deleted, author, conversation, turn, at).also { versions += it }

    init {
        add(1, "Salary from Acme Lda lands on the 25th of each month, about €3,100 after tax.", "Paid on the 25th", true, ago(60), conversation = 6, turn = 104)
        add(2, "Aims to keep groceries under €350 a month.", "Groceries budget", false, ago(40), conversation = 8, turn = 106)
        add(3, "Splits the rent 60/40 with Marta: pays €720 of the €1,200.", "Rent split with Marta", false, ago(12), conversation = 6, turn = 104)
        add(4, "Prefers short answers with the numbers first, and tables over long lists.", "Likes short answers", true, ago(30), author = "user")
        add(5, "Gym membership at Fitness Hut, €34.90 a month, paid by card on the 1st.", "Gym membership", false, ago(50), conversation = 5, turn = 103)
        add(5, "Gym membership at Fitness Hut, €34.90 a month, paid by card on the 1st.", "Gym membership", false, ago(4), conversation = 5, turn = 103, deleted = true)
        add(6, "Car insurance with Fidelidade renews every March, around €410 a year.", "Car insurance renews in March", false, ago(16), conversation = 7, turn = 105)
        // The demo's worked conversation raised the groceries budget.
        add(2, "Aims to keep groceries under €400 a month, since prices went up in the autumn.", "Groceries budget", false, ago(0, 30), conversation = 1, turn = 1)
        // The November conversation learnt which card is for every day.
        add(7, "Uses the Revolut card for day-to-day spending; the Millennium current account is for bills and salary.", "Revolut is the everyday card", false, ago(0, 2), conversation = 20, turn = 21)
    }

    private val deletedIds get() = versions.groupBy { it.memoryId }.filterValues { it.last().deleted }.keys

    private fun memory(id: Long): Memory? {
        val vs = versions.filter { it.memoryId == id }.ifEmpty { return null }
        val last = vs.last()
        val live = vs.lastOrNull { !it.deleted } ?: last
        return Memory(id, live.text, live.summary, live.pinned, vs.first().at, last.at, if (last.deleted) last.at else null)
    }

    fun memories(deleted: Boolean): List<Memory> =
        versions.map { it.memoryId }.distinct().mapNotNull(::memory).filter { (it.deletedAt != null) == deleted }.sortedBy { it.createdAt }

    fun history(id: Long): MemoryHistory = MemoryHistory(memory(id) ?: throw ServerError(404, "memory_not_found", null), versions.filter { it.memoryId == id })

    fun create(text: String, summary: String, pinned: Boolean): Memory {
        val id = (versions.maxOfOrNull { it.memoryId } ?: 0) + 1
        add(id, text, summary, pinned, System.currentTimeMillis(), author = "user")
        return memory(id)!!
    }

    fun edit(id: Long, text: String, summary: String, pinned: Boolean): Memory {
        if (memory(id)?.deletedAt != null || memory(id) == null) throw ServerError(404, "memory_not_found", null)
        add(id, text, summary, pinned, System.currentTimeMillis(), author = "user")
        return memory(id)!!
    }

    fun delete(id: Long) {
        val m = memory(id)?.takeIf { it.deletedAt == null } ?: throw ServerError(404, "memory_not_found", null)
        add(id, m.text, m.summary, m.pinned, System.currentTimeMillis(), author = "user", deleted = true)
    }

    fun restore(id: Long, versionId: Long): Memory {
        val v = versions.firstOrNull { it.id == versionId && it.memoryId == id } ?: throw ServerError(404, "memory_not_found", null)
        if (v.deleted) { if (id !in deletedIds) delete(id) } else add(id, v.text, v.summary, v.pinned, System.currentTimeMillis(), author = "user")
        return memory(id)!!
    }

    /** What a turn did to memories, as the server reports it. */
    fun changes(turn: Long): List<MemoryChange> = versions.filter { it.turnId == turn && it.byNuo }.map { v ->
        val earlier = versions.any { it.memoryId == v.memoryId && it.id < v.id }
        MemoryChange(
            v.memoryId, v.id,
            when { v.deleted -> MemoryChange.Action.Deleted; earlier -> MemoryChange.Action.Updated; else -> MemoryChange.Action.Created },
            v.summary, v.author, v.conversationId, v.turnId, v.at,
        )
    }

    // Proposals.

    private fun s(v: String?): JsonElement = v?.let(::JsonPrimitive) ?: JsonNull

    private fun tx(date: String, amount: String, description: String, product: String, institution: String, category: String, parent: String, kind: String = "expense") = mapOf(
        "date" to s(date), "amount" to s(amount), "currency" to s("EUR"), "description" to s(description), "counterparty" to s(null),
        "kind" to s(kind), "product" to s(product), "institution" to s(institution), "category" to s(category), "parent_category" to s(parent),
        "transfer_group" to s(null), "quantity" to s(null), "fx_rate" to s(null),
    )

    private fun create(entity: String, after: Map<String, JsonElement>) = ProposedChange(ProposedChange.Op.Create, entity, null, null, after, emptyList())

    private val proposals = mutableListOf(
        Proposal(
            1, 20, 20, "October on the Revolut card", Proposal.Status.Applied, null, 41, ago(1, 3), ago(1, 2),
            ProposalView(
                3, 0, 0,
                listOf(ProposalView.Total("Savings vault", "EUR", 3, BigDecimal("-61.70"))),
                listOf(ProposalView.Total("Food", "EUR", 2, BigDecimal("-27.20")), ProposalView.Total("Leisure", "EUR", 1, BigDecimal("-34.50"))),
                listOf(
                    create("transaction", tx("2026-10-04", "-18.40", "Pingo Doce", "Savings vault", "Revolut", "Groceries", "Food")),
                    create("transaction", tx("2026-10-11", "-34.50", "Cinema NOS", "Savings vault", "Revolut", "Going out", "Leisure")),
                    create("transaction", tx("2026-10-19", "-8.80", "Café Nicola", "Savings vault", "Revolut", "Eating out", "Food")),
                ),
            ),
        ),
        Proposal(
            2, 20, 21, "November from your Revolut export", Proposal.Status.Pending, null, null, ago(0, 2), null,
            ProposalView(
                6, 2, 1,
                listOf(ProposalView.Total("Revolut card", "EUR", 5, BigDecimal("-130.59"))),
                listOf(
                    ProposalView.Total("Food", "EUR", 2, BigDecimal("-48.90")),
                    ProposalView.Total("Transport", "EUR", 2, BigDecimal("-70.70")),
                    ProposalView.Total("Leisure", "EUR", 1, BigDecimal("-10.99")),
                ),
                listOf(
                    create("product", mapOf(
                        "name" to s("Revolut card"), "institution" to s("Revolut"), "asset_class" to s("Cash"),
                        "is_liability" to JsonPrimitive(false), "currency" to s("EUR"), "identifier" to s("···· 3318"), "archived" to JsonPrimitive(false),
                    )),
                    create("transaction", tx("2026-11-03", "-42.10", "Pingo Doce", "Revolut card", "Revolut", "Groceries", "Food")),
                    create("transaction", tx("2026-11-07", "-12.40", "Uber", "Revolut card", "Revolut", "Public transport", "Transport")),
                    create("transaction", tx("2026-11-14", "-10.99", "Spotify", "Revolut card", "Revolut", "Subscriptions", "Leisure")),
                    create("transaction", tx("2026-11-21", "-58.30", "Galp", "Revolut card", "Revolut", "Fuel", "Transport")),
                    create("transaction", tx("2026-11-22", "-6.80", "Café Nicola", "Revolut card", "Revolut", "Eating out", "Food")),
                    ProposedChange(
                        ProposedChange.Op.Update, "transaction", 812,
                        tx("2026-11-09", "-86.40", "Continente", "Current account", "Millennium", "Eating out", "Food"),
                        tx("2026-11-09", "-86.40", "Continente", "Current account", "Millennium", "Groceries", "Food"),
                        listOf("category"),
                    ),
                    ProposedChange(
                        ProposedChange.Op.Update, "transaction", 830,
                        tx("2026-11-16", "-15.99", "Netflix", "Credit card", "Millennium", "Subscriptions", "Leisure"),
                        tx("2026-11-16", "-17.99", "Netflix Standard", "Credit card", "Millennium", "Subscriptions", "Leisure"),
                        listOf("amount", "description"),
                    ),
                    ProposedChange(
                        ProposedChange.Op.Delete, "transaction", 845,
                        tx("2026-11-03", "-42.10", "Pingo Doce", "Current account", "Millennium", "Groceries", "Food"), null, emptyList(),
                    ),
                ),
            ),
        ),
    )
    private var nextRecord = 50L

    fun proposals(turn: Long): List<Proposal> = proposals.filter { it.turnId == turn }

    fun proposal(id: Long): Proposal = proposals.firstOrNull { it.id == id } ?: throw ServerError(404, "proposal_not_found", null)

    private fun decide(id: Long, change: (Proposal) -> Proposal): Proposal {
        val p = proposal(id)
        if (p.status != Proposal.Status.Pending) throw ServerError(409, "proposal_decided", p.status.name.lowercase())
        return change(p).also { n -> proposals.replaceAll { if (it.id == id) n else it } }
    }

    fun approve(id: Long) = decide(id) { it.copy(status = Proposal.Status.Applied, recordId = nextRecord++, decidedAt = System.currentTimeMillis()) }

    fun reject(id: Long, note: String?) = decide(id) { it.copy(status = Proposal.Status.Rejected, note = note, decidedAt = System.currentTimeMillis()) }

    fun revert(record: Long) {
        val p = proposals.firstOrNull { it.recordId == record } ?: throw ServerError(404, "record_not_found", null)
        if (p.status == Proposal.Status.Reverted) throw ServerError(409, "already_reverted", null)
        proposals.replaceAll { if (it.id == p.id) it.copy(status = Proposal.Status.Reverted) else it }
    }
}
