package com.alayshoo.nuo.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A conversation's last messages as the server sent them, and when (epoch ms). */
class KeptChat(val json: JsonObject, val savedAt: Long) {
    val id: Long get() = json.long("id")
}

/**
 * The chats kept on the phone: the menu's list, and the last messages of the
 * main chat and of the [SideChats] side chats written in last. They are held as
 * the server's own JSON, so they are read by the code that reads the server's.
 * Never changed: each change makes a new one.
 */
class KeptChats(val list: JsonArray? = null, val chats: List<KeptChat> = emptyList()) {
    fun chat(id: Long): KeptChat? = chats.firstOrNull { it.id == id }
    val main: KeptChat? get() = chats.firstOrNull { it.json.strOrNull("main") == "true" }

    /** The server's list, [json]: chats it no longer has, or no longer counts among the last, go. */
    fun withList(json: JsonArray): KeptChats {
        val wanted = wanted(json)
        return KeptChats(json, chats.filter { it.id in wanted })
    }

    /** With conversation [json], if it is one to keep and isn't older than the one here. */
    fun with(json: JsonObject, at: Long): KeptChats {
        val id = json.long("id")
        // Nuo's threads are its own, not chats of the person's.
        if (json.longOrNull("task_id") != null) return this
        val listed = list?.any { it.jsonObject.long("id") == id } == true
        // One the list doesn't have yet was only just made: the next list settles whether it stays.
        if (listed && id !in wanted(list!!)) return this
        val short = trim(json)
        val was = chat(id)
        if (was != null && lastTurn(was.json) > lastTurn(short)) return this
        return KeptChats(list, chats.filter { it.id != id } + KeptChat(short, at))
    }

    fun without(id: Long) = KeptChats(list?.let { l -> JsonArray(l.filter { it.jsonObject.long("id") != id }) }, chats.filter { it.id != id })

    /** The chats to keep that aren't here, or were written in since they were. */
    fun behind(): List<Long> {
        val list = list ?: return emptyList()
        val updated = list.associate { it.jsonObject.long("id") to (it.jsonObject.longOrNull("updated_at") ?: 0L) }
        return wanted(list).filter { id -> (chat(id)?.json?.longOrNull("updated_at") ?: -1L) < updated.getValue(id) }
    }

    companion object {
        /** How many side chats are kept, besides the main one. */
        const val SideChats = 5
        /** How many of a chat's last turns are kept: a message and its answer each. */
        const val Turns = 30

        private fun wanted(list: JsonArray): List<Long> {
            val all = ChatJson.summaries(list).filter { it.taskId == null }
            val (main, side) = all.partition { it.main }
            return main.map { it.id } + side.sortedByDescending { it.updatedAt }.take(SideChats).map { it.id }
        }

        private fun lastTurn(json: JsonObject): Long =
            (json["messages"] as? JsonArray).orEmpty().maxOfOrNull { it.jsonObject.long("turn_id") } ?: -1L

        /**
         * Conversation [json] with only its last [turns] turns, and what belongs
         * to them. What the ones left out cost stays as a sum, so the total
         * under each answer is still the whole chat's.
         */
        fun trim(json: JsonObject, turns: Int = Turns): JsonObject {
            fun rows(key: String) = (json[key] as? JsonArray).orEmpty().map { it.jsonObject }
            val messages = rows("messages")
            val last = messages.map { it.long("turn_id") }.distinct().takeLast(turns).toSet()
            val kept = messages.filter { it.long("turn_id") in last }
            val ids = kept.mapNotNull { it.longOrNull("id") }.toSet()
            val (summaries, earlier) = rows("compactions").partition { it.longOrNull("through_message_id") in ids }
            fun cost(rows: List<JsonObject>) = rows.sumOf { it.strOrNull("cost_usd")?.toDoubleOrNull() ?: 0.0 }
            val before = (json.strOrNull(EarlierCost)?.toDoubleOrNull() ?: 0.0) + cost(rows("turns").filter { it.long("id") !in last }) + cost(earlier)
            val out = json.toMutableMap<String, JsonElement>()
            out["messages"] = JsonArray(kept)
            out["turns"] = JsonArray(rows("turns").filter { it.long("id") in last })
            out["compactions"] = JsonArray(summaries)
            if ("resets" in json) out["resets"] = JsonArray(rows("resets").filter { it.longOrNull("after_turn_id") in last })
            for (key in listOf("files", "memory_changes", "skill_changes", "proposals")) {
                if (key in json) out[key] = JsonArray(rows(key).filter { it.longOrNull("turn_id") in last })
            }
            out[EarlierCost] = JsonPrimitive(before)
            // True only of the moment it was sent.
            out.remove("compacting")
            out.remove("compaction_error")
            return JsonObject(out)
        }
    }
}

