package com.alayshoo.nuo.server

import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.Goal
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64

/** The server answered with an error: its HTTP status, its `error` code and any `detail`. */
class ServerError(val status: Int, val code: String, val detail: String?) : Exception("$status $code${detail?.let { ": $it" } ?: ""}")

/** The server couldn't be reached at all: wrong address, Tailscale off, or the server down. */
class Unreachable(cause: Throwable) : Exception(cause.message, cause) {
    /** Whether the request may have reached the server: false only when the connection never opened. */
    val maybeSent: Boolean = !(
        cause is java.net.ConnectException || cause is java.net.UnknownHostException || cause is java.net.NoRouteToHostException ||
            (cause is java.net.SocketTimeoutException && cause.message?.contains("connect", ignoreCase = true) == true)
        )
}

/** What was typed isn't an address at all. */
class BadAddress : Exception("not an address")

/** Each vault's state, and whether the server has been set up. */
data class ServerStatus(val initialized: Boolean, val vaults: Map<String, String>, val chatModel: String?) {
    val financeUnlocked: Boolean get() = vaults["finance"] == "unlocked"
}

/** What the server keeps for chat. The OpenRouter key itself never comes back, only whether it is set. */
data class ServerSettings(
    val apiKeySet: Boolean,
    val chatModel: String?,
    val titleModel: String?,
    /** Reasoning level for each model (see [ReasoningEfforts]); null is the model's own default. */
    val chatReasoning: String? = null,
    val titleReasoning: String? = null,
    /** The model web searches run on; the title model if null, then the chat model. */
    val searchModel: String? = null,
    val searchReasoning: String? = null,
    /** Whether the server can search the web: one from before that has no search settings at all. */
    val searchSupported: Boolean = true,
    /** The model that reads photos and scans sent in chat; the chat model if null. */
    val readingModel: String? = null,
    val readingReasoning: String? = null,
    /** Whether the server reads files sent in chat: one from before has no reading settings. */
    val readingSupported: Boolean = false,
    /** The speech-to-text model dictated messages are written out with; dictation is off while null. */
    val transcriptionModel: String? = null,
    /** Whether the server takes dictation: one from before has no transcription setting. */
    val transcriptionSupported: Boolean = false,
    /** The main currency totals are shown in; EUR on a server from before it had one. */
    val currency: String = "EUR",
    /** The model that summarizes long conversations; the title model if null, then the chat model. */
    val compactionModel: String? = null,
    val compactionReasoning: String? = null,
    /** How long a conversation gets, in tokens, before its start is summarized; 0 is never. */
    val compactionTokens: Long = DefaultCompactionTokens,
    /** Whether the server summarizes long conversations: one from before has no such settings. */
    val compactionSupported: Boolean = false,
    /** The time zone the server reads the calendar in: the phone's, once it has said. */
    val timeZone: String? = null,
    /** Whether the server has a calendar, and so a time zone to set. */
    val timeZoneSupported: Boolean = false,
    /** The Firebase project notifications are pushed through, once its key is set; never the key. */
    val firebaseProjectId: String? = null,
    /** Whether the server pushes notifications: one from before has no Firebase setting. */
    val pushSupported: Boolean = false,
) {
    /** The model summaries are actually written with, as the server falls back. */
    val compactionModelUsed: String? get() = compactionModel ?: titleModel ?: chatModel

    companion object {
        /** The server's threshold when none is set. */
        const val DefaultCompactionTokens = 60_000L
    }

    /** The model searches actually run on, as the server falls back. */
    val searchModelUsed: String? get() = searchModel ?: titleModel ?: chatModel

    /** The model files are actually read with, as the server falls back. */
    val readingModelUsed: String? get() = readingModel ?: chatModel
}

/** A computer paired with the server, which reaches the calendar and the notes only. [addedAt] is epoch ms. */
data class Computer(val id: String, val name: String, val addedAt: Long)

/** A one-time code that pairs a computer, until [until] (ms on the clock that keeps going in sleep, whatever the time is set to). */
data class ComputerCode(val code: String, val until: Long) {
    fun secondsLeft(): Long = ((until - now() + 999) / 1000).coerceAtLeast(0)

    companion object {
        fun lasting(code: String, seconds: Long) = ComputerCode(code, now() + seconds * 1000)
        private fun now() = android.os.SystemClock.elapsedRealtime()
    }
}

/**
 * The Nuo server's HTTP API (server/README.md). Plain HTTP over the tailnet,
 * JSON in and out; every call runs off the main thread. [token] is the device
 * token, sent on every call that needs one.
 */
class ServerApi(address: String, var token: String? = null) {
    val base: String = normalize(address)

