package com.alayshoo.nuo.desktop

import com.alayshoo.nuo.server.ChatListState
import com.alayshoo.nuo.server.DeviceApi
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.Doc
import com.alayshoo.nuo.server.NoteFile
import com.alayshoo.nuo.server.sha256
import com.alayshoo.nuo.ui.notes.Note
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The phone's side of pairing a computer. */
private class Phone(address: String, token: String? = null) : DeviceApi(address, token) {
    private val key = ByteArray(32).also(SecureRandom()::nextBytes)

    suspend fun setUp(): String = request("POST", "/v1/setup", buildJsonObject {
        // What the key is made from is the phone's business: any will do here.
        put("kdf", Json.parseToJsonElement("""{"algorithm":"argon2id","salt":"${b64(ByteArray(16))}","m_cost":262144,"t_cost":3,"p_cost":1}"""))
        put("master_key", b64(key))
    }, auth = false).jsonObject.getValue("device_token").jsonPrimitive.content

    suspend fun unlock() = request("POST", "/v1/unlock", buildJsonObject { put("master_key", b64(key)) })
    suspend fun code() = request("POST", "/v1/computers/code").jsonObject.getValue("code").jsonPrimitive.content
    suspend fun removeAll() = request("GET", "/v1/computers").jsonArray.forEach { request("DELETE", "/v1/computers/${it.jsonObject.getValue("id").jsonPrimitive.content}") }
}

class SessionTest {
    /** Against a real nuo-server that's never been set up, at NUO_E2E_URL. */
    @Test
    fun pairsLocksKeepsWhatWasJustWrittenAndIsRemoved() = runBlocking {
        val url = System.getenv("NUO_E2E_URL")
        assumeTrue("NUO_E2E_URL not set", url != null)
        val phone = Phone(url!!).apply { token = setUp(); unlock() }
        val dir = Files.createTempDirectory("nuo").toFile()
        val folder = File(Files.createTempDirectory("shared").toFile(), "Nuo docs")
        // One thread, like the one the interface runs on.
        val one = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + one)
        suspend fun until(what: () -> String, done: () -> Boolean) =
            runCatching { withTimeout(20_000) { while (!withContext(one) { done() }) delay(20) } }.getOrElse { throw AssertionError("Never: ${what()}", it) }
        suspend fun <T> ui(act: () -> T): T = withContext(one) { act() }
        suspend fun open(s: DeskSession) = ui { s.calendar.open(LocalDate.now(), System.currentTimeMillis()); s.notes.open(); s.docs.open(); s.shared.start(200) }

        val s = DeskSession(dir, scope, listOf(NoGuard), sharedRoot = folder)
        ui { s.pair(url, "AAAA-AAAA", "Laptop") }
        until({ "a wrong code said" }) { s.error != null && !s.busy }
        assertEquals("That code isn't right, or it has run out. Ask your phone for a new one.", s.error)
        val code = phone.code()
        ui { s.pair(url, code, "Laptop") }
        until({ "paired: ${s.error}" }) { s.phase == DeskPhase.Ready }
        open(s)
        until({ "synced: ${s.notes.sync} ${s.notes.syncProblem} ${s.calendar.sync} ${s.calendar.syncProblem} ${s.phase}" }) { s.notes.sync == LedgerSync.Synced && s.calendar.sync == LedgerSync.Synced }

        // A doc with a picture, there and back through the server, and as a file here.
        val picture = ByteArray(3_000_000).also(SecureRandom()::nextBytes)
        val hash = withContext(one) { s.docs.addFile(picture)!! }
        val long = Doc(Doc.newKey(), "Desk secret plan", "Work", "Desk secret ![](attachments/a.png)", listOf(NoteFile("attachments/a.png", hash)))
        ui { s.docs.save(long, null); s.docs.reload() }
        until({ "doc sent: ${s.docs.syncProblem} ${s.docs.unsaved}" }) { s.docs.waiting == 0 && s.docs.sync == LedgerSync.Synced }
        assertArrayEquals(picture, phone.noteFile(hash))
        val there = phone.docs(null, 0).getValue("documents").jsonArray.single().jsonObject
        phone.changeDoc(there.getValue("id").jsonPrimitive.content.toLong(), buildJsonObject { put("body", "Desk secret, changed ![](attachments/a.png)"); put("was", sha256(long.body.toByteArray())) })
        ui { s.docs.reload() }
        until({ "changed there" }) { s.docs.notes.single().body.startsWith("Desk secret, changed") }
        withContext(one) { s.shared.share(long.key) }
        val file = File(folder, "Work/Desk secret plan.md")
        assertTrue("${s.shared.problem}", file.readText().startsWith("Desk secret, changed"))
        file.writeText("Written in another app ![](attachments/a.png)")
        until({ "the file's change: ${s.shared.problem}" }) { s.docs.notes.single().body.startsWith("Written in another app") }
        // Its chats: none yet, and the server has no key to ask a model with.
        ui { s.chats.refreshList() }
        until({ "the chats listed: ${s.chats.list}" }) { (s.chats.list as? ChatListState.Loaded)?.chats?.isEmpty() == true }
        ui { s.chats.send("What's on today?") }
        until({ "told that chat isn't set up: ${s.chats.pendingHere}" }) { s.chats.pendingHere?.needsSetup == true }

        // Locked in the same breath as it was written: it's still kept.
        val id = ui { s.notes.newId().also { s.notes.save(Note(it, "Desk secret", "Kept", edited = LocalDateTime.now())); s.lock() } }
        assertTrue(id < 0)
        until({ "put away" }) { s.phase == DeskPhase.Locked && s.notes.notes.isEmpty() }
        assertTrue(phone.notes().toString().let { "Desk secret" !in it })
        dir.walk().filter(File::isFile).forEach { assertFalse(it.name, "Desk secret" in it.readBytes().decodeToString()) }

        // The app started again, from what's on the disk.
        val again = DeskSession(dir, scope, listOf(NoGuard), sharedRoot = folder)
        assertEquals(DeskPhase.Locked, again.phase)
        ui { again.unlock() }
        until({ "unlocked: ${again.error}" }) { again.phase == DeskPhase.Ready }
        open(again)
        until({ "the note back" }) { again.notes.notes.any { it.title == "Desk secret" } }
        until({ "the doc back, still shared" }) { again.docs.notes.singleOrNull()?.body?.startsWith("Written in another app") == true && again.shared.paths.size == 1 }
        assertArrayEquals(picture, File(folder, "Work/attachments/a.png").readBytes())
        until({ "sent" }) { again.notes.waiting == 0 && again.notes.sync == LedgerSync.Synced }
        assertTrue("Desk secret" in phone.notes().toString())

        // Removed on the phone: at the next sync, nothing it kept is left.
        phone.removeAll()
        ui { again.notes.reload() }
        until({ "signed out" }) { again.phase is DeskPhase.Pair && !dir.walk().any { it.name.endsWith(".sealed") || it.name == "computer.json" } }
        assertFalse("the shared files go too", folder.exists())
        assertNotNull((again.phase as DeskPhase.Pair).note)
    }

    @Test
    fun windowsSignInGivesTheKeyBack() {
        assumeTrue(onWindows)
        val key = ByteArray(32) { it.toByte() }
        val w = WindowsSignIn().run { assertTrue(available()); wrap(key, 0) }
        assertFalse(w.contentEquals(key))
        assertArrayEquals(key, WindowsSignIn().open(w, 0))
    }
}
