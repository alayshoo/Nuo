package com.alayshoo.nuo.server

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Something Nuo keeps across conversations. Times are epoch milliseconds. */
data class Memory(
    val id: Long,
    val text: String,
    val summary: String,
    val pinned: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long? = null,
    /** The chats started on a computer have it too. The person's to say: Nuo isn't told. */
    val computers: Boolean = false,
)

/** One state a memory has been in. */
data class MemoryVersion(
    val id: Long,
    val memoryId: Long,
    val text: String,
    val summary: String,
    val pinned: Boolean,
    val deleted: Boolean,
    /** "agent" or "user". */
    val author: String,
    val conversationId: Long?,
    val turnId: Long?,
    val at: Long,
) {
    val byNuo: Boolean get() = author == "agent"
}

/** A memory and every state it has been in, oldest first. */
data class MemoryHistory(val memory: Memory, val versions: List<MemoryVersion>)

/** What a turn did to a memory, as the chat shows it. */
data class MemoryChange(
    val memoryId: Long,
    val versionId: Long,
    val action: Action,
    val summary: String,
    val author: String,
    val conversationId: Long?,
    val turnId: Long?,
    val at: Long,
    /** Whether computers' chats have it, as the switch is now. */
    val computers: Boolean = false,
) {
    enum class Action { Created, Updated, Deleted }
}

/**
 * One of the user's skills: how Nuo does a task the way this user wants it,
 * written by Nuo (or the user) and loaded when the task comes up.
 */
data class UserSkill(
    val id: Long,
    /** Lowercase letters, digits and `_`: what Nuo loads it by. */
    val name: String,
    /** One line Nuo sees in every chat, to know when to load it. */
    val description: String,
    val instructions: String,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long? = null,
    /** The chats started on a computer have it too. The person's to say: Nuo isn't told. */
    val computers: Boolean = false,
)

/** One state a skill has been in. */
data class SkillVersion(
    val id: Long,
    val skillId: Long,
    val name: String,
    val description: String,
    val instructions: String,
    val deleted: Boolean,
    /** "agent" or "user". */
    val author: String,
    val conversationId: Long?,
    val turnId: Long?,
    val at: Long,
) {
    val byNuo: Boolean get() = author == "agent"
}

/** A skill and every state it has been in, oldest first. */
data class SkillHistory(val skill: UserSkill, val versions: List<SkillVersion>)

/** What a turn did to a skill, as the chat shows it. */
data class SkillChange(
    val skillId: Long,
    val versionId: Long,
    val action: MemoryChange.Action,
    val name: String,
    val description: String,
    val author: String,
    val conversationId: Long?,
    val turnId: Long?,
    val at: Long,
    /** Whether computers' chats have it, as the switch is now. */
    val computers: Boolean = false,
)

/** A batch of ledger or calendar changes Nuo proposed, and where it stands. */
data class Proposal(
    val id: Long,
    val conversationId: Long,
    val turnId: Long,
    val summary: String,
    val status: Status,
    val note: String?,
    val recordId: Long?,
    val createdAt: Long,
    val decidedAt: Long?,
    val view: ProposalView,
    /** "finance" or "calendar": the data it changes. */
    val domain: String = "finance",
    /** Applied without asking: the only calendar event its answer changed. */
    val auto: Boolean = false,
    /** The waiting proposals whose place it took, corrected. */
    val replaces: List<Long> = emptyList(),
) {
    enum class Status { Pending, Applying, Applied, Rejected, Failed, Reverted, /** A newer version took its place. */ Replaced;
        companion object {
            fun of(s: String?) = when (s) {
                "applying" -> Applying
                "applied" -> Applied
                "rejected" -> Rejected
                "failed" -> Failed
                "reverted" -> Reverted
                "replaced" -> Replaced
                else -> Pending
            }
        }
    }

    /** Still waiting for the person. */
    val open: Boolean get() = status == Status.Pending
}

/** What the review shows: counts, totals of new transactions, and each change before and after. */
data class ProposalView(
    val creates: Int,
    val updates: Int,
    val deletes: Int,
    val byProduct: List<Total>,
    val byCategory: List<Total>,
    val changes: List<ProposedChange>,
) {
    /** New transactions summed under one product or top-level category, in one currency. */
    data class Total(val name: String, val currency: String, val count: Int, val amount: java.math.BigDecimal)
}

/** One row a proposal creates, edits or removes, read with names rather than ids. */
data class ProposedChange(
    val op: Op,
    /** "transaction", "product", "snapshot", "category", "institution", "asset_class" or "goal". */
    val entity: String,
    val id: Long?,
    val before: Map<String, JsonElement>?,
    val after: Map<String, JsonElement>?,
    /** For edits: the fields that differ. */
    val changed: List<String>,
    /** Made alongside the change before it, as a note's linked task: part of that one. */
    val linked: Boolean = false,
) {
    enum class Op { Create, Update, Delete }

    /** The row as it reads now: after, or before for a removal. */
    val row: Map<String, JsonElement> get() = after ?: before.orEmpty()
}

/** A field's value as text, or null when it has none. */
fun Map<String, JsonElement>.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }

/** Reads the server's memory and proposal JSON. Pure, so it can be tested without a server. */
object AgentJson {
    fun memory(o: JsonObject) = Memory(
        o.long("id"), o.str("text"), o.str("summary"), o.strOrNull("pinned")?.toBoolean() ?: false,
        o.longOrNull("created_at") ?: 0, o.longOrNull("updated_at") ?: 0, o.longOrNull("deleted_at"),
        o.strOrNull("computers")?.toBoolean() ?: false,
    )

    fun memories(json: JsonElement): List<Memory> = json.jsonArray.map { memory(it.jsonObject) }

