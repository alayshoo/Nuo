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
        kotlinx.coroutines.withTimeout(30_000) { while (session.sync != LedgerSync.Failed || session.finance !is FinanceState.Loaded) kotlinx.coroutines.delay(20) }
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

    private class Shared : SharedCalendar {
        @Volatile var shown: List<String>? = null
        override var hideTitles = false
        override fun publish(snapshot: CalendarSnapshot) { shown = snapshot.occurrences.map { it.event.title } }
        override fun clear() { shown = null }
    }

    /** The calendar kept on the phone opens the same way, fills the widget, and both go when they should. */
    @Test
    fun theKeptCalendarOpensAndTheWidgetIsEmptied() = runBlocking {
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + one)
        suspend fun until(done: () -> Boolean) = kotlinx.coroutines.withTimeout(30_000) { while (!kotlinx.coroutines.withContext(one) { done() }) kotlinx.coroutines.delay(20) }
        val day = java.time.LocalDate.of(2026, 12, 23)
        val event = com.alayshoo.nuo.ui.calendar.CalEvent(0, "Dentist", day.atTime(9, 0), day.atTime(10, 0), calendar = 1)
        val kept = CalendarSnapshot(listOf(com.alayshoo.nuo.ui.calendar.Cal(1, "Personal", com.alayshoo.nuo.ui.calendar.EventTint.Pink)), listOf(Occurrence(event, 7, null)), 1_765_000_000_000)
        val file = MemorySealedFile().apply { write(CalendarSeal.seal(key, kept)) }
        val shared = Shared()
        val session = Session(MemoryCredentialStore("http://127.0.0.1:9", Credentials("token", key.copyOf())), JvmArgon2, scope, calendarFile = file, shared = shared)
        kotlinx.coroutines.withContext(one) { session.start(); session.republish(); session.unlock() }
        until { session.phase == Phase.Ready }
        // Locked, there was no key to fill it with.
        assertNull(shared.shown)
        kotlinx.coroutines.withContext(one) { session.calendar.open(day, 0) }
        until { session.calendar.sync == LedgerSync.Failed && session.calendar.events.isNotEmpty() }
        assertEquals("Dentist", session.calendar.events.single().title)
        assertEquals(1_765_000_000_000L, session.calendar.asOf)

        // A widget placed now is filled from the kept calendar; the app locking itself leaves it be.
        kotlinx.coroutines.withContext(one) { session.republish() }
        until { shared.shown == listOf("Dentist") }
        kotlinx.coroutines.withContext(one) { session.lockApp() }
        kotlinx.coroutines.delay(100)
        assertEquals(listOf("Dentist"), shared.shown)
        assertTrue(session.calendar.events.isEmpty())

        // Locking the server empties the widget but keeps the sealed calendar; forgetting it removes both.
        kotlinx.coroutines.withContext(one) { session.lockServer() }
        until { shared.shown == null }
        assertNotNull(file.blob)
        shared.shown = listOf("x")
        kotlinx.coroutines.withContext(one) { session.forget() }
        until { shared.shown == null && file.blob == null }
        scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        one.close()
    }
}
