package com.alayshoo.nuo.server

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

/**
 * Seals the cache with AES-256-GCM under HMAC-SHA256(master key, a fixed
 * label), the format's version bound in as associated data.
 */
object LedgerSeal {
    private const val Version: Byte = 1
    private const val IvLength = 12
    private val random = SecureRandom()

    fun seal(masterKey: ByteArray, ledger: CachedLedger): ByteArray {
        val plain = buildJsonObject {
            put("currency", ledger.currency)
            put("saved_at", ledger.savedAt)
            put("ledger", ledger.json)
        }.toString().toByteArray()
        val iv = ByteArray(IvLength).also(random::nextBytes)
        val sealed = cipher(masterKey, Cipher.ENCRYPT_MODE, iv).run { updateAAD(byteArrayOf(Version)); doFinal(plain) }
        return byteArrayOf(Version) + iv + sealed
    }

    fun open(masterKey: ByteArray, blob: ByteArray): CachedLedger? {
        if (blob.size <= 1 + IvLength || blob[0] != Version) return null
        val plain = try {
            cipher(masterKey, Cipher.DECRYPT_MODE, blob.copyOfRange(1, 1 + IvLength)).run {
                updateAAD(byteArrayOf(Version))
                doFinal(blob, 1 + IvLength, blob.size - 1 - IvLength)
            }
        } catch (e: Exception) {
            return null
        }
        return try {
            val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            CachedLedger(o.getValue("ledger").jsonObject, o.getValue("currency").jsonPrimitive.content, o["saved_at"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L)
        } catch (e: Exception) {
            null
        }
    }

    private fun cipher(masterKey: ByteArray, mode: Int, iv: ByteArray): Cipher {
        val key = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(masterKey, "HmacSHA256"))
            doFinal("nuo ledger cache v1".toByteArray())
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            key.fill(0)
        }
    }
}

/** In the app's private files, in the folder backups never copy. */
class FileLedgerCache(context: Context) : LedgerCache {
    private val file = File(context.noBackupFilesDir, "ledger.sealed")

    override fun read(masterKey: ByteArray): CachedLedger? =
        if (file.exists()) runCatching { LedgerSeal.open(masterKey, file.readBytes()) }.getOrNull() else null

    override fun write(masterKey: ByteArray, ledger: CachedLedger) {
        val tmp = File(file.parentFile, "ledger.sealed.tmp")
        tmp.writeBytes(LedgerSeal.seal(masterKey, ledger))
        if (!tmp.renameTo(file)) tmp.delete()
    }

    override fun clear() {
        File(file.parentFile, "ledger.sealed.tmp").delete()
        file.delete()
    }
}

/** Keeps the sealed bytes in memory: for screenshots and tests. */
class MemoryLedgerCache : LedgerCache {
    var blob: ByteArray? = null
    override fun read(masterKey: ByteArray) = blob?.let { LedgerSeal.open(masterKey, it) }
    override fun write(masterKey: ByteArray, ledger: CachedLedger) { blob = LedgerSeal.seal(masterKey, ledger) }
    override fun clear() { blob = null }
}
