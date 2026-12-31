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
    /** The memories and skills that computers' chats have too. */
    private val memoriesOnComputers = mutableSetOf(4L)
    private val skillsOnComputers = mutableSetOf<Long>()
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
        return Memory(id, live.text, live.summary, live.pinned, vs.first().at, last.at, if (last.deleted) last.at else null, id in memoriesOnComputers)
    }

    fun memories(deleted: Boolean): List<Memory> =
        versions.map { it.memoryId }.distinct().mapNotNull(::memory).filter { (it.deletedAt != null) == deleted }.sortedBy { it.createdAt }

    fun history(id: Long): MemoryHistory = MemoryHistory(memory(id) ?: throw ServerError(404, "memory_not_found", null), versions.filter { it.memoryId == id })

    fun create(text: String, summary: String, pinned: Boolean, computers: Boolean?): Memory {
        val id = (versions.maxOfOrNull { it.memoryId } ?: 0) + 1
        memoriesOnComputers.set(id, computers)
        add(id, text, summary, pinned, System.currentTimeMillis(), author = "user")
        return memory(id)!!
    }

    fun edit(id: Long, text: String, summary: String, pinned: Boolean, computers: Boolean?): Memory {
        if (memory(id)?.deletedAt != null || memory(id) == null) throw ServerError(404, "memory_not_found", null)
        memoriesOnComputers.set(id, computers)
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
            v.summary, v.author, v.conversationId, v.turnId, v.at, v.memoryId in memoriesOnComputers,
        )
    }

    private fun MutableSet<Long>.set(id: Long, on: Boolean?) { if (on == true) add(id) else if (on == false) remove(id) }

    // Skills.

    private val skillVersions = mutableListOf<SkillVersion>()

    private fun skill(id: Long, name: String, description: String, instructions: String, at: Long, author: String = "agent", conversation: Long? = null, turn: Long? = null, deleted: Boolean = false) {
        skillVersions += SkillVersion(nextVersion++, id, name, description, instructions, deleted, author, conversation, turn, at)
    }

    init {
        skill(
            1, "revolut_import", "Adding spending from a Revolut CSV export to the ledger",
            """
            1. Read the export with pandas. Dates are in the Started Date column; use the Amount column, in EUR.
            2. Card payments go on the Revolut card account. Skip transfers to and from the savings vault.
            3. Match each payment to a category the way earlier ones were: Pingo Doce and Continente are groceries, cafés and restaurants are eating out.
            4. Propose all of it as one change, with a short list of anything unusual.
            """.trimIndent(),
            ago(1, 3), conversation = 20, turn = 20,
        )
        skill(
            1, "revolut_import", "Adding spending from a Revolut CSV export to the ledger",
            """
            1. Read the export with pandas. Dates are in the Started Date column; use the Amount column, in EUR.
            2. Card payments go on the Revolut card account. Skip transfers to and from the savings vault.
            3. Match each payment to a category the way earlier ones were: Pingo Doce and Continente are groceries, cafés and restaurants are eating out.
            4. Check every row against the ledger first: the same date, amount and shop means it is already there.
            5. Propose all of it as one change, with a short list of anything unusual, duplicates first.
            """.trimIndent(),
            ago(0, 2), conversation = 20, turn = 21,
        )
        skill(
            2, "monthly_review", "The monthly spending review, when asked how a month went",
            """
            Start with one line: spent, earned, and what's left against the budgets.
            Then a table by top category, this month next to last month, biggest change first.
            Call out groceries against the €400 budget. Leave out categories under €20.
            Keep it short: no advice unless asked.
            """.trimIndent(),
            ago(0, 30), conversation = 1, turn = 1,
        )
        skill(
            3, "rent_split", "Splitting shared bills with Marta",
            "Rent, electricity and internet are split 60/40: the user pays 60%. Show what each owes and round to the cent. Groceries are not split.",
            ago(20), conversation = 8, turn = 106,
        )
        skill(
            3, "shared_bills", "Splitting shared bills with Marta: rent, electricity and internet",
            "Rent, electricity and internet are split 60/40: the user pays 60%. Show what each owes and round to the cent. Groceries are not split.",
            ago(6), author = "user",
        )
        skill(4, "weekly_digest", "A short Sunday summary of the week's spending", "List the five biggest payments of the week and the total by category.", ago(25), conversation = 7, turn = 105)
        skill(4, "weekly_digest", "A short Sunday summary of the week's spending", "List the five biggest payments of the week and the total by category.", ago(3), author = "user", deleted = true)
    }

    private fun userSkill(id: Long): UserSkill? {
        val vs = skillVersions.filter { it.skillId == id }.ifEmpty { return null }
        val last = vs.last()
        val live = vs.lastOrNull { !it.deleted } ?: last
        return UserSkill(id, live.name, live.description, live.instructions, vs.first().at, last.at, if (last.deleted) last.at else null, id in skillsOnComputers)
    }

    fun skills(deleted: Boolean): List<UserSkill> =
        skillVersions.map { it.skillId }.distinct().mapNotNull(::userSkill).filter { (it.deletedAt != null) == deleted }.sortedBy { it.createdAt }

    fun skillHistory(id: Long): SkillHistory = SkillHistory(userSkill(id) ?: throw ServerError(404, "skill_not_found", null), skillVersions.filter { it.skillId == id })

    private fun checkName(name: String, id: Long?) {
        if (!Regex("[a-z0-9_]{1,40}").matches(name)) throw ServerError(422, "invalid_skill", "name must be 1 to 40 lowercase letters, digits or _")
        if (name in setOf("finance", "web")) throw ServerError(422, "invalid_skill", "\"$name\" is one of Nuo's own skills: choose another name")
        if (skills(false).any { it.name == name && it.id != id }) throw ServerError(422, "invalid_skill", "there is already a skill called \"$name\"")
    }

    fun createSkill(name: String, description: String, instructions: String, computers: Boolean?): UserSkill {
        checkName(name, null)
        val id = (skillVersions.maxOfOrNull { it.skillId } ?: 0) + 1
        skillsOnComputers.set(id, computers)
        skill(id, name, description, instructions, System.currentTimeMillis(), author = "user")
        return userSkill(id)!!
    }

    fun editSkill(id: Long, name: String, description: String, instructions: String, computers: Boolean?): UserSkill {
        if (userSkill(id)?.deletedAt != null || userSkill(id) == null) throw ServerError(404, "skill_not_found", null)
        checkName(name, id)
        skillsOnComputers.set(id, computers)
        skill(id, name, description, instructions, System.currentTimeMillis(), author = "user")
        return userSkill(id)!!
    }

    fun deleteSkill(id: Long) {
        val s = userSkill(id)?.takeIf { it.deletedAt == null } ?: throw ServerError(404, "skill_not_found", null)
        skill(id, s.name, s.description, s.instructions, System.currentTimeMillis(), author = "user", deleted = true)
    }

    fun restoreSkill(id: Long, versionId: Long): UserSkill {
        val v = skillVersions.firstOrNull { it.id == versionId && it.skillId == id } ?: throw ServerError(404, "skill_not_found", null)
        if (v.deleted) { if (userSkill(id)?.deletedAt == null) deleteSkill(id) } else skill(id, v.name, v.description, v.instructions, System.currentTimeMillis(), author = "user")
        return userSkill(id)!!
    }

    /** What a turn did to skills, as the server reports it. */
    fun skillChanges(turn: Long): List<SkillChange> = skillVersions.filter { it.turnId == turn && it.byNuo }.map { v ->
        val earlier = skillVersions.any { it.skillId == v.skillId && it.id < v.id }
        SkillChange(
            v.skillId, v.id,
            when { v.deleted -> MemoryChange.Action.Deleted; earlier -> MemoryChange.Action.Updated; else -> MemoryChange.Action.Created },
            v.name, v.description, v.author, v.conversationId, v.turnId, v.at, v.skillId in skillsOnComputers,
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
                        "is_liability" to JsonPrimitive(0), "currency" to s("EUR"), "identifier" to s("···· 3318"), "archived" to JsonPrimitive(0),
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
