package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.AgentJson
import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.ChatReply
import com.alayshoo.nuo.server.Conversation
import com.alayshoo.nuo.server.ConversationSummary
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.MemoryChange
import com.alayshoo.nuo.server.Proposal
import com.alayshoo.nuo.server.ServerError
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import com.alayshoo.nuo.server.TurnEvent
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json

/** Made-up chats, kept in memory: what they propose changes nothing. [pace] is how long each step of an answer takes, in ms. */
class DemoChats(private val pace: Long = 500, private val now: () -> Long = System::currentTimeMillis) : ChatBackend {
    private class Kept(var title: String, var at: Long, var exchanges: List<Exchange>)

    private val hour = 3_600_000L
    private var turns = 10L
    private val kept = linkedMapOf(
        1L to Kept(
            "A free evening for dinner", now() - hour,
            listOf(
                exchange(
                    1, "Which evening is good to have Ana over for dinner?",
                    "You're in Porto from Saturday to Monday, so these fit best:\n\n- **Thursday**, but it's your mum's birthday\n- **Tuesday**, once you're back\n\nI'd pick **Tuesday**.",
                    "calendar_query",
                ),
                exchange(2, "Tuesday then. Put it in, and start a list of what to buy.", "Both are ready for you to look over: dinner on Tuesday at 19:30, and a shopping list linked to it.", "propose_calendar_changes", listOf(proposal())),
            ),
        ),
        2L to Kept("Packing for Porto", now() - 26 * hour, listOf(
            exchange(3, "What's still open on my packing list?", "Three things: the charger, the rain jacket and the tickets.", "notes_query"),
            exchange(5, "I always forget the charger, keep that in mind for next time.", "Noted: I'll put it first when we pack.", "write_memory")
                .copy(memoryChanges = listOf(MemoryChange(1, 1, MemoryChange.Action.Created, "Forgets the charger when packing", "agent", 2, 5, now(), computers = true))),
        )),
        3L to Kept("The design review", now() - 75 * hour, listOf(exchange(4, "When is the design review?", "Wednesday at 16:00.", "calendar_query"))),
    )

    private fun exchange(turn: Long, message: String, reply: String, tool: String, proposals: List<Proposal> = emptyList()) = Exchange(
        turn, message, emptyList(), listOf(ToolUse(tool, null, null, ok = true, error = null, durationMs = 40)),
        reply, Stop.Done, emptyList(), 0.004, "demo/model", proposals = proposals,
    )

    private fun proposal(): Proposal = AgentJson.proposal(Json.parseToJsonElement("""
        {"id": 1, "conversation_id": 1, "turn_id": 2, "domain": "calendar", "status": "pending", "created_at": ${now() - hour},
         "summary": "Dinner with Ana on Tuesday, and what to buy",
         "view": {"counts": {"create": 2, "update": 0, "delete": 0}, "changes": [
            {"op": "create", "entity": "event", "after": {"calendar": "Personal", "title": "Dinner with Ana", "start": "2026-09-22T19:30", "end": "2026-09-22T22:00", "place": "Home"}},
            {"op": "create", "entity": "note", "after": {"title": "Dinner on Tuesday", "list": "Mushrooms\nRisotto rice\nWhite wine\nLemons", "linked": "Dinner with Ana"}}]}}
    """))

    private fun chat(id: Long) = kept[id] ?: throw ServerError(404, "conversation_not_found", null)

    override suspend fun conversations() = kept.map { (id, c) -> ConversationSummary(id, c.title, c.at, c.at, c.exchanges.size, 0.01, computer = true) }.sortedByDescending { it.updatedAt }

    override suspend fun conversation(id: Long) = chat(id).let { Conversation(id, it.title, it.exchanges) }

    override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean): ChatReply = chatStream(conversationId, message, attachments, dictated) {}

    override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
        val answer = "This is a demo, so there's no model to ask. With a server, Nuo answers here from your **calendar** and **notes**."
        val turn = ++turns
        onEvent(TurnEvent.Round(1, turn))
        delay(pace)
        onEvent(TurnEvent.ToolStart(1, "c$turn", "calendar_query", null))
        delay(pace)
        onEvent(TurnEvent.ToolEnd("c$turn", true, null, null))
        onEvent(TurnEvent.Round(2, turn))
        answer.split(" ").forEach { delay(pace / 12); onEvent(TurnEvent.Text(2, "$it ")) }
        val e = exchange(turn, message, answer, "calendar_query")
        val id = conversationId ?: (kept.keys.max() + 1)
        val c = kept.getOrPut(id) { Kept(message.take(40), now(), emptyList()) }
        c.exchanges += e
        c.at = now()
        return ChatReply(id, e)
    }

    override suspend fun rename(id: Long, title: String) { chat(id).title = title }
    override suspend fun delete(id: Long) { kept.remove(id) }
    override suspend fun file(conversationId: Long, fileId: Long): ByteArray = throw ServerError(404, "not_found", null)

    override suspend fun proposal(id: Long) = kept.values.flatMap { it.exchanges }.flatMap { it.proposals }.firstOrNull { it.id == id } ?: throw ServerError(404, "proposal_not_found", null)
    override suspend fun approve(id: Long) = decide(id) { it.copy(status = Proposal.Status.Applied, recordId = 1) }
    override suspend fun reject(id: Long, note: String?) = decide(id) { it.copy(status = Proposal.Status.Rejected, note = note) }
    override suspend fun revertCalendarRecord(id: Long) { decide(1) { it.copy(status = Proposal.Status.Reverted) } }

    private suspend fun decide(id: Long, change: (Proposal) -> Proposal): Proposal {
        val now = change(proposal(id)).copy(decidedAt = now())
        kept.values.forEach { c -> c.exchanges = c.exchanges.map { e -> e.copy(proposals = e.proposals.map { if (it.id == id) now else it }) } }
        return now
    }
}
