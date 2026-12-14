package com.alayshoo.nuo.server

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerCacheTest {
    private val key = ByteArray(32) { it.toByte() }
    private val json = Json.parseToJsonElement(
        """{"institutions":[{"id":1,"name":"Bank","type":"bank"}],"asset_classes":[{"id":1,"name":"Cash","series":"teal","is_liability":false,"sort_order":0}],
           "products":[{"id":1,"institution_id":1,"asset_class_id":1,"name":"Current","currency":"EUR","archived":false}],
           "snapshots":[{"id":1,"product_id":1,"date":"2026-11-30","value":"1234.50"}]}""",
    ).jsonObject

    @Test
    fun opensWhatItSealed() {
        val back = LedgerSeal.open(key, LedgerSeal.seal(key, CachedLedger(json, "CHF", 1_765_000_000_000)))
        assertNotNull(back)
        assertEquals(json, back!!.json)
        assertEquals("CHF", back.currency)
        assertEquals(1_765_000_000_000, back.savedAt)
    }

    @Test
    fun anotherKeyOrATamperedFileReadsAsNone() {
        val blob = LedgerSeal.seal(key, CachedLedger(json, "EUR", 1_765_000_000_000))
        assertNull(LedgerSeal.open(ByteArray(32) { 7 }, blob))
        assertNull(LedgerSeal.open(key, blob.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        assertNull(LedgerSeal.open(key, ByteArray(5)))
        // The ledger isn't readable in the sealed bytes.
        assertTrue(!blob.decodeToString().contains("Current"))
    }

    /** With the server out of reach, unlocking still opens on the ledger kept on the phone, and says it couldn't sync. */
    @Test
    fun unlockShowsTheKeptLedgerWhenTheServerIsAway() = runBlocking {
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + one)
        val cache = MemoryLedgerCache().apply { write(key, CachedLedger(json, "EUR", 1_765_000_000_000)) }
        val store = MemoryCredentialStore("http://127.0.0.1:9", Credentials("token", key.copyOf()))
        val session = Session(store, JvmArgon2, scope, cache = cache)
        kotlinx.coroutines.withContext(one) { session.start(); session.unlock() }
        kotlinx.coroutines.withTimeout(30_000) { while (session.sync != LedgerSync.Failed) kotlinx.coroutines.delay(20) }
        val finance = session.finance
        assertTrue(finance.toString().take(200), finance is FinanceState.Loaded)
        assertEquals("Current", (finance as FinanceState.Loaded).ledger.products.single().name)
        // Said in the header's warning, not over the screen.
        assertNotNull(session.syncProblem)
        assertNull(session.error)
        assertEquals(1_765_000_000_000L, session.ledgerAsOf)

        // Forgetting the server forgets the ledger kept for it.
        kotlinx.coroutines.withContext(one) { session.forget() }
        kotlinx.coroutines.withTimeout(5_000) { while (cache.blob != null) kotlinx.coroutines.delay(20) }
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        one.close()
    }
}
