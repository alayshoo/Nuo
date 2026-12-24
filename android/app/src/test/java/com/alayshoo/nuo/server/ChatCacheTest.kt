package com.alayshoo.nuo.server

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chats kept on the phone: which, how much of each, sealed, and opened on with the server away. */
class ChatCacheTest {
    private val key = ByteArray(32) { it.toByte() }

    /** Conversation [id] with turns 1 to [turns], each costing a cent, as the server sends it. */
    private fun conversation(id: Long, turns: Int, updated: Long = 100, main: Boolean = false, task: Long? = null) = Json.parseToJsonElement(
        """{"id":$id,"title":"Chat $id","main":$main,"unread":0,"task_id":$task,"created_at":1,"updated_at":$updated,"compacting":true,
           "messages":[${(1..turns).joinToString { """{"id":${it * 10},"turn_id":$it,"role":"user","content":"Question $it"},{"id":${it * 10 + 1},"turn_id":$it,"role":"assistant","content":"Answer $it"}""" }}],
           "turns":[${(1..turns).joinToString { """{"id":$it,"model":"m","stop":"done","cost_usd":0.01,"trace":[]}""" }}],
           "files":[{"id":1,"turn_id":1,"name":"a.csv","size":1},{"id":2,"turn_id":$turns,"name":"b.csv","size":1}],
           "compactions":[{"id":1,"through_message_id":11,"summary":"Early","model":"m","cost_usd":0.5,"created_at":1}]}""",
    ).jsonObject

    private fun list(vararg rows: String) = Json.parseToJsonElement(rows.joinToString(",", "[", "]")).jsonArray
    private fun row(id: Long, updated: Long, main: Boolean = false, task: Long? = null) =
        """{"id":$id,"title":"Chat $id","created_at":1,"updated_at":$updated,"turns":1,"cost_usd":0.0,"main":$main,"unread":0,"task_id":$task}"""

    @Test
    fun aLongChatKeepsItsLastTurnsAndWhatTheRestCost() {
        val c = ChatJson.conversation(KeptChats.trim(conversation(1, 50)))
        assertEquals((21L..50L).toList(), c.exchanges.map { it.turnId })
        assertEquals("Answer 50", c.exchanges.last().reply)
        assertEquals(listOf("b.csv"), c.exchanges.flatMap { it.files }.map { it.name })
        // Twenty turns at a cent, and the summary of them.
        assertEquals(0.70, c.earlierCostUsd, 1e-9)
        assertTrue(c.compactions.isEmpty())
        assertFalse(c.compacting)
        // One that is short enough is kept whole.
        val short = ChatJson.conversation(KeptChats.trim(conversation(1, 3)))
        assertEquals(3, short.exchanges.size)
        assertEquals(0.0, short.earlierCostUsd, 0.0)
        assertEquals(1, short.compactions.size)
    }

    @Test
    fun theMainChatAndTheLastSideChatsAreKept() {
        // Side chats 1 to 8, the later the newer; 20 is a thread of Nuo's, the newest of all.
        val rows = (1L..8L).map { row(it, 100 + it) } + row(9, 1, main = true) + row(20, 999, task = 4)
        var kept = KeptChats().withList(list(*rows.toTypedArray()))
        assertEquals(listOf(9L, 8L, 7L, 6L, 5L, 4L), kept.behind())
        for (id in 1L..8L) kept = kept.with(conversation(id, 2, updated = 100 + id), 1)
        kept = kept.with(conversation(9, 2, updated = 1, main = true), 1).with(conversation(20, 2, updated = 999, task = 4), 1)
        assertEquals(setOf(9L, 8L, 7L, 6L, 5L, 4L), kept.chats.map { it.id }.toSet())
        assertEquals(9L, kept.main!!.id)
        assertTrue(kept.behind().isEmpty())
        // Written in since: behind. A new one pushes the oldest out; one deleted elsewhere goes.
        kept = kept.withList(list(*(rows.drop(4) - row(7, 107) + row(7, 500) + row(30, 600)).toTypedArray()))
        assertEquals(listOf(30L, 7L), kept.behind())
        assertNull(kept.chat(4))
        // An older answer that came late doesn't replace a newer one.
        assertEquals(2, ChatJson.conversation(kept.with(conversation(8, 1, updated = 108), 2).chat(8)!!.json).exchanges.size)
        assertNull(kept.without(8).chat(8))
    }

    @Test
    fun onlyTheSameKeyOpensThem() {
        val blob = ChatSeal.seal(key, KeptChats(list(row(1, 1)), listOf(KeptChat(conversation(1, 1), 5))))
        val back = ChatSeal.open(key, blob)!!
        assertEquals(5L, back.chat(1)!!.savedAt)
        assertEquals(conversation(1, 1), back.chat(1)!!.json)
        assertNull(ChatSeal.open(ByteArray(32) { 7 }, blob))
        assertFalse(blob.decodeToString().contains("Question"))
    }

    /** With the server out of reach, unlocking opens on the main chat kept on the phone, and side chats open too. */
    @Test
    fun unlockShowsTheKeptChatsWhenTheServerIsAway() = runBlocking {
        val one = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + one)
        suspend fun until(done: () -> Boolean) = withTimeout(30_000) { while (!withContext(one) { done() }) delay(20) }
        val kept = KeptChats(
            list(row(9, 5, main = true), row(1, 4), row(2, 3)),
            listOf(KeptChat(conversation(9, 2, main = true), 1_765_000_000_000), KeptChat(conversation(1, 3), 1_765_000_000_000)),
        )
        val file = MemorySealedFile().apply { write(ChatSeal.seal(key, kept)) }
        val session = Session(MemoryCredentialStore("http://127.0.0.1:9", Credentials("token", key.copyOf())), JvmArgon2, scope, chatFile = file)
        withContext(one) { session.start(); session.unlock() }
        val chats = session.chats
        until { chats.exchanges.size == 2 && chats.sync == LedgerSync.Failed && chats.list is ChatListState.Loaded }
        assertTrue(chats.onMain)
        assertNull(chats.openError)
        assertNotNull(chats.syncProblem)
        assertEquals(1_765_000_000_000, chats.asOf)
        assertEquals(3, (chats.list as ChatListState.Loaded).chats.size)

        withContext(one) { chats.open(1) }
        until { chats.exchanges.size == 3 && chats.sync == LedgerSync.Failed }
        assertEquals("Chat 1", chats.title)
        // One that isn't kept says why it can't be shown.
        withContext(one) { chats.open(2) }
        until { chats.openError != null }

        // Locking takes them off the screen but keeps the sealed file; forgetting the server removes it.
        withContext(one) { session.lockApp() }
        assertTrue(chats.exchanges.isEmpty())
        delay(100)
        assertNotNull(file.blob)
        withContext(one) { session.forget() }
        until { file.blob == null }
        scope.coroutineContext[Job]!!.cancel()
        one.close()
    }
}
