package com.alayshoo.nuo.server

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** When calls are encrypted, and when they aren't made at all. The encryption itself needs a real server: NUO_E2E_URL. */
class SecureLinkTest {
    private class Plain(@Volatile var secure: Boolean) : AutoCloseable {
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

    @Test
    fun aServerUpdatedMeanwhileIsNoticed() {
        Plain(secure = false).use { s ->
            val api = ServerApi(s.url, "token", MemoryServerKey())
            runBlocking { api.healthy() }
            s.secure = true
            runBlocking { api.healthy() }
            s.asked.clear()
            // From here it tries to encrypt, which this stand-in can't do: the token isn't sent in the open.
            val next = thread { runBlocking { runCatching { api.status() } } }
            next.join(1_500)
            assertEquals(listOf("/healthz"), s.asked.toList())
        }
    }

    /** Signed out, then started again: the address is tried by itself, and must not make another server trusted. */
    @Test
    fun aRestartWhileSignedOutTrustsNoNewKeyUntilTheUserSaysSo() = runBlocking {
        val url = System.getenv("NUO_E2E_URL")
        assumeTrue("NUO_E2E_URL not set", url != null)
        val wrong = "ab".repeat(32)
        val store = MemoryCredentialStore(DeviceApi.normalize(url!!)).apply { serverKey.fingerprint = wrong }
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + one)
        try {
            val session = Session(store, JvmArgon2, scope)
            suspend fun act(f: () -> Unit) {
                kotlinx.coroutines.withContext(one) { f() }
                kotlinx.coroutines.withTimeout(20_000) { while (kotlinx.coroutines.withContext(one) { session.busy }) kotlinx.coroutines.delay(10) }
            }
            act { session.start() }
            assertTrue("${session.phase}", session.phase is Phase.Connect)
            assertTrue("${session.error}", "isn't the server" in session.error!!)
            assertEquals(wrong, store.serverKey.fingerprint)

            // Told, the user goes on: the new key is kept.
            act { session.connect(url) }
            assertTrue("${session.phase} ${session.error}", session.phase is Phase.Setup || session.phase is Phase.Pair)
            assertEquals(64, store.serverKey.fingerprint!!.length)
            assertFalse(store.serverKey.fingerprint == wrong)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            one.close()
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