    suspend fun healthy(): Boolean = request("GET", "/healthz", auth = false).let { true }

    /** The Argon2id parameters, or null if the server has never been set up. */
    suspend fun kdf(): KdfParams? = try {
        KdfParams.fromJson(request("GET", "/v1/kdf", auth = false).jsonObject)
    } catch (e: ServerError) {
        if (e.code == "not_initialized") null else throw e
    }

    /** Sets the server up with this key, and pairs this phone: returns the device token. */
    suspend fun setup(params: KdfParams, masterKey: ByteArray): String =
        request("POST", "/v1/setup", buildJsonObject { put("kdf", params.toJson()); put("master_key", b64(masterKey)) }, auth = false)
            .jsonObject.str("device_token")

    /** Pairs this phone by proving it knows the passphrase; the phone paired before is signed out. */
    suspend fun pair(masterKey: ByteArray): String =
        request("POST", "/v1/pair", buildJsonObject { put("master_key", b64(masterKey)) }, auth = false).jsonObject.str("device_token")

    suspend fun unlock(masterKey: ByteArray) {
        request("POST", "/v1/unlock", buildJsonObject { put("master_key", b64(masterKey)) })
    }

    /** Notifications are pushed to this phone, by its FCM token. */
    suspend fun registerPushDevice(token: String) {
        request("POST", "/v1/push/devices", buildJsonObject { put("token", token) })
    }

    /** No more pushes to this phone. */
    suspend fun forgetPushDevice(token: String) {
        request("DELETE", "/v1/push/devices", buildJsonObject { put("token", token) })
    }

    /** The computers paired, oldest first. */
    suspend fun computers(): List<Computer> = request("GET", "/v1/computers").jsonArray.map { it.jsonObject }.map {
        Computer(it.str("id"), it.str("name"), it.long("added_at"))
    }

    /** A new code to pair a computer with, and the seconds it lasts; the one before stops working. */
    suspend fun computerCode(): Pair<String, Long> =
        request("POST", "/v1/computers/code").jsonObject.let { it.str("code") to it.long("expires_in") }

    suspend fun removeComputer(id: String) {
        request("DELETE", "/v1/computers/$id")
    }

    suspend fun lock() {
        request("POST", "/v1/lock")
    }

    suspend fun status(): ServerStatus {
        val o = request("GET", "/v1/status").jsonObject
        return ServerStatus(
            initialized = o.bool("initialized"),
            vaults = o["vaults"]!!.jsonArray.associate { it.jsonObject.str("domain") to it.jsonObject.str("state") },
            chatModel = (o["agent"] as? JsonObject)?.strOrNull("model"),
        )
    }

    suspend fun settings(): ServerSettings = parseSettings(request("GET", "/v1/settings").jsonObject)

    /** Changes only the fields given; a null value clears that field. */
    /** Saves the settings given: text, or a number (compaction_tokens); null clears one. */
    suspend fun updateSettings(changes: Map<String, Any?>): ServerSettings =
        parseSettings(
            request(
                "PATCH", "/v1/settings",
                JsonObject(
                    changes.mapValues { (_, v) ->
                        when (v) {
                            null -> JsonNull
                            is Number -> JsonPrimitive(v)
                            else -> JsonPrimitive(v.toString())
                        }
                    },
                ),
            ).jsonObject,
        )

    suspend fun ledger(currency: String = "EUR"): Ledger = LedgerJson.parse(ledgerJson(), currency = currency)

    /** The ledger as the server sends it, to keep on the phone as well as show. */
    suspend fun ledgerJson(): JsonObject = request("GET", "/v1/finance/ledger").jsonObject

    suspend fun createGoal(name: String, target: BigDecimal, currency: String, series: Series): Goal =
        LedgerJson.goal(
            request(
                "POST", "/v1/finance/goals",
                buildJsonObject {
                    put("name", name); put("target", target.toPlainString()); put("currency", currency); put("series", series.name.lowercase())
                },
            ).jsonObject,
        )

    /** Changes only the fields given. */
    suspend fun updateGoal(id: Long, name: String? = null, target: BigDecimal? = null, currency: String? = null, series: Series? = null): Goal =
        LedgerJson.goal(
            request(
                "PATCH", "/v1/finance/goals/$id",
                buildJsonObject {
                    name?.let { put("name", it) }
                    target?.let { put("target", it.toPlainString()) }
                    currency?.let { put("currency", it) }
                    series?.let { put("series", it.name.lowercase()) }
                },
            ).jsonObject,
        )

