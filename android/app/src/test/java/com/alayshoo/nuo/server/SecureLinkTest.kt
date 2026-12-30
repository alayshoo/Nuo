package com.alayshoo.nuo.server

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** When calls are encrypted, and when they aren't made at all. The encryption itself needs a real server: NUO_E2E_URL. */
class SecureLinkTest {
    private class Plain(secure: Boolean) : AutoCloseable {
        val asked = CopyOnWriteArrayList<String>()
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                asked += ex.requestURI.path + (ex.requestHeaders.getFirst("Authorization")?.let { " with token" } ?: "")
                if (secure) ex.responseHeaders.add("nuo-secure", "1")
                ex.sendResponseHeaders(200, 2)
                ex.responseBody.use { it.write("ok".toByteArray()) }
            }
            start()
        }
        val url = "http://127.0.0.1:${http.address.port}"
        override fun close() = http.stop(0)
    }

    private fun failure(call: suspend () -> Unit): Throwable? = runBlocking { runCatching { call() }.exceptionOrNull() }

    @Test
    fun aServerNotUpdatedIsSpokenToAsBeforeButGetsNoPassphraseKey() {
        Plain(secure = false).use { old ->
            val key = MemoryServerKey()
            val api = ServerApi(old.url, "token", key)
            runBlocking { api.healthy() }
            assertNull(key.fingerprint)
            old.asked.clear()
            assertTrue(failure { api.pair(ByteArray(32)) } is ServerTooOld)
            assertEquals(emptyList<String>(), old.asked.toList())
        }
    }

    @Test
    fun aServerWhoseKeyIsKnownIsNeverSpokenToInTheOpen() {
        Plain(secure = false).use { old ->
            val api = ServerApi(old.url, "token", MemoryServerKey("ab".repeat(32)))
            // It isn't TLS that answers, so the call fails.
            val hung = thread { runBlocking { runCatching { api.status() } } }
            hung.join(1_500)
            assertEquals(emptyList<String>(), old.asked.toList())
        }
    }

    @Test
    fun onlyPostQuantumIsOffered() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val hello = CompletableFuture<ByteArray>()
            thread {
                server.accept().use { s ->
                    val head = s.getInputStream().readNBytes(5)
                    hello.complete(s.getInputStream().readNBytes((head[3].toInt() and 0xff shl 8) or (head[4].toInt() and 0xff)))
                }
            }
            failure { ServerApi("http://127.0.0.1:${server.localPort}", "token", MemoryServerKey("ab".repeat(32))).status() }
            val extensions = extensions(hello.get(10, TimeUnit.SECONDS))
            // supported_groups: X25519MLKEM768 alone. signature_algorithms: ML-DSA-65 alone.
            assertEquals("000211ec", extensions[10])
            assertEquals("00020905", extensions[13])
            // key_share: its one share is for that group too. supported_versions: TLS 1.3 alone.
            assertEquals("11ec", extensions.getValue(51).substring(4, 8))
            assertEquals("020304", extensions[43])
        }
    }

    /** A ClientHello's extensions, by number, in hex. */
    private fun extensions(hello: ByteArray): Map<Int, String> {
        val b = java.nio.ByteBuffer.wrap(hello)
        fun u8() = b.get().toInt() and 0xff
        fun u16() = b.getShort().toInt() and 0xffff
        fun skip(n: Int) { b.position(b.position() + n) }
        skip(4 + 2 + 32); skip(u8()); skip(u16()); skip(u8()); u16()
        return buildMap {
            while (b.remaining() >= 4) {
                val type = u16()
                put(type, ByteArray(u16()).also(b::get).joinToString("") { "%02x".format(it) })
            }
        }
    }

    @Test
    fun aRealServerIsMetOnceAndNoOtherWillDo() {
        val url = System.getenv("NUO_E2E_URL")
        assumeTrue("NUO_E2E_URL not set", url != null)
        val key = MemoryServerKey()
        runBlocking { ServerApi(url!!, serverKey = key).healthy() }
        assertEquals(64, key.fingerprint!!.length)
        runBlocking { ServerApi(url!!, serverKey = key).healthy() }

        val e = failure { ServerApi(url!!, "token", MemoryServerKey("ab".repeat(32))).status() }
        assertTrue("$e", e is OtherServer)
        assertFalse((e as OtherServer).maybeSent)
    }
}
