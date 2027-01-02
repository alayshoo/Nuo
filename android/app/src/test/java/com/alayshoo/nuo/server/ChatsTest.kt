package com.alayshoo.nuo.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat state's hard cases: answers after a dropped connection, never sending twice, stale fetches. */
class ChatsTest {

    /** Messages that went together, as sent; the ones in [spoken] dictated. */
    private fun joined(vararg texts: String, spoken: String? = null) = Bubbles.join(texts.map { Bubbles.Bubble(it, it == spoken) })


    /** A server in memory. [onChat] decides what a chat call does after the turn is (or isn't) stored. */
    private class Fake : ChatBackend {
        val convos = mutableMapOf<Long, Conversation>()
        val created = mutableMapOf<Long, Long>()
        var chats = 0
        var nextTurn = 10L
        var onChat: suspend (ChatReply) -> ChatReply = { it }
        var store = true
        var gate: CompletableDeferred<Unit>? = null
        /** Whether each chat call was dictated, in order. */
        val dictated = mutableListOf<Boolean>()
        /** What each recording says; a failure to throw instead, while set. */
        var heard = "How did I sleep?"
        var deaf: Exception? = null
        var ears: CompletableDeferred<Unit>? = null
        val recordings = mutableListOf<ByteArray>()
        override suspend fun transcribe(audio: ByteArray, mediaType: String): String {
            recordings += audio
            ears?.await()
            deaf?.let { throw it }
            return heard
        }

        fun add(id: Long, createdAt: Long, vararg messages: String) {
            convos[id] = Conversation(id, "Chat $id", messages.map { ex(nextTurn++, it) })
            created[id] = createdAt
        }

