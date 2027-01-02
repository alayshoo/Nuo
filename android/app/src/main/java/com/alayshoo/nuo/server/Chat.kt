package com.alayshoo.nuo.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/** A past conversation, as the menu lists it. Times are epoch milliseconds. */
data class ConversationSummary(
    val id: Long,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val turns: Int,
    val costUsd: Double,
    /** The main chat: the one that goes on for good. Every other conversation is a side chat. */
    val main: Boolean = false,
    /** Answers Nuo wrote on its own (scheduled checks) since the person last opened it. */
    val unread: Int = 0,
    /** A thread: Nuo's own side conversation, working on this task of its list. Not one of the person's chats. */
    val taskId: Long? = null,
    /** Started on a computer: Nuo has the calendar, the notes and the docs only in it, and every paired computer can read it. */
    val computer: Boolean = false,
)

/** A task on Nuo's own list, which it keeps in the main chat; [threadId] is its thread, while it has one. */
data class NuoTask(
    val id: Long,
    val title: String,
    /** open, waiting, done or dropped. */
    val status: String,
    val nextStep: String?,
    val threadId: Long?,
    /** working (its thread runs a turn), queued (work waits to start), or null. */
    val threadState: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val closedAt: Long?,
    val notes: List<TaskNote>,
) {
    val active: Boolean get() = status == "open" || status == "waiting"
}

/** A line in a task's log, by Nuo or by the person. */
data class TaskNote(val id: Long, val text: String, val byUser: Boolean, val createdAt: Long)

/**
 * A check Nuo scheduled for itself in the main chat: when it falls due, Nuo
 * does [what] and writes the person a message there.
 */
data class Check(
    val id: Long,
    val conversationId: Long,
    /** Nuo's instruction to itself. */
    val what: String,
    /** The local date and time it was set for: `2026-12-24 09:00`. */
    val localTime: String,
    /** `daily`, `weekly` or `monthly`; null for once. */
    val repeat: String?,
    /** When it runs next (Unix ms). */
    val dueAt: Long,
    val createdAt: Long,
    val runs: Int = 0,
    val lastRunAt: Long? = null,
)

/** A file a turn wrote, such as a chart or a CSV, or one the person sent with their message. [data] is there when the server sent the bytes along. */
data class ChatFile(
    val id: Long,
    val name: String,
    val mediaType: String,
    val size: Long,
    val data: ByteArray? = null,
    /** The person added it to their message, rather than Nuo making it. */
    val uploaded: Boolean = false,
) {
    val isImage: Boolean get() = mediaType.startsWith("image/") && mediaType != "image/svg+xml"
    override fun equals(other: Any?) = other is ChatFile && other.id == id && other.name == name && other.data.contentEquals(data)
    override fun hashCode() = id.hashCode()
}

/**
 * A file the person adds to a message: a photo, a PDF, a CSV. Sent with the
 * message; the server keeps it with the conversation and Nuo opens it with a tool.
 */
data class Attachment(val name: String, val mediaType: String, val bytes: ByteArray) {
    val isImage: Boolean get() = mediaType.startsWith("image/") && mediaType != "image/svg+xml"
    val size: Long get() = bytes.size.toLong()
    override fun equals(other: Any?) = other is Attachment && other.name == name && other.mediaType == mediaType && other.bytes.contentEquals(bytes)
    override fun hashCode() = name.hashCode() * 31 + bytes.size

    /** As a file shown in the chat before the server has stored it. */
    fun asFile(id: Long) = ChatFile(id, name, mediaType, size, bytes, uploaded = true)
}

/** One tool call the model made while answering: what it asked for, what came back, and whether it worked. */
data class ToolUse(val tool: String, val arguments: JsonElement?, val result: String?, val ok: Boolean, val error: String?, val durationMs: Long)

/** How a turn ended: an answer, or a limit it ran into. */
enum class Stop { Done, Empty, MaxRounds, Budget, Timeout, Interrupted, /** The person pressed stop. */ Stopped;
    companion object {
        fun of(s: String?) = when (s) {
            "empty" -> Empty
            "max_rounds" -> MaxRounds
            "budget" -> Budget
            "timeout" -> Timeout
            "interrupted" -> Interrupted
            "stopped" -> Stopped
            else -> Done
        }
    }
}

