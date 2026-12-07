package com.alayshoo.nuo.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/** A past conversation, as the menu lists it. Times are epoch milliseconds. */
data class ConversationSummary(val id: Long, val title: String, val createdAt: Long, val updatedAt: Long, val turns: Int, val costUsd: Double)

/** A file a turn wrote, such as a chart or a CSV. [data] is there when the server sent the bytes along. */
data class ChatFile(val id: Long, val name: String, val mediaType: String, val size: Long, val data: ByteArray? = null) {
    val isImage: Boolean get() = mediaType.startsWith("image/") && mediaType != "image/svg+xml"
    override fun equals(other: Any?) = other is ChatFile && other.id == id && other.name == name && other.data.contentEquals(data)
    override fun hashCode() = id.hashCode()
}

/** One tool call the model made while answering: what it asked for, what came back, and whether it worked. */
data class ToolUse(val tool: String, val arguments: JsonElement?, val result: String?, val ok: Boolean, val error: String?, val durationMs: Long)

/** How a turn ended: an answer, or a limit it ran into. */
enum class Stop { Done, Empty, MaxRounds, Budget, Timeout;
    companion object {
        fun of(s: String?) = when (s) {
            "empty" -> Empty
            "max_rounds" -> MaxRounds
            "budget" -> Budget
            "timeout" -> Timeout
            else -> Done
        }
    }
}

/**
 * One exchange: the person's message, and what Nuo did and said back. Text
 * the model wrote alongside its tool calls is kept in [thoughts], in order.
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
)

/** A whole conversation, as stored on the server. */
data class Conversation(val id: Long, val title: String, val exchanges: List<Exchange>)

/** What a chat call answers: the conversation it went into (new or not) and the exchange it added. */
data class ChatReply(val conversationId: Long, val exchange: Exchange)

/** Reads the server's chat JSON. Pure, so it can be tested without a server. */
object ChatJson {
    fun summaries(json: JsonElement): List<ConversationSummary> = json.jsonArray.map {
        val o = it.jsonObject
        ConversationSummary(
            o.long("id"), o.str("title"), o.long("created_at"), o.long("updated_at"),
            o.longOrNull("turns")?.toInt() ?: 0, o.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
        )
    }

    fun conversation(json: JsonElement): Conversation {
        val o = json.jsonObject
        val messages = o["messages"]?.jsonArray.orEmpty().map { it.jsonObject }
        val turns = o["turns"]?.jsonArray.orEmpty().map { it.jsonObject }.associateBy { it.long("id") }
        val files = o["files"]?.jsonArray.orEmpty().map { it.jsonObject }.groupBy { it.long("turn_id") }
        // Messages come oldest first, each tagged with its turn: one exchange per turn, in that order.
        val exchanges = messages.groupBy { it.long("turn_id") }.map { (turnId, ms) ->
            val turn = turns[turnId]
            exchange(
                turnId = turnId,
                message = ms.firstOrNull { it.strOrNull("role") == "user" }?.strOrNull("content").orEmpty(),
                messages = ms.filter { it.strOrNull("role") != "user" },
                trace = turn?.get("trace") as? JsonArray,
                stop = Stop.of(turn?.strOrNull("stop")),
                files = files[turnId].orEmpty().map(::file),
                costUsd = turn?.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
                model = turn?.strOrNull("model"),
                reply = null,
            )
        }
        return Conversation(o.long("id"), o.str("title"), exchanges)
    }

    fun reply(json: JsonElement, message: String): ChatReply {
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
                files = o["files"]?.jsonArray.orEmpty().map { file(it.jsonObject) },
                costUsd = usage?.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0,
                model = null,
                reply = o.strOrNull("reply"),
            ),
        )
    }

    /**
     * The model's messages for one turn, read into thoughts, tool uses and a
     * reply: an assistant message with tool calls is thinking out loud, the
     * last one without is the answer.
     */
    private fun exchange(
        turnId: Long, message: String, messages: List<JsonObject>, trace: JsonArray?, stop: Stop,
        files: List<ChatFile>, costUsd: Double, model: String?, reply: String?,
    ): Exchange {
        val assistant = messages.filter { it.strOrNull("role") == "assistant" }
        val answer = reply ?: assistant.lastOrNull { (it["tool_calls"] as? JsonArray).isNullOrEmpty() }?.strOrNull("content")
        val thoughts = assistant.filter { !(it["tool_calls"] as? JsonArray).isNullOrEmpty() }
            .mapNotNull { it.strOrNull("content")?.trim()?.takeIf(String::isNotEmpty) }
        val results = messages.filter { it.strOrNull("role") == "tool" }.associate { it.strOrNull("tool_call_id") to it.strOrNull("content") }
        val tools = trace.orEmpty().map { it.jsonObject }.map { s ->
            ToolUse(
                tool = s.strOrNull("tool") ?: "tool",
                arguments = s["arguments"],
                result = results[s.strOrNull("call_id")],
                ok = s.strOrNull("ok")?.toBoolean() ?: true,
                error = s.strOrNull("error"),
                durationMs = s.longOrNull("duration_ms") ?: 0,
            )
        }
        return Exchange(turnId, message, thoughts, tools, answer?.takeIf { it.isNotBlank() }, stop, files, costUsd, model)
    }

    private fun file(o: JsonObject) = ChatFile(
        o.long("id"), o.str("name"), o.strOrNull("media_type") ?: "application/octet-stream", o.longOrNull("size") ?: 0,
        o.strOrNull("data")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() },
    )

    internal fun parse(text: String): JsonElement = Json.parseToJsonElement(text)
}

/** What a tool's arguments say, short: a script's first line, or the arguments as written. */
fun ToolUse.argumentsText(): String? = when (val a = arguments) {
    null -> null
    is JsonObject -> (a["code"] as? JsonPrimitive)?.content ?: a.toString()
    else -> a.toString()
}
