package com.alayshoo.nuo.server

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class PassphraseCheckTest {
    /** Right or wrong, testing the passphrase only reads the salt: no pairing try, and the app stays as it was. */
    @Test
    fun comparesOnThePhoneAndChangesNothing() = runBlocking {
        // Low costs: this is about the comparison, not the hash.
        val params = KdfParams(ByteArray(32) { it.toByte() }, mCost = 64, tCost = 1, pCost = 1)
        val key = params.masterKey("four random words here", JvmArgon2)
        val asked = CopyOnWriteArrayList<String>()
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        // While set, the salt's answer waits for it.
        val hold = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        http.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        http.createContext("/") { x ->
            asked += "${x.requestMethod} ${x.requestURI.path}"
            val kdf = x.requestURI.path == "/v1/kdf"
            if (kdf) hold.get()?.await(20, java.util.concurrent.TimeUnit.SECONDS)
            val body = (if (kdf) params.toJson().toString() else """{"error":"unavailable"}""").toByteArray()
            x.responseHeaders.add("Content-Type", "application/json")
            x.sendResponseHeaders(if (kdf) 200 else 503, body.size.toLong())
            x.responseBody.use { it.write(body) }
        }
        http.start()
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + one)
        try {
            val store = MemoryCredentialStore("http://127.0.0.1:${http.address.port}", Credentials("token", key.copyOf()))
            val session = Session(store, JvmArgon2, scope)
            suspend fun check(passphrase: String) = withContext(one) { session.checkPassphrase(passphrase) }
            withContext(one) { session.start() }
            // Locked, there is no key to compare with, and the server isn't asked.
            assertTrue(check("four random words here") is PassphraseCheck.Failed)
            assertTrue(asked.isEmpty())

            withContext(one) { session.unlock() }
            kotlinx.coroutines.withTimeout(30_000) { while (withContext(one) { session.phase } != Phase.Ready) kotlinx.coroutines.delay(20) }
            repeat(5) { assertEquals(PassphraseCheck.Wrong, check("four random words")) }
            assertEquals(PassphraseCheck.Right, check("four random words here"))
            // The key the app holds isn't wiped by a check: another still works.
            assertEquals(PassphraseCheck.Right, check("four random words here"))

            assertEquals(7, asked.count { it == "GET /v1/kdf" })
            assertTrue(asked.toString(), asked.none { it.endsWith("/pair") || it.endsWith("/unlock") || it.endsWith("/lock") })
            assertEquals(Phase.Ready, session.phase)
            assertNull(session.error)
            assertNull(session.retryAt)
            assertArrayEquals(key, store.read().masterKey)

            // Locked while the server was answering: no verdict, and the app stays locked.
            val latch = java.util.concurrent.CountDownLatch(1)
            hold.set(latch)
            val before = asked.count { it == "GET /v1/kdf" }
            val late = scope.async { session.checkPassphrase("four random words here") }
            kotlinx.coroutines.withTimeout(10_000) { while (asked.count { it == "GET /v1/kdf" } == before) kotlinx.coroutines.delay(10) }
            withContext(one) { session.lockApp() }
            latch.countDown()
            assertEquals(PassphraseCheck.Failed("Nuo is locked."), late.await())
            assertEquals(Phase.Locked, session.phase)
            hold.set(null)
            withContext(one) { session.unlock() }
            kotlinx.coroutines.withTimeout(30_000) { while (withContext(one) { session.phase } != Phase.Ready) kotlinx.coroutines.delay(20) }

            // Out of reach says so, rather than calling the passphrase wrong.
            http.stop(0)
            assertTrue(check("four random words here") is PassphraseCheck.Failed)
            assertEquals(Phase.Ready, session.phase)
        } finally {
            http.stop(0)
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
            one.close()
        }
    }
}