/** Why an answer came back with nothing in it, as far as the model's provider said. */
data class EmptyAnswer(
    val why: Why,
    /** The provider's own words for it: "content_filter (refusal)". */
    val finishReason: String?,
) {
    enum class Why { /** Refused, or filtered. */ Blocked, /** Out of tokens before it answered. */ Length, Unclear }
}

/** One thing Nuo did on its way to an answer, in the order it did it. */
sealed interface ExchangeStep {
    /** The model's reasoning in words, or its summary. */
    data class Reasoning(val text: String) : ExchangeStep
    /** Text the model wrote alongside its tool calls: thinking aloud. */
    data class Thought(val text: String) : ExchangeStep
    data class Tool(val use: ToolUse) : ExchangeStep
}

/**
 * One exchange: the person's message, and what Nuo did and said back. Text
 * the model wrote alongside its tool calls is kept in [thoughts], in order;
 * [steps] has those, its reasoning and its tools, interleaved as they happened.
 */
data class Exchange(
    val turnId: Long,
    val message: String,
    val thoughts: List<String>,
    val tools: List<ToolUse>,
    val reply: String?,
    val stop: Stop,
    val files: List<ChatFile>,
    val costUsd: Double,
    val model: String?,
    val steps: List<ExchangeStep> = thoughts.map(ExchangeStep::Thought) + tools.map(ExchangeStep::Tool),
    /** What the turn did to Nuo's memories. */
    val memoryChanges: List<MemoryChange> = emptyList(),
    /** What the turn did to the user's skills. */
    val skillChanges: List<SkillChange> = emptyList(),
    /** Ledger changes the turn proposed, as they stand now. */
    val proposals: List<Proposal> = emptyList(),
    /** Files the person sent with [message]. */
    val uploads: List<ChatFile> = emptyList(),
    /** The person spoke [message], and it was transcribed. */
    val dictated: Boolean = false,
    /** A scheduled check started this turn, not the person: [message] is empty. */
    val check: Check? = null,
    /** When the turn started (Unix ms); 0 when unknown. */
    val startedAt: Long = 0,
    /** What started the turn, if not the person: check, report (threads' reports) or thread (the main chat's request). */
    val wake: String? = null,
    /** The check's instruction, the reports, or the request. */
    val wakeText: String? = null,
    /** The server's ids of its messages, to find the one a search found; none for a turn that has only just landed. */
    val messageIds: List<Long> = emptyList(),
    /** Why, when [stop] is Empty; null from a server that doesn't say. */
    val empty: EmptyAnswer? = null,
)

/** A conversation a search found, and the message that matched best: whose it is, and the words around the match. */
data class ChatFound(val conversationId: Long, val messageId: Long, val mine: Boolean, val snippet: List<Piece>) {
    /** Some of the snippet, and whether it is what was searched for. */
    data class Piece(val text: String, val match: Boolean)
}

/**
 * The start of a long conversation, summarized: later turns send Nuo [summary]
 * in place of the messages up to [throughMessageId], the last of turn
 * [afterTurnId]. The messages stay stored and shown.
 */
data class Compaction(
    val id: Long,
    val throughMessageId: Long,
    val afterTurnId: Long?,
    val summary: String,
    val model: String,
    val costUsd: Double,
    val createdAt: Long,
)

/**
 * The person started the main chat over: later turns send Nuo nothing up to
 * turn [afterTurnId]. All of it stays stored and shown. Numbered along with
 * the [Compaction]s, so one with a lower id came before it.
 */
data class Reset(val id: Long, val afterTurnId: Long, val createdAt: Long)

/**
 * A whole conversation, as stored on the server, with the times its start
 * was summarized, oldest first; [compacting] while it is being summarized.
 */
data class Conversation(
    val id: Long,
    val title: String,
    val exchanges: List<Exchange>,
    val compactions: List<Compaction> = emptyList(),
    val compacting: Boolean = false,
    /** The main chat: the one that goes on for good. */
    val main: Boolean = false,
    /** Answers checks wrote since the person last opened it. */
    val unread: Int = 0,
    /** A thread: the task of Nuo's list it works on. */
    val taskId: Long? = null,
    /** What turns before [exchanges] cost, where only the last ones are kept (see [KeptChats]). */
    val earlierCostUsd: Double = 0.0,
    /** Why the last summary failed, if it did, and as far as the server says. */
    val compactionError: CompactionError? = null,
    /** The times the person started it over, oldest first. */
    val resets: List<Reset> = emptyList(),
)