    fun history(json: JsonElement): MemoryHistory {
        val o = json.jsonObject
        return MemoryHistory(memory(o), o["versions"]?.jsonArray.orEmpty().map { version(it.jsonObject) })
    }

    private fun version(o: JsonObject) = MemoryVersion(
        o.long("id"), o.longOrNull("memory_id") ?: 0, o.str("text"), o.str("summary"),
        o.strOrNull("pinned")?.toBoolean() ?: false, o.strOrNull("deleted")?.toBoolean() ?: false,
        o.strOrNull("author") ?: "user", o.longOrNull("conversation_id"), o.longOrNull("turn_id"), o.longOrNull("at") ?: 0,
    )

    fun memoryChange(o: JsonObject) = MemoryChange(
        o.long("memory_id"), o.long("version_id"),
        when (o.strOrNull("action")) {
            "created" -> MemoryChange.Action.Created
            "deleted" -> MemoryChange.Action.Deleted
            else -> MemoryChange.Action.Updated
        },
        o.strOrNull("summary").orEmpty(), o.strOrNull("author") ?: "agent",
        o.longOrNull("conversation_id"), o.longOrNull("turn_id"), o.longOrNull("at") ?: 0,
        o.strOrNull("computers")?.toBoolean() ?: false,
    )

    fun memoryChanges(json: JsonElement?): List<MemoryChange> =
        (json as? JsonArray).orEmpty().map { memoryChange(it.jsonObject) }

    fun skill(o: JsonObject) = UserSkill(
        o.long("id"), o.str("name"), o.strOrNull("description").orEmpty(), o.strOrNull("instructions").orEmpty(),
        o.longOrNull("created_at") ?: 0, o.longOrNull("updated_at") ?: 0, o.longOrNull("deleted_at"),
        o.strOrNull("computers")?.toBoolean() ?: false,
    )

    fun skills(json: JsonElement): List<UserSkill> = json.jsonArray.map { skill(it.jsonObject) }

    fun skillHistory(json: JsonElement): SkillHistory {
        val o = json.jsonObject
        return SkillHistory(skill(o), o["versions"]?.jsonArray.orEmpty().map { skillVersion(it.jsonObject) })
    }

    private fun skillVersion(o: JsonObject) = SkillVersion(
        o.long("id"), o.longOrNull("skill_id") ?: 0, o.str("name"), o.strOrNull("description").orEmpty(), o.strOrNull("instructions").orEmpty(),
        o.strOrNull("deleted")?.toBoolean() ?: false, o.strOrNull("author") ?: "user",
        o.longOrNull("conversation_id"), o.longOrNull("turn_id"), o.longOrNull("at") ?: 0,
    )

    fun skillChange(o: JsonObject) = SkillChange(
        o.long("skill_id"), o.long("version_id"),
        when (o.strOrNull("action")) {
            "created" -> MemoryChange.Action.Created
            "deleted" -> MemoryChange.Action.Deleted
            else -> MemoryChange.Action.Updated
        },
        o.strOrNull("name").orEmpty(), o.strOrNull("description").orEmpty(), o.strOrNull("author") ?: "agent",
        o.longOrNull("conversation_id"), o.longOrNull("turn_id"), o.longOrNull("at") ?: 0,
        o.strOrNull("computers")?.toBoolean() ?: false,
    )

    /** Changes to skills; a server from before skills sends none. */
    fun skillChanges(json: JsonElement?): List<SkillChange> =
        (json as? JsonArray).orEmpty().map { skillChange(it.jsonObject) }

    fun proposal(json: JsonElement): Proposal {
        val o = json.jsonObject
        return Proposal(
            o.long("id"), o.longOrNull("conversation_id") ?: 0, o.longOrNull("turn_id") ?: 0,
            o.strOrNull("summary").orEmpty(), Proposal.Status.of(o.strOrNull("status")), o.strOrNull("note"),
            o.longOrNull("record_id"), o.longOrNull("created_at") ?: 0, o.longOrNull("decided_at"),
            view(o["view"] as? JsonObject ?: JsonObject(emptyMap())),
            o.strOrNull("domain") ?: "finance",
            (o["auto"] as? JsonPrimitive)?.content == "true",
            (o["replaces"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() },
        )
    }

    fun proposals(json: JsonElement?): List<Proposal> = (json as? JsonArray).orEmpty().map(::proposal)

    private fun view(o: JsonObject): ProposalView {
        val counts = o["counts"] as? JsonObject
        val totals = o["new_transactions"] as? JsonObject
        fun totals(key: String, name: String) = (totals?.get(key) as? JsonArray).orEmpty().mapNotNull { t ->
            val t = t as? JsonObject ?: return@mapNotNull null
            ProposalView.Total(
                t.strOrNull(name).orEmpty(), t.strOrNull("currency").orEmpty(), t.longOrNull("count")?.toInt() ?: 0,
                t.strOrNull("amount")?.toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO,
            )
        }
        return ProposalView(
            counts?.longOrNull("create")?.toInt() ?: 0, counts?.longOrNull("update")?.toInt() ?: 0, counts?.longOrNull("delete")?.toInt() ?: 0,
            totals("by_product", "product"), totals("by_category", "category"),
            (o["changes"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::change) },
        )
    }

    private fun change(o: JsonObject) = ProposedChange(
        op = when (o.strOrNull("op")) {
            "create" -> ProposedChange.Op.Create
            "delete" -> ProposedChange.Op.Delete
            else -> ProposedChange.Op.Update
        },
        entity = o.strOrNull("entity") ?: "row",
        id = o.longOrNull("id"),
        before = (o["before"] as? JsonObject)?.toMap(),
        after = (o["after"] as? JsonObject)?.toMap(),
        changed = (o["changed"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        linked = o.strOrNull("linked") == "true",
    )
}
