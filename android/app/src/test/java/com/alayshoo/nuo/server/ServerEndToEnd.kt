package com.alayshoo.nuo.server

import com.alayshoo.nuo.ui.theme.Series
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import com.alayshoo.nuo.ui.parcels.tracking
import com.alayshoo.nuo.ui.parcels.untracked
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
        assertEquals("high", api.updateSettings(mapOf("chat_reasoning" to "high")).chatReasoning)
        // A new chat model starts at its own default level.
        assertEquals(null, api.updateSettings(mapOf("chat_model" to "anthropic/claude-other")).chatReasoning)

        computerPairedAndRemoved(api)

        // Memories: written, edited, deleted and brought back, every state kept.
        val m = api.createMemory("Pays rent on the 1st.", "Rent day", pinned = false)
        val edited = api.editMemory(m.id, "Pays rent on the 2nd.", "Rent day", pinned = true)
        assertTrue(edited.pinned)
        // Letting computers have it is no change to what it says: no version of its own.
        assertTrue(api.editMemory(m.id, edited.text, edited.summary, pinned = true, computers = true).computers)
        api.deleteMemory(m.id)
        assertTrue(api.memories().none { it.id == m.id })
        assertTrue(api.memories(deleted = true).any { it.id == m.id })
        val history = api.memory(m.id)
        assertEquals(3, history.versions.size)
        val back = api.restoreMemory(m.id, history.versions[0].id)
        assertEquals("Pays rent on the 1st.", back.text)
        assertEquals(null, back.deletedAt)
        val bad = try { api.createMemory("x", "two\nlines", pinned = false); null } catch (e: ServerError) { e.code }
        assertEquals("invalid_memory", bad)
        val none = try { api.proposal(999); null } catch (e: ServerError) { e.code }
        assertEquals("proposal_not_found", none)

        val goal = api.createGoal("Winter jacket", BigDecimal("240"), "EUR", Series.Saffron)
        assertEquals(BigDecimal("240"), goal.target)
        assertEquals("EUR", goal.currency)
        val changed = api.updateGoal(goal.id, name = "Warm jacket", target = BigDecimal("250"))
        assertEquals("Warm jacket", changed.name)
        assertEquals(0, BigDecimal("250").compareTo(changed.target))
        assertEquals(0, changed.saved.signum())
        // The main currency is a setting; it starts as EUR.
        assertEquals("EUR", api.settings().currency)

        val ledger = api.ledger()
        assertTrue(ledger.goals.any { it.name == "Warm jacket" && it.series == Series.Saffron && it.currency == "EUR" })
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
            // A spending transaction moves to another spending category, then back; an income one is refused.
            val spent = ledger.transactions.first { it.kind == com.alayshoo.nuo.finance.TxKind.Expense }
            val other = ledger.categories.first { it.kind == com.alayshoo.nuo.finance.FlowKind.Expense && it.id != spent.categoryId }
            assertEquals(other.id, api.saveTransaction(spent.copy(categoryId = other.id)).categoryId)
            assertEquals(other.id, api.ledger().transactions.single { it.id == spent.id }.categoryId)
            assertEquals(null, api.saveTransaction(spent.copy(categoryId = null)).categoryId)
            assertEquals(spent, api.saveTransaction(spent))
            ledger.categories.firstOrNull { it.kind == com.alayshoo.nuo.finance.FlowKind.Income }?.let { income ->
                val wrong = try { api.saveTransaction(spent.copy(categoryId = income.id)); null } catch (e: ServerError) { e.code }
                assertEquals("invalid_holding", wrong)
            }
        }
        val noTx = try { api.saveTransaction(com.alayshoo.nuo.finance.Transaction(999_999, 1, java.time.LocalDate.of(2026, 1, 1), BigDecimal.ONE, "Gone", com.alayshoo.nuo.finance.TxKind.Income)); null } catch (e: ServerError) { e.code }
        assertEquals("holding_not_found", noTx)
        // Holdings, as the app edits them: a class, an institution, a product and its snapshots.
        val cls = api.saveAssetClass(com.alayshoo.nuo.finance.AssetClass(0, "E2E cash", Series.Teal, false))
        val bank = api.saveInstitution(com.alayshoo.nuo.finance.Institution(0, "E2E bank", com.alayshoo.nuo.finance.InstitutionType.Bank))
        val acct = api.saveProduct(com.alayshoo.nuo.finance.Product(0, bank.id, cls.id, "E2E account"))
        val snap = api.saveSnapshot(com.alayshoo.nuo.finance.Snapshot(acct.id, java.time.LocalDate.of(2026, 11, 30), BigDecimal("1250.50"), note = "Statement"))
        // A transaction made by hand, edited in every field, then deleted.
        val lunch = api.saveTransaction(
            com.alayshoo.nuo.finance.Transaction(0, acct.id, java.time.LocalDate.of(2026, 11, 28), BigDecimal("-12.40"), "Lunch", com.alayshoo.nuo.finance.TxKind.Expense),
        )
        assertTrue(lunch.id > 0)
        val refund = lunch.copy(date = java.time.LocalDate.of(2026, 11, 29), amount = BigDecimal("12.40"), description = "Refund", kind = com.alayshoo.nuo.finance.TxKind.Income, counterparty = "Café")
        assertEquals(refund, api.saveTransaction(refund).copy(amount = BigDecimal("12.40")))
        assertEquals("Refund", api.ledger().transactions.single { it.id == lunch.id }.description)
        api.deleteHolding("transactions", lunch.id)
        assertTrue(api.ledger().transactions.none { it.id == lunch.id })
        assertEquals(BigDecimal("1250.5"), snap.value)
        assertEquals("Statement", snap.note)
        // The account feeds the goal: saved follows the source, and promising more than it holds is refused.
        val fed = api.setGoalSource(goal.id, acct.id, BigDecimal("200"))
        assertEquals(0, BigDecimal("200").compareTo(fed.saved))
        assertEquals(acct.id, fed.sources.single().productId)
        val refused = try { api.setGoalSource(goal.id, acct.id, BigDecimal("2000")); null } catch (e: ServerError) { e.code }
        assertEquals("invalid_goal", refused)
        // When the account later holds less than it was promised for, the goal is flagged.
        api.setGoalSource(goal.id, acct.id, BigDecimal("1000"))
        api.saveSnapshot(snap.copy(value = BigDecimal("250.50")))
        assertTrue(api.ledger().goals.single { it.id == goal.id }.sources.single().overCommitted)
        val c = api.ledger().commitments.single { it.productId == acct.id }
        assertEquals(0, BigDecimal("749.5").compareTo(c.overBy))
        assertEquals(0, api.removeGoalSource(goal.id, acct.id).sources.size)
        api.deleteGoal(goal.id)
        assertTrue(api.ledger().goals.none { it.id == goal.id })
        val moved = api.saveSnapshot(snap.copy(value = BigDecimal("1300"), quantity = BigDecimal("2")))
        assertEquals(snap.id, moved.id)
        assertEquals(BigDecimal("2"), moved.quantity)
        // Units float with the price: 1300 for 2 units is 650 each.
        val shares = api.createGoal("Shares", BigDecimal("1000"), "EUR", Series.Jade)
        val inUnits = api.setGoalSource(shares.id, acct.id, BigDecimal.ZERO, units = BigDecimal("1.5"))
        assertEquals(0, BigDecimal("1.5").compareTo(inUnits.sources.single().units))
        assertEquals(0, BigDecimal("975").compareTo(inUnits.saved))
        api.deleteGoal(shares.id)
        assertEquals(null, api.saveSnapshot(moved.copy(quantity = null)).quantity)
        val renamed = api.saveInstitution(bank.copy(name = "E2E bank renamed", notes = "Salary"))
        assertEquals("Salary", renamed.notes)
        assertEquals(true, api.saveProduct(acct.copy(archived = true)).archived)
        val taken = try { api.saveSnapshot(snap.copy(id = 0)); null } catch (e: ServerError) { e.code }
        assertEquals("holding_conflict", taken)
        val held = try { api.deleteHolding("institutions", bank.id); null } catch (e: ServerError) { e.code }
        assertEquals("holding_conflict", held)
        val read = api.ledger()
        assertEquals(BigDecimal("1300"), read.snapshots.single { it.id == snap.id }.value)
        assertEquals("E2E bank renamed", read.institutions.single { it.id == bank.id }.name)
        api.deleteHolding("products", acct.id)
        assertTrue(api.ledger().snapshots.none { it.id == snap.id })
        api.deleteHolding("institutions", bank.id)
        api.deleteHolding("asset_classes", cls.id)

        // Categories: a top-level one and a sub-category in its colour; a new colour reaches both.
        val top = api.saveCategory(com.alayshoo.nuo.finance.Category(0, "E2E food", com.alayshoo.nuo.finance.FlowKind.Expense, Series.Saffron))
        val sub = api.saveCategory(com.alayshoo.nuo.finance.Category(0, "E2E groceries", com.alayshoo.nuo.finance.FlowKind.Expense, Series.Teal, parentId = top.id))
        assertEquals(Series.Saffron, sub.series)
        api.saveCategory(top.copy(name = "E2E food and drink", series = Series.Coral))
        val cats = api.ledger().categories
        assertEquals("E2E food and drink", cats.single { it.id == top.id }.name)
        assertEquals(Series.Coral, cats.single { it.id == sub.id }.series)
        assertEquals("E2E fresh", api.saveCategory(sub.copy(name = "E2E fresh")).name)
        val parent = try { api.deleteHolding("categories", top.id); null } catch (e: ServerError) { e.code }
        assertEquals("holding_conflict", parent)
        api.deleteHolding("categories", sub.id)
        api.deleteHolding("categories", top.id)
        assertTrue(api.ledger().categories.none { it.id == top.id || it.id == sub.id })
        val gone = try { api.deleteHolding("snapshots", snap.id); null } catch (e: ServerError) { e.code }
        assertEquals("holding_not_found", gone)

        val day = java.time.LocalDate.of(2027, 3, 1)
        calendar(api, day)
        notesOnTwoDevices(api)
        calendarKeptOnThePhone(api, day)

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

    /** The calendar, as the app uses it: the phone's time zone, a calendar, a weekly event moved and ticked, an import. Apart from the test above, which is as long as one method can be. */
    private suspend fun calendar(api: ServerApi, day: java.time.LocalDate) {
        assertEquals("Europe/Lisbon", api.updateSettings(mapOf("time_zone" to "Europe/Lisbon")).timeZone)
        val work = api.createCalendar("E2E work", "teal")
        val standup = com.alayshoo.nuo.ui.calendar.CalEvent(
            0, "Stand-up", day.atTime(9, 30), day.atTime(9, 45), calendar = work.id, tint = com.alayshoo.nuo.ui.calendar.EventTint.Teal,
            repeat = com.alayshoo.nuo.ui.calendar.Repeat.Weekly, reminders = listOf(10),
        )
        val id = api.createEvent(CalendarJson.eventJson(standup, work.tint))
        val backend = object : ServerCalendarBackend() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = block(api) }
        val weeks = backend.occurrences(day, day.plusDays(20)) { if (it == work.id) work.tint else null }
        assertEquals(3, weeks.size)
        assertTrue(weeks.all { it.eventId == id && it.event.repeat == com.alayshoo.nuo.ui.calendar.Repeat.Weekly && it.event.reminders == listOf(10) })
        assertEquals(day.atTime(9, 30), weeks[1].firstStart)
        // The second week moved half an hour later moves the series from its first start.
        val second = weeks[1].event
        val later = second.copy(start = second.start.plusMinutes(30), end = second.end.plusMinutes(30))
        backend.changeEvent(id, second.copy(start = day.atTime(9, 30), end = day.atTime(9, 45)), later.copy(start = day.atTime(10, 0), end = day.atTime(10, 15)), work.tint, moved = true)
        assertEquals(day.atTime(10, 0), backend.occurrences(day, day) { work.tint }.single().event.start)
        // Only the changed field goes: the patch for a tick is just done, and of a weekly task, which week.
        assertEquals(setOf("done"), CalendarJson.patch(later, later.copy(done = true), work.tint).keys)
        val bins = api.createEvent(CalendarJson.eventJson(standup.copy(title = "Bins", start = day.atTime(20, 0), end = day.atTime(20, 0), task = true), work.tint))
        suspend fun binDays() = backend.occurrences(day, day.plusDays(20)) { work.tint }.filter { it.eventId == bins }.map { it.event }
        val week = binDays()[1]
        backend.changeEvent(bins, week, week.copy(done = true), work.tint, moved = false)
        assertEquals(listOf(false, true, false), binDays().map { it.done })
        val ics = "BEGIN:VCALENDAR\r\nX-WR-CALNAME:E2E club\r\nBEGIN:VEVENT\r\nUID:e2e-1\r\nDTSTART:20270305T180000Z\r\nDTEND:20270305T190000Z\r\nSUMMARY:Climbing\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        val club = api.importCalendar(ics, null, "", "sage")
        assertEquals("E2E club", club.name)
        assertEquals(1, club.count)
        assertEquals("Climbing", backend.occurrences(day.plusDays(4), day.plusDays(4)) { null }.single().event.title)
        // Merged into another, its events are there and it's gone; asked for again, there's nothing to merge.
        val spare = api.importCalendar(ics, null, "E2E spare", "sky")
        val had = api.calendars().single { it.id == work.id }.count
        val into = api.mergeCalendar(spare.id, work.id)
        assertEquals(work.id to had + 1, into.id to into.count)
        assertTrue(api.calendars().none { it.id == spare.id })
        assertEquals("calendar_not_found", try { api.mergeCalendar(spare.id, work.id); null } catch (e: ServerError) { e.code })
        assertTrue(api.changeCalendar(club.id, hidden = true).hidden)
        api.deleteCalendar(club.id)
        // A country's holidays come at once, in their own colour, from the server's own table.
        val portugal = api.holidayCountries().first { it.code == "PT" }
        val holidays = api.subscribeCalendar(com.alayshoo.nuo.ui.calendar.HolidayScheme + portugal.code, portugal.calendar, "holiday")
        assertEquals("PT", holidays.holidaysOf)
        val freedom = java.time.LocalDate.of(2027, 4, 25)
        val on = backend.occurrences(freedom, freedom) { if (it == holidays.id) holidays.tint else null }.single { it.event.calendar == holidays.id }.event
        assertTrue(on.holiday && on.allDay && on.title == "Freedom Day")
        api.deleteCalendar(holidays.id)
        api.deleteEvent(id)
        api.deleteCalendar(work.id)
        assertTrue(api.calendars().none { it.id == work.id || it.id == club.id })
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
        val kept = java.nio.file.Files.createTempDirectory("long").toFile()
        val session = Session(store, JvmArgon2, scope, docsDir = kept)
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

        // A doc written on the computer is there to read, and kept only sealed.
        val picture = ByteArray(200_000) { (it * 7).toByte() }
        val api = ServerApi(url, store.read().token)
        api.putNoteFile(sha256(picture), picture)
        api.createDoc(Doc(Doc.newKey(), "Phone reads this", "Work", "Written at the desk ![](a.png)", listOf(NoteFile("a.png", sha256(picture)))).let { n ->
            kotlinx.serialization.json.buildJsonObject {
                put("name", kotlinx.serialization.json.JsonPrimitive(n.name)); put("folder", kotlinx.serialization.json.JsonPrimitive(n.folder)); put("body", kotlinx.serialization.json.JsonPrimitive(n.body))
                put("files", kotlinx.serialization.json.JsonArray(n.files.map { f -> kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(f.name)); put("hash", kotlinx.serialization.json.JsonPrimitive(f.hash)) } }))
            }
        }, Doc.newKey())
        suspend fun reads() = kotlinx.coroutines.withContext(one) {
            session.docs.open()
            kotlinx.coroutines.withTimeout(20_000) { while (session.docs.notes.none { it.name == "Phone reads this" }) kotlinx.coroutines.delay(20) }
            assertTrue(picture.contentEquals(session.docs.file(sha256(picture))))
        }
        reads()
        assertTrue(kept.walk().any { it.isFile })
        kept.walk().filter { it.isFile }.forEach { assertTrue(it.name, "Written at the desk" !in it.readBytes().decodeToString()) }

        session.lockServer()
        assertTrue(session.docs.notes.isEmpty())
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

        reads()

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

    /**
     * Chat through the server, with NUO_E2E_FAKE_LLM=1: the server's OpenRouter
     * address points at a stand-in that answers, calls a tool when asked to
     * ("use a tool") and names conversations. Starts, continues, reads back,
     * renames and deletes a conversation, through the session's [Chats] too.
     */
    @Test
    fun chatsThroughTheServer() = runBlocking {
        assumeTrue("NUO_E2E_URL not set", url != null)
        assumeTrue("NUO_E2E_FAKE_LLM not set", System.getenv("NUO_E2E_FAKE_LLM") == "1")
        val api = ServerApi(url!!)
        val passphrase = "four random words here"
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
        api.unlock(key)
        api.updateSettings(mapOf("chat_model" to null, "openrouter_api_key" to null))
        val notSetUp = try { api.chat(null, "Hello"); null } catch (e: ServerError) { e.code }
        assertEquals("agent_unavailable", notSetUp)
        api.updateSettings(mapOf("chat_model" to "test/model", "openrouter_api_key" to "sk-or-test"))

        val first = api.chat(null, "Hello there")
        assertEquals("You said: Hello there. **Done.**", first.exchange.reply)
        assertEquals(Stop.Done, first.exchange.stop)
        val id = first.conversationId
        assertTrue(api.conversations().any { it.id == id && it.title == "Test title" })

        // A tool call: python is off on this server, so it fails, and the model answers after.
        val second = api.chat(id, "Please use a tool")
        assertEquals(1, second.exchange.tools.size)
        assertEquals("run_python", second.exchange.tools[0].tool)
        assertEquals(listOf("Let me check."), second.exchange.thoughts)
        assertEquals("print(1+1)", second.exchange.tools[0].argumentsText())
        assertTrue(second.exchange.reply!!.startsWith("You said: Please use a tool"))

        // Read back, it's the same.
        val c = api.conversation(id)
        assertEquals("Test title", c.title)
        assertEquals(listOf("Hello there", "Please use a tool"), c.exchanges.map { it.message })
        assertEquals(second.exchange.reply, c.exchanges[1].reply)
        assertEquals(second.exchange.thoughts, c.exchanges[1].thoughts)
        assertEquals(second.exchange.tools.map { it.tool to it.ok }, c.exchanges[1].tools.map { it.tool to it.ok })
        assertEquals(second.exchange.tools[0].result, c.exchanges[1].tools[0].result)

        api.renameConversation(id, "Renamed")
        assertEquals("Renamed", api.conversation(id).title)

        // Streamed: the same turn, told as it happens, ending with the same record.
        val events = mutableListOf<TurnEvent>()
        val streamed = api.chatStream(id, "Please use a tool") { events += it }
        val text = { round: Int -> events.filterIsInstance<TurnEvent.Text>().filter { it.round == round }.joinToString("") { it.text } }
        assertEquals(TurnEvent.Round(1), events.first())
        assertEquals("Let me check.", text(1))
        assertEquals("Thinking about it.", events.filterIsInstance<TurnEvent.Reasoning>().filter { it.round == 1 }.joinToString("") { it.text })
        assertEquals(ExchangeStep.Reasoning("Thinking about it."), streamed.exchange.steps.first())
        assertEquals(ExchangeStep.Reasoning("Thinking about it."), api.conversation(id).exchanges.last().steps.first())
        assertTrue(events.filterIsInstance<TurnEvent.Text>().size > 2)
        val started = events.filterIsInstance<TurnEvent.ToolStart>().single()
        assertEquals("run_python", started.tool)
        assertEquals(false, events.filterIsInstance<TurnEvent.ToolEnd>().single { it.callId == started.callId }.ok)
        assertTrue(TurnEvent.Round(2) in events)
        assertEquals(streamed.exchange.reply, text(2))
        assertEquals(listOf("Let me check."), streamed.exchange.thoughts)
        assertEquals(id, streamed.conversationId)
        assertEquals(streamed.exchange.reply, api.conversation(id).exchanges.last().reply)
        val missing = try { api.chatStream(999_999, "Hi") {}; null } catch (e: ServerError) { e.code }
        assertEquals("conversation_not_found", missing)

        // The same through Chats, on one thread like the app's main thread.
        val thread = java.util.concurrent.Executors.newSingleThreadExecutor()
        val scope = kotlinx.coroutines.CoroutineScope(thread.asCoroutineDispatcher() + kotlinx.coroutines.SupervisorJob())
        val chats = Chats(object : ChatBackend {
            override suspend fun conversations() = api.conversations()
            override suspend fun conversation(id: Long) = api.conversation(id)
            override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean) = api.chat(conversationId, message, attachments)
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
                api.chatStream(conversationId, message, attachments, dictated, onEvent)
            override suspend fun rename(id: Long, title: String) = api.renameConversation(id, title)
            override suspend fun delete(id: Long) = api.deleteConversation(id)
            override suspend fun file(conversationId: Long, fileId: Long) = api.file(conversationId, fileId)
        }, scope)
        suspend fun until(what: String, check: () -> Boolean) {
            repeat(100) { if (kotlinx.coroutines.withContext(scope.coroutineContext) { check() }) return; kotlinx.coroutines.delay(50) }
            throw AssertionError("timed out waiting for $what")
        }
        kotlinx.coroutines.withContext(scope.coroutineContext) { chats.refreshList(); chats.newChat(); chats.send("Start fresh") }
        until("the answer") { chats.pending == null && chats.exchanges.size == 1 }
        val fresh = kotlinx.coroutines.withContext(scope.coroutineContext) { chats.openId }!!
        assertNotEquals(id, fresh)
        until("the title") { chats.title == "Test title" }
        kotlinx.coroutines.withContext(scope.coroutineContext) { chats.open(id) }
        until("the old conversation") { !chats.opening && chats.exchanges.size == 3 }
        kotlinx.coroutines.withContext(scope.coroutineContext) { chats.delete(fresh) }
        until("the deletion") { (chats.list as? ChatListState.Loaded)?.chats?.none { it.id == fresh } == true }

        // A memory written in a turn comes back with it, and with the conversation.
        val remembered = api.chat(id, "Please remember this")
        val change = remembered.exchange.memoryChanges.single()
        assertEquals(MemoryChange.Action.Created, change.action)
        assertEquals("Tea drinker", change.summary)
        assertEquals(listOf(change), api.conversation(id).exchanges.last().memoryChanges)
        assertTrue(api.memories().any { it.id == change.memoryId })

        // A proposal: approved, undone, and another rejected with a note.
        val proposed = api.chatStream(id, "Please propose a goal") {}
        val p = proposed.exchange.proposals.single()
        assertEquals(Proposal.Status.Pending, p.status)
        assertEquals(1, p.view.creates)
        assertEquals("Bike", p.view.changes.single().after?.text("name"))
        assertEquals(p, api.conversation(id).exchanges.last().proposals.single())
        val applied = api.approveProposal(p.id)
        assertEquals(Proposal.Status.Applied, applied.status)
        assertTrue(api.ledger().goals.any { it.name == "Bike" })
        val twice = try { api.approveProposal(p.id); null } catch (e: ServerError) { e.code }
        assertEquals("proposal_decided", twice)
        api.revertRecord(applied.recordId!!)
        assertEquals(Proposal.Status.Reverted, api.proposal(p.id).status)
        assertTrue(api.ledger().goals.none { it.name == "Bike" })
        val again = api.chat(id, "Please propose a goal").exchange.proposals.single()
        val rejected = api.rejectProposal(again.id, "Not now")
        assertEquals(Proposal.Status.Rejected, rejected.status)
        assertEquals("Not now", rejected.note)

        api.deleteConversation(id)
        val gone = try { api.conversation(id); null } catch (e: ServerError) { e.code }
        assertEquals("conversation_not_found", gone)

        // The main chat: made once, flagged in the list, and kept.
        val main = api.mainConversation()!!
        assertTrue(main.main)
        assertEquals(main.id, api.mainConversation()!!.id)
        assertTrue(api.conversations().single { it.id == main.id }.main)
        assertEquals(main.id, api.chat(main.id, "Morning").conversationId)
        val kept = try { api.deleteConversation(main.id); null } catch (e: ServerError) { e.code }
        assertEquals("main_conversation", kept)
        scope.cancel()
        thread.shutdown()
        api.lock()
    }

    /** Computers: one pairs with a code from the phone, then is removed. */
    private suspend fun computerPairedAndRemoved(api: ServerApi) {
        val (code, seconds) = api.computerCode()
        assertEquals(300L, seconds)
        val pairing = okhttp3.Request.Builder().url("$url/v1/computers/pair")
            .post(okhttp3.RequestBody.create(DeviceApi.JsonType, """{"code":"$code","name":"Laptop"}""")).build()
        assertEquals(201, kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { api.send(pairing, secret = true).use { it.code } })
        val laptop = api.computers().single()
        assertEquals("Laptop", laptop.name)
        api.removeComputer(laptop.id)
        assertEquals(emptyList<Computer>(), api.computers())
        assertEquals("computer_not_found", try { api.removeComputer(laptop.id); null } catch (e: ServerError) { e.code })
    }

    /** A note edited on two devices, neither having seen the other's: both texts are kept, and a list's lines join. */
    private suspend fun notesOnTwoDevices(api: ServerApi) {
        val server = object : ServerNotesBackend() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = block(api) }
        val phone = OfflineNotes(server, MemoryNotesFiles())
        val laptop = OfflineNotes(server, MemoryNotesFiles())
        val at = java.time.LocalDateTime.now()
        phone.create(com.alayshoo.nuo.ui.notes.Note(-1, "E2E trip", "Plan", edited = at))
        phone.create(com.alayshoo.nuo.ui.notes.Note(-2, "E2E shop", items = listOf(com.alayshoo.nuo.ui.notes.NoteItem("Milk")), edited = at))
        phone.sync(); laptop.sync()
        suspend fun OfflineNotes.of(title: String) = notes()!!.filter { it.title.startsWith(title) }
        suspend fun OfflineNotes.edit(title: String, f: (com.alayshoo.nuo.ui.notes.Note) -> com.alayshoo.nuo.ui.notes.Note) = of(title).single().let { change(it, f(it)) }
        phone.edit("E2E trip") { it.copy(body = "Plan by train") }
        laptop.edit("E2E trip") { it.copy(body = "Plan by car") }
        phone.edit("E2E shop") { it.copy(items = it.items + com.alayshoo.nuo.ui.notes.NoteItem("Eggs")) }
        laptop.edit("E2E shop") { it.copy(items = it.items.map { i -> i.copy(done = true) }) }
        phone.sync(); laptop.sync(); phone.sync()
        for (device in listOf(phone, laptop)) {
            assertEquals(mapOf("E2E trip" to "Plan by car", "E2E trip (other version)" to "Plan by train"), device.of("E2E trip").associate { it.title to it.body })
            assertEquals(listOf("Milk" to true, "Eggs" to false), device.of("E2E shop").single().items.map { it.text to it.done })
        }
        // A parcel tracked on one shows on the other, pinned; stopped there, it's gone from both.
        phone.edit("E2E shop") { it.tracking(com.alayshoo.nuo.ui.parcels.Parcel("RR123456785PT")) }
        phone.sync(); laptop.sync()
        assertEquals("RR123456785PT" to true, laptop.of("E2E shop").single().let { it.parcel?.number to it.pinned })
        laptop.edit("E2E shop") { it.untracked() }
        laptop.sync(); phone.sync()
        assertEquals(null to false, phone.of("E2E shop").single().let { it.parcel to it.pinned })
        (laptop.of("E2E trip") + laptop.of("E2E shop")).forEach { api.deleteNote(it.id) }
    }

    /** The same calendar kept on the phone: made and changed with the server away, sent once it's back. */
    private suspend fun calendarKeptOnThePhone(api: ServerApi, day: java.time.LocalDate) {
        var away = false
        val far = object : ServerCalendarBackend() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = if (away) throw Unreachable(java.io.IOException()) else block(api) }
        val offline = OfflineCalendar(far, object : CalendarFiles {
            override suspend fun copy(): CalendarCopy? = null
            override suspend fun changes(): CalendarChanges? = null
            override suspend fun keepCopy(copy: CalendarCopy) {}
            override suspend fun keepChanges(changes: CalendarChanges) {}
        })
        offline.sync()
        away = true
        val trips = offline.createCalendar("E2E trips", com.alayshoo.nuo.ui.calendar.EventTint.Sky)
        val train = com.alayshoo.nuo.ui.calendar.CalEvent(
            0, "Train", day.atTime(9, 30), day.atTime(9, 45), calendar = trips.id, tint = com.alayshoo.nuo.ui.calendar.EventTint.Teal,
            repeat = com.alayshoo.nuo.ui.calendar.Repeat.Weekly, reminders = listOf(10),
        )
        val made = offline.createEvent(train, trips.tint)
        offline.changeEvent(made, train, train.copy(title = "Night train"), trips.tint, moved = false)
        val here = offline.kept(day, day.plusDays(60))!!.occurrences.filter { it.event.title == "Night train" }
        assertEquals(9, here.size)
        assertEquals(3, offline.waiting)
        away = false
        offline.sync()
        assertEquals(0, offline.waiting)
        val there = api.calendars().single { it.name == "E2E trips" }
        val sent = far.occurrences(day, day.plusDays(60)) { null }.filter { it.event.calendar == there.id }
        assertEquals(here.map { it.event.start }, sent.map { it.event.start })
        assertEquals(sent, offline.kept(day, day.plusDays(60))!!.occurrences.filter { it.event.calendar == there.id }.map { it.copy(event = it.event.copy(tint = sent[0].event.tint)) })
        offline.deleteCalendar(there.id)
        offline.sync()
        assertTrue(api.calendars().none { it.id == there.id })
    }
}
