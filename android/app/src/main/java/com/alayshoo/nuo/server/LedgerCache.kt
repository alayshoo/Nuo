package com.alayshoo.nuo.server

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The ledger as the server last sent it, the main currency it was shown in, and when it came (epoch ms). */
class CachedLedger(val json: JsonObject, val currency: String, val savedAt: Long)

/**
 * The last ledger fetched, kept on the phone so the Finance tab opens on it
 * at once while a fresh one comes. It is sealed with a key derived from the
 * master key, so it can be read only while the app is unlocked, just like
 * the server's vaults.
 */
interface LedgerCache {
    /** Null if there is none, or it was sealed under another master key. */
    fun read(masterKey: ByteArray): CachedLedger?
    fun write(masterKey: ByteArray, ledger: CachedLedger)
    fun clear()
}

/** The cache's contents, sealed under its own key (see [Seal]). */
object LedgerSeal {
    private val seal = Seal("nuo ledger cache v1")

    fun seal(masterKey: ByteArray, ledger: CachedLedger): ByteArray = seal.seal(
        masterKey,
        buildJsonObject {
            put("currency", ledger.currency)
            put("saved_at", ledger.savedAt)
            put("ledger", ledger.json)
        }.toString().toByteArray(),
    )

    fun open(masterKey: ByteArray, blob: ByteArray): CachedLedger? {
        val plain = seal.open(masterKey, blob) ?: return null
        return try {
            val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            CachedLedger(o.getValue("ledger").jsonObject, o.getValue("currency").jsonPrimitive.content, o["saved_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L)
        } catch (e: Exception) {
            null
        }
    }
}

/** In the app's private files, in the folder backups never copy. */
class FileLedgerCache(context: Context) : LedgerCache {
    private val file = PrivateSealedFile(context, "ledger.sealed")

    override fun read(masterKey: ByteArray): CachedLedger? = file.read()?.let { LedgerSeal.open(masterKey, it) }
    override fun write(masterKey: ByteArray, ledger: CachedLedger) = file.write(LedgerSeal.seal(masterKey, ledger))
    override fun clear() = file.clear()
}

/** Keeps the sealed bytes in memory: for screenshots and tests. */
class MemoryLedgerCache : LedgerCache {
    var blob: ByteArray? = null
    override fun read(masterKey: ByteArray) = blob?.let { LedgerSeal.open(masterKey, it) }
    override fun write(masterKey: ByteArray, ledger: CachedLedger) { blob = LedgerSeal.seal(masterKey, ledger) }
    override fun clear() { blob = null }
}
