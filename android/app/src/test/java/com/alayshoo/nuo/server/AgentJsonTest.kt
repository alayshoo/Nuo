package com.alayshoo.nuo.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentJsonTest {
    private val conversation = """
        {"id": 4, "title": "Revolut", "created_at": 1, "updated_at": 2,
         "messages": [
           {"turn_id": 9, "role": "user", "content": "Add November"},
           {"turn_id": 9, "role": "assistant", "content": "Done, have a look."}
         ],
         "turns": [{"id": 9, "stop": "done", "trace": []}],
         "files": [],
         "proposals": [{"id": 3, "conversation_id": 4, "turn_id": 9, "call_id": "c1", "summary": "November",
           "status": "pending", "note": null, "record_id": null, "created_at": 5, "decided_at": null,
           "view": {"summary": "November", "counts": {"create": 1, "update": 1, "delete": 0},
             "new_transactions": {"by_product": [{"product": "Card", "currency": "EUR", "count": 1, "amount": "-42.1"}],
                                  "by_category": [{"category": "Food", "currency": "EUR", "count": 1, "amount": "-42.1"}]},
             "changes": [
               {"op": "create", "entity": "transaction", "before": null,
                "after": {"date": "2026-11-03", "amount": "-42.10", "currency": "EUR", "description": "Pingo Doce", "category": "Groceries", "parent_category": "Food"}},
               {"op": "update", "entity": "transaction", "id": 10,
                "before": {"id": 10, "category": "Food"}, "after": {"id": 10, "category": "Groceries"}, "changed": ["category"]}
             ]}}],
         "memory_changes": [{"memory_id": 2, "version_id": 7, "action": "updated", "summary": "Groceries budget",
           "author": "agent", "conversation_id": 4, "turn_id": 9, "at": 6}]}
    """.trimIndent()

    @Test
    fun a_conversation_carries_its_proposals_and_memory_changes_by_turn() {
        val c = ChatJson.conversation(ChatJson.parse(conversation))
        val e = c.exchanges.single()
        assertEquals(1, e.memoryChanges.size)
        assertEquals(MemoryChange.Action.Updated, e.memoryChanges[0].action)
        assertEquals("Groceries budget", e.memoryChanges[0].summary)
        val p = e.proposals.single()
        assertEquals(Proposal.Status.Pending, p.status)
        assertEquals(1, p.view.creates)
        assertEquals(java.math.BigDecimal("-42.1"), p.view.byProduct[0].amount)
        assertEquals("Pingo Doce", p.view.changes[0].row.text("description"))
        assertNull(p.view.changes[0].id)
        assertEquals(listOf("category"), p.view.changes[1].changed)
        assertEquals(10L, p.view.changes[1].id)
    }

    @Test
    fun a_proposal_says_whether_it_was_applied_without_asking() {
        fun auto(more: String) = AgentJson.proposal(ChatJson.parse("""{"id": 3, "status": "applied", "domain": "calendar"$more}""")).auto
        assertEquals(true, auto(""", "auto": true"""))
        assertEquals(false, auto(""", "auto": false"""))
        // A server from before.
        assertEquals(false, auto(""))
    }

    @Test
    fun a_proposal_says_which_ones_it_replaces() {
        fun read(more: String) = AgentJson.proposal(ChatJson.parse("""{"id": 3$more}"""))
        assertEquals(listOf(1L, 2L), read(""", "replaces": [1, 2]""").replaces)
        assertEquals(Proposal.Status.Replaced, read(""", "status": "replaced"""").status)
        // A server from before.
        assertEquals(emptyList<Long>(), read("").replaces)
    }

    @Test
    fun a_memory_reads_with_its_versions() {
        val h = AgentJson.history(ChatJson.parse("""
            {"id": 2, "text": "Under 400", "summary": "Groceries budget", "pinned": true, "created_at": 1, "updated_at": 3,
             "versions": [
               {"id": 1, "memory_id": 2, "text": "Under 350", "summary": "Groceries budget", "pinned": false, "deleted": false, "author": "agent", "conversation_id": 4, "turn_id": 8, "at": 1},
               {"id": 7, "memory_id": 2, "text": "Under 400", "summary": "Groceries budget", "pinned": true, "deleted": false, "author": "user", "conversation_id": null, "turn_id": null, "at": 3}
             ]}
        """))
        assertEquals(true, h.memory.pinned)
        assertNull(h.memory.deletedAt)
        assertEquals(2, h.versions.size)
        assertEquals(true, h.versions[0].byNuo)
        assertNull(h.versions[1].turnId)
    }
}