/**
 * Why a summary couldn't be written: the [model] that was to (blank if not
 * known), the [reason] in words, when (Unix ms), and the last turn there was
 * then, which the line saying so goes after.
 */
data class CompactionError(val model: String, val reason: String, val at: Long = 0, val afterTurnId: Long? = null)

/**
 * What a chat call answers: the conversation it went into (new or not) and
 * the exchange it added. [compacting]: the conversation got long, and its
 * start is being summarized now; the next message waits for it.
 */
data class ChatReply(val conversationId: Long, val exchange: Exchange, val compacting: Boolean = false)

/**
 * What a streamed turn says as it goes. Only for showing the way: the
 * finished turn ([ChatReply]) is the record and replaces it all.
 */
sealed interface TurnEvent {
    /** A model call starts; text from here on belongs to [round]. */
    data class Round(val round: Int, /** Names the turn, to ask it to make way; null when it can't be asked. */ val turn: Long? = null, /** Whether that turn can be stopped outright. */ val stoppable: Boolean = false) : TurnEvent
    /** Text the model just wrote: thinking aloud if the round goes on to call tools, else the answer. */
    data class Text(val round: Int, val text: String) : TurnEvent
    /** The model's reasoning in words (or its summary), as it reasons. */
    data class Reasoning(val round: Int, val text: String) : TurnEvent
    data class ToolStart(val round: Int, val callId: String, val tool: String, val arguments: JsonElement?) : TurnEvent
    data class ToolEnd(val callId: String, val ok: Boolean, val error: String?, val result: String?) : TurnEvent
    /** The conversation's start is still being summarized: the turn starts once that is done. */
    data object Compacting : TurnEvent
    /** A check Nuo scheduled is running in the conversation: the turn starts once it is done. */
    data object CheckRunning : TurnEvent
}