    /**
     * Puts [amount] of a product, in its own currency, towards a goal; 0 stops it. With [units], that many
     * units instead, worth whatever they're worth at its latest price ([amount] is kept only when nothing
     * prices them). The goal comes back as it now is.
     */
    suspend fun setGoalSource(goalId: Long, productId: Long, amount: BigDecimal, units: BigDecimal? = null): Goal =
        LedgerJson.goal(
            request(
                "PUT", "/v1/finance/goals/$goalId/sources/$productId",
                buildJsonObject {
                    put("amount", amount.toPlainString())
                    if (units != null) put("units", units.toPlainString())
                },
            ).jsonObject,
        )

    suspend fun removeGoalSource(goalId: Long, productId: Long): Goal =
        LedgerJson.goal(request("DELETE", "/v1/finance/goals/$goalId/sources/$productId").jsonObject)

    suspend fun deleteGoal(id: Long) {
        request("DELETE", "/v1/finance/goals/$id")
    }

    // Holdings: asset classes, institutions, products and snapshots. An update
    // sends every field, as the form holds them; the server sends the row back.

    suspend fun saveAssetClass(c: AssetClass): AssetClass = LedgerJson.assetClass(
        save("asset_classes", c.id, buildJsonObject {
            put("name", c.name); put("series", c.series.name.lowercase()); put("is_liability", c.isLiability)
            if (c.id != 0L) put("sort_order", c.sortOrder)
        }),
    )

    /** A top-level category sends its kind and colour; a sub-category its parent, whose kind and colour it takes. */
    suspend fun saveCategory(c: Category): Category = LedgerJson.category(
        save("categories", c.id, buildJsonObject {
            put("name", c.name)
            if (c.parentId == null) {
                if (c.id == 0L) put("kind", c.kind.name.lowercase())
                put("series", c.series.name.lowercase())
            } else {
                put("parent_id", c.parentId)
            }
        }),
    )

    suspend fun saveInstitution(i: Institution): Institution = LedgerJson.institution(
        save("institutions", i.id, buildJsonObject { put("name", i.name); put("type", i.type.name.lowercase()); put("notes", i.notes) }),
    )

    suspend fun saveProduct(p: Product): Product = LedgerJson.product(
        save("products", p.id, buildJsonObject {
            put("institution_id", p.institutionId); put("asset_class_id", p.assetClassId); put("name", p.name)
            put("currency", p.currency); put("identifier", p.identifier); put("archived", p.archived)
        }),
    )

    suspend fun saveSnapshot(s: Snapshot): Snapshot = LedgerJson.snapshot(
        save("snapshots", s.id, buildJsonObject {
            if (s.id == 0L) put("product_id", s.productId)
            put("date", s.date.toString()); put("value", s.value.toPlainString())
            put("quantity", s.quantity?.toPlainString()?.let(::JsonPrimitive) ?: JsonNull)
            put("note", s.note)
        }),
    )

    /** Id 0 is a new row. */
    private suspend fun save(kind: String, id: Long, body: JsonObject): JsonObject =
        (if (id == 0L) request("POST", "/v1/finance/$kind", body) else request("PATCH", "/v1/finance/$kind/$id", body)).jsonObject

    /**
     * A new transaction sends every field; an edit only what differs from [was],
     * so what changed elsewhere meanwhile stays, and an imported row's untouched
     * text isn't checked again. The server keeps the transfer group and exchange rate.
     */
    suspend fun saveTransaction(t: Transaction, was: Transaction? = null): Transaction = LedgerJson.transaction(
        save("transactions", t.id, buildJsonObject {
            val all = t.id == 0L || was == null
            if (all || t.productId != was!!.productId) put("product_id", t.productId)
            if (all || t.date != was!!.date) put("date", t.date.toString())
            if (all || t.amount.compareTo(was!!.amount) != 0) put("amount", t.amount.toPlainString())
            if (all || t.description != was!!.description) put("description", t.description)
            if (all || t.counterparty != was!!.counterparty) put("counterparty", t.counterparty)
            if (all || t.kind != was!!.kind) put("kind", t.kind.name.lowercase())
            if (all || t.categoryId != was!!.categoryId) put("category_id", t.categoryId)
            val units = t.quantity
            if (all || (units == null) != (was!!.quantity == null) || (units != null && units.compareTo(was.quantity) != 0)) {
                put("quantity", units?.toPlainString()?.let(::JsonPrimitive) ?: JsonNull)
            }
        }),
    )

    /** [kind] is `asset_classes`, `categories`, `institutions`, `products`, `snapshots` or `transactions`. */
    suspend fun deleteHolding(kind: String, id: Long) {
        request("DELETE", "/v1/finance/$kind/$id")
    }

    // Chat.

