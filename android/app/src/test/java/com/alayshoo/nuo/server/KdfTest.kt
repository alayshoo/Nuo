package com.alayshoo.nuo.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun privateAddresses() {
        for (a in listOf("nuo-home:8740", "http://nuo-home.tail1234.ts.net:8740", "100.101.102.103:8740", "192.168.1.20", "10.0.0.5:8740", "localhost:8740", "https://nuo.example.com", "[fd7a:115c:a1e0::1]:8740"))
            assertTrue(a, ServerApi.isPrivate(a))
        for (a in listOf("nuo.example.com:8740", "http://8.8.8.8", "100.200.1.1", "172.40.0.1"))
            assertFalse(a, ServerApi.isPrivate(a))
    }
}
