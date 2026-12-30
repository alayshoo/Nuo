package com.alayshoo.nuo.ui.finance

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Credentials
import com.alayshoo.nuo.server.FinanceState
import com.alayshoo.nuo.server.JvmArgon2
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.server.MemoryCredentialStore
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.FinancePage
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Reverting one of Nuo's changes from the Records page undoes it on the server, where the ledger is. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class RecordsPageTest {
    @get:Rule
    val compose = createComposeRule()

    private val asked = CopyOnWriteArrayList<String>()
    /** Why the server won't revert; null when it does. */
    @Volatile private var refuses: String? = null
    @Volatile private var reverted = false
    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)

    @Before
    fun serve() {
        http.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        http.createContext("/") { x ->
            val call = "${x.requestMethod} ${x.requestURI.path}"
            asked += call
            val (status, body) = when (call) {
                "GET /v1/finance/ledger" ->
                    200 to """{"records":[{"id":7,"at":1765000000000,"summary":"Added rent","added":1,"edited":0,"removed":0,"reverted_at":${if (reverted) "1765000001000" else "null"}}]}"""
                "POST /v1/finance/records/7/revert" ->
                    refuses?.let { 409 to """{"error":"revert_conflict","detail":"$it"}""" } ?: (204 to "").also { reverted = true }
                else -> 503 to """{"error":"unavailable"}"""
            }
            x.responseHeaders.add("Content-Type", "application/json")
            x.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.toByteArray().size.toLong())
            x.responseBody.use { if (body.isNotEmpty()) it.write(body.toByteArray()) }
        }
        http.start()
    }

    @After
    fun stop() = http.stop(0)

    /** Waits for [met], letting the answers that came back to the main thread through. */
    private fun until(met: () -> Boolean) = compose.waitUntil(20_000) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        met()
    }

    private fun open(): Session {
        val session = Session(MemoryCredentialStore("http://127.0.0.1:${http.address.port}", Credentials("token", ByteArray(32))), JvmArgon2)
        compose.runOnUiThread { session.start(); session.unlock() }
        until { session.finance is FinanceState.Loaded }
        compose.setContent {
            NuoTheme {
                CompositionLocalProvider(LocalSession provides session) {
                    (session.finance as? FinanceState.Loaded)?.let { FinancePageScreen(FinancePage.Records, it.ledger, onBack = {}) }
                }
            }
        }
        return session
    }

    @Test
    fun revertingAsksTheServer() {
        open()
        compose.onNodeWithText("Revert").performClick()
        until { compose.onAllNodesWithText("Reverted").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, asked.count { it == "POST /v1/finance/records/7/revert" })
        // It can't be put back from here, so nothing offers to.
        compose.onNodeWithText("Restore").assertDoesNotExist()
        compose.onNodeWithText("Revert").assertDoesNotExist()
    }

    @Test
    fun aRefusedRevertSaysWhyAndStaysAsItWas() {
        refuses = "the row it added changed since"
        open()
        compose.onNodeWithText("Revert").performClick()
        until { compose.onAllNodesWithText("The row it added changed since").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Reverted").assertDoesNotExist()
        compose.onNodeWithText("Revert").assertExists()
    }
}