    /** What the health vault holds for the days from [from] to [to]: kind → key → digest. */
    suspend fun healthBackup(from: java.time.LocalDate, to: java.time.LocalDate): com.alayshoo.nuo.health.ServerBackup {
        val o = request("GET", "/v1/health/backup?from=$from&to=$to", slow = true).jsonObject
        val kinds = o["kinds"]!!.jsonObject.mapValues { (_, keys) -> keys.jsonObject.mapValues { it.value.jsonPrimitive.content } }
        return com.alayshoo.nuo.health.ServerBackup(kinds, o.longOrNull("last_received_at")?.let(java.time.Instant::ofEpochMilli))
    }

    /** The rows the health vault holds between two days, data and all. */
    suspend fun healthRows(from: java.time.LocalDate, to: java.time.LocalDate): List<com.alayshoo.nuo.health.BackupRow> =
        request("GET", "/v1/health/rows?from=$from&to=$to", slow = true).jsonObject["rows"]!!.jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            runCatching {
                com.alayshoo.nuo.health.BackupRow(
                    o["kind"]!!.jsonPrimitive.content,
                    o["key"]!!.jsonPrimitive.content,
                    java.time.LocalDate.parse(o["date"]!!.jsonPrimitive.content),
                    o["data"]!!.jsonObject,
                )
            }.getOrNull()
        }

    /** Deletes rows gone from Health Connect, if dated within [from]..[to]; how many went. */
    suspend fun forgetHealth(from: java.time.LocalDate, to: java.time.LocalDate, rows: List<Pair<String, String>>): Int {
        val body = buildJsonObject {
            put("from", from.toString())
            put("to", to.toString())
            put("rows", JsonArray(rows.map { (kind, key) -> buildJsonObject { put("kind", kind); put("key", key) } }))
        }
        return request("POST", "/v1/health/forget", body, slow = true).jsonObject.long("forgotten").toInt()
    }

    /** Sends rows to the health vault; the number it wrote (new or changed). */
    suspend fun uploadHealth(rows: List<com.alayshoo.nuo.health.BackupRow>): Int {
        val body = buildJsonObject {
            put(
                "rows",
                JsonArray(
                    rows.map { r ->
                        buildJsonObject {
                            put("kind", r.kind)
                            put("key", r.key)
                            put("date", r.date.toString())
                            put("digest", r.digest)
                            put("data", r.data)
                        }
                    },
                ),
            )
        }
        return request("POST", "/v1/health/upload", body, slow = true).jsonObject.long("stored").toInt()
    }

    /** A chat request: the message, its conversation, and the files sent with it, their bytes in base64. */
    private fun chatBody(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean = false) = buildJsonObject {
        put("message", message)
        conversationId?.let { put("conversation_id", it) }
        // Only when true: a server from before dictation refuses fields it doesn't know.
        if (dictated) put("dictated", true)
        if (attachments.isNotEmpty()) {
            put(
                "attachments",
                JsonArray(
                    attachments.map { a ->
                        buildJsonObject {
                            put("name", a.name)
                            put("media_type", a.mediaType)
                            put("data", java.util.Base64.getEncoder().encodeToString(a.bytes))
                        }
                    },
                ),
            )
        }
    }

    suspend fun conversations(): List<ConversationSummary> = ChatJson.summaries(conversationsJson())

    /** The list as the server sends it, for the phone's copy (see [ChatCache]). */
    suspend fun conversationsJson(): JsonElement = request("GET", "/v1/conversations")

    suspend fun conversation(id: Long): Conversation = ChatJson.conversation(conversationJson(id))

    /** A conversation as the server sends it, for the phone's copy. */
    suspend fun conversationJson(id: Long): JsonElement = request("GET", "/v1/conversations/$id")

    /** The checks Nuo scheduled that are waiting, soonest first. */
    suspend fun checks(): List<Check> = ChatJson.checks(request("GET", "/v1/checks"))

    suspend fun cancelCheck(id: Long) {
        request("DELETE", "/v1/checks/$id")
    }

    /** Nuo's own task list; with [closed], done and dropped ones too. */
    suspend fun tasks(closed: Boolean): List<NuoTask> =
        ChatJson.tasks(request("GET", "/v1/tasks" + if (closed) "?closed=true" else ""))

    /** Changes a task of Nuo's, as the person: Nuo is told before its next turn. [nextStep] "" clears it. */
    suspend fun updateTask(id: Long, status: String?, note: String?, nextStep: String?, title: String?): NuoTask =
        ChatJson.task(
            request(
                "PATCH", "/v1/tasks/$id",
                kotlinx.serialization.json.buildJsonObject {
                    status?.let { put("status", JsonPrimitive(it)) }
                    note?.let { put("note", JsonPrimitive(it)) }
                    nextStep?.let { put("next_step", JsonPrimitive(it)) }
                    title?.let { put("title", JsonPrimitive(it)) }
                },
            ),
        )

    /** What checks wrote in conversation [id] is read now. */
    suspend fun markRead(id: Long, through: Long?) {
        request("POST", "/v1/conversations/$id/read" + (through?.let { "?through=$it" } ?: ""))
    }

    /** Another message waits for conversation [id]: Nuo stops after the step it is on, keeping what it did. */
    suspend fun makeWay(id: Long, turn: Long) {
        request("POST", "/v1/conversations/$id/make_way?turn=$turn")
    }

    /** That message was taken back: Nuo goes on. */
    suspend fun keepGoing(id: Long, turn: Long) {
        request("DELETE", "/v1/conversations/$id/make_way?turn=$turn")
    }

    /** The main chat, made the first time it's asked for; null from a server from before it, which has no such route. */
    suspend fun mainConversation(): Conversation? = mainConversationJson()?.let(ChatJson::conversation)

    /** [mainConversation] as the server sends it, for the phone's copy. */
    suspend fun mainConversationJson(): JsonElement? = try {
        request("GET", "/v1/main")
    } catch (e: ServerError) {
        if (e.status == 404) null else throw e
    }

    /** One turn: Nuo reads, runs its tools and answers, which can take minutes. Null [conversationId] starts a conversation. */
    suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment> = emptyList(), dictated: Boolean = false): ChatReply {
        val body = chatBody(conversationId, message, attachments, dictated)
        return ChatJson.reply(request("POST", "/v1/chat", body, slow = true), message, dictated)
    }

    /**
     * What a recording says: the server sends it to its transcription model
     * (under the same zero-data-retention rule as chat) and keeps it nowhere.
     * The body is the recording itself, as [mediaType].
     */
    suspend fun transcribe(audio: ByteArray, mediaType: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$base/v1/transcribe")
            .header("Accept", "application/json")
            .apply { token?.let { header("Authorization", "Bearer $it") } }
            .post(audio.toRequestBody(mediaType.toMediaType()))
            .build()
        try {
            // Not resent behind the app's back: each try is paid for.
            slowClient.newCall(req).execute().use { res ->
                val text = res.body.string()
                val o = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                if (!res.isSuccessful) throw ServerError(res.code, o?.strOrNull("error") ?: "http_${res.code}", o?.strOrNull("detail"))
                o?.strOrNull("text") ?: throw IOException("the server's answer had no text")
            }
        } catch (e: IOException) {
            throw Unreachable(e)
        }
    }

    /**
     * The same turn as [chat], streamed: [onEvent] hears what Nuo does as it
     * does it, on a background thread. A server from before streaming gets
     * the plain call instead. A stream that breaks off is [Unreachable]:
     * the turn may still finish, and is stored if it does.
     */
    suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment> = emptyList(), dictated: Boolean = false, onEvent: (TurnEvent) -> Unit): ChatReply {
        val body = chatBody(conversationId, message, attachments, dictated)
        val req = Request.Builder().url("$base/v1/chat/stream")
            .header("Accept", "application/x-ndjson")
            .apply { token?.let { header("Authorization", "Bearer $it") } }
            .post(body.toString().toRequestBody(JsonType))
            .build()
        val outcome = withContext(Dispatchers.IO) {
            try {
                streamClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) {
                        val err = runCatching { Json.parseToJsonElement(res.body.string()).jsonObject }.getOrNull()
                        val code = err?.strOrNull("error")
                        // No such route: a server from before streaming. Nothing ran, so the plain call is safe.
                        if (res.code == 404 && code == null) return@withContext null
                        throw ServerError(res.code, code ?: "http_${res.code}", err?.strOrNull("detail"))
                    }
                    val source = res.body.source()
                    while (true) {
                        val text = source.readUtf8Line() ?: break
                        when (val line = ChatJson.line(text)) {
                            is ChatJson.Line.Event -> onEvent(line.event)
                            is ChatJson.Line.Done -> return@withContext ChatJson.reply(line.turn, message, dictated)
                            is ChatJson.Line.Failed -> throw line.error
                            ChatJson.Line.Nothing -> {}
                        }
                    }
                    throw IOException("the stream ended before the turn did")
                }
            } catch (e: IOException) {
                throw Unreachable(e)
            }
        }
        return outcome ?: chat(conversationId, message, dictated = dictated)
    }

    suspend fun renameConversation(id: Long, title: String) {
        request("PATCH", "/v1/conversations/$id", buildJsonObject { put("title", title) })
    }

    suspend fun deleteConversation(id: Long) {
        request("DELETE", "/v1/conversations/$id")
    }

    suspend fun memories(deleted: Boolean = false): List<Memory> =
        AgentJson.memories(request("GET", if (deleted) "/v1/memories?deleted=true" else "/v1/memories"))

    suspend fun memory(id: Long): MemoryHistory = AgentJson.history(request("GET", "/v1/memories/$id"))

    suspend fun createMemory(text: String, summary: String, pinned: Boolean): Memory = AgentJson.memory(
        request("POST", "/v1/memories", buildJsonObject { put("text", text); put("summary", summary); put("pinned", pinned) }).jsonObject,
    )

    suspend fun editMemory(id: Long, text: String, summary: String, pinned: Boolean): Memory = AgentJson.memory(
        request("PATCH", "/v1/memories/$id", buildJsonObject { put("text", text); put("summary", summary); put("pinned", pinned) }).jsonObject,
    )

    suspend fun deleteMemory(id: Long) {
        request("DELETE", "/v1/memories/$id")
    }

    suspend fun restoreMemory(id: Long, versionId: Long): Memory = AgentJson.memory(
        request("POST", "/v1/memories/$id/restore", buildJsonObject { put("version_id", versionId) }).jsonObject,
    )

    suspend fun skills(deleted: Boolean = false): List<UserSkill> =
        AgentJson.skills(request("GET", if (deleted) "/v1/skills?deleted=true" else "/v1/skills"))

    suspend fun skill(id: Long): SkillHistory = AgentJson.skillHistory(request("GET", "/v1/skills/$id"))

    private fun skillBody(name: String, description: String, instructions: String) =
        buildJsonObject { put("name", name); put("description", description); put("instructions", instructions) }

    suspend fun createSkill(name: String, description: String, instructions: String): UserSkill =
        AgentJson.skill(request("POST", "/v1/skills", skillBody(name, description, instructions)).jsonObject)

    suspend fun editSkill(id: Long, name: String, description: String, instructions: String): UserSkill =
        AgentJson.skill(request("PATCH", "/v1/skills/$id", skillBody(name, description, instructions)).jsonObject)

    suspend fun deleteSkill(id: Long) {
        request("DELETE", "/v1/skills/$id")
    }

    suspend fun restoreSkill(id: Long, versionId: Long): UserSkill = AgentJson.skill(
        request("POST", "/v1/skills/$id/restore", buildJsonObject { put("version_id", versionId) }).jsonObject,
    )

    suspend fun proposal(id: Long): Proposal = AgentJson.proposal(request("GET", "/v1/proposals/$id"))

    suspend fun approveProposal(id: Long): Proposal = AgentJson.proposal(request("POST", "/v1/proposals/$id/approve", slow = true))

    suspend fun rejectProposal(id: Long, note: String?): Proposal =
        AgentJson.proposal(request("POST", "/v1/proposals/$id/reject", buildJsonObject { note?.let { put("note", it) } }))

    suspend fun revertRecord(id: Long) {
        request("POST", "/v1/finance/records/$id/revert", slow = true)
    }

    // The calendar.

    suspend fun calendars(): List<com.alayshoo.nuo.ui.calendar.Cal> = CalendarJson.calendars(request("GET", "/v1/calendar/calendars"))

    /** Sent again with the same [key], it isn't made twice. */
    suspend fun createCalendar(name: String, tint: String, key: String? = null): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(request("POST", "/v1/calendar/calendars" + keyed(key), buildJsonObject { put("name", name); put("tint", tint) }).jsonObject)

    /** Changes a calendar's name, colour or whether it's shown; a null field stays as it is. */
    suspend fun changeCalendar(id: Long, name: String? = null, tint: String? = null, hidden: Boolean? = null): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(
            request("PATCH", "/v1/calendar/calendars/$id", buildJsonObject {
                name?.let { put("name", it) }; tint?.let { put("tint", it) }; hidden?.let { put("hidden", it) }
            }).jsonObject,
        )

    suspend fun deleteCalendar(id: Long) {
        done(request("DELETE", "/v1/calendar/calendars/$id"))
    }

    /** Fetches a link's calendar now; a failed fetch is on the calendar it sends back. */
    suspend fun refreshCalendar(id: Long): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(request("POST", "/v1/calendar/calendars/$id/refresh", slow = true).jsonObject["calendar"]!!.jsonObject)

    /** Adds a calendar link; an empty [name] takes the calendar's own. */
    suspend fun subscribeCalendar(url: String, name: String, tint: String): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(
            request("POST", "/v1/calendar/links", buildJsonObject {
                put("url", url); if (name.isNotBlank()) put("name", name); put("tint", tint)
            }, slow = true).jsonObject["calendar"]!!.jsonObject,
        )

    /** The countries whose public holidays can be added, each a link to `holidays:<code>`. */
    suspend fun holidayCountries(): List<com.alayshoo.nuo.ui.calendar.HolidayCountry> =
        (request("GET", "/v1/calendar/holidays") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .map { com.alayshoo.nuo.ui.calendar.HolidayCountry(it.str("code"), it.str("name")) }

    /** Copies an .ics file's events into calendar [into], or a new one called [name]. */
    suspend fun importCalendar(text: String, into: Long?, name: String, tint: String): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(
            request("POST", "/v1/calendar/import", buildJsonObject {
                put("text", text)
                if (into != null) put("calendar", into) else { if (name.isNotBlank()) put("name", name); put("tint", tint) }
            }, slow = true).jsonObject["calendar"]!!.jsonObject,
        )

    /** Every occurrence from [from] to [to], both included: the server's time zone, and the occurrences as JSON. */
    suspend fun calendarEvents(from: java.time.LocalDate, to: java.time.LocalDate): Pair<String?, List<JsonObject>> {
        val o = request("GET", "/v1/calendar/events?from=$from&to=$to").jsonObject
        return o.strOrNull("time_zone") to (o["events"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    }

    /**
     * The calendars, and the events themselves from [from] to [to], repeats
     * not worked out: their version, the calendars, and the events, null when
     * they are still those of version [have].
     */
    suspend fun calendarCopy(from: java.time.LocalDate, to: java.time.LocalDate, have: String?): Triple<String, List<com.alayshoo.nuo.ui.calendar.Cal>, List<KeptEvent>?> {
        val o = request("GET", "/v1/calendar/copy?from=$from&to=$to" + have?.let { "&have=$it" }.orEmpty()).jsonObject
        return withContext(Dispatchers.Default) {
            Triple(o.str("version"), CalendarJson.calendars(o.getValue("calendars")), (o["events"] as? JsonArray)?.let(CalendarCopy::events))
        }
    }

    /** Sent again with the same [key], it isn't made twice. */
    suspend fun createEvent(body: JsonObject, key: String? = null): Long = request("POST", "/v1/calendar/events" + keyed(key), body).jsonObject.long("id")

    suspend fun changeEvent(id: Long, patch: JsonObject) {
        // The event comes back: anything else, such as a hotel's sign-in page, isn't the server.
        request("PATCH", "/v1/calendar/events/$id", patch).jsonObject.long("id")
    }

    suspend fun deleteEvent(id: Long) {
        done(request("DELETE", "/v1/calendar/events/$id"))
    }

    private fun keyed(key: String?) = key?.let { "?key=$it" }.orEmpty()

    /** Every note, the bin's too, as the server writes them. */
    suspend fun notes(): List<JsonObject> = (request("GET", "/v1/notes").jsonObject["notes"] as JsonArray).map { it.jsonObject }

    /** Sent again with the same [key], it isn't made twice. */
    suspend fun createNote(body: JsonObject, key: String? = null): Long = request("POST", "/v1/notes" + keyed(key), body).jsonObject.long("id")

    suspend fun changeNote(id: Long, patch: JsonObject) {
        request("PATCH", "/v1/notes/$id", patch).jsonObject.long("id")
    }

    suspend fun deleteNote(id: Long) {
        done(request("DELETE", "/v1/notes/$id"))
    }

    /** A deletion answers with nothing: a page of something is from somewhere else, and nothing was deleted. */
    private fun done(answer: JsonElement) {
        if ((answer as? JsonPrimitive)?.content?.isBlank() != true) throw Unreachable(IOException("that wasn't the Nuo server"))
    }

    suspend fun revertCalendarRecord(id: Long) {
        request("POST", "/v1/calendar/records/$id/revert", slow = true)
    }

    /** A file's bytes, such as a chart from an earlier turn. */
    suspend fun file(conversationId: Long, fileId: Long): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$base/v1/conversations/$conversationId/files/$fileId")
            .apply { token?.let { header("Authorization", "Bearer $it") } }.build()
        try {
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    val err = runCatching { Json.parseToJsonElement(res.body.string()).jsonObject }.getOrNull()
                    throw ServerError(res.code, err?.strOrNull("error") ?: "http_${res.code}", err?.strOrNull("detail"))
                }
                res.body.bytes()
            }
        } catch (e: IOException) {
            throw Unreachable(e)
        }
    }

    private fun parseSettings(o: JsonObject) = ServerSettings(
        o.bool("openrouter_api_key_set"), o.strOrNull("chat_model"), o.strOrNull("title_model"),
        o.strOrNull("chat_reasoning"), o.strOrNull("title_reasoning"),
        o.strOrNull("search_model"), o.strOrNull("search_reasoning"),
        // The server sends every setting, null or not.
        searchSupported = "search_model" in o,
        readingModel = o.strOrNull("reading_model"), readingReasoning = o.strOrNull("reading_reasoning"),
        readingSupported = "reading_model" in o,
        transcriptionModel = o.strOrNull("transcription_model"),
        transcriptionSupported = "transcription_model" in o,
        currency = o.strOrNull("currency") ?: "EUR",
        compactionModel = o.strOrNull("compaction_model"), compactionReasoning = o.strOrNull("compaction_reasoning"),
        compactionTokens = o.longOrNull("compaction_tokens") ?: ServerSettings.DefaultCompactionTokens,
        compactionSupported = "compaction_tokens" in o,
        timeZone = o.strOrNull("time_zone"),
        timeZoneSupported = "time_zone" in o,
        firebaseProjectId = o.strOrNull("firebase_project_id"),
        pushSupported = "firebase_project_id" in o,
    )

    private suspend fun request(method: String, path: String, body: JsonElement? = null, auth: Boolean = true, slow: Boolean = false): JsonElement =
        withContext(Dispatchers.IO) {
            val req = try {
                Request.Builder()
                    .url(base + path)
                    .header("Accept", "application/json")
                    .apply { if (auth) token?.let { header("Authorization", "Bearer $it") } }
                    .method(method, body?.toString()?.toRequestBody(JsonType) ?: if (method == "GET" || method == "DELETE") null else ByteArray(0).toRequestBody(null))
                    .build()
            } catch (e: IllegalArgumentException) {
                throw BadAddress()
            }
            try {
                (if (slow) slowClient else client).newCall(req).execute().use { res ->
                    val text = res.body.string()
                    if (!res.isSuccessful) {
                        val err = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                        throw ServerError(res.code, err?.strOrNull("error") ?: "http_${res.code}", err?.strOrNull("detail"))
                    }
                    val json = res.header("Content-Type")?.startsWith("application/json") == true
                    if (text.isBlank() || !json) JsonPrimitive(text) else Json.parseToJsonElement(text)
                }
            } catch (e: IOException) {
                throw Unreachable(e)
            }
        }

    companion object {
        /** `nuo-home:8740` → `http://nuo-home:8740`; no trailing slash. */
        fun normalize(address: String): String {
            val a = address.trim().trimEnd('/')
            return if ("://" in a) a else "http://$a"
        }

        /**
         * Whether [address] stays inside the tailnet or the local network: a
         * MagicDNS name (no dot, or under ts.net), a Tailscale (100.64.0.0/10) or
         * private IP, or localhost. Anything else over plain HTTP would send the
         * master key across the internet unencrypted.
         */
        fun isPrivate(address: String): Boolean {
            val url = normalize(address)
            if (url.startsWith("https://")) return true
            val host = url.substringAfter("://").substringBefore('/').let {
                if (it.startsWith("[")) it.substringAfter('[').substringBefore(']') else it.substringBefore(':')
            }.lowercase()
            if (host.isEmpty()) return true
            if (host == "localhost" || host == "::1" || '.' !in host && ':' !in host) return true
            if (host.endsWith(".ts.net") || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
            if (':' in host) return host.startsWith("fd") || host.startsWith("fe80")
            val parts = host.split('.').map { it.toIntOrNull() ?: return false }
            if (parts.size != 4) return false
            val (a, b) = parts
            return a == 10 || a == 127 || (a == 100 && b in 64..127) || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }

        fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

        private val JsonType = "application/json".toMediaType()

        // Unlocking runs Argon2 on the server only for a passphrase; a master key is quick. The ledger can be a few MB.
        private val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        /** For calls that take minutes. A chat turn not streamed can outlast it; its answer is then watched for. */
        // Never resent behind the app's back: a chat sent twice is answered, and paid for, twice.
        private val slowClient = client.newBuilder().readTimeout(6, TimeUnit.MINUTES).retryOnConnectionFailure(false).build()

        /** For a streamed turn: the server writes at least every 15 s, so a minute of silence means the line is gone. */
        private val streamClient = client.newBuilder().readTimeout(60, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    }
}

internal fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content
internal fun JsonObject.strOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
internal fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.content.toBoolean()
internal fun JsonObject.long(key: String): Long = this[key]!!.jsonPrimitive.content.toLong()
internal fun JsonObject.longOrNull(key: String): Long? = strOrNull(key)?.toLong()
