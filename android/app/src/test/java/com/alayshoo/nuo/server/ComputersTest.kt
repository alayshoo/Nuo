package com.alayshoo.nuo.server

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Adding and removing computers from the phone, against a stand-in server. */
@RunWith(AndroidJUnit4::class)
class ComputersTest {
    @Test
    fun aCodeStaysUntilAComputerUsesIt() = runBlocking {
        val paired = ConcurrentHashMap(mapOf("a" to "Desktop"))
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/") { x ->
            val path = x.requestURI.path
            val (status, body) = when {
                path == "/v1/computers/code" -> 200 to """{"code":"K7PM4XQD","expires_in":300}"""
                path == "/v1/computers" -> 200 to paired.toSortedMap().map { (id, name) -> """{"id":"$id","name":"$name","added_at":1}""" }.joinToString(",", "[", "]")
                path.startsWith("/v1/computers/") ->
                    if (paired.remove(path.substringAfterLast('/')) != null) 204 to "" else 404 to """{"error":"computer_not_found"}"""
                else -> 503 to """{"error":"unavailable"}"""
            }
            x.responseHeaders.add("Content-Type", "application/json")
            x.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.length.toLong())
            x.responseBody.use { it.write(body.toByteArray()) }
        }
        http.start()
        val one = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + one)
        try {
            val session = Session(MemoryCredentialStore("http://127.0.0.1:${http.address.port}", Credentials("token", ByteArray(32))), JvmArgon2, scope)
            suspend fun <T> on(f: suspend () -> T): T = withContext(one) { f() }
            suspend fun idle() = withTimeout(20_000) { while (on { session.busy }) delay(10) }
            on { session.start(); session.unlock() }
            withTimeout(20_000) { while (on { session.phase } != Phase.Ready) delay(10) }

            // Added without the list having been opened: the computer there already isn't taken for the new one.
            on { session.addComputer() }
            idle()
            assertEquals("K7PM4XQD", session.computerCode?.code)
            on { session.refreshComputers() }
            assertNotNull(session.computerCode)

            paired["b"] = "Laptop"
            on { session.refreshComputers() }
            assertNull(session.computerCode)
            assertEquals("Laptop", session.computerAdded)
            assertEquals(listOf("Desktop", "Laptop"), session.computers?.map { it.name })

            // Removed, and again once it's gone already: either way it's off the list, with nothing to say.
            on { session.removeComputer("b") }
            idle()
            paired.remove("a")
            on { session.removeComputer("a") }
            idle()
            assertEquals(emptyList<Computer>(), session.computers)
            assertNull(session.error)

            // Locking leaves no code behind.
            on { session.addComputer() }
            idle()
            on { session.lockApp() }
            assertNull(session.computerCode)
            assertNull(session.computers)
        } finally {
            scope.cancel()
            one.close()
            http.stop(0)
        }
    }
}
