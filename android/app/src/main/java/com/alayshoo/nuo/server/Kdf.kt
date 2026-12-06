package com.alayshoo.nuo.server

import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64

/**
 * How the passphrase becomes the master key: Argon2id with these costs over
 * this salt, 32 bytes out (doc 02). The phone derives the key itself; only
 * the key goes to the server, never the passphrase.
 */
data class KdfParams(val salt: ByteArray, val mCost: Int, val tCost: Int, val pCost: Int) {
    fun toJson(): JsonObject = buildJsonObject {
        put("algorithm", "argon2id")
        put("salt", Base64.getEncoder().encodeToString(salt))
        put("m_cost", mCost)
        put("t_cost", tCost)
        put("p_cost", pCost)
    }

    override fun equals(other: Any?) = other is KdfParams && salt.contentEquals(other.salt) && mCost == other.mCost && tCost == other.tCost && pCost == other.pCost
    override fun hashCode() = salt.contentHashCode() * 31 + mCost * 7 + tCost * 3 + pCost

    companion object {
        /** The recommended costs: 256 MiB, 3 passes, 1 lane, about half a second on the laptop (doc 02). */
        fun fresh(random: SecureRandom = SecureRandom()) = KdfParams(ByteArray(32).also(random::nextBytes), mCost = 262_144, tCost = 3, pCost = 1)

        fun fromJson(o: JsonObject): KdfParams {
            require(o.str("algorithm") == "argon2id") { "unknown algorithm ${o.str("algorithm")}" }
            return KdfParams(Base64.getDecoder().decode(o.str("salt")), o.long("m_cost").toInt(), o.long("t_cost").toInt(), o.long("p_cost").toInt())
        }
    }
}

/** Argon2id, version 0x13. Swappable so tests on the JVM can use a pure-Java implementation. */
fun interface Argon2 {
    fun hash(password: ByteArray, salt: ByteArray, mCostKib: Int, tCost: Int, pCost: Int, length: Int): ByteArray
}

/** The phone's Argon2id: the reference C implementation, so its 256 MiB live outside the Java heap. */
object NativeArgon2 : Argon2 {
    private val argon by lazy { Argon2Kt() }

    override fun hash(password: ByteArray, salt: ByteArray, mCostKib: Int, tCost: Int, pCost: Int, length: Int): ByteArray =
        argon.hash(
            mode = Argon2Mode.ARGON2_ID,
            password = password,
            salt = salt,
            tCostInIterations = tCost,
            mCostInKibibyte = mCostKib,
            parallelism = pCost,
            hashLengthInBytes = length,
        ).rawHashAsByteArray()
}

/** The 32-byte master key for this passphrase. Slow on purpose: call it off the main thread. */
fun KdfParams.masterKey(passphrase: String, argon2: Argon2): ByteArray =
    argon2.hash(passphrase.toByteArray(Charsets.UTF_8), salt, mCost, tCost, pCost, 32)
