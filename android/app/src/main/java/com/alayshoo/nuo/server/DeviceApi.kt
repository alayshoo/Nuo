package com.alayshoo.nuo.server

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The server answered with an error: its HTTP status, its `error` code and any `detail`. */
class ServerError(val status: Int, val code: String, val detail: String?) : Exception("$status $code${detail?.let { ": $it" } ?: ""}")

/** The server couldn't be reached at all: wrong address, Tailscale off, or the server down. */
open class Unreachable(cause: Throwable, sent: Boolean = true) : Exception(cause.message, cause) {
    /** Whether the request may have reached the server: false only when the connection never opened. */
    val maybeSent: Boolean = sent && !(
        cause is java.net.ConnectException || cause is java.net.UnknownHostException || cause is java.net.NoRouteToHostException ||
            (cause is java.net.SocketTimeoutException && cause.message?.contains("connect", ignoreCase = true) == true)
        )
}

/** What was typed isn't an address at all. */
class BadAddress : Exception("not an address")

/**
 * What any paired device may call: the calendar and the notes. JSON in and
 * out (server/README.md), over the tailnet and encrypted inside it (see
 * [SecureLink]); every call runs off the main thread. [token] is the device
 * token, sent on every call that needs one, and [serverKey] the server's key
 * as this device knows it.
 */
open class DeviceApi(address: String, var token: String? = null, serverKey: ServerKey = MemoryServerKey()) {
    val base: String = normalize(address)
    private val link = SecureLink(serverKey)

    /** Makes a call to the server, the only way there is. [secret]: only if it's encrypted. */
    internal fun send(req: Request, via: OkHttpClient = client, secret: Boolean = false): okhttp3.Response = link.send(req, via, secret)

    suspend fun healthy(): Boolean = request("GET", "/healthz", auth = false).let { true }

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

    /** Moves every event of calendar [from] into [into] and removes [from]; the one they went to. */
    suspend fun mergeCalendar(from: Long, into: Long): com.alayshoo.nuo.ui.calendar.Cal =
        CalendarJson.calendar(request("POST", "/v1/calendar/calendars/$from/merge", buildJsonObject { put("into", into) }).jsonObject)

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

    /** The tracking number in what was pasted, and its carrier. */
    suspend fun findParcel(text: String): com.alayshoo.nuo.ui.parcels.FoundParcel {
        val o = request("POST", "/v1/parcels/find", buildJsonObject { put("text", text.take(8_000)) }).jsonObject
        val carrier = o["carrier"] as? JsonObject
        return com.alayshoo.nuo.ui.parcels.FoundParcel(o.str("number"), carrier?.strOrNull("id"), carrier?.strOrNull("name"), o.strOrNull("url"))
    }

    /** Where a parcel is. The carrier can take a minute to answer. */
    suspend fun lookAtParcel(asked: JsonObject): JsonObject = request("POST", "/v1/parcels/look", asked, slow = true).jsonObject

    suspend fun deleteNote(id: Long) {
        done(request("DELETE", "/v1/notes/$id"))
    }

    // Long notes.

    /** The long notes changed after [rev] of the vault [epoch], and those deleted. */
    suspend fun longNotes(epoch: String?, rev: Long): JsonObject = request("GET", "/v1/documents?since=$rev" + epoch?.let { "&epoch=$it" }.orEmpty()).jsonObject

    /** Sent again with the same [key], it isn't made twice. */
    suspend fun createLongNote(body: JsonObject, key: String): JsonObject = request("POST", "/v1/documents" + keyed(key), body).jsonObject

    suspend fun changeLongNote(id: Long, patch: JsonObject): JsonObject = request("PATCH", "/v1/documents/$id", patch).jsonObject

    suspend fun deleteLongNote(id: Long) {
        done(request("DELETE", "/v1/documents/$id"))
    }

    suspend fun putNoteFile(hash: String, bytes: ByteArray) = call("PUT", "/v1/documents/files/$hash", bytes.toRequestBody(BytesType), slow = true) { res ->
        if (res.code != 204) throw IOException("that wasn't the Nuo server")
    }

    suspend fun noteFile(hash: String): ByteArray = call("GET", "/v1/documents/files/$hash", null, slow = true) { it.body.bytes() }

    /** A deletion answers with nothing: a page of something is from somewhere else, and nothing was deleted. */
    private fun done(answer: JsonElement) {
        if ((answer as? JsonPrimitive)?.content?.isBlank() != true) throw Unreachable(IOException("that wasn't the Nuo server"))
    }

    protected suspend fun request(method: String, path: String, body: JsonElement? = null, auth: Boolean = true, slow: Boolean = false, secret: Boolean = false): JsonElement =
        call(method, path, body?.toString()?.toRequestBody(JsonType), auth, slow, secret) { res ->
            val text = res.body.string()
            val json = res.header("Content-Type")?.startsWith("application/json") == true
            if (text.isBlank() || !json) JsonPrimitive(text) else Json.parseToJsonElement(text)
        }

    /** A call whose answer, when it's not an error, [read] makes something of. */
    private suspend fun <T> call(method: String, path: String, body: okhttp3.RequestBody?, auth: Boolean = true, slow: Boolean = false, secret: Boolean = false, read: (okhttp3.Response) -> T): T =
        withContext(Dispatchers.IO) {
            val req = try {
                Request.Builder()
                    .url(base + path)
                    .header("Accept", "application/json")
                    .apply { if (auth) token?.let { header("Authorization", "Bearer $it") } }
                    .method(method, body ?: if (method == "GET" || method == "DELETE") null else ByteArray(0).toRequestBody(null))
                    .build()
            } catch (e: IllegalArgumentException) {
                throw BadAddress()
            }
            try {
                send(req, if (slow) slowClient else client, secret).use { res ->
                    if (!res.isSuccessful) {
                        val text = res.body.string()
                        val err = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                        throw ServerError(res.code, err?.strOrNull("error") ?: "http_${res.code}", err?.strOrNull("detail"))
                    }
                    read(res)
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
         * private IP, or localhost. Anywhere else, the server's key would be taken
         * on trust the first time from whoever answers on the internet.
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

        internal val JsonType = "application/json".toMediaType()
        private val BytesType = "application/octet-stream".toMediaType()

        // Unlocking runs Argon2 on the server only for a passphrase; a master key is quick. The ledger can be a few MB.
        internal val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        /** For calls that take minutes. A chat turn not streamed can outlast it; its answer is then watched for. */
        // Never resent behind the app's back: a chat sent twice is answered, and paid for, twice.
        internal val slowClient = client.newBuilder().readTimeout(6, TimeUnit.MINUTES).retryOnConnectionFailure(false).build()
    }
}

internal fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content
internal fun JsonObject.strOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
internal fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.content.toBoolean()
internal fun JsonObject.long(key: String): Long = this[key]!!.jsonPrimitive.content.toLong()
internal fun JsonObject.longOrNull(key: String): Long? = strOrNull(key)?.toLong()