/** The kept chats' contents, sealed under their own key (see [Seal]). */
object ChatSeal {
    private val seal = Seal("nuo chat cache v1")

    fun seal(masterKey: ByteArray, kept: KeptChats): ByteArray = seal.seal(
        masterKey,
        buildJsonObject {
            kept.list?.let { put("list", it) }
            put("chats", JsonArray(kept.chats.map { c -> buildJsonObject { put("saved_at", c.savedAt); put("chat", c.json) } }))
        }.toString().toByteArray(),
    )

    /** Null if it was sealed under another master key, or can't be read. */
    fun open(masterKey: ByteArray, blob: ByteArray): KeptChats? = seal.open(masterKey, blob)?.let { plain ->
        runCatching {
            val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            KeptChats(
                o["list"] as? JsonArray,
                o.getValue("chats").jsonArray.map { it.jsonObject }.map { KeptChat(it.getValue("chat").jsonObject, it.longOrNull("saved_at") ?: 0L) },
            )
        }.getOrNull()
    }
}

/** Where [Chats] finds the chats kept on the phone. What the server sends is kept as it comes, by the backend. */
interface ChatKeeper {
    /** The menu's list; null if there's none. */
    suspend fun list(): List<ConversationSummary>?
    /** The last messages of conversation [id], or of the main chat when null, and when they came; null if they aren't kept. */
    suspend fun chat(id: Long?): Pair<Conversation, Long>?
    /** The chats to keep whose copy is missing or older than the list says. */
    suspend fun behind(): List<Long>
    /** Conversation [id] is gone. */
    fun forget(id: Long)
}

/**
 * The last messages of the main chat and of the latest side chats, kept on the
 * phone so the chat opens on them at once while the server's come. Sealed
 * like the ledger's copy (see [LedgerCache]), and in memory only while the app
 * is unlocked. Everything it does runs one at a time and in order.
 */
class ChatCache(
    private val file: SealedFile,
    private val scope: CoroutineScope,
    /** A copy of the master key, wiped here once used; null while the app is locked. */
    private val key: () -> ByteArray?,
) : ChatKeeper {
    private val lane = Dispatchers.IO.limitedParallelism(1)

    /** Goes up when the app locks: what was asked for before it does nothing after. */
    @Volatile
    private var generation = 0

    /** What the file holds, once read. Only touched in [lane]. */
    private var kept: KeptChats? = null

    private fun load(key: ByteArray): KeptChats =
        kept ?: (runCatching { file.read()?.let { ChatSeal.open(key, it) } }.getOrNull() ?: KeptChats()).also { kept = it }

    private suspend fun <T> read(block: (KeptChats) -> T?): T? {
        val gen = generation
        val key = key() ?: return null
        return try {
            withContext(lane) { if (gen == generation) runCatching { block(load(key)) }.getOrNull() else null }
        } finally {
            key.fill(0)
        }
    }

    private fun change(block: (KeptChats) -> KeptChats) {
        val gen = generation
        val key = key() ?: return
        scope.launch(lane) {
            try {
                if (gen != generation) return@launch
                val was = load(key)
                val now = block(was)
                if (now === was) return@launch
                kept = now
                file.write(ChatSeal.seal(key, now))
            } catch (e: Exception) {
                // Only a head start is lost: the next open waits on the server instead.
            } finally {
                key.fill(0)
            }
        }
    }

    override suspend fun list() = read { k -> k.list?.let(ChatJson::summaries) }
    override suspend fun chat(id: Long?) = read { k -> (if (id == null) k.main else k.chat(id))?.let { ChatJson.conversation(it.json) to it.savedAt } }
    override suspend fun behind() = read { it.behind() }.orEmpty()
    override fun forget(id: Long) = change { it.without(id) }

    /** The server sent the list of conversations. */
    fun keepList(json: JsonElement) {
        if (json is JsonArray) change { if (it.list == json) it else it.withList(json) }
    }

    /** The server sent a conversation. */
    fun keep(json: JsonElement) {
        val at = System.currentTimeMillis()
        if (json is JsonObject) change { it.with(json, at) }
    }

    /** The app locked: nothing stays in memory. The sealed file stays. */
    fun close() {
        generation++
        scope.launch(lane) { kept = null }
    }

    /** Forgets the chats kept, after any write already on its way. */
    fun clear() {
        generation++
        scope.launch(lane) { kept = null; runCatching { file.clear() } }
    }
}

/** In a kept conversation, what the turns left out of it cost. */
internal const val EarlierCost = "earlier_cost_usd"