        override suspend fun conversations() = convos.values.map {
            ConversationSummary(it.id, it.title, created.getValue(it.id), created.getValue(it.id), it.exchanges.size, 0.0, main = it.main, unread = unread[it.id] ?: 0)
        }
        /** Turns each chat has that the person hasn't seen, and the chats marked read. */
        val unread = mutableMapOf<Long, Int>()
        val read = mutableListOf<Long>()
        override suspend fun markRead(id: Long, through: Long?) { read += id; readThrough += through; unread.remove(id) }
        val readThrough = mutableListOf<Long?>()
        /** The checks waiting; null is a server from before checks. */
        var waiting: MutableList<Check>? = mutableListOf()
        override suspend fun checks(): List<Check> = waiting?.toList() ?: throw ServerError(404, "http_404", null)
        override suspend fun cancelCheck(id: Long) {
            if (waiting?.removeAll { it.id == id } != true) throw ServerError(404, "check_not_found", null)
        }
        override suspend fun conversation(id: Long) = convos[id] ?: throw ServerError(404, "conversation_not_found", null)
        /** The files sent with each message, in order. */
        val sent = mutableListOf<List<Attachment>>()
        override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean): ChatReply {
            chats++
            this.dictated += dictated
            gate?.await()
            val id = conversationId ?: ((convos.keys.maxOrNull() ?: 0) + 1)
            val e = ex(nextTurn++, message)
            if (store) {
                val c = convos[id]
                convos[id] = Conversation(id, c?.title ?: message, c?.exchanges.orEmpty() + e)
                created.putIfAbsent(id, System.currentTimeMillis())
            }
            return onChat(ChatReply(id, e))
        }
        /** Told to the app before the reply, as the server streams them. */
        var stream: List<TurnEvent> = emptyList()
        override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
            sent += attachments
            stream.forEach(onEvent)
            return chat(conversationId, message, attachments, dictated)
        }
        override suspend fun rename(id: Long, title: String) {}
        override suspend fun delete(id: Long) {
            if (id == mainId) throw ServerError(409, "main_conversation", null)
            convos.remove(id)
        }
        /** The main chat's id once made; [hasMain] false is a server from before it. */
        var mainId: Long? = null
        var hasMain = true
        override suspend fun main(): Conversation? {
            if (!hasMain) return null
            val id = mainId ?: 99L.also { mainId = it; convos[it] = Conversation(it, "Nuo", emptyList(), main = true); created[it] = 1L }
            return convos.getValue(id)
        }
        override suspend fun file(conversationId: Long, fileId: Long) = ByteArray(0)
        /** The conversations asked to stop for a message, and the turn asked for each time. */
        val madeWay = mutableListOf<Long>()
        val turnsAsked = mutableListOf<Long>()
        var askFails: Exception? = null
        override suspend fun makeWay(id: Long, turn: Long) { madeWay += id; turnsAsked += turn; askFails?.let { throw it } }
        /** The turns stopped for good, by conversation. */
        val halted = mutableListOf<Pair<Long, Long>>()
        override suspend fun stop(id: Long, turn: Long) { halted += id to turn; askFails?.let { throw it } }
        /** What a search finds. */
        var found = emptyList<ChatFound>()
        override suspend fun search(query: String) = found
        /** The conversations told to go on after all. */
        val wentOn = mutableListOf<Long>()
        override suspend fun keepGoing(id: Long, turn: Long) { wentOn += id }
        /** The conversations asked to start over, and what the server says to it. */
        val startedOver = mutableListOf<Long>()
        var onReset: suspend (Long) -> Reset? = { null }
        override suspend fun reset(id: Long): Reset? { startedOver += id; return onReset(id) }
        /** The conversations asked to be summarized, and what the server says to it. */
        val compacted = mutableListOf<Long>()
        var onCompact: (Long) -> Boolean = { true }
        override suspend fun compact(id: Long): Boolean { compacted += id; return onCompact(id) }
    }

    companion object {
        fun ex(turn: Long, message: String) = Exchange(turn, message, emptyList(), emptyList(), "Answer to $message", Stop.Done, emptyList(), 0.0, null)
    }

    private fun test(block: suspend CoroutineScope.(Fake, Chats) -> Unit) = runBlocking {
        val fake = Fake()
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(fake, scope)
        try {
            block(fake, chats)
        } finally {
            chats.reset()
            scope.coroutineContext[Job]!!.cancel()
        }
    }

    /** The main chat starts over where it is: nothing leaves the screen, and a line says where. */
    @Test
    fun theMainChatStartsOverWhenAsked() = test { fake, chats ->
        fake.add(1, 100, "Side")
        chats.open(1); settle()
        assertFalse(chats.startOver())
        assertEquals(Chats.OnlyMainStartsOver, chats.compactProblem)

        chats.openMain(); settle()
        assertFalse(chats.startOver())
        assertEquals(Chats.NothingToReset, chats.compactProblem)
        assertTrue(chats.send("Hello")); settle()
        val said = chats.exchanges
        assertEquals(1, said.size)

        fake.onReset = { throw ServerError(409, "conversation_busy", null) }
        assertTrue(chats.startOver()); settle()
        assertTrue(chats.compactProblem!!.contains("busy"))
        assertTrue(chats.resets.isEmpty())

        val reset = Reset(3, said.last().turnId, 0)
        fake.convos[99] = fake.convos.getValue(99).copy(compactionError = CompactionError("a/b", "Cut off."))
        chats.resync(); settle()
        assertTrue(chats.compactionError != null)
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.onReset = { asked.await(); fake.convos[99] = fake.convos.getValue(99).copy(resets = listOf(reset), compactionError = null); reset }
        val before = fake.chats
        assertTrue(chats.startOver()); settle()
        asked.complete(Unit); settle()
        assertNull(chats.compactProblem)
        assertEquals(listOf(reset), chats.resets)
        assertNull(chats.compactionError)
        assertEquals(said, chats.exchanges)
        assertEquals(before, fake.chats)
        // Once is enough: the server isn't asked again.
        assertFalse(chats.startOver())
        assertEquals(Chats.NothingToReset, chats.compactProblem)
        assertEquals(listOf(99L, 99L), fake.startedOver)

        // A message sent right behind one waits for it, so Nuo reads it afresh.
        assertTrue(chats.send("More")); settle()
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        fake.onReset = { slow.await(); Reset(4, chats.exchanges.last().turnId, 0) }
        assertTrue(chats.startOver())
        assertTrue(chats.send("Afresh")); settle()
        assertEquals(before + 1, fake.chats)
        slow.complete(Unit); settle(); settle()
        assertEquals(before + 2, fake.chats)
        assertEquals("Afresh", chats.exchanges.last().message)
    }

    /** Asked for, the summary is watched until the server has it; one that never came is said, and so is nothing to summarize. */
    @Test
    fun aChatIsSummarizedWhenAsked() = test { fake, chats ->
        fake.add(1, 100, "One", "Two", "Three")
        val whole = fake.convos.getValue(1)
        // Nothing on screen to summarize: the server isn't asked.
        chats.newChat()
        assertFalse(chats.compact())
        assertEquals(Chats.NothingToSummarize, chats.compactProblem)
        chats.open(1)
        assertFalse(chats.compact())
        settle()
        assertTrue(fake.compacted.isEmpty())

        fake.onCompact = { fake.convos[1] = whole.copy(compacting = true); true }
        assertTrue(chats.compact()); settle()
        assertNull(chats.compactProblem)
        assertTrue(chats.compactingHere)
        // Under way already: not asked for twice.
        assertTrue(chats.compact()); settle()
        assertEquals(listOf(1L), fake.compacted)
        val summary = Compaction(7, 2, whole.exchanges[1].turnId, "## Summary", "m", 0.0, 0)
        fake.convos[1] = whole.copy(compactions = listOf(summary))
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertFalse(chats.compactingHere)
        assertEquals(listOf(summary), chats.compactions)
        assertNull(chats.compactProblem)

        // Again, but no new summary came of it.
        fake.onCompact = { fake.convos[1] = fake.convos.getValue(1).copy(compactionError = CompactionError("a/b", "The model took longer than 4 minutes.")); true }
        assertTrue(chats.compact())
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertTrue(chats.compactionError != null)
        assertEquals("The model took longer than 4 minutes.", chats.compactionError!!.reason)

        fake.onCompact = { false }
        assertTrue(chats.compact()); settle()
        assertFalse(chats.compactingHere)
        assertEquals(Chats.NothingToSummarize, chats.compactProblem)

        // Said until the next message, however it is sent.
        chats.sendVoice(ByteArray(1)); settle()
        assertNull(chats.compactProblem)

        // The answer lost on the way: it is watched all the same.
        val now = fake.convos.getValue(1).copy(compactions = chats.compactions)
        fake.onCompact = { fake.convos[1] = now.copy(compacting = true); throw Unreachable(java.io.IOException("reset")) }
        assertTrue(chats.compact()); settle()
        assertTrue(chats.compactingHere)
        assertNull(chats.compactProblem)
        fake.convos[1] = now
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertTrue(chats.compactionError != null)

        // A server from before it.
        fake.onCompact = { throw ServerError(404, "http_404", null) }
        assertTrue(chats.compact()); settle()
        assertTrue(chats.compactProblem!!.contains("Update it"))
        // What was said of one chat isn't said of another.
        chats.newChat()
        assertNull(chats.compactProblem)

        // Not while Nuo answers there.
        chats.open(1); settle()
        fake.gate = CompletableDeferred()
        chats.send("Four"); settle()
        assertFalse(chats.compact())
        assertEquals(5, fake.compacted.size)
        fake.gate!!.complete(Unit); settle()
    }

    /** One the server started by itself never just goes either: its line gives way to the summary, or to why there is none. */
    @Test
    fun aSummaryNobodyAskedForSaysWhyItFailed() = test { fake, chats ->
        fake.add(1, 100, "One", "Two")
        chats.open(1); settle()
        fake.onChat = { it.copy(compacting = true) }
        chats.send("Three"); settle()
        assertTrue(chats.compactingHere)
        fake.convos[1] = fake.convos.getValue(1).copy(compactionError = CompactionError("a/b", "Cut off."))
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertFalse(chats.compactingHere)
        assertEquals("Cut off.", chats.compactionError!!.reason)
        val rows = com.alayshoo.nuo.ui.chat.turns(chats.exchanges, null, summaryError = chats.compactionError)
        assertEquals("summary-failed", rows.last().key)

        // No reason given, as when the server started again meanwhile.
        chats.send("Four"); settle()
        assertNull(chats.compactionError)
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertTrue(chats.compactionError != null)

        // It worked: the summary shows, and nothing is said.
        chats.send("Five"); settle()
        val whole = fake.convos.getValue(1)
        val summary = Compaction(7, 2, whole.exchanges[0].turnId, "## Summary", "m", 0.0, 0)
        fake.convos[1] = whole.copy(compactions = listOf(summary))
        kotlinx.coroutines.delay(Chats.SummaryEveryMs + 500)
        assertEquals(listOf(summary), chats.compactions)
        assertNull(chats.compactionError)
    }

    /** The chats on the phone: [kept] by id. */
    private class Kept(val kept: MutableMap<Long, Conversation>) : ChatKeeper {
        override suspend fun list(): List<ConversationSummary>? = null
        override suspend fun chat(id: Long?) = (if (id == null) kept.values.firstOrNull { it.main } else kept[id])?.let { it to 5L }
        override suspend fun behind() = emptyList<Long>()
        override fun forget(id: Long) { kept.remove(id) }
    }

    /** A chat opens on what the phone kept; the server's takes over when it comes, and nothing can be sent until then. */
    @Test
    fun aKeptChatShowsUntilTheServersComes() = runBlocking {
        val fake = Fake()
        fake.add(1, 100, "One", "Two", "Three")
        val whole = fake.convos.getValue(1)
        val keeper = Kept(mutableMapOf(1L to whole.copy(exchanges = whole.exchanges.takeLast(2), earlierCostUsd = 0.5)))
        var gate = CompletableDeferred<Unit>()
        var fail: Exception? = null
        val slow = object : ChatBackend by fake {
            override suspend fun conversation(id: Long): Conversation { gate.await(); fail?.let { throw it }; return fake.conversation(id) }
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
                fake.chatStream(conversationId, message, attachments, dictated, onEvent)
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(slow, scope, keeper = keeper)
        chats.open(1); settle()
        assertEquals(listOf("Two", "Three"), chats.exchanges.map { it.message })
        assertFalse(chats.opening)
        assertEquals(LedgerSync.Syncing, chats.sync)
        assertEquals(5L, chats.asOf)
        assertEquals(1, chats.opened)
        assertFalse(chats.canSend)
        // Sent already, it waits for them, then goes by itself.
        assertTrue(chats.send("Four")); settle()
        assertEquals(listOf("Four"), chats.queuedHere.map { it.message })
        assertEquals(0, fake.chats)
        gate.complete(Unit); settle()
        assertTrue(chats.queue.isEmpty())
        assertEquals(listOf("One", "Two", "Three", "Four"), chats.exchanges.map { it.message })
        assertEquals(LedgerSync.Synced, chats.sync)
        assertEquals(0.0, chats.earlierCostUsd, 0.0)
        assertEquals(1, chats.opened)
        assertEquals(1, chats.caughtUp)

        // The server away: the kept messages stay, with a warning; back again, the next list brings the chat up to date.
        fail = Unreachable(java.net.ConnectException("refused"))
        chats.newChat()
        assertEquals(LedgerSync.Synced, chats.sync)
        chats.open(1); settle()
        assertEquals(LedgerSync.Failed, chats.sync)
        assertNull(chats.openError)
        assertEquals(2, chats.exchanges.size)
        assertFalse(chats.canSend)
        // A new chat has nothing to sync first.
        chats.newChat()
        assertTrue(chats.canSend)
        chats.open(1); settle()
        fail = null
        chats.refreshList(); settle()
        assertEquals(LedgerSync.Synced, chats.sync)
        assertEquals(4, chats.exchanges.size)

        // Gone from the server, it goes from the phone too.
        chats.newChat()
        fail = ServerError(404, "conversation_not_found", null)
        chats.open(1); settle()
        assertTrue(chats.exchanges.isEmpty())
        assertTrue(chats.openError != null)
        assertTrue(keeper.kept.isEmpty())
        chats.reset()
        scope.coroutineContext[Job]!!.cancel()
    }

    /** Fetched behind another tab, what Nuo wrote stays unread; it is read once the chat is on screen again. */
    @Test
    fun aSyncOutOfSightLeavesNuosMessagesUnread() = test { fake, chats ->
        fake.add(1, 100, "One")
        chats.open(1); settle()
        fake.read.clear()
        fake.convos[1] = fake.convos.getValue(1).let { it.copy(exchanges = it.exchanges + ex(50, "Two"), main = true, unread = 1) }
        fake.unread[1] = 1
        chats.visible = false
        chats.resync(); settle()
        assertEquals(2, chats.exchanges.size)
        assertTrue(fake.read.isEmpty())
        chats.visible = true
        chats.refreshList(); settle()
        assertEquals(listOf(1L), fake.read.distinct())
    }

    /** A conversation fetched before a proposal was approved doesn't show it waiting again. */
    @Test
    fun aFetchFromBeforeADecisionIsAskedForAgain() = runBlocking {
        val fake = Fake()
        fake.add(1, 100, "One")
        fun proposal(s: Proposal.Status) = Proposal(7, 1, 10, "Fix", s, null, null, 0, null, ProposalView(0, 0, 0, emptyList(), emptyList(), emptyList()))
        fun with(s: Proposal.Status) = fake.convos.getValue(1).let { c -> c.copy(exchanges = c.exchanges.map { it.copy(proposals = listOf(proposal(s))) }) }
        var stored = with(Proposal.Status.Pending)
        val gates = List(3) { CompletableDeferred<Unit>() }
        var fetches = 0
        val slow = object : ChatBackend by fake {
            override suspend fun conversation(id: Long): Conversation { val c = stored; gates.getOrNull(fetches++)?.await(); return c }
            override suspend fun approve(id: Long): Proposal { stored = with(Proposal.Status.Applied); return proposal(Proposal.Status.Applied) }
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(slow, scope, keeper = Kept(mutableMapOf(1L to stored)))
        fun shown() = chats.exchanges.single().proposals.single().status
        chats.open(1); settle()
        chats.decide(proposal(Proposal.Status.Pending), approve = true); settle()
        assertEquals(Proposal.Status.Applied, shown())
        gates[0].complete(Unit); settle()
        assertEquals(Proposal.Status.Applied, shown())
        gates.forEach { it.complete(Unit) }; settle()
        assertEquals(Proposal.Status.Applied, shown())
        assertEquals(LedgerSync.Synced, chats.sync)
        chats.reset()
        scope.coroutineContext[Job]!!.cancel()
    }

    /** A corrected proposal takes the old card's place as the answer lands, and an approval of the old one brings the new. */
    @Test
    fun aCorrectedProposalReplacesTheOldCard() = runBlocking {
        val fake = Fake()
        fun proposal(id: Long, turn: Long, s: Proposal.Status = Proposal.Status.Pending, replaces: List<Long> = emptyList()) =
            Proposal(id, 1, turn, "Fix $id", s, null, null, 0, null, ProposalView(0, 0, 0, emptyList(), emptyList(), emptyList()), replaces = replaces)
        fake.add(1, 100, "One")
        fun stored(vararg e: Exchange) { fake.convos[1] = fake.convos.getValue(1).copy(exchanges = e.toList()) }
        val first = ex(10, "One")
        stored(first.copy(proposals = listOf(proposal(7, 10))))
        val server = object : ChatBackend by fake {
            override suspend fun approve(id: Long): Proposal = throw ServerError(409, "proposal_decided", "replaced")
            override suspend fun proposal(id: Long) = proposal(id, 11, Proposal.Status.Replaced)
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
                val e = ex(11, message).copy(proposals = listOf(proposal(8, 11, replaces = listOf(7))))
                stored(first, e)
                return ChatReply(1, e)
            }
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(server, scope)
        fun shown() = chats.exchanges.flatMap { it.proposals }.map { it.id }
        chats.open(1); settle()
        assertEquals(listOf(7L), shown())
        chats.send("Make it 12"); settle()
        assertEquals(listOf(8L), shown())
        // Corrected from elsewhere: approving the old version fails, and the new one comes.
        stored(first, ex(11, "Make it 12"), ex(12, "And 13").copy(proposals = listOf(proposal(9, 12, replaces = listOf(8)))))
        val failed = chats.decide(chats.exchanges.last().proposals.single(), approve = true); settle()
        assertTrue(failed.isFailure)
        assertEquals(listOf(9L), shown())
        assertTrue(chats.wasCorrected(8))
        assertFalse(chats.wasCorrected(9))
        chats.reset()
        scope.coroutineContext[Job]!!.cancel()
    }

    private suspend fun settle() = repeat(5) { delay(1) }

    /** Nuo changes a single event without asking: the calendar is read again when the answer comes, not for one still waiting. */
    @Test
    fun anAnswerThatChangedTheCalendarHasItReadAgain() = runBlocking {
        val fake = Fake()
        fake.add(1, 100, "One")
        fun with(turn: Long, s: Proposal.Status) = ex(turn, "Move it").copy(
            proposals = listOf(Proposal(turn, 1, turn, "Gym", s, null, 5, 0, null, ProposalView(0, 1, 0, emptyList(), emptyList(), emptyList()), "calendar", auto = true)),
        )
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        var read = 0
        val chats = Chats(fake, scope, onCalendarChanged = { read++ })
        fun answer(e: Exchange) { fake.convos[1] = fake.convos.getValue(1).let { it.copy(exchanges = it.exchanges + e) } }
        answer(with(50, Proposal.Status.Applied))
        // Opening a chat with an old change in it is not news.
        chats.open(1); settle()
        assertEquals(0, read)
        answer(with(51, Proposal.Status.Pending))
        chats.resync(); settle()
        assertEquals(0, read)
        answer(with(52, Proposal.Status.Applied))
        chats.resync(); settle()
        assertEquals(1, read)
        chats.resync(); settle()
        assertEquals(1, read)
        chats.reset()
        scope.coroutineContext[Job]!!.cancel()
    }

    @Test
    fun aDroppedNewChatIsWatchedForNotSentAgain() = test { fake, chats ->
        fake.onChat = { throw Unreachable(java.net.SocketException("Connection reset")) }
        chats.refreshList(); settle()
        assertTrue(chats.send("Where did my money go?"))
        settle()
        assertTrue(chats.pendingHere!!.lost)
        // Trying again only looks; nothing is sent twice.
        chats.retry(); settle()
        assertEquals(1, fake.chats)
        // The server kept the answer: the watch finds it and shows it.
        delay(5_300)
        assertNull(chats.pending)
        assertEquals(listOf("Where did my money go?"), chats.exchanges.map { it.message })
        assertEquals(1L, chats.openId)
        assertEquals(1, fake.chats)
    }

    @Test
    fun theMainChatOpensFirstAndIsWhereADeletedChatGoesBackTo() = test { fake, chats ->
        fake.add(1, 100, "Fixed or variable?")
        chats.refreshList(); chats.openMain(); settle()
        assertEquals(99L, chats.mainId)
        assertEquals(99L, chats.openId)
        assertTrue(chats.onMain)
        assertEquals("Nuo", chats.title)
        // Made just now, it is fetched into the menu's list.
        assertTrue((chats.list as ChatListState.Loaded).chats.any { it.id == 99L })
        // A message here goes into the main chat.
        assertTrue(chats.send("Morning!")); settle()
        assertEquals(listOf("Morning!"), fake.convos.getValue(99L).exchanges.map { it.message })
        // Deleting the side chat on screen goes back to the main chat.
        chats.open(1); settle()
        assertFalse(chats.onMain)
        chats.delete(1); settle()
        assertEquals(99L, chats.openId)
        // The main chat itself can't be deleted, and the menu says so.
        chats.delete(99); settle()
        assertEquals("The main chat goes on for good, so it can't be deleted.", chats.notice)
        assertTrue(99L in fake.convos)
    }

    @Test
    fun theMainChatIsKnownFromTheListWhenOpeningItWasCutShort() = test { fake, chats ->
        fake.main()
        chats.refreshList(); settle()
        assertEquals(99L, chats.mainId)
        chats.open(99); settle()
        assertTrue(chats.onMain)
    }

    @Test
    fun aServerFromBeforeTheMainChatStartsOnANewChat() = test { fake, chats ->
        fake.hasMain = false
        chats.openMain(); settle()
        assertNull(chats.mainId)
        assertNull(chats.openId)
        assertFalse(chats.opening)
        assertFalse(chats.onMain)
        assertTrue(chats.canSend)
    }

    @Test
    fun aRecordingIsWrittenOutThenSentAsADictatedMessage() = test { fake, chats ->
        val audio = byteArrayOf(82, 73, 70, 70)
        fake.ears = CompletableDeferred()
        assertTrue(chats.sendVoice(audio))
        settle()
        // While it is written out: no words yet, the recording held, Nuo not asked.
        val p = chats.pendingHere!!
        assertTrue(p.transcribing)
        assertTrue(p.dictated)
        assertEquals("", p.message)
        assertEquals(0, fake.chats)
        fake.ears!!.complete(Unit)
        settle()
        assertNull(chats.pending)
        assertEquals(listOf("How did I sleep?"), chats.exchanges.map { it.message })
        assertEquals(listOf(true), fake.dictated)
        assertEquals(1, fake.recordings.size)
        // A typed message after it isn't.
        chats.send("Thanks"); settle()
        assertEquals(listOf(true, false), fake.dictated)
    }

    @Test
    fun aRecordingThatCouldntBeWrittenOutIsTriedAgainWithoutSayingItTwice() = test { fake, chats ->
        fake.deaf = ServerError(502, "transcription_error", "503: provider down")
        chats.sendVoice(byteArrayOf(1, 2, 3)); settle()
        val p = chats.pendingHere!!
        assertFalse(p.transcribing)
        assertTrue(p.error!!.startsWith("The dictation model couldn't write that out"))
        assertEquals(0, fake.chats)
        fake.deaf = null
        chats.retry(); settle()
        assertNull(chats.pending)
        assertEquals(2, fake.recordings.size)
        assertTrue(fake.recordings[1].contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(listOf(true), fake.dictated)
    }

    @Test
    fun aSilentRecordingAsksNothing() = test { fake, chats ->
        fake.heard = "  "
        chats.sendVoice(byteArrayOf(1)); settle()
        assertEquals("Nuo didn't catch any words in that recording.", chats.pendingHere!!.error)
        assertEquals(0, fake.chats)
        // Dropped, it leaves nothing behind in the typing box.
        chats.discard()
        assertNull(chats.pending)
        assertEquals("", chats.draft)
    }

    @Test
    fun withoutADictationModelTheWayOutIsSettings() = test { fake, chats ->
        fake.deaf = ServerError(409, "transcription_unavailable", null)
        chats.sendVoice(byteArrayOf(1)); settle()
        val p = chats.pendingHere!!
        assertTrue(p.needsSetup)
        assertEquals("Dictation isn't set up yet. Pick a dictation model in Settings.", p.error)
    }

    @Test
    fun anOldChatWithTheSameQuestionIsNotTakenForTheAnswer() = test { fake, chats ->
        fake.add(1, System.currentTimeMillis() - 86_400_000L, "Where did my money go?")
        fake.store = false
        fake.onChat = { throw Unreachable(java.net.SocketException("Connection reset")) }
        // The list isn't loaded yet, as right after unlocking.
        assertTrue(chats.send("Where did my money go?"))
        settle()
        chats.retry(); settle()
        assertTrue(chats.pending!!.lost)
        assertNull(chats.openId)
        assertEquals(emptyList<Exchange>(), chats.exchanges)
    }

    @Test
    fun aMessageThatNeverLeftCanBeSentAgainToItsConversation() = test { fake, chats ->
        fake.add(5, 0, "Hi")
        chats.open(5); settle()
        fake.onChat = { throw Unreachable(java.net.ConnectException("refused")) }
        chats.send("Again?"); settle()
        val p = chats.pendingHere!!
        assertFalse(p.lost)
        fake.onChat = { it }
        chats.retry(); settle()
        assertNull(chats.pending)
        assertEquals(listOf("Hi", "Again?"), chats.exchanges.map { it.message })
        assertEquals(2, fake.chats)
    }

    @Test
    fun filesGoWithTheMessageAndComeBackWhenItFails() = test { fake, chats ->
        val receipt = Attachment("receipt.jpg", "image/jpeg", byteArrayOf(1, 2, 3))
        val pdf = Attachment("a.pdf", "application/pdf", byteArrayOf(4))
        // Nothing typed and nothing attached: nothing to send.
        assertFalse(chats.send("  "))
        chats.attach(listOf(receipt, pdf, receipt))
        assertEquals(listOf(receipt, pdf), chats.attachments)
        chats.detach(pdf)
        // Files alone can go.
        fake.onChat = { throw ServerError(422, "invalid_attachment", "receipt.jpg is larger than 20 MB") }
        assertTrue(chats.send(""))
        assertTrue(chats.attachments.isEmpty())
        settle()
        assertEquals(listOf(listOf(receipt)), fake.sent)
        assertEquals("Couldn't send the files: Receipt.jpg is larger than 20 MB.", chats.pendingHere!!.error)
        // Editing a failed message puts its files back in the box too.
        chats.discard()
        assertEquals(listOf(receipt), chats.attachments)
        // Retrying a failed one sends its files again.
        fake.onChat = { throw Unreachable(java.net.ConnectException("refused")) }
        assertTrue(chats.send("What did I spend?")); settle()
        fake.onChat = { it }
        chats.retry(); settle()
        assertEquals(listOf(listOf(receipt), listOf(receipt), listOf(receipt)), fake.sent)
        assertNull(chats.pending)
        // No more than a message can carry.
        assertEquals(
            "A message can carry 10 files at most.",
            chats.attach(List(Chats.MaxAttachments + 3) { Attachment("f$it.csv", "text/csv", byteArrayOf(it.toByte())) }),
        )
        assertEquals(Chats.MaxAttachments, chats.attachments.size)
        // Nor more than the server takes in all.
        chats.send(""); settle()
        val big = Attachment("big.pdf", "application/pdf", ByteArray(16 * 1024 * 1024))
        assertNull(chats.attach(listOf(big)))
        assertEquals(
            "big2.pdf didn't fit: a message's files can weigh 30 MB together.",
            chats.attach(listOf(big.copy(name = "big2.pdf"))),
        )
        assertEquals(listOf(big), chats.attachments)
        // While picked files are still being read, the message waits for them.
        chats.readingFiles = 1
        assertFalse(chats.send("These"))
        chats.readingFiles = 0
        assertTrue(chats.send("These"))
    }

    @Test
    fun deletingAChatDropsWhatWaitedOnIt() = test { fake, chats ->
        fake.add(3, 0, "Hi")
        chats.open(3); settle()
        fake.onChat = { throw ServerError(504, "http_504", null) }
        chats.send("Still there?"); settle()
        assertTrue(chats.pending!!.lost)
        assertFalse(chats.canSend)
        chats.delete(3); settle()
        assertNull(chats.pending)
        assertTrue(chats.canSend)
    }

    /** Messages sent while Nuo works wait, stop it after its step, and go in order; one can be taken back. */
    @Test
    fun messagesWaitTheirTurnWhileNuoWorks() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        assertTrue(chats.send("Two"))
        assertTrue(chats.sendVoice(byteArrayOf(1)))
        assertTrue(chats.send("Never mind"))
        settle()
        assertEquals(listOf(2L), fake.madeWay)
        // The recording is written out while it waits.
        assertEquals(listOf("Two", "How did I sleep?", "Never mind"), chats.queuedHere.map { it.message })
        chats.unqueue(chats.queue[2].id)
        assertEquals("Never mind", chats.draft)
        fake.gate!!.complete(Unit); settle()
        assertEquals(listOf("Hi", "One", joined("Two", "How did I sleep?", spoken = "How did I sleep?")), chats.exchanges.map { it.message })
        assertEquals(listOf(false, true), fake.dictated)
        assertTrue(chats.queue.isEmpty())
        assertNull(chats.pending)
    }

    /** Stop ends the answer being worked on, once; what waits then goes. Not offered by a server that can't. */
    @Test
    fun stoppingNuo() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        assertFalse(chats.canStop)
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        assertFalse(chats.canStop)
        fake.gate!!.complete(Unit); settle()

        fake.stream = listOf(TurnEvent.Round(1, turn = 8, stoppable = true))
        fake.gate = CompletableDeferred()
        chats.send("Two"); settle()
        assertTrue(chats.canStop)
        // Not reached: it can be pressed again.
        fake.askFails = Unreachable(java.net.ConnectException("refused"))
        chats.stop(); settle()
        assertFalse(chats.stoppingHere)
        fake.askFails = null
        chats.stop(); chats.stop(); settle()
        assertTrue(chats.stoppingHere)
        assertEquals(listOf(2L to 8L, 2L to 8L), fake.halted)
        // Another chat has nothing to stop.
        chats.newChat()
        assertFalse(chats.canStop)
        chats.open(2); settle()
        fake.gate!!.complete(Unit); settle()
        assertFalse(chats.canStop)
        assertFalse(chats.stoppingHere)
        assertEquals(listOf("Hi", "One", "Two"), chats.exchanges.map { it.message })
    }

    /** A search leaves out Nuo's threads; opening what it found goes to that message, even in the chat already open. */
    @Test
    fun openingWhatASearchFound() = test { fake, chats ->
        fake.add(1, 100, "One"); fake.add(2, 200, "Two")
        chats.refreshList(); settle()
        fake.found = listOf(ChatFound(1, 41, true, listOf(ChatFound.Piece("One", true))))
        assertEquals(fake.found, chats.search("one").getOrThrow())
        chats.openAt(1, 41)
        assertEquals(41L, chats.goTo)
        settle()
        assertEquals(1L, chats.openId)
        assertEquals(41L, chats.goTo)
        chats.wentTo()
        chats.openAt(1, 42); settle()
        assertEquals(42L, chats.goTo)
        // Another chat opened instead: it isn't looked for there.
        chats.open(2); settle()
        assertNull(chats.goTo)
    }

    /** A message Nuo is already stopping for can be taken back: Nuo goes on, or stops for the next one instead. */
    @Test
    fun takingBackWhatNuoStopsFor() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        chats.send("Two"); chats.send("Three"); settle()
        assertTrue(chats.queue[0].going)
        chats.unqueue(chats.queue[0].id); settle()
        assertEquals(listOf("Three"), chats.queue.map { it.message })
        assertTrue(chats.queue[0].going)
        assertEquals(listOf(2L), fake.wentOn)
        assertEquals(listOf(2L, 2L), fake.madeWay)
        chats.unqueue(chats.queue[0].id); settle()
        assertEquals(listOf(2L, 2L), fake.wentOn)
        fake.gate!!.complete(Unit); settle()
        assertEquals(listOf("Hi", "One"), chats.exchanges.map { it.message })
    }

    /** A message taken back is in the box to be edited; a dictated one as its words, even if they were still on their way. */
    @Test
    fun aMessageTakenBackCanBeEdited() = test { fake, chats ->
        fake.gate = CompletableDeferred()
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        chats.send("One"); settle()
        chats.sendVoice(byteArrayOf(1)); settle()
        chats.unqueue(chats.queue[0].id)
        assertEquals("How did I sleep?", chats.draft)
        assertEquals(1, chats.returned)
        chats.draft = ""
        fake.ears = CompletableDeferred()
        chats.sendVoice(byteArrayOf(1)); settle()
        chats.unqueue(chats.queue[0].id)
        assertTrue(chats.queue.isEmpty())
        assertEquals("", chats.draft)
        fake.ears!!.complete(Unit); settle()
        assertEquals("How did I sleep?", chats.draft)
        assertEquals(2, chats.returned)
        assertTrue(chats.queue.isEmpty())
    }

    /** What is said before the main chat is even known goes there, whatever is opened meanwhile. */
    @Test
    fun aMessageForTheMainChatWaitsForIt() = runBlocking {
        val fake = Fake()
        fake.add(1, 100, "Side")
        val gate = CompletableDeferred<Unit>()
        val slow = object : ChatBackend by fake {
            override suspend fun main(): Conversation? { gate.await(); return fake.main() }
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(slow, scope)
        chats.openMain(); settle()
        assertTrue(chats.sendVoice(byteArrayOf(1))); settle()
        assertEquals(1, chats.queuedHere.size)
        assertEquals(0, fake.recordings.size)
        chats.open(1); settle()
        assertTrue(chats.queuedHere.isEmpty())
        chats.openMain(); settle()
        assertEquals(1, chats.queuedHere.size)
        gate.complete(Unit); settle()
        assertEquals(listOf("How did I sleep?"), fake.convos.getValue(99).exchanges.map { it.message })
        assertEquals(listOf("Side"), fake.convos.getValue(1).exchanges.map { it.message })
        chats.reset(); scope.coroutineContext[Job]!!.cancel()
    }

    /** Messages sent to a new chat all go to the one the first of them makes. */
    @Test
    fun aNewChatsMessagesStayTogether() = test { fake, chats ->
        fake.gate = CompletableDeferred()
        // A server from before it doesn't name its turns.
        fake.stream = listOf(TurnEvent.Round(1))
        chats.send("Plan a trip"); settle()
        chats.send("To Lisbon"); settle()
        chats.send("In May"); settle()
        fake.gate!!.complete(Unit); settle()
        assertEquals(listOf(1L), fake.convos.keys.toList())
        assertEquals(listOf("Plan a trip", joined("To Lisbon", "In May")), chats.exchanges.map { it.message })
    }

    /** One that fails holds the rest back until it is tried again or dropped; a recording that can't be written out says so in turn. */
    @Test
    fun aFailureHoldsTheQueue() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.deaf = ServerError(502, "transcription_error", "no")
        chats.send("One"); settle()
        chats.sendVoice(byteArrayOf(1)); settle()
        chats.send("Two"); settle()
        // Nothing to stop Nuo for.
        assertEquals(emptyList<Long>(), fake.madeWay)
        fake.gate!!.complete(Unit); settle()
        assertTrue(chats.pending!!.error!!.contains("couldn't write that out"))
        assertEquals(listOf("Two"), chats.queuedHere.map { it.message })
        fake.deaf = null
        chats.retry(); settle()
        assertEquals(listOf("Hi", "One", "How did I sleep?", "Two"), chats.exchanges.map { it.message })
    }

    /** A queued message that fails after its chat was left waits there, holding up neither the other chat's nor being lost to them. */
    @Test
    fun aFailureInAnotherChatStaysThere() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        chats.send("Two")
        chats.send("Three")
        chats.open(3); settle()
        chats.send("Four"); settle()
        fake.onChat = { if (it.exchange.message.startsWith("Two")) throw ServerError(502, "llm_error", "no") else it }
        fake.gate!!.complete(Unit); settle()
        assertEquals(listOf("Ho", "Four"), chats.exchanges.map { it.message })
        chats.send("Five"); settle()
        assertEquals(listOf("Ho", "Four", "Five"), chats.exchanges.map { it.message })
        assertNull(chats.pendingHere)
        assertEquals(joined("Two", "Three"), chats.failedElsewhere!!.message)
        chats.openFailed(); settle()
        assertEquals(2L, chats.openId)
        assertEquals(joined("Two", "Three"), chats.pendingHere!!.message)
        assertNull(chats.failedElsewhere)
        fake.onChat = { it }
        fake.store = true
        chats.retry(); settle()
        assertEquals(joined("Two", "Three"), chats.exchanges.last().message)
        assertNull(chats.pendingHere)
        assertTrue(chats.queue.isEmpty())
    }

    /** One that failed is on screen: the next waits behind it rather than taking its place. */
    @Test
    fun aMessageAfterAFailedOneWaits() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.store = false
        fake.onChat = { throw ServerError(502, "llm_error", "no") }
        chats.send("One"); settle()
        chats.send("Two"); settle()
        assertEquals("One", chats.pendingHere!!.message)
        assertEquals(listOf("Two"), chats.queuedHere.map { it.message })
        fake.store = true
        fake.onChat = { it }
        chats.discard(); settle()
        assertEquals("One", chats.draft)
        assertEquals(listOf("Hi", "Two"), chats.exchanges.map { it.message })
    }

    /** A recording that failed isn't thrown away by looking at another chat. */
    @Test
    fun aFailedRecordingWaitsInItsChat() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.deaf = ServerError(502, "transcription_error", "no")
        chats.sendVoice(byteArrayOf(1)); settle()
        chats.open(3); settle()
        assertNull(chats.pendingHere)
        chats.open(2); settle()
        assertTrue(chats.pendingHere!!.audio != null)
        fake.deaf = null
        chats.retry(); settle()
        assertEquals(listOf("Hi", "How did I sleep?"), chats.exchanges.map { it.message })
    }

    /** The connection dropping as a queued recording is written out: it stays in line and goes once the server answers. */
    @Test
    fun aQueuedRecordingOutlivesALostConnection() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        fake.deaf = Unreachable(java.net.ConnectException("refused"))
        chats.send("One"); settle()
        chats.sendVoice(byteArrayOf(1)); settle()
        assertEquals(1, fake.recordings.size)
        assertNull(chats.queue.single().problem)
        fake.gate!!.complete(Unit); settle()
        assertEquals(1, chats.queue.size)
        fake.deaf = null
        chats.refreshList(); settle()
        assertEquals(listOf("Hi", "One", "How did I sleep?"), chats.exchanges.map { it.message })
    }

    /** Everything waiting for a chat goes at the first opportunity, as one message, a recording's words in their place; another chat's stay apart. */
    @Test
    fun whatWaitsGoesTogether() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        val photo = Attachment("a.png", "image/png", byteArrayOf(1))
        chats.send("One"); settle()
        chats.send("Two")
        fake.ears = CompletableDeferred()
        chats.sendVoice(byteArrayOf(1))
        chats.attach(listOf(photo))
        chats.send("Four"); settle()
        chats.open(3); settle()
        chats.send("Elsewhere"); settle()
        // Nuo is done before the recording has its words: they are waited for.
        fake.gate!!.complete(Unit); settle()
        assertEquals(1, fake.chats)
        fake.ears!!.complete(Unit); settle()
        assertEquals(listOf("Hi", "One", joined("Two", "How did I sleep?", "Four", spoken = "How did I sleep?")), fake.convos.getValue(2).exchanges.map { it.message })
        assertEquals(listOf(photo), fake.sent[1])
        assertEquals(listOf(false, true, false), fake.dictated)
        assertEquals(listOf("Ho", "Elsewhere"), chats.exchanges.map { it.message })
        assertTrue(chats.queue.isEmpty())
    }

    /** Messages that went together come apart as they were said, and are plain text to edit. */
    @Test
    fun messagesTogetherKeepTheirBoxes() {
        val three = listOf(Bubbles.Bubble("One\n\nwith a gap", true), Bubbles.Bubble("Two", false), Bubbles.Bubble("Three", true))
        val text = Bubbles.join(three)
        assertEquals(three, Bubbles.split(text, dictated = true))
        assertEquals("One\n\nwith a gap\n\nTwo\n\nThree", Bubbles.plain(text))
        assertEquals(listOf(Bubbles.Bubble("Alone", true)), Bubbles.split("Alone", dictated = true))
        assertEquals("Alone", Bubbles.join(listOf(Bubbles.Bubble("Alone", true))))
    }

    /** Several that failed together come back to the box as plain text. */
    @Test
    fun messagesTogetherComeBackAsText() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        chats.send("Two"); chats.send("Three"); settle()
        fake.onChat = { if (it.exchange.message != "One") throw ServerError(502, "llm_error", "no") else it }
        fake.gate!!.complete(Unit); settle()
        chats.discard()
        assertEquals("Two\n\nThree", chats.draft)
    }

    /** Another chat's stuck messages don't stop an answer to Nuo's question here. */
    @Test
    fun aChoiceGoesWhileAnotherChatIsStuck() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.store = false
        fake.onChat = { throw ServerError(502, "llm_error", "no") }
        chats.send("One"); settle()
        chats.send("Two"); settle()
        fake.store = true
        fake.onChat = { it }
        chats.open(3); settle()
        assertTrue(chats.sendChoice("Yes")); settle()
        assertEquals(listOf("Ho", "Yes"), chats.exchanges.map { it.message })
        assertEquals(listOf("Two"), chats.queue.map { it.message })
    }

    /** A recording that can't reach the server holds up nothing written before it. */
    @Test
    fun aTypedMessageDoesntWaitForAStuckRecording() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        fake.ears = CompletableDeferred()
        fake.deaf = Unreachable(java.net.ConnectException("refused"))
        chats.send("One"); settle()
        chats.send("Two")
        chats.sendVoice(byteArrayOf(1)); settle()
        fake.gate!!.complete(Unit); settle()
        assertEquals(1, fake.chats)
        fake.ears!!.complete(Unit); settle()
        assertEquals(listOf("Hi", "One", "Two"), chats.exchanges.map { it.message })
        assertEquals(1, chats.queue.size)
    }

    /** Tried again after failing, a message can still be stopped for the next. */
    @Test
    fun aRetriedMessageMakesWayToo() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        fake.onChat = { throw ServerError(502, "llm_error", "no") }
        chats.send("One"); settle()
        chats.send("Two"); settle()
        chats.open(3); settle()
        fake.gate!!.complete(Unit); settle()
        chats.open(2); settle()
        chats.unqueue(chats.queue.single().id)
        fake.gate = CompletableDeferred()
        fake.onChat = { it }
        chats.retry(); settle()
        chats.send("Three"); settle()
        assertEquals(2, fake.madeWay.size)
        fake.gate!!.complete(Unit); settle()
    }

    /** What was meant for a chat deleted elsewhere goes back to the box. */
    @Test
    fun aDeletedChatGivesItsMessagesBack() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        fake.store = false
        fake.onChat = { throw ServerError(404, "conversation_not_found", null) }
        chats.send("One"); settle()
        chats.send("Two")
        chats.open(3); settle()
        fake.convos.remove(2)
        fake.gate!!.complete(Unit); settle()
        chats.openFailed(); settle()
        assertEquals("One\n\nTwo", chats.draft)
        assertNull(chats.failedElsewhere)
        assertTrue(chats.queue.isEmpty())
    }

    /** More than one message may carry goes in the next. */
    @Test
    fun whatDoesntFitTogetherGoesNext() = test { fake, chats ->
        chats.openMain(); settle()
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        for (n in 0..1) {
            chats.attach(List(6) { Attachment("$n$it.csv", "text/csv", byteArrayOf(n.toByte(), it.toByte())) })
            chats.send("Files $n")
        }
        fake.gate!!.complete(Unit); settle()
        assertEquals(listOf("One", "Files 0", "Files 1"), chats.exchanges.map { it.message })
        assertEquals(listOf(0, 6, 6), fake.sent.map { it.size })
    }

    /** Without a connection, a recording isn't uploaded again and again: once each time the server answers, and three times in all. */
    @Test
    fun aQueuedRecordingIsntTriedForEver() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        fake.deaf = Unreachable(java.net.ConnectException("refused"))
        chats.send("One"); settle()
        chats.sendVoice(byteArrayOf(1)); settle()
        repeat(5) { chats.send("More $it"); settle() }
        assertEquals(1, fake.recordings.size)
        repeat(4) { chats.refreshList(); settle() }
        assertEquals(3, fake.recordings.size)
        assertTrue(chats.queue.first().problem != null)
    }

    /** Leaving a chat where one failed and another waits behind it: both stay, in order. */
    @Test
    fun whatWaitsBehindAFailureDoesntGoWithoutIt() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        fake.add(3, 0, "Ho")
        chats.open(2); settle()
        fake.store = false
        fake.onChat = { throw ServerError(502, "llm_error", "no") }
        chats.send("One"); settle()
        chats.send("Two"); settle()
        fake.store = true
        fake.onChat = { it }
        chats.open(3); settle()
        assertEquals("", chats.draft)
        assertEquals(1, fake.convos.getValue(2).exchanges.size)
        chats.openFailed(); settle()
        chats.retry(); settle()
        assertEquals(listOf("Hi", joined("One", "Two")), chats.exchanges.map { it.message })
    }

    /** A message for a main chat not known yet doesn't hold up another chat's. */
    @Test
    fun theUnknownMainChatHoldsUpNoOther() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        val slow = CompletableDeferred<Unit>()
        // Its own scope, ended with the test: it would wait for it otherwise.
        val own = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val waiting = Chats(object : ChatBackend by fake {
            override suspend fun main(): Conversation? { slow.await(); return null }
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
                fake.chatStream(conversationId, message, attachments, dictated, onEvent)
        }, own)
        waiting.openMain(); settle()
        waiting.send("Early")
        waiting.open(2); settle()
        waiting.send("Hello"); settle()
        assertEquals(listOf("Hi", "Hello"), waiting.exchanges.map { it.message })
        assertEquals(listOf("Early"), waiting.queue.map { it.message })
        waiting.reset()
        own.coroutineContext[Job]!!.cancel()
    }

    /** The request to stop failed and its message was taken back: the next one still asks. */
    @Test
    fun theNextAsksEvenIfTheFirstCouldnt() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        fake.askFails = Unreachable(java.net.ConnectException("refused"))
        chats.send("One"); settle()
        chats.send("Two"); chats.send("Three"); settle()
        fake.askFails = null
        chats.unqueue(chats.queue.first().id); settle()
        assertEquals(2, fake.madeWay.size)
        assertTrue(chats.queue.single().going)
    }

    /** Taken back, a message is in the box even if what is there already says the same. */
    @Test
    fun aShortMessageTakenBackIsntSwallowed() = test { fake, chats ->
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        chats.send("no")
        chats.draft = "Do it now"
        chats.unqueue(chats.queue.single().id)
        assertEquals("no\n\nDo it now", chats.draft)
    }

    /** While a message waits, Nuo is asked again: the server forgets it otherwise. */
    @Test
    fun nuoIsAskedAgainWhileAMessageWaits() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.stream = listOf(TurnEvent.Round(1, turn = 7))
        fake.gate = CompletableDeferred()
        chats.send("One"); settle()
        chats.send("Two"); settle()
        delay(5_200)
        assertEquals(listOf(7L, 7L), fake.turnsAsked)
        chats.unqueue(chats.queue.single().id); settle()
        delay(5_200)
        assertEquals(2, fake.turnsAsked.size)
    }

    @Test
    fun anAnswerIsShownOnce() = test { fake, chats ->
        fake.add(2, 0, "Hi")
        chats.open(2); settle()
        fake.gate = CompletableDeferred()
        chats.send("How much?"); settle()
        // Away and back while it's answered: the stored turn and the reply are the same exchange.
        chats.newChat()
        chats.open(2)
        fake.gate!!.complete(Unit)
        settle()
        assertEquals(listOf("Hi", "How much?"), chats.exchanges.map { it.message })
        assertNull(chats.pending)
    }

    @Test
    fun aFetchThatLeftBeforeTheAnswerKeepsIt() {
        val landed = listOf(ex(1, "Hi"), ex(2, "How much?"))
        assertEquals(listOf(1L, 2L), Chats.merge(listOf(ex(1, "Hi")), landed).map { it.turnId })
        assertEquals(listOf(1L, 2L), Chats.merge(landed, landed).map { it.turnId })
    }

    @Test
    fun aFailedMessageGoesBackToTheTypingBox() = test { fake, chats ->
        fake.onChat = { throw ServerError(503, "agent_unavailable", null) }
        chats.draft = "half typed"
        chats.send("First"); settle()
        assertTrue(chats.pendingHere!!.needsSetup)
        chats.discard()
        assertEquals("First\n\nhalf typed", chats.draft)
    }

    @Test
    fun anAnswerIsShownAsItIsWrittenThenReplacedByTheRecord() = test { fake, chats ->
        fake.stream = listOf(
            TurnEvent.Round(1),
            TurnEvent.Text(1, "Let me check. "),
            TurnEvent.ToolStart(1, "c1", "run_python", null),
            TurnEvent.ToolEnd("c1", true, null, "42"),
            TurnEvent.Round(2),
            TurnEvent.Text(2, "It's "),
            TurnEvent.Text(2, "42."),
        )
        fake.gate = CompletableDeferred()
        chats.send("How much?"); settle()
        val live = chats.liveHere!!
        assertEquals(listOf("Let me check. ", "It's 42."), live.rounds.map { it.text })
        assertTrue(live.rounds[0].tools.single().done)
        val working = com.alayshoo.nuo.ui.chat.turns(chats.exchanges, chats.pendingHere, live).last() as com.alayshoo.nuo.ui.chat.Turn.Nuo
        assertEquals("It's 42.", working.answer)
        assertEquals(listOf("Thought", "Python"), working.steps.map { it.label })
        assertEquals("Answering", working.activity)

        fake.gate!!.complete(Unit); settle()
        assertNull(chats.live)
        assertNull(chats.pending)
        assertEquals("Answer to How much?", chats.exchanges.single().reply)
    }

    @Test
    fun aToolStillRunningSaysSo() {
        val live = Live(1).with(TurnEvent.Round(1)).with(TurnEvent.ToolStart(1, "c1", "run_python", null))
        val nuo = com.alayshoo.nuo.ui.chat.turns(emptyList(), Pending(1, null, "Hi"), live).last() as com.alayshoo.nuo.ui.chat.Turn.Nuo
        assertEquals("Running Python", nuo.activity)
        assertNull(nuo.answer)
    }

    @Test
    fun aMessageKeepsItsRowsWhenItsAnswerLands() = test { fake, chats ->
        fake.gate = CompletableDeferred()
        chats.send("How much?"); settle()
        val before = com.alayshoo.nuo.ui.chat.turns(chats.exchanges, chats.pendingHere, chats.liveHere, chats.landed).map { it.key }
        fake.gate!!.complete(Unit); settle()
        val after = com.alayshoo.nuo.ui.chat.turns(chats.exchanges, chats.pendingHere, chats.liveHere, chats.landed).map { it.key }
        assertEquals(before, after)
    }

    @Test
    fun anAnswerSaysItsModelAndWhatTheChatHasCost() {
        val e1 = ex(1, "Hi").copy(costUsd = 0.0021, model = "anthropic/claude-haiku-5.5")
        val e2 = ex(2, "And?").copy(costUsd = 0.013, model = "anthropic/claude-haiku-5.5")
        val nuo = com.alayshoo.nuo.ui.chat.turns(listOf(e1, e2), null, modelName = { "Claude Haiku 5.5" })
            .filterIsInstance<com.alayshoo.nuo.ui.chat.Turn.Nuo>()
        assertEquals(com.alayshoo.nuo.ui.chat.AnswerDetails("Claude Haiku 5.5", "\$0.0021", "\$0.0021"), nuo[0].details)
        assertEquals(com.alayshoo.nuo.ui.chat.AnswerDetails("Claude Haiku 5.5", "\$0.013", "\$0.015"), nuo[1].details)
        assertEquals("\$1.25", com.alayshoo.nuo.ui.chat.usd(1.249))
        assertNull(com.alayshoo.nuo.ui.chat.turns(listOf(ex(3, "x")), null).filterIsInstance<com.alayshoo.nuo.ui.chat.Turn.Nuo>().single().details)
    }

    @Test
    fun reasoningShowsAsAStepAndSaysItIsThinking() {
        val thinking = Live(1).with(TurnEvent.Round(1)).with(TurnEvent.Reasoning(1, "Sum the "))
            .with(TurnEvent.Reasoning(1, "rows."))
        val nuo = com.alayshoo.nuo.ui.chat.turns(emptyList(), Pending(1, null, "Hi"), thinking).last() as com.alayshoo.nuo.ui.chat.Turn.Nuo
        assertEquals("Thinking", nuo.activity)
        assertEquals(listOf("Reasoning" to "Sum the rows."), nuo.steps.map { it.label to it.detail })
        assertNull(nuo.answer)
        val answering = thinking.with(TurnEvent.Text(1, "It's 4."))
        val next = com.alayshoo.nuo.ui.chat.turns(emptyList(), Pending(1, null, "Hi"), answering).last() as com.alayshoo.nuo.ui.chat.Turn.Nuo
        assertEquals("Answering", next.activity)
        assertEquals("It's 4.", next.answer)
        assertEquals(listOf("Reasoning"), next.steps.map { it.label })
    }

    @Test fun listsAndCancelsChecks() = test { fake, chats ->
        fake.waiting = mutableListOf(Check(1, 99, "Look at AAPL", "2026-12-24 09:00", null, 5, 1), Check(2, 99, "Weekly spend", "2026-12-28 08:30", "weekly", 9, 1))
        chats.refreshChecks(); settle()
        assertEquals(listOf(1L, 2L), (chats.checks as ChecksState.Loaded).checks.map { it.id })
        assertEquals(true, chats.checksSupported)
        assertTrue(chats.cancelCheck(1).isSuccess)
        assertEquals(listOf(2L), (chats.checks as ChecksState.Loaded).checks.map { it.id })
        // Already gone on the server (it ran, or Nuo cancelled it): gone here too, not an error.
        fake.waiting!!.clear()
        assertTrue(chats.cancelCheck(2).isSuccess)
        assertEquals(emptyList<Check>(), (chats.checks as ChecksState.Loaded).checks)
    }

    @Test fun aServerFromBeforeChecksHasNone() = test { fake, chats ->
        fake.waiting = null
        chats.refreshChecks(); settle()
        assertEquals(false, chats.checksSupported)
        assertEquals(emptyList<Check>(), (chats.checks as ChecksState.Loaded).checks)
    }

    @Test fun theMainChatIsUnreadUntilOpened() = test { fake, chats ->
        fake.add(1, 5, "Hi")
        val main = fake.main()!!.id
        fake.unread[main] = 1
        chats.open(1); settle()
        chats.refreshList(); settle()
        assertTrue(chats.mainUnread)
        chats.openMain(); settle()
        assertFalse(chats.mainUnread)
        assertEquals(listOf(main), fake.read)
        // Read up to the last turn shown: one a check writes after it stays unread on the server.
        assertEquals(listOf(fake.convos.getValue(main).exchanges.lastOrNull()?.turnId), fake.readThrough)
    }

    /** Sent while its chat was still opening, from another one: coming back doesn't take an old "ok" for this one. */
    @Test
    fun anOldMessageLikeOneSentBeforeItsChatOpenedIsNotTakenForIt() = runBlocking {
        val fake = Fake()
        fake.add(1, 100, "ok")
        fake.add(2, 200, "Hello")
        fake.convos[1] = fake.convos.getValue(1).let { c -> c.copy(exchanges = c.exchanges.map { it.copy(startedAt = System.currentTimeMillis() - 24 * 3_600_000L) }) }
        val slow = CompletableDeferred<Unit>()
        val backend = object : ChatBackend by fake {
            var asked = 0
            // The first look at chat 1 never comes back.
            override suspend fun conversation(id: Long): Conversation { if (id == 1L && asked++ == 0) slow.await(); return fake.conversation(id) }
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
                fake.chatStream(conversationId, message, attachments, dictated, onEvent)
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(backend, scope)
        try {
            fake.gate = CompletableDeferred()
            chats.open(1); settle()
            assertTrue(chats.send("ok"))
            chats.open(2); settle()
            assertEquals("it goes once another chat is open", 1, fake.chats)
            chats.open(1); settle()
            assertEquals("ok", chats.pendingHere?.message)
            assertTrue(chats.answering)
            fake.gate!!.complete(Unit); settle()
            assertNull(chats.pendingHere)
            assertEquals(listOf("ok", "ok"), chats.exchanges.map { it.message })
        } finally {
            chats.reset()
            scope.coroutineContext[Job]!!.cancel()
        }
    }

    /** An empty chat has no old message to mistake for this one, however far apart the clocks are. */
    @Test
    fun theFirstMessageOfAnEmptyChatIsFoundWithAPhoneWellAhead() = runBlocking {
        val fake = Fake()
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val chats = Chats(fake, scope)
        try {
            chats.openMain(); settle()
            val main = fake.mainId!!
            fake.onChat = {
                val c = fake.convos.getValue(main)
                fake.convos[main] = c.copy(exchanges = c.exchanges.map { it.copy(startedAt = System.currentTimeMillis() - 15 * 60_000L) })
                throw Unreachable(java.net.SocketException("Connection reset"))
            }
            assertTrue(chats.send("Hello")); settle()
            assertTrue(chats.pendingHere!!.lost)
            chats.retry(); settle()
            assertNull(chats.pendingHere)
            assertEquals(listOf("Hello"), chats.exchanges.map { it.message })
            assertEquals(1, fake.chats)
        } finally {
            chats.reset()
            scope.coroutineContext[Job]!!.cancel()
        }
    }
}
