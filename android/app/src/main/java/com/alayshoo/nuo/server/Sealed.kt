package com.alayshoo.nuo.server

import android.content.Context
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals what the phone keeps of the server's data: AES-256-GCM under
 * HMAC-SHA256(master key, [label]), the format's version bound in as
 * associated data. Each kind of copy has its own label, so its own key, and
 * all of them can be read only while the app is unlocked.
 */
class Seal(private val label: String) {
    fun seal(masterKey: ByteArray, plain: ByteArray): ByteArray = under(masterKey).seal(plain)

    /** Null if it was sealed under another key or label, or changed since. */
    fun open(masterKey: ByteArray, blob: ByteArray): ByteArray? = under(masterKey).open(blob)

    /** This seal's own key from [masterKey], to seal or open many things with. */
    fun under(masterKey: ByteArray): Keyed {
        val key = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(masterKey, "HmacSHA256"))
            doFinal(label.toByteArray())
        }
        return Keyed(SecretKeySpec(key, "AES")).also { key.fill(0) }
    }

    class Keyed internal constructor(private val key: SecretKeySpec) {
        fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(IvLength).also(random::nextBytes)
            val sealed = cipher(Cipher.ENCRYPT_MODE, iv).run { updateAAD(byteArrayOf(Version)); doFinal(plain) }
            return byteArrayOf(Version) + iv + sealed
        }

        fun open(blob: ByteArray): ByteArray? {
            if (blob.size <= 1 + IvLength || blob[0] != Version) return null
            return try {
                cipher(Cipher.DECRYPT_MODE, blob.copyOfRange(1, 1 + IvLength)).run {
                    updateAAD(byteArrayOf(Version))
                    doFinal(blob, 1 + IvLength, blob.size - 1 - IvLength)
                }
            } catch (e: Exception) {
                null
            }
        }

        private fun cipher(mode: Int, iv: ByteArray): Cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)) }
    }

    private companion object {
        const val Version: Byte = 1
        const val IvLength = 12
        val random = SecureRandom()
    }
}

/** Somewhere to keep one blob of sealed bytes. */
interface SealedFile {
    fun read(): ByteArray?
    fun write(blob: ByteArray)
    fun clear()
}

/** In the app's private files, in the folder backups never copy. Written whole or not at all, which throws. */
class PrivateSealedFile(context: Context, name: String) : SealedFile {
    private val file = File(context.noBackupFilesDir, name)
    private val tmp = File(file.parentFile, "$name.tmp")

    override fun read(): ByteArray? = if (file.exists()) runCatching { file.readBytes() }.getOrNull() else null

    override fun write(blob: ByteArray) {
        // On the disk before it takes the old one's place, so a phone that dies meanwhile has one or the other.
        java.io.FileOutputStream(tmp).use { it.write(blob); it.fd.sync() }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw java.io.IOException("couldn't replace ${file.name}")
        }
    }

    override fun clear() {
        tmp.delete()
        file.delete()
    }
}

/** Keeps the bytes in memory: for screenshots and tests. */
class MemorySealedFile : SealedFile {
    @Volatile
    var blob: ByteArray? = null
    override fun read() = blob
    override fun write(blob: ByteArray) { this.blob = blob }
    override fun clear() { blob = null }
}
