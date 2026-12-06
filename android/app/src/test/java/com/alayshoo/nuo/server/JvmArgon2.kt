package com.alayshoo.nuo.server

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/** Argon2id in pure Java (Bouncy Castle), for tests on the JVM where the phone's native library can't load. */
object JvmArgon2 : Argon2 {
    override fun hash(password: ByteArray, salt: ByteArray, mCostKib: Int, tCost: Int, pCost: Int, length: Int): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(mCostKib)
            .withIterations(tCost)
            .withParallelism(pCost)
            .build()
        return ByteArray(length).also { Argon2BytesGenerator().apply { init(params) }.generateBytes(password, it) }
    }
}
