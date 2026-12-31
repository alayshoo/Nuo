package com.alayshoo.nuo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.server.BadAddress
import com.alayshoo.nuo.server.CalendarChanges
import com.alayshoo.nuo.server.CalendarCopy
import com.alayshoo.nuo.server.CalendarFiles
import com.alayshoo.nuo.server.CalendarStore
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.DemoParcelLookup
import com.alayshoo.nuo.server.DeviceApi
import com.alayshoo.nuo.server.MemoryServerKey
import com.alayshoo.nuo.server.NoteChanges
import com.alayshoo.nuo.server.NotesCopy
import com.alayshoo.nuo.server.NotesFiles
import com.alayshoo.nuo.server.DocsStore
import com.alayshoo.nuo.server.NotesStore
import com.alayshoo.nuo.server.OfflineDocs
import com.alayshoo.nuo.server.SealedDocs
import com.alayshoo.nuo.server.ServerDocs
import com.alayshoo.nuo.server.OfflineCalendar
import com.alayshoo.nuo.server.OfflineCalendarSeal
import com.alayshoo.nuo.server.OfflineNotes
import com.alayshoo.nuo.server.OfflineNotesSeal
import com.alayshoo.nuo.server.Seal
import com.alayshoo.nuo.server.SealedFile
import com.alayshoo.nuo.server.ServerCalendarBackend
import com.alayshoo.nuo.server.ServerError
import com.alayshoo.nuo.server.ServerKey
import com.alayshoo.nuo.server.ServerNotesBackend
import com.alayshoo.nuo.server.ServerParcels
import com.alayshoo.nuo.server.SignedOut
import com.alayshoo.nuo.server.describeProblem
import com.alayshoo.nuo.ui.parcels.ParcelLookup
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The server's API with the one call only a computer makes. */
class ComputerApi(address: String, token: String?, serverKey: ServerKey) : DeviceApi(address, token, serverKey) {
    /** Trades a one-time code from the phone for this computer's token. */
    suspend fun pair(code: String, name: String): String =
        request("POST", "/v1/computers/pair", buildJsonObject { put("code", code); put("name", name) }, auth = false, secret = true)
            .jsonObject.getValue("device_token").jsonPrimitive.content
}

/** Where the app is. Every screen before the app itself is one of these. */
sealed interface DeskPhase {
    /** Not paired. [note] says why, if it was before. */
    data class Pair(val note: String? = null) : DeskPhase
    /** Paired just now, and Windows Hello didn't take the key: try it again, or do without. */
    data object Protect : DeskPhase
    data object Locked : DeskPhase
    data object Ready : DeskPhase
}

/** What the user chose, kept with the pairing. */
data class DeskSettings(
    /** Locks after this many minutes without a key or the mouse; 0 for never. */
    val lockAfter: Int = 15,
    /** Left out of screenshots and shared screens. */
    val hideFromCapture: Boolean = true,
)

/** Made-up data in place of the server's. */
class DemoStores(val calendar: CalendarStore, val notes: NotesStore, val docs: DocsStore)

/**
 * This computer's side of the server: pairing, locking, the calendar and
 * notes kept here for when there's no server, and the chats, which aren't. Everything on the disk is
 * sealed under a key of this computer's own, held by [guards]; the server is
 * unlocked only from the phone.
 */
