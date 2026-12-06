package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.theme.Series
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * The app's client against a real nuo-server, fresh and never set up, at
 * NUO_E2E_URL. Skipped without it. Walks what the app does: setup, unlock,
 * settings, goals, the ledger, pairing again, and locking. With
 * NUO_E2E_IMPORTED=1 the server's finance vault holds the Strata test
 * backup (server/tests/fixtures), and the ledger is checked against it.
 */
class ServerEndToEnd {
    private val url = System.getenv("NUO_E2E_URL")

    @Test
    fun setupPairUnlockAndRead() = runBlocking {
        assumeTrue("NUO_E2E_URL not set", url != null)
        val api = ServerApi(url!!)
        assertTrue(api.healthy())
        val passphrase = "four random words here"
        // The floor the server accepts (64 MiB, 3 passes), to keep the test quick.
        var params = api.kdf()
        val key: ByteArray
        if (params == null) {
            params = KdfParams(ByteArray(16) { it.toByte() }, mCost = 65_536, tCost = 3, pCost = 1)
            key = params.masterKey(passphrase, JvmArgon2)
            api.token = api.setup(params, key)
        } else {
            key = params.masterKey(passphrase, JvmArgon2)
            api.token = api.pair(key)
        }
        assertEquals("locked", api.status().vaults["finance"])
        api.unlock(key)
        assertTrue(api.status().financeUnlocked)

        // A wrong passphrase is refused.
        val wrong = try { ServerApi(url).pair(params.masterKey("four random words hers", JvmArgon2)); null } catch (e: ServerError) { e.code }
        assertEquals("wrong_passphrase", wrong)

        val settings = api.updateSettings(mapOf("chat_model" to "anthropic/claude-test", "openrouter_api_key" to "sk-or-test"))
        assertTrue(settings.apiKeySet)
        assertEquals("anthropic/claude-test", api.settings().chatModel)

        val goal = api.createGoal("Winter jacket", BigDecimal("240"), Series.Saffron)
        assertEquals(BigDecimal("240"), goal.target)
        val changed = api.updateGoal(goal.id, saved = BigDecimal("180.50"))
        assertEquals(BigDecimal("180.5"), changed.saved)

        val ledger = api.ledger()
        assertTrue(ledger.goals.any { it.name == "Winter jacket" && it.series == Series.Saffron })
        if (System.getenv("NUO_E2E_IMPORTED") == "1") {
            assertTrue("institutions", ledger.institutions.isNotEmpty())
            assertTrue("products", ledger.products.isNotEmpty())
            assertTrue("snapshots", ledger.snapshots.isNotEmpty())
            assertTrue("transactions", ledger.transactions.isNotEmpty())
            // Every product and category points at something that exists.
            assertTrue(ledger.products.all { p -> ledger.institutions.any { it.id == p.institutionId } && ledger.assetClasses.any { it.id == p.assetClassId } })
            assertTrue(ledger.transactions.all { t -> t.categoryId == null || ledger.category(t.categoryId) != null })
            // The charts can be worked out from it.
            val a = com.alayshoo.nuo.finance.Analytics(ledger, com.alayshoo.nuo.finance.Period.All)
            println("e2e: net worth ${a.netWorthNow}, ${ledger.transactions.size} transactions, ${a.buckets.size} buckets")
        }
        api.deleteGoal(goal.id)
        assertTrue(api.ledger().goals.none { it.id == goal.id })

        // Pairing again signs the old token out. (The wrong passphrase above set a 1 s wait first.)
        kotlinx.coroutines.delay(1_500)
        val old = api.token
        val again = ServerApi(url).pair(key)
        assertNotEquals(old, again)
        val rejected = try { api.status(); null } catch (e: ServerError) { e.code }
        assertEquals("unauthorized", rejected)
        api.token = again
        api.lock()
        assertEquals("locked", api.status().vaults["finance"])
    }

    /**
     * The app's state machine on top: pair (or set up), open, lock the server
     * from the app, unlock again with the stored key, then get signed out when
     * another phone pairs. Ends with the server locked, as it started.
     */
    @Test
    fun sessionPairsLocksAndSignsOut() = runBlocking {
        assumeTrue("NUO_E2E_URL not set", url != null)
        val passphrase = "four random words here"
        // One thread, like the main thread the app runs the session on.
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + one)
        val store = MemoryCredentialStore()
        val session = Session(store, JvmArgon2, scope)
        suspend fun settle() {
            kotlinx.coroutines.delay(50)
            kotlinx.coroutines.withTimeout(60_000) { while (session.busy) kotlinx.coroutines.delay(20) }
        }
        // The first ledger load runs in the background once the app is open.
        suspend fun ledger() {
            kotlinx.coroutines.withTimeout(60_000) { while (session.finance == FinanceState.Loading) kotlinx.coroutines.delay(20) }
        }
        session.start()
        session.connect(url!!)
        settle()
        assertEquals(null, session.error)
        when (session.phase) {
            is Phase.Setup -> session.setup(passphrase)
            is Phase.Pair -> session.pair(passphrase)
            else -> error("unexpected ${session.phase}")
        }
        settle()
        assertEquals(session.error, Phase.Ready, session.phase)
        ledger()
        assertTrue(session.finance.toString().take(200), session.finance is FinanceState.Loaded)
        assertTrue(store.hasCredentials)

        session.lockServer()
        assertEquals(Phase.Locked, session.phase)
        assertEquals(FinanceState.Loading, session.finance)
        settle()
        assertEquals(null, session.error)
        assertEquals("locked", ServerApi(url, store.read().token).status().vaults["finance"])

        // Unlocking from the stored credentials opens the server again (423, then unlock, then the ledger).
        session.unlock()
        settle()
        assertEquals(session.error, Phase.Ready, session.phase)
        ledger()
        assertTrue(session.finance.toString().take(200), session.finance is FinanceState.Loaded)

        // Another phone pairs: this one is signed out at its next call.
        kotlinx.coroutines.delay(1_500)
        val other = ServerApi(url)
        other.token = other.pair(other.kdf()!!.masterKey(passphrase, JvmArgon2))
        session.refresh()
        settle()
        kotlinx.coroutines.delay(500)
        assertTrue(session.phase.toString(), session.phase is Phase.Pair)
        assertTrue(!store.hasCredentials)
        other.lock()
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        one.close()
    }
}
