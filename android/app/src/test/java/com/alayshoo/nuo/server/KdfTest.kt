package com.alayshoo.nuo.server

import org.junit.Assert.assertEquals
import org.junit.Test

class KdfTest {
    /** The server's known answer (server/src/keys.rs): the phone must derive exactly the key the server checks. */
    @Test
    fun matchesTheServersKnownAnswer() {
        val params = KdfParams(ByteArray(16) { 7 }, mCost = 64, tCost = 1, pCost = 1)
        val key = params.masterKey("correct horse battery staple", JvmArgon2)
        assertEquals("96a88be15c9689b19b1453a1b6a93f5c630c5adf3fde1bd9ad08ceb8e81ada54", key.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun paramsRoundTripThroughJson() {
        val p = KdfParams.fresh()
        assertEquals(p, KdfParams.fromJson(p.toJson()))
        assertEquals(262_144, p.mCost)
        assertEquals(32, p.salt.size)
    }

    @Test
    fun addressesGetASchemeAndLoseTheirSlash() {
        assertEquals("http://nuo-home:8740", ServerApi.normalize(" nuo-home:8740/ "))
        assertEquals("https://nuo.example.ts.net", ServerApi.normalize("https://nuo.example.ts.net"))
    }
}