class DeskSession(
    private val dir: File,
    private val scope: CoroutineScope,
    private val guards: List<KeyGuard> = guards(),
    /** The app's window, for a prompt to sit over. */
    var window: () -> Long = { 0L },
    /** Made-up data, open at once, to look at the app with. */
    private val demo: DemoStores? = null,
    /** Where shared docs are as files. */
    sharedRoot: File = File(System.getProperty("user.home"), "Nuo docs"),
    demoChats: ChatBackend = DemoChats(),
) {
    var phase: DeskPhase by mutableStateOf(DeskPhase.Pair())
        private set
    var busy by mutableStateOf(false)
        private set
    /** What went wrong with the last action, in words for the user. */
    var error: String? by mutableStateOf(null)
        private set
    var settings by mutableStateOf(DeskSettings())
        private set
    var address by mutableStateOf("")
        private set
    var name by mutableStateOf("")
        private set
    /** The server's key once this computer has met it over post-quantum encryption (see [com.alayshoo.nuo.server.SecureLink]); null before. */
    var serverKey: String? by mutableStateOf(null)
        private set
    val protection: String get() = guard?.label.orEmpty()

    private var guard: KeyGuard? = null
    private var wrapped: ByteArray? = null
    private var key: ByteArray? = null
    private var api: ComputerApi? = null
    /** The lock under way: the screen is covered at once, the rest follows. */
    private var closing: Job? = null
    /** Goes up at each lock, so an answer that comes after one is dropped. */
    private var generation = 0
    /** The files are read and written one at a time, in order. */
    private val disk = Dispatchers.IO.limitedParallelism(1)

    /** Goes up when this computer is unpaired. */
    @Volatile private var pairing = 0
    private var wiping = false

    /**
     * The kept key, as one [ComputerApi] uses it. A computer paired before the
     * server had one learns it during a call, off the main thread. A call
     * still on its way when this computer is unpaired goes on with the key it
     * had, and what it learns isn't kept.
     */
    private inner class KeptServerKey : ServerKey {
        private val of = pairing
        @Volatile private var mine = serverKey
        override var fingerprint: String?
            get() = mine
            set(value) {
                mine = value
                scope.launch {
                    if (of != pairing) return@launch
                    serverKey = value
                    if (guard != null && demo == null) runCatching { save() }
                }
            }
    }

    private val about = File(dir, "computer.json")
    private val tokenFile = file("token")
    private val calendarCopy = file("calendar")
    private val calendarChanges = file("calendar-changes")
    private val notesCopy = file("notes")
    private val notesChanges = file("notes-changes")

    private fun file(name: String): SealedFile = DiskFile(File(dir, "$name.sealed"))

    val calendar: CalendarStore = demo?.calendar ?: CalendarStore(
        OfflineCalendar(
            object : ServerCalendarBackend() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block) },
            object : CalendarFiles {
                override suspend fun copy() = read(calendarCopy, OfflineCalendarSeal.copy, CalendarCopy::parse)
                override suspend fun changes() = read(calendarChanges, OfflineCalendarSeal.changes, CalendarChanges::parse)
                override suspend fun keepCopy(copy: CalendarCopy) = write(calendarCopy, OfflineCalendarSeal.copy) { copy.json() }
                override suspend fun keepChanges(changes: CalendarChanges) = write(calendarChanges, OfflineCalendarSeal.changes) { changes.json() }
            },
            describe = ::describe,
        ),
        scope,
        ::describe,
        unlocked = { key != null },
    )

    val notes: NotesStore = demo?.notes ?: NotesStore(
        OfflineNotes(
            object : ServerNotesBackend() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block) },
            object : NotesFiles {
                override suspend fun copy() = read(notesCopy, OfflineNotesSeal.copy, NotesCopy::parse)
                override suspend fun changes() = read(notesChanges, OfflineNotesSeal.changes, NoteChanges::parse)
                override suspend fun keepCopy(copy: NotesCopy) = write(notesCopy, OfflineNotesSeal.copy) { copy.json() }
                override suspend fun keepChanges(changes: NoteChanges) = write(notesChanges, OfflineNotesSeal.changes) { changes.json() }
            },
            eventId = { calendar.settled(it) },
            eventsWaiting = { calendar.waiting > 0 },
            describe = ::describe,
        ),
        scope,
        ::describe,
        unlocked = { key != null },
    )

    private val docFiles = SealedDocs(File(dir, "docs"), ::DiskFile) { use ->
        val k = key?.copyOf() ?: throw SignedOut()
        // Written even if the app locks meanwhile.
        withContext(disk + NonCancellable) { try { use(k) } finally { k.fill(0) } }
    }

    val docs: DocsStore = demo?.docs ?: DocsStore(
        OfflineDocs(
            object : ServerDocs() { override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block) },
            docFiles,
            describe = ::describe,
        ),
        scope,
        ::describe,
        unlocked = { key != null },
    )

    private val sharedFile = file("shared-notes")
    private var demoShared: JsonObject? = null
    /** The docs that are files on this computer too. */
    internal val shared = SharedFolder(
        if (demo != null) File(dir, "Nuo docs") else sharedRoot, docs, scope,
        load = { if (demo != null) demoShared else read(sharedFile, SharedSeal) { it } },
        save = { o -> if (demo != null) demoShared = o else write(sharedFile, SharedSeal) { o } },
    )

    /**
     * The chats started on a computer, this one or another, with the calendar,
     * the notes and the docs: the server shows a computer no others. Read from it each
     * time, and in memory only while the app is unlocked.
     */
    val chats = Chats(
        if (demo != null) demoChats else ServerChats { server(it) },
        scope,
        onCalendarChanged = { calendar.reload(); notes.reload() },
    )

    /** Looks up a parcel on the link page. */
    val parcels: ParcelLookup = if (demo != null) DemoParcelLookup else object : ServerParcels() {
        override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block)
    }

    init {
        dir.mkdirs()
        // Held by something else for now, it isn't taken for a computer never paired: Unlock tries again.
        try { readAbout() } catch (e: IOException) { phase = DeskPhase.Locked; error = e.message }
        if (demo != null) { name = "Laptop"; address = "http://nuo-home:8740"; serverKey = "3f9a41c07be2d585"; guard = guards.first(); phase = DeskPhase.Ready }
    }

    private fun readAbout() {
        val o = DiskFile(about).read()?.let { runCatching { Json.parseToJsonElement(it.decodeToString()).jsonObject }.getOrNull() }
        fun text(k: String) = (o?.get(k) as? JsonPrimitive)?.content
        settings = DeskSettings(text("lock_after")?.toIntOrNull() ?: 15, text("hide_from_capture") != "false")
        address = text("address").orEmpty()
        serverKey = text("server_key")
        val by = guards.firstOrNull { it.id == text("guard") }
        val kept = text("key")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        if (by != null && kept != null) {
            guard = by; wrapped = kept; name = text("name").orEmpty()
            phase = DeskPhase.Locked
        } else phase = DeskPhase.Pair(null)
    }

    /** Pairs with a one-time code from the phone, then makes this computer's key and has it guarded. */
    fun pair(address: String, code: String, name: String) = run {
        // Not paired with it yet: its key is taken as it comes.
        val met = MemoryServerKey()
        val api = ComputerApi(address, null, met)
        // Whatever an earlier pairing left goes, before the code is used up: its key is gone already.
        withContext(disk) { clearFiles() }
        val token = api.pair(code, name)
        serverKey = met.fingerprint
        this.api = ComputerApi(api.base, token, KeptServerKey())
        this.address = api.base
        this.name = name
        key = ByteArray(32).also(SecureRandom()::nextBytes)
        phase = DeskPhase.Protect
        protect(withoutHello = false)
    }

    /** After pairing: tries Windows Hello again, or does [withoutHello]. */
    fun protectAgain(withoutHello: Boolean) = run { protect(withoutHello) }

    private suspend fun protect(withoutHello: Boolean) {
        val key = key ?: return
        val token = api?.token ?: return
        val by = withContext(Dispatchers.IO) { guards.filter { it.available() } }.let { if (withoutHello) it.last() else it.first() }
        val kept = withContext(Dispatchers.IO) {
            val w = by.wrap(key, window())
            // Opened once before it's counted on: a key that couldn't be would take the changes made here with it.
            if (!by.open(w, window()).contentEquals(key)) throw KeyGuard.GuardFailed("${by.label} gave back another key.")
            w
        }
        guard = by; wrapped = kept
        withContext(disk) { tokenFile.write(TokenSeal.seal(key, token.toByteArray())) }
        save()
        phase = DeskPhase.Ready
    }

    fun unlock() = run {
        closing?.join()
        if (demo != null) { phase = DeskPhase.Ready; return@run }
        if (guard == null) readAbout()
        val by = guard ?: return@run
        val opened = withContext(Dispatchers.IO) { by.open(wrapped!!, window()) }
        val token = withContext(disk) { tokenFile.read()?.let { TokenSeal.open(opened, it) } }
        if (token == null) {
            opened.fill(0)
            throw KeyGuard.GuardFailed("What this computer kept can't be read. Pair it again from your phone.")
        }
        key = opened
        api = ComputerApi(address, token.decodeToString(), KeptServerKey())
        // Paired before Hello's part was made safe from quantum computers: it is now, without another prompt.
        runCatching { withContext(Dispatchers.IO) { by.renewed(wrapped!!) } }.getOrNull()?.let { wrapped = it; runCatching { save() } }
        phase = DeskPhase.Ready
    }

    /** Puts everything away: nothing readable stays in the app. Changes not sent yet are on the disk, sealed. */
    fun lock() {
        if (phase != DeskPhase.Ready) return
        phase = DeskPhase.Locked
        closing = scope.launch { written(); close() }
    }

    /** Waits for the changes just made to be on the disk. A write that hangs isn't waited for long. */
    suspend fun written() {
        withTimeoutOrNull(3_000) { while (calendar.saving || notes.saving || docs.saving) delay(10) }
    }

    private fun close() {
        generation++
        shared.stop()
        calendar.reset()
        notes.reset()
        docs.reset()
        chats.reset()
        key?.fill(0)
        key = null
        api = null
    }

    /** Signs this computer out and deletes what it kept. The phone's list of computers still has it until it's removed there. */
    fun unpair() = run { wipe(null) }

    private suspend fun wipe(note: String?) {
        // Removed on the phone, as when it was lost: what was shared goes too. Unpaired here, those files are the user's to keep.
        if (note != null && demo == null) withTimeoutOrNull(5_000) { runCatching { shared.clear() } }
        close()
        // From here nothing is saved: it would come back after it was deleted.
        pairing++
        wiping = true
        val left = withContext(disk + NonCancellable) { runCatching { clearFiles() }.exceptionOrNull() }
        guard = null; wrapped = null; serverKey = null
        wiping = false
        phase = DeskPhase.Pair(if (left == null) note else "Some of what Nuo kept here couldn't be deleted. Without its key it can't be read; it goes when you pair again.")
    }

    private fun clearFiles() {
        // The demo may share its folder with the real thing.
        if (demo != null) return
        // All of them tried: one that's held doesn't leave the others behind.
        val left = listOf(tokenFile, calendarCopy, calendarChanges, notesCopy, notesChanges, sharedFile, DiskFile(about)).mapNotNull { runCatching { it.clear() }.exceptionOrNull() } +
            listOfNotNull(runCatching { docFiles.clear() }.exceptionOrNull())
        guard?.forget()
        left.firstOrNull()?.let { throw it }
    }

    fun change(settings: DeskSettings) {
        this.settings = settings
        if (guard != null && demo == null) scope.launch { runCatching { save() } }
    }

    private suspend fun save() {
        if (wiping) return
        val o = buildJsonObject {
            put("address", address); put("name", name)
            serverKey?.let { put("server_key", it) }
            put("guard", guard!!.id); put("key", Base64.getEncoder().encodeToString(wrapped!!))
            put("lock_after", settings.lockAfter); put("hide_from_capture", settings.hideFromCapture)
        }
        withContext(disk) { DiskFile(about).write(o.toString().toByteArray()) }
    }

    /** Calls the server. Told that this computer was removed on the phone, it deletes what it kept; one the server just doesn't know, as after a restore, it doesn't. */
    private suspend fun <T> server(call: suspend (DeviceApi) -> T): T {
        val api = api ?: throw SignedOut()
        val gen = generation
        return try {
            call(api)
        } catch (e: ServerError) {
            if (e.code != "computer_removed" || gen != generation) throw e
            // On its own: this call may be part of a sync, which the wipe stops.
            scope.launch { if (gen == generation) wipe("This computer was removed on your phone, so what it kept was deleted. Pair it again to use it.") }
            throw SignedOut()
        }
    }

    private suspend fun <T> read(file: SealedFile, seal: Seal, parse: (JsonObject) -> T): T? {
        val k = key?.copyOf() ?: throw SignedOut()
        return withContext(disk) {
            try {
                // One that can't be read now is an error; one that makes no sense is as good as none.
                val blob = file.read()
                runCatching { blob?.let { seal.open(k, it) }?.let { parse(Json.parseToJsonElement(it.decodeToString()).jsonObject) } }.getOrNull()
            } finally {
                k.fill(0)
            }
        }
    }

    /** Written even if the app locks meanwhile: a change made just before is not to be lost. */
    private suspend fun write(file: SealedFile, seal: Seal, json: () -> JsonElement) {
        val k = key?.copyOf() ?: throw SignedOut()
        withContext(disk + NonCancellable) {
            try {
                file.write(seal.seal(k, json().toString().toByteArray()))
            } finally {
                k.fill(0)
            }
        }
    }

    private fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: KeyGuard.Cancelled) {
                // They closed the prompt: the button is still there.
            } catch (e: Exception) {
                error = describe(e)
            } finally {
                busy = false
            }
        }
    }

    private companion object {
        val SharedSeal = Seal("nuo computer shared notes v1")
        val TokenSeal = Seal("nuo computer token v1")

        fun describe(e: Throwable): String = when {
            e is BadAddress -> "That doesn't look like an address. Try something like nuo-home:8740."
            e is ServerError && e.code == "unauthorized" -> "The server doesn't know this computer, as when it was set up again or restored. What's here is kept. To pair again, unpair in the settings first; changes not sent yet go with that."
            e is ServerError && e.code == "wrong_code" -> "That code isn't right, or it has run out. Ask your phone for a new one."
            e is ServerError && e.code == "invalid_computer" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
            e is ServerError && e.code == "locked" -> "The server is locked. Open Nuo on your phone to unlock it; what you change here meanwhile is kept, and sent after."
            else -> describeProblem(e)
        }
    }
}