/** Reads the server's chat JSON. Pure, so it can be tested without a server. */
object ChatJson {
    fun summaries(json: JsonElement): List<ConversationSummary> = json.jsonArray.map {
        val o = it.jsonObject
        ConversationSummary(
            o.long("id"), o.str("title"), o.long("created_at"), o.long("updated_at"),
            o.longOrNull("turns")?.toInt() ?: 0, o.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
            main = (o["main"] as? JsonPrimitive)?.booleanOrNull == true,
            unread = o.longOrNull("unread")?.toInt() ?: 0,
            taskId = o.longOrNull("task_id"),
            computer = (o["computer"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }

    /** What `GET /v1/conversations/search` found, best first; one that matched by date only has no words to show. */
    fun found(json: JsonElement): List<ChatFound> = json.jsonArray.map { it.jsonObject }.mapNotNull { f ->
        val hit = (f["hits"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return@mapNotNull null
        ChatFound(f.long("conversation_id"), hit.long("message_id"), hit.strOrNull("role") == "user", pieces(hit.strOrNull("snippet").orEmpty()))
    }

    private val Markdown = Regex("[*_`#|]+")
    private val Blank = Regex("\\s+")

    /** A snippet cut at the marks around what matched, as one line without its Markdown. */
    private fun pieces(snippet: String): List<ChatFound.Piece> {
        val clean = snippet.replace(Markdown, "").replace(Blank, " ").trim()
        return clean.split('\uE000').flatMapIndexed { i, part ->
            if (i == 0) return@flatMapIndexed listOf(ChatFound.Piece(part, false))
            val end = part.indexOf('\uE001').let { if (it < 0) part.length else it }
            listOf(ChatFound.Piece(part.take(end), true), ChatFound.Piece(part.drop(end + 1), false))
        }.filter { it.text.isNotEmpty() }
    }

    fun tasks(json: JsonElement): List<NuoTask> = json.jsonArray.map { task(it) }

    fun task(json: JsonElement): NuoTask {
        val t = json.jsonObject
        return NuoTask(
            t.long("id"), t.str("title"), t.strOrNull("status") ?: "open", t.strOrNull("next_step"),
            t.longOrNull("thread_id"), t.strOrNull("thread_state"),
            t.longOrNull("created_at") ?: 0L, t.longOrNull("updated_at") ?: 0L, t.longOrNull("closed_at"),
            (t["notes"] as? JsonArray).orEmpty().map { it.jsonObject }.map { n ->
                TaskNote(n.long("id"), n.strOrNull("text").orEmpty(), n.strOrNull("author") == "user", n.longOrNull("created_at") ?: 0L)
            },
        )
    }

    fun checks(json: JsonElement?): List<Check> = (json as? JsonArray).orEmpty().map { it.jsonObject }.map { c ->
        Check(
            c.long("id"), c.long("conversation_id"), c.strOrNull("what").orEmpty(), c.strOrNull("local_time").orEmpty(),
            c.strOrNull("repeat"), c.longOrNull("due_at") ?: 0L, c.longOrNull("created_at") ?: 0L,
            c.longOrNull("runs")?.toInt() ?: 0, c.longOrNull("last_run_at"),
        )
    }

    fun conversation(json: JsonElement): Conversation {
        val o = json.jsonObject
        val messages = o["messages"]?.jsonArray.orEmpty().map { it.jsonObject }
        val turns = o["turns"]?.jsonArray.orEmpty().map { it.jsonObject }.associateBy { it.long("id") }
        val files = o["files"]?.jsonArray.orEmpty().map { it.jsonObject }.groupBy { it.long("turn_id") }
        val memories = AgentJson.memoryChanges(o["memory_changes"]).groupBy { it.turnId }
        val skills = AgentJson.skillChanges(o["skill_changes"]).groupBy { it.turnId }
        val proposals = AgentJson.proposals(o["proposals"]).groupBy { it.turnId }
        val checks = checks(o["checks"]).associateBy { it.id }
        // Messages come oldest first, each tagged with its turn: one exchange per turn, in that order.
        val exchanges = messages.groupBy { it.long("turn_id") }.map { (turnId, ms) ->
            val turn = turns[turnId]
            exchange(
                turnId = turnId,
                message = ms.firstOrNull { it.strOrNull("role") == "user" }?.strOrNull("content").orEmpty(),
                messages = ms.filter { it.strOrNull("role") != "user" },
                trace = turn?.get("trace") as? JsonArray,
                stop = Stop.of(turn?.strOrNull("stop")),
                files = files[turnId].orEmpty().map(::file).filterNot { it.uploaded },
                costUsd = turn?.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
                model = turn?.strOrNull("model"),
                reply = null,
                empty = turn?.get("empty") as? JsonObject,
            ).copy(
                memoryChanges = memories[turnId].orEmpty(), skillChanges = skills[turnId].orEmpty(), proposals = proposals[turnId].orEmpty(),
                uploads = files[turnId].orEmpty().map(::file).filter { it.uploaded },
                dictated = ms.firstOrNull { it.strOrNull("role") == "user" }?.let { (it["dictated"] as? JsonPrimitive)?.booleanOrNull } == true,
                // A server that doesn't list the check still says a check ran the turn.
                check = turn?.longOrNull("check_id")?.let { id -> checks[id] ?: Check(id, o.long("id"), "", "", null, 0, 0) },
                startedAt = turn?.longOrNull("started_at") ?: 0L,
                wake = turn?.strOrNull("wake"),
                wakeText = turn?.strOrNull("wake_text"),
                messageIds = ms.mapNotNull { it.longOrNull("id") },
            )
        }
        val turnOf = messages.mapNotNull { m -> m.longOrNull("id")?.let { it to m.long("turn_id") } }.toMap()
        val compactions = o["compactions"]?.jsonArray.orEmpty().map { it.jsonObject }.map { c ->
            Compaction(
                c.long("id"), c.long("through_message_id"), turnOf[c.long("through_message_id")],
                c.strOrNull("summary").orEmpty(), c.strOrNull("model").orEmpty(),
                c.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0, c.longOrNull("created_at") ?: 0L,
            )
        }
        return Conversation(
            o.long("id"), o.str("title"), exchanges, compactions,
            compacting = (o["compacting"] as? JsonPrimitive)?.booleanOrNull == true,
            main = (o["main"] as? JsonPrimitive)?.booleanOrNull == true,
            unread = o.longOrNull("unread")?.toInt() ?: 0,
            taskId = o.longOrNull("task_id"),
            earlierCostUsd = o.strOrNull(EarlierCost)?.toDoubleOrNull() ?: 0.0,
            compactionError = (o["compaction_error"] as? JsonObject)?.let { e ->
                val at = e.longOrNull("at") ?: 0L
                e.strOrNull("reason")?.let { reason ->
                    CompactionError(e.strOrNull("model").orEmpty(), reason, at, exchanges.lastOrNull { it.startedAt <= at }?.turnId)
                }
            },
            resets = o["resets"]?.jsonArray.orEmpty().map { resetOf(it.jsonObject) },
        )
    }

    fun reply(json: JsonElement, message: String, dictated: Boolean = false): ChatReply {
        val o = json.jsonObject
        val usage = o["usage"] as? JsonObject
        return ChatReply(
            o.long("conversation_id"),
            exchange(
                turnId = o.long("turn_id"),
                message = message,
                messages = o["messages"]?.jsonArray.orEmpty().map { it.jsonObject },
                trace = o["trace"] as? JsonArray,
                stop = Stop.of(o.strOrNull("stop")),
                files = o["files"]?.jsonArray.orEmpty().map { file(it.jsonObject) }.filterNot { it.uploaded },
                costUsd = usage?.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
                model = null,
                reply = o.strOrNull("reply"),
                empty = o["empty"] as? JsonObject,
            ).copy(
                memoryChanges = AgentJson.memoryChanges(o["memory_changes"]), skillChanges = AgentJson.skillChanges(o["skill_changes"]), proposals = AgentJson.proposals(o["proposals"]),
                uploads = (o["uploads"]?.jsonArray.orEmpty() + o["files"]?.jsonArray.orEmpty()).map { file(it.jsonObject) }.filter { it.uploaded },
                dictated = dictated,
            ),
            compacting = (o["compacting"] as? JsonPrimitive)?.booleanOrNull == true,
        )
    }

    /** Whether the summary asked for is being written: false when there was nothing to summarize. */
    fun compacting(json: JsonElement): Boolean = (json.jsonObject["compacting"] as? JsonPrimitive)?.booleanOrNull == true

    private fun resetOf(o: JsonObject) = Reset(o.long("id"), o.long("after_turn_id"), o.longOrNull("created_at") ?: 0L)

    /** The reset asked for; null when nothing was said since the last one. */
    fun reset(json: JsonElement): Reset? = (json.jsonObject["reset"] as? JsonObject)?.let(::resetOf)

    /**
     * The model's messages for one turn, read into thoughts, tool uses and a
     * reply: an assistant message with tool calls is thinking out loud, the
     * last one without is the answer.
     */
    private fun exchange(
        turnId: Long, message: String, messages: List<JsonObject>, trace: JsonArray?, stop: Stop,
        files: List<ChatFile>, costUsd: Double, model: String?, reply: String?, empty: JsonObject?,
    ): Exchange {
        val assistant = messages.filter { it.strOrNull("role") == "assistant" }
        val answer = reply ?: assistant.lastOrNull { (it["tool_calls"] as? JsonArray).isNullOrEmpty() }?.strOrNull("content")
        val thoughts = assistant.filter { !(it["tool_calls"] as? JsonArray).isNullOrEmpty() }
            .mapNotNull { it.strOrNull("content")?.trim()?.takeIf(String::isNotEmpty) }
        val results = messages.filter { it.strOrNull("role") == "tool" }.associate { it.strOrNull("tool_call_id") to it.strOrNull("content") }
        val traced = trace.orEmpty().map { it.jsonObject }.map { s ->
            s.strOrNull("call_id") to ToolUse(
                tool = s.strOrNull("tool") ?: "tool",
                arguments = s["arguments"],
                result = results[s.strOrNull("call_id")],
                ok = s.strOrNull("ok")?.toBoolean() ?: true,
                error = s.strOrNull("error"),
                durationMs = s.longOrNull("duration_ms") ?: 0,
            )
        }
        val tools = traced.map { it.second }
        // Round by round: what the model reasoned, what it said while calling tools, then the tools it called.
        val byCall = traced.filter { it.first != null }.toMap()
        val placed = mutableSetOf<String>()
        val steps = buildList {
            assistant.forEach { m ->
                m.strOrNull("reasoning")?.trim()?.takeIf(String::isNotEmpty)?.let { add(ExchangeStep.Reasoning(it)) }
                val calls = (m["tool_calls"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.strOrNull("id") }
                if (calls.isEmpty()) return@forEach
                m.strOrNull("content")?.trim()?.takeIf(String::isNotEmpty)?.let { add(ExchangeStep.Thought(it)) }
                calls.forEach { id -> byCall[id]?.let { add(ExchangeStep.Tool(it)); placed += id } }
            }
            // Anything traced that no message called, at the end rather than lost.
            traced.filter { it.first == null || it.first !in placed }.forEach { add(ExchangeStep.Tool(it.second)) }
            // What it reasoned before it came back with nothing: in no message, as there is none.
            empty?.strOrNull("reasoning")?.trim()?.takeIf(String::isNotEmpty)?.let { add(ExchangeStep.Reasoning(it)) }
        }
        return Exchange(turnId, message, thoughts, tools, answer?.takeIf { it.isNotBlank() }, stop, files, costUsd, model, steps, empty = empty?.let(::emptyAnswer))
    }

    private fun emptyAnswer(o: JsonObject): EmptyAnswer {
        val finish = o.strOrNull("finish_reason")
        val native = o.strOrNull("native_finish_reason")?.takeIf { it != finish }
        return EmptyAnswer(
            when (o.strOrNull("why")) {
                "blocked" -> EmptyAnswer.Why.Blocked
                "length" -> EmptyAnswer.Why.Length
                else -> EmptyAnswer.Why.Unclear
            },
            if (finish != null && native != null) "$finish ($native)" else finish ?: native,
        )
    }

    private fun file(o: JsonObject) = ChatFile(
        o.long("id"), o.str("name"), o.strOrNull("media_type") ?: "application/octet-stream", o.longOrNull("size") ?: 0,
        o.strOrNull("data")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() },
        uploaded = o.strOrNull("uploaded")?.toBoolean() ?: false,
    )

    /** One line of a streamed turn, read. */
    sealed interface Line {
        data class Event(val event: TurnEvent) : Line
        data class Done(val turn: JsonElement) : Line
        data class Failed(val error: ServerError) : Line
        /** A keep-alive, or a kind this app doesn't know yet. */
        data object Nothing : Line
    }

    fun line(text: String): Line {
        val o = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return Line.Nothing
        return when (o.strOrNull("type")) {
            "round" -> Line.Event(TurnEvent.Round(o.long("round").toInt(), o.longOrNull("turn"), stoppable = o.strOrNull("stoppable")?.toBoolean() ?: false))
            "text" -> Line.Event(TurnEvent.Text(o.long("round").toInt(), o.strOrNull("text").orEmpty()))
            "reasoning" -> Line.Event(TurnEvent.Reasoning(o.long("round").toInt(), o.strOrNull("text").orEmpty()))
            "tool_start" -> Line.Event(TurnEvent.ToolStart(o.long("round").toInt(), o.str("call_id"), o.strOrNull("tool") ?: "tool", o["arguments"]))
            "tool_end" -> Line.Event(
                TurnEvent.ToolEnd(o.str("call_id"), o.strOrNull("ok")?.toBoolean() ?: true, o.strOrNull("error"), o.strOrNull("result")),
            )
            "compacting" -> Line.Event(TurnEvent.Compacting)
            "check_running" -> Line.Event(TurnEvent.CheckRunning)
            "done" -> o["turn"]?.let { Line.Done(it) } ?: Line.Nothing
            "error" -> {
                val code = o.strOrNull("error") ?: "internal"
                val status = when (code) {
                    "conversation_not_found" -> 404
                    "conversation_busy" -> 409
                    "llm_error" -> 502
                    "bad_history" -> 400
                    else -> 500
                }
                Line.Failed(ServerError(status, code, o.strOrNull("detail")))
            }
            else -> Line.Nothing
        }
    }

    internal fun parse(text: String): JsonElement = Json.parseToJsonElement(text)
}

/** What a tool's arguments say, short: a script's first line, or the arguments as written. */
fun ToolUse.argumentsText(): String? = when (val a = arguments) {
    null -> null
    is JsonObject -> (a["code"] as? JsonPrimitive)?.content ?: a.toString()
    else -> a.toString()
}
