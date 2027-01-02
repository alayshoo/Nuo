package com.alayshoo.nuo.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.finance.AssetClass
import com.alayshoo.nuo.finance.Category
import com.alayshoo.nuo.finance.Goal
import com.alayshoo.nuo.finance.GoalMath
import com.alayshoo.nuo.finance.GoalSource
import com.alayshoo.nuo.finance.SourceSet
import com.alayshoo.nuo.finance.Money
import com.alayshoo.nuo.finance.Institution
import com.alayshoo.nuo.finance.Product
import com.alayshoo.nuo.finance.Snapshot
import com.alayshoo.nuo.finance.Transaction
import com.alayshoo.nuo.finance.TxKind
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal

/** Where the app is with its server. Every screen before the app itself is one of these. */
sealed interface Phase {
    /** Reading what the phone has stored. */
    data object Starting : Phase
    /** No server yet, or the user chose another: ask for its address. */
    data class Connect(val address: String) : Phase
    /** The server has never been set up: choose the passphrase. */
    data class Setup(val address: String) : Phase
    /** The server is set up but this phone isn't paired: enter the passphrase. [note] says why, if it was paired before. */
    data class Pair(val address: String, val note: String? = null) : Phase
    /** Paired, with the credentials behind the Keystore: waiting for a fingerprint, face or the screen lock. */
    data object Locked : Phase
    /** Paired and unlocked: the app itself. */
    data object Ready : Phase
}

/** OpenRouter's model list, for picking the chat and title models. */
sealed interface ModelsState {
    data object Loading : ModelsState
    data class Loaded(val models: List<AiModel>) : ModelsState
    data class Failed(val message: String) : ModelsState
}

/** How a passphrase typed only to see if it's remembered compares with the real one. */
sealed interface PassphraseCheck {
    data object Right : PassphraseCheck
    data object Wrong : PassphraseCheck
    /** It couldn't be compared, so this says nothing about the passphrase. */
    data class Failed(val message: String) : PassphraseCheck
}

/** The Finance tab's data. */
sealed interface FinanceState {
    data object Loading : FinanceState
    data class Loaded(val ledger: Ledger) : FinanceState
    data class Failed(val message: String) : FinanceState
}

/**
 * The phone's side of the server: connecting, setting up or pairing, unlocking,
 * and the finance data. The screens read its state and call its actions; every
 * action runs on [scope] and reports through [busy] and [error].
 */
class Session(
    private val store: CredentialStore,
    private val argon2: Argon2 = NativeArgon2,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** Shows the fingerprint, face or screen-lock prompt; true if the user got through. */
    var authenticate: suspend (title: String) -> Boolean = { true },
    /** The last ledger fetched, kept on the phone so the Finance tab opens on it at once. */
    private val cache: LedgerCache = MemoryLedgerCache(),
    /** The same for the calendar, so its tab opens on the days around today. */
    private val calendarFile: SealedFile = MemorySealedFile(),
    /** The calendar itself, years of it, and the changes made here that the server doesn't have yet (see [OfflineCalendar]). */
    private val calendarCopyFile: SealedFile = MemorySealedFile(),
    private val calendarChangesFile: SealedFile = MemorySealedFile(),
    /** The notes, and the changes made to them here that the server doesn't have yet (see [OfflineNotes]). */
    private val notesCopyFile: SealedFile = MemorySealedFile(),
    private val notesChangesFile: SealedFile = MemorySealedFile(),
    /** Where the docs are kept, each sealed on its own; in memory only where there's none. */
    private val docsDir: java.io.File? = null,
    /** And for the last messages of the main chat and the latest side chats. */
    chatFile: SealedFile = MemorySealedFile(),
    /** What was read from Health Connect, kept on the phone under the master key it's given; in memory only where there's none. */
    private val healthKept: ((ByteArray) -> com.alayshoo.nuo.health.HealthStore)? = null,
    /** What the Home Screen widget may show, readable without unlocking the app; null where there is none. */
    val shared: SharedCalendar? = null,
    /** The same for the notes widget. */
    val sharedNotes: SharedNotes? = null,
    /** Deletes the copies of files handed to other apps, which aren't sealed. */
    private val clearHandedOver: () -> Unit = {},
    /** The phone's time zone, as an IANA name. */
    private val phoneZone: () -> String = { java.time.ZoneId.systemDefault().id },
    /** This phone's FCM token, to register for pushed notifications; null where there's none (tests, no Play services). */
    private val pushToken: suspend () -> String? = { null },
) {
    var phase: Phase by mutableStateOf(Phase.Starting)
        private set
    var busy by mutableStateOf(false)
        private set

    /** The last category made here, by the user, so a form that asked for one can pick it. */
    var createdCategory: Long? by mutableStateOf(null)
        private set
    /** What went wrong with the last action, in words for the user. */
    var error: String? by mutableStateOf(null)
        private set
    /** After too many wrong passphrases, when the server takes the next one (epoch ms). */
    var retryAt: Long? by mutableStateOf(null)
        private set
    var finance: FinanceState by mutableStateOf(FinanceState.Loading)
        private set
    var sync: LedgerSync by mutableStateOf(LedgerSync.Syncing)
        internal set
    /** Why the last sync failed, in words for the user. */
    var syncProblem: String? by mutableStateOf(null)
        internal set
    /** When the ledger on screen came from the server (epoch ms), if known. */
    var ledgerAsOf: Long? by mutableStateOf(null)
        internal set
    var settings: ServerSettings? by mutableStateOf(null)
        private set
    /** Why the settings couldn't be loaded, if they couldn't. */
    var settingsError: String? by mutableStateOf(null)
        private set
    var models: ModelsState by mutableStateOf(ModelsState.Loading)
        internal set
    /** OpenRouter's speech-to-text models that have a zero-data-retention endpoint, for dictation. */
    var speechModels: ModelsState by mutableStateOf(ModelsState.Loading)
        internal set

    /** The computers paired with the server; null until it has said. */
    var computers: List<Computer>? by mutableStateOf(null)
        private set
    /** Why the computers couldn't be loaded, if they couldn't. */
    var computersError: String? by mutableStateOf(null)
        private set
    /** The code on screen to pair a computer with. */
    var computerCode: ComputerCode? by mutableStateOf(null)
        private set
    /** The name of the computer the last code paired. */
    var computerAdded: String? by mutableStateOf(null)
        private set

    val address: String get() = store.address.orEmpty()

    /** The server's key once this phone has met it over post-quantum encryption (see [SecureLink]); null before. */
    val serverKey: String? get() = store.serverKey.fingerprint

    /** Goes up when the phone turns to a server, or forgets it. */
    @Volatile private var pairing = 0
    /** The address the user was told has another server now. */
    private var toldOther: String? = null

    /**
     * The kept key, as one [ServerApi] uses it. A call still on its way when
     * the server is forgotten goes on with the key it had, and what it learns
     * isn't taken for the next server's.
     */
    private inner class KeptServerKey : ServerKey {
        private val of = pairing
        @Volatile private var mine = store.serverKey.fingerprint
        override var fingerprint: String?
            get() = mine
            set(value) {
                mine = value
                if (of == pairing) store.serverKey.fingerprint = value
            }
    }

    /** Set when the app starts locked, so the unlock prompt shows by itself once rather than after every lock. */
    var promptOnLocked = false

    private var api: ServerApi? = null
    /** Held only while the app is unlocked, to unlock the server again after it restarts. */
    private var masterKey: ByteArray? = null
    private val chatCache = ChatCache(chatFile, scope) { masterKey?.copyOf() }
    /**
     * Goes up whenever the app locks, signs out or forgets the server. Work
     * started before checks it before writing anything back, so a load still
     * in flight can't refill a locked app or unlock the server again.
     */
    @Volatile
    private var generation = 0

    /** Picks up where the phone left off. */
    fun start() {
        val address = store.address
        phase = when {
            address == null -> Phase.Connect("")
            store.hasCredentials -> Phase.Locked.also { promptOnLocked = true }
            else -> Phase.Connect(address)
        }
        if (phase is Phase.Connect && address != null) connect(address)
    }

    fun clearError() { error = null }

    /** Checks the address, then offers setup or pairing depending on whether the server has been set up. */
    fun connect(address: String) = run {
        // A server not met before: its key is taken as it comes. One met at this address keeps its own,
        // unless the user goes on after being told that it's another now: no new key is trusted silently.
        val base = DeviceApi.normalize(address)
        val met = MemoryServerKey(store.serverKey.fingerprint.takeIf { base == store.address && base != toldOther })
        val api = ServerApi(address, serverKey = met)
        val kdf = try {
            api.healthy()
            api.kdf()
        } catch (e: OtherServer) {
            toldOther = base
            throw IllegalStateException("What answered isn't the server this phone knows at that address, so nothing was sent to it. Check that Tailscale is on. Only if you set the server up anew, or lost its tls_key.der, continue again to trust its new key.")
        } catch (e: ServerError) {
            // A bare "not found" here is some other web service at that address, not an older Nuo.
            if (e.code == "http_404") throw IllegalStateException("That address doesn't look like a Nuo server. Check the address and port.")
            throw e
        }
        pairing++
        toldOther = null
        store.address = api.base
        store.serverKey.fingerprint = met.fingerprint
        phase = if (kdf == null) Phase.Setup(api.base) else Phase.Pair(api.base)
    }

    /** Back to the address screen, to use another server. */
    fun changeServer() {
        error = null
        phase = Phase.Connect(address)
    }

    /** Sets the server up with a new passphrase, pairs this phone, and opens the app. */
    fun setup(passphrase: String) = run {
        require(passphrase.length >= MinPassphrase)
        // Check the phone can keep the credentials before the server hands any out.
        withContext(Dispatchers.IO) { store.prepare() }
        val api = ServerApi(address, serverKey = KeptServerKey())
        val params = KdfParams.fresh()
        val key = withContext(Dispatchers.Default) { params.masterKey(passphrase, argon2) }
        val token = try {
            api.setup(params, key)
        } catch (e: ServerError) {
            key.fill(0)
            // Set up already, perhaps by this phone when an answer got lost: pair instead.
            if (e.code == "already_initialized") {
                phase = Phase.Pair(address, "This server is set up already. Enter its passphrase to pair this phone.")
                throw Cancelled()
            }
            throw e
        }
        try {
            keep(Credentials(token, key))
        } catch (e: Exception) {
            // The server is set up now, so this screen can't be used again: pairing gets a new token.
            key.fill(0)
            phase = Phase.Pair(address, "The server is set up, but this phone couldn't keep its key. Enter the passphrase to pair it.")
            throw e
        }
        open(token, key)
    }

    /** Pairs this phone with a server that is already set up, and opens the app. */
    fun pair(passphrase: String) = run {
        val api = ServerApi(address, serverKey = KeptServerKey())
        val params = api.kdf()
        if (params == null) {
            // Set up from scratch since: offer setup instead.
            phase = Phase.Setup(address)
            return@run
        }
        withContext(Dispatchers.IO) { store.prepare() }
        val key = withContext(Dispatchers.Default) { params.masterKey(passphrase, argon2) }
        val token = api.pair(key)
        try {
            keep(Credentials(token, key))
        } catch (e: Exception) {
            key.fill(0)
            throw e
        }
        open(token, key)
    }

    /** Opens the stored credentials with a fingerprint, face or the screen lock. */
    fun unlock() = run {
        val credentials = try {
            withContext(Dispatchers.IO) { store.read() }
        } catch (e: NeedsAuthentication) {
            if (!authenticate("Unlock Nuo")) return@run
            withContext(Dispatchers.IO) { store.read() }
        }
        open(credentials.token, credentials.masterKey)
    }

    /** Fetches the ledger again if it is more than a few minutes old. */
    fun refreshIfStale() {
        // A fetch already on its way (as just after unlocking) is fresh enough.
        if (System.currentTimeMillis() - loadedAt > 5 * 60_000 && !fetching.isLocked) refresh()
        if (phase == Phase.Ready && !demoMode) {
            calendar.refreshIfStale()
            notes.refreshIfStale()
            docs.refreshIfStale()
            chats.refreshIfStale()
            if (shared?.owed == true) republish()
            if (sharedNotes?.owed == true) notes.republish()
        }
    }

    private var loadedAt = 0L

    /** The phone is on a network again, or on Tailscale. */
    fun reconnected() {
        if (phase != Phase.Ready || demoMode) return
        calendar.reconnected()
        notes.reconnected()
        docs.reconnected()
        // The list getting through also brings the chat up to date, and with it what waits to be sent.
        chats.refreshList()
    }

    /** Fetches the ledger again. */
    fun refresh() {
        if (phase != Phase.Ready || demoMode) return
        scope.launch { loadFinance() }
    }

    /** Locks the app, not the server: the master key leaves memory until a fingerprint brings it back. */
    fun lockApp() {
        if (phase != Phase.Ready || demoMode) return
        closeLocally()
        phase = Phase.Locked
        promptOnLocked = true
    }

    /**
     * Locks every vault on the server and the app with them; a fingerprint opens
     * both again. The app locks first, so it is locked even if the server can't
     * be reached. The widget is emptied too: this is the way to close everything.
     */
    fun lockServer() {
        val api = api
        if (!demoMode) clearShared()
        closeLocally()
        phase = Phase.Locked
        if (demoMode || api == null) return
        run {
            try {
                api.lock()
            } catch (e: Exception) {
                throw IllegalStateException("Locked on this phone, but the server couldn't be reached to lock it there.")
            }
        }
    }

    /**
     * Whether [passphrase] is the one this server was set up with. Only a check:
     * the key it makes is compared here, on the phone, with the one that opened
     * the app. The server is asked only for its salt and costs, so a wrong try is
     * never counted, and nothing is locked, signed out or kept.
     */
    suspend fun checkPassphrase(passphrase: String): PassphraseCheck {
        if (demoMode) {
            kotlinx.coroutines.delay(600)
            return if (passphrase == DemoPassphrase) PassphraseCheck.Right else PassphraseCheck.Wrong
        }
        if (masterKey == null) return PassphraseCheck.Failed("Nuo is locked.")
        return try {
            val params = ServerApi(address, serverKey = KeptServerKey()).kdf() ?: return PassphraseCheck.Failed("This server isn't set up any more.")
            // Copied only now, so a lock while the server was slow leaves no key behind: a lock wipes the original.
            val real = masterKey?.copyOf() ?: return PassphraseCheck.Failed("Nuo is locked.")
            try {
                withContext(Dispatchers.Default) {
                    val typed = params.masterKey(passphrase, argon2)
                    val same = java.security.MessageDigest.isEqual(typed, real)
                    typed.fill(0)
                    if (same) PassphraseCheck.Right else PassphraseCheck.Wrong
                }
            } finally {
                real.fill(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Unreachable) {
            PassphraseCheck.Failed("Couldn't reach the server, which the check needs. Make sure Tailscale is on, then try again.")
        } catch (e: Exception) {
            PassphraseCheck.Failed(describe(e))
        }
    }

    /** Forgets the server and this phone's pairing; the address screen comes back. */
    fun forget() {
        // No more pushes to a phone signed out: best effort, on its way out.
        api?.let { old -> scope.launch { runCatching { pushToken()?.let { old.forgetPushDevice(it) } } } }
        // Deleting the Keystore entry can take a while on StrongBox: off the main thread.
        // The ledger, calendar and chats kept on the phone go too, after any write already on its way.
        scope.launch(cacheWriter) { runCatching { cache.clear() } }
        for (file in listOf(calendarFile, calendarCopyFile, calendarChangesFile, notesCopyFile, notesChangesFile)) scope.launch(cacheWriter) { runCatching { file.clear() } }
        docFiles?.let { f -> scope.launch(cacheWriter) { runCatching { f.clear() } } }
        chatCache.clear()
        clearShared()
        scope.launch(Dispatchers.IO) { store.clearCredentials() }
        pairing++
        toldOther = null
        store.address = null
        store.serverKey.fingerprint = null
        closeLocally()
        api = null
        error = null
        phase = Phase.Connect("")
    }

    /** The server's own version; null while it can't be asked, or if it's too old to say. */
    suspend fun serverVersion(): String? = if (demoMode) null else try {
        api?.status()?.version
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** Drops the master key and everything loaded with it. */
    private fun closeLocally() {
        generation++
        current?.cancel()
        current = null
        masterKey?.fill(0)
        masterKey = null
        healthOpen = null
        finance = FinanceState.Loading
        sync = LedgerSync.Syncing
        syncProblem = null
        ledgerAsOf = null
        resync?.cancel()
        resync = null
        settings = null
        settingsError = null
        computers = null
        computersError = null
        computerCode = null
        computerAdded = null
        busy = false
        chats.reset()
        chatCache.close()
        calendar.reset()
        notes.reset()
        docs.reset()
    }

    /** Asks which computers are paired. One that wasn't there before has used the code, which goes. */
    suspend fun refreshComputers() {
        if (demoMode) {
            computers = computers ?: listOf(Computer("1", "Laptop", 1_798_000_000_000))
            return
        }
        val gen = generation
        try {
            val now = server { it.computers() }
            if (gen != generation) return
            val before = computers
            computers = now
            computersError = null
            if (computerCode != null && before != null) {
                now.firstOrNull { c -> before.none { it.id == c.id } }?.let {
                    computerCode = null
                    computerAdded = it.name
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignedOut) {
        } catch (e: Exception) {
            if (gen == generation) computersError = describe(e)
        }
    }

    /** Gets a code to type on a computer, which pairs it. */
    fun addComputer() = run {
        computerAdded = null
        if (demoMode) {
            computerCode = ComputerCode.lasting("K7PM4XQD", 300)
            return@run
        }
        // First, so the one the code pairs is known to be new.
        computers = server { it.computers() }
        val (code, seconds) = server { it.computerCode() }
        computerCode = ComputerCode.lasting(code, seconds)
    }

    /** The code has run out. */
    fun endComputerCode() { computerCode = null }

    fun removeComputer(id: String) = run {
        computerAdded = null
        if (!demoMode) {
            try {
                server { it.removeComputer(id) }
            } catch (e: ServerError) {
                // Gone already is what was wanted.
                if (e.code != "computer_not_found") throw e
            }
        }
        computers = computers?.filter { it.id != id }
    }

    /** Reads the settings. Not behind [busy], so it isn't dropped while another action runs. */
    fun loadSettings() {
        if (demoMode) {
            settings = settings ?: ServerSettings(false, null, null, readingSupported = true, transcriptionSupported = true, pushSupported = true)
            return
        }
        val gen = generation
        settingsError = null
        scope.launch {
            try {
                var s = server { it.settings() }
                // Nuo reads the calendar in the phone's time zone: the server learns it, and again after a move.
                val zone = phoneZone()
                if (s.timeZoneSupported && s.timeZone != zone && gen == generation) {
                    s = runCatching { server { it.updateSettings(mapOf("time_zone" to zone)) } }.getOrDefault(s)
                }
                if (gen == generation) settings = s
            } catch (e: SignedOut) {
            } catch (e: Exception) {
                if (gen == generation) settingsError = describe(e)
            }
        }
    }

    /** Saves the fields given; a null value clears that field. Calls [onDone] once saved. */
    fun saveSettings(changes: Map<String, Any?>, onDone: () -> Unit = {}) = run {
        settings = if (demoMode) {
            val s = settings ?: ServerSettings(false, null, null, readingSupported = true, transcriptionSupported = true, compactionSupported = true, pushSupported = true)
            val text = changes.mapValues { it.value as? String }
            // As the server does: a new model starts at its own default level.
            fun level(key: String, model: String, old: String?) = when {
                key in changes -> text[key]
                model in changes -> null
                else -> old
            }
            ServerSettings(
                apiKeySet = if ("openrouter_api_key" in changes) text["openrouter_api_key"] != null else s.apiKeySet,
                chatModel = if ("chat_model" in changes) text["chat_model"] else s.chatModel,
                titleModel = if ("title_model" in changes) text["title_model"] else s.titleModel,
                chatReasoning = level("chat_reasoning", "chat_model", s.chatReasoning),
                titleReasoning = when {
                    "title_reasoning" in changes -> text["title_reasoning"]
                    // Titles follow the chat model when none is set.
                    "title_model" in changes || ("chat_model" in changes && (if ("title_model" in changes) text["title_model"] else s.titleModel) == null) -> null
                    else -> s.titleReasoning
                },
                searchModel = if ("search_model" in changes) text["search_model"] else s.searchModel,
                readingModel = if ("reading_model" in changes) text["reading_model"] else s.readingModel,
                readingSupported = s.readingSupported,
                transcriptionModel = if ("transcription_model" in changes) text["transcription_model"] else s.transcriptionModel,
                transcriptionSupported = s.transcriptionSupported,
                currency = s.currency,
                compactionModel = if ("compaction_model" in changes) text["compaction_model"] else s.compactionModel,
                compactionTokens = if ("compaction_tokens" in changes) (changes["compaction_tokens"] as? Number)?.toLong() ?: ServerSettings.DefaultCompactionTokens else s.compactionTokens,
                compactionSupported = s.compactionSupported,
                // Any key file stands in for one in the demo.
                firebaseProjectId = if ("firebase_service_account" in changes) text["firebase_service_account"]?.let { "demo-project" } else s.firebaseProjectId,
                pushSupported = s.pushSupported,
            ).let { n ->
                // Searches fall back to the title model, then the chat model: a new model
                // to search on starts at its own default level.
                n.copy(
                    searchReasoning = when {
                        "search_reasoning" in changes -> text["search_reasoning"]
                        n.searchModelUsed != s.searchModelUsed -> null
                        else -> s.searchReasoning
                    },
                    compactionReasoning = when {
                        "compaction_reasoning" in changes -> text["compaction_reasoning"]
                        n.compactionModelUsed != s.compactionModelUsed -> null
                        else -> s.compactionReasoning
                    },
                    readingReasoning = when {
                        "reading_reasoning" in changes -> text["reading_reasoning"]
                        n.readingModelUsed != s.readingModelUsed -> null
                        else -> s.readingReasoning
                    },
                )
            }
        } else server { it.updateSettings(changes) }
        onDone()
    }

    /** The reasoning levels [modelId] takes, when it is in OpenRouter's list and can reason. */
    fun levelsOf(modelId: String?): ReasoningLevels? =
        modelId?.let { id -> (models as? ModelsState.Loaded)?.models?.firstOrNull { it.id == id }?.reasoning }

    /** Fetches the models dictation can use, once per run of the app unless it failed. */
    fun loadSpeechModels(force: Boolean = false) {
        if (demoMode || (speechModels is ModelsState.Loaded && !force)) return
        scope.launch {
            speechModels = ModelsState.Loading
            speechModels = try {
                ModelsState.Loaded(OpenRouter.speechModels())
            } catch (e: Exception) {
                ModelsState.Failed(describe(e))
            }
        }
    }

    /** Fetches OpenRouter's model list, once per run of the app unless it failed. */
    fun loadModels(force: Boolean = false) {
        if (demoMode || (models is ModelsState.Loaded && !force)) return
        scope.launch {
            models = ModelsState.Loading
            models = try {
                ModelsState.Loaded(OpenRouter.models())
            } catch (e: Exception) {
                ModelsState.Failed(describe(e))
            }
        }
    }

    // Goals. Each change goes to the server first; the ledger updates with what it sends back.

    fun createGoal(name: String, target: BigDecimal, currency: String, series: Series, onDone: (Goal) -> Unit = {}) = run {
        val goal = if (demoMode) {
            val goals = (finance as? FinanceState.Loaded)?.ledger?.goals.orEmpty()
            Goal((goals.maxOfOrNull { it.id } ?: 0) + 1, name, target, BigDecimal.ZERO, series, currency)
        } else try {
            server { it.createGoal(name, target, currency, series) }
        } catch (e: Unreachable) {
            // It may have been made before the answer got lost: show what the server has, so a retry doesn't make it twice.
            refresh()
            throw e
        }
        updateLedger { it.copy(goals = it.goals + goal) }
        onDone(goal)
    }

    /** Saves what differs between [g] and [was]: its name, price, currency and colour. */
    fun updateGoal(g: Goal, was: Goal, onDone: () -> Unit = {}) = run {
        val saved = if (demoMode) g else server {
            it.updateGoal(
                g.id,
                name = g.name.takeIf { it != was.name },
                target = g.target.takeIf { it.compareTo(was.target) != 0 },
                currency = g.currency.takeIf { it != was.currency },
                series = g.series.takeIf { it != was.series },
            )
        }
        updateGoalInLedger(saved)
        onDone()
    }

    /**
     * Puts [amount] of a product towards a goal, in the product's currency; 0
     * takes it off. Other goals' warnings can change with it, so the ledger is
     * fetched again.
     */
    fun setGoalSource(goalId: Long, productId: Long, amount: BigDecimal, onDone: () -> Unit = {}) = setGoalSources(goalId, listOf(SourceSet(productId, amount)), onDone)

    /**
     * Several accounts towards one goal at once, each with its amount in its own
     * currency. They go one by one; if one fails, the ledger is fetched again so
     * it shows the ones that landed.
     */
    fun setGoalSources(goalId: Long, amounts: List<SourceSet>, onDone: () -> Unit = {}) = run {
        try {
            for (s in amounts) {
                val gone = if (s.units != null) s.units.signum() == 0 else s.amount.signum() == 0
                val goal = if (demoMode) demoGoalSource(goalId, s)
                else server { if (gone) it.removeGoalSource(goalId, s.productId) else it.setGoalSource(goalId, s.productId, s.amount, s.units) }
                updateGoalInLedger(goal)
            }
        } catch (e: Exception) {
            if (!demoMode && e !is SignedOut) refresh()
            throw e
        }
        if (!demoMode) refresh()
        onDone()
    }

    /** What the server would make of one source, for a demo. */
    private fun demoGoalSource(goalId: Long, set: SourceSet): Goal {
        val (productId, amount, units) = set
        val l = (finance as? FinanceState.Loaded)?.ledger
        val g = l?.goal(goalId) ?: throw ServerError(404, "goal_not_found", null)
        val p = l.products.firstOrNull { it.id == productId }
        demoCheck(p != null, "there is no such product")
        demoCheck(g.source(productId) != null || !p!!.archived, "an archived product can't start feeding a goal")
        demoCheck(l.assetClasses.none { it.id == p!!.assetClassId && it.isLiability }, "a debt can't feed a goal")
        demoCheck(amount.signum() >= 0, "the amount can't be below 0")
        demoCheck(units == null || units.signum() >= 0, "units can't be below 0")
        val worth = units?.let { u -> GoalMath.unitPrice(l, productId)?.let { GoalMath.worth(u, it) } }
        demoCheck(units == null || units.signum() == 0 || worth != null || amount.signum() > 0, "this product has no snapshot with a quantity to price its units: give an amount too")
        val gone = if (units != null) units.signum() == 0 else amount.signum() == 0
        val value = worth ?: amount
        val rest = g.sources.filter { it.productId != productId }
        return g.copy(
            sources = if (gone) rest
            else rest + (
                g.source(productId)?.copy(amount = value, units = units)
                    ?: GoalSource((l.goals.flatMap { it.sources }.maxOfOrNull { it.id } ?: 0) + 1, productId, value, p!!.currency, null, units = units)
                ),
        )
    }

    private fun updateGoalInLedger(g: Goal) = updateLedger { l -> l.copy(goals = l.goals.map { if (it.id == g.id) g else it }) }

    /** A product that feeds goals changed: what they've saved, and the warnings, come from the server again. */
    private fun goalsMayMove(productId: Long) {
        if (!demoMode && ledgerNow.goalsFedBy(productId).isNotEmpty()) refresh()
    }

    fun deleteGoal(id: Long, onDone: () -> Unit = {}) = run {
        if (!demoMode) server { it.deleteGoal(id) }
        updateLedger { l -> l.copy(goals = l.goals.filter { it.id != id }) }
        onDone()
    }

    /** Makes [code] the main currency. The ledger comes again, with that currency's rates. */
    fun setMainCurrency(code: String, onDone: () -> Unit = {}) = run {
        if (demoMode) {
            settings = (settings ?: ServerSettings(false, null, null, pushSupported = true)).copy(currency = code)
        } else {
            settings = server { it.updateSettings(mapOf("currency" to code)) }
            loadFinance()
            // The figures are still in the old currency: say so, rather than relabel them.
            if (sync == LedgerSync.Failed) throw IllegalStateException(syncProblem ?: "Couldn't fetch the ledger in $code.")
        }
        updateLedger { it.copy(currency = code) }
        onDone()
    }

    // Holdings. Like goals: each change goes to the server first, and the
    // ledger takes the row it sends back. A demo applies them in memory.

    fun saveAssetClass(c: AssetClass, onDone: (AssetClass) -> Unit = {}) = run {
        val saved = if (demoMode) {
            demoCheck(ledgerNow.assetClasses.none { it.id != c.id && it.name == c.name }, "an asset class with that name already exists")
            demoCheck(!c.isLiability || ledgerNow.products.none { p -> p.assetClassId == c.id && ledgerNow.goalsFedBy(p.id).isNotEmpty() }, "its products feed goals, so it can't become a debt")
            if (c.id != 0L) c else c.copy(id = nextId(ledgerNow.assetClasses.map { it.id }), sortOrder = (ledgerNow.assetClasses.maxOfOrNull { it.sortOrder } ?: -1) + 1)
        } else holding(c.id) { it.saveAssetClass(c) }
        updateLedger { l -> l.copy(assetClasses = l.assetClasses.upsert(saved) { it.id }.sortedWith(compareBy({ it.sortOrder }, { it.id }))) }
        onDone(saved)
    }

    fun saveInstitution(i: Institution, onDone: (Institution) -> Unit = {}) = run {
        val saved = if (demoMode) {
            demoCheck(ledgerNow.institutions.none { it.id != i.id && it.name == i.name }, "an institution with that name already exists")
            if (i.id != 0L) i else i.copy(id = nextId(ledgerNow.institutions.map { it.id }))
        } else holding(i.id) { it.saveInstitution(i) }
        updateLedger { l -> l.copy(institutions = l.institutions.upsert(saved) { it.id }.sortedWith(compareBy({ it.name }, { it.id }))) }
        onDone(saved)
    }

    fun saveProduct(p: Product, onDone: (Product) -> Unit = {}) = run {
        val saved = if (demoMode) {
            // As the server: a product that feeds goals keeps its currency and can't become a debt.
            val was = ledgerNow.products.firstOrNull { it.id == p.id }
            if (was != null && ledgerNow.goalsFedBy(p.id).isNotEmpty()) {
                demoCheck(was.currency == p.currency, "it feeds goals, so its currency can't change")
                demoCheck(ledgerNow.assetClasses.none { it.id == p.assetClassId && it.isLiability }, "it feeds goals, so it can't become a debt")
            }
            if (p.id != 0L) p else p.copy(id = nextId(ledgerNow.products.map { it.id }))
        } else holding(p.id) { it.saveProduct(p) }
        updateLedger { l -> l.copy(products = l.products.upsert(saved) { it.id }) }
        goalsMayMove(saved.id)
        onDone(saved)
    }

    fun saveSnapshot(snap: Snapshot, onDone: (Snapshot) -> Unit = {}) = run {
        val saved = if (demoMode) {
            demoCheck(ledgerNow.snapshots.none { it.productId == snap.productId && it.date == snap.date && it.id != snap.id }, "this product already has a snapshot on that date")
            if (snap.id != 0L) snap else snap.copy(id = nextId(ledgerNow.snapshots.map { it.id }))
        } else holding(snap.id) { it.saveSnapshot(snap) }
        updateLedger { l -> l.copy(snapshots = l.snapshots.upsert(saved) { it.id }.sortedWith(compareBy({ it.date }, { it.productId }))) }
        goalsMayMove(saved.productId)
        onDone(saved)
    }

    /** A new colour on a top-level category is its sub-categories' too. */
    fun saveCategory(c: Category, onDone: (Category) -> Unit = {}) = run {
        val saved = if (demoMode) {
            demoCheck(ledgerNow.categories.none { it.id != c.id && it.parentId == c.parentId && it.name == c.name }, "a category with that name already exists")
            val parent = c.parentId?.let { p -> ledgerNow.categories.first { it.id == p } }
            val placed = if (parent != null) c.copy(kind = parent.kind, series = parent.series) else c
            if (c.id != 0L) placed else placed.copy(id = nextId(ledgerNow.categories.map { it.id }))
        } else holding(c.id) { it.saveCategory(c) }
        updateLedger { l ->
            val cats = l.categories.upsert(saved) { it.id }
                .map { if (saved.parentId == null && it.parentId == saved.id) it.copy(series = saved.series) else it }
            l.copy(categories = cats.sortedWith(compareBy({ it.kind }, { it.name }, { it.id })))
        }
        if (c.id == 0L) createdCategory = saved.id
        onDone(saved)
    }

    /** A category only for spending or income, and of its own kind; id 0 makes a new one. */
    fun saveTransaction(t: Transaction, was: Transaction? = null, onDone: (Transaction) -> Unit = {}) = run {
        val saved = if (demoMode) {
            val kind = t.categoryId?.let { id -> ledgerNow.categories.firstOrNull { it.id == id }?.kind }
            demoCheck(t.categoryId == null || (kind != null && kind.name == t.kind.name), "that category doesn't fit this transaction")
            demoCheck(t.amount.signum() != 0, "amount can't be zero")
            if (t.id != 0L) t else t.copy(id = nextId(ledgerNow.transactions.map { it.id }))
        } else holding(t.id) { it.saveTransaction(t, was) }
        updateLedger { l -> l.copy(transactions = l.transactions.upsert(saved) { it.id }) }
        onDone(saved)
    }

    /** Only this one: the other side of a transfer or trade stays. */
    fun deleteTransaction(id: Long, onDone: () -> Unit = {}) = run {
        if (!demoMode) holding(id) { it.deleteHolding("transactions", id) }
        updateLedger { l -> l.copy(transactions = l.transactions.filter { it.id != id }) }
        onDone()
    }

    /** A sub-category's transactions move up to its parent; a top-level one's become uncategorised. */
    fun deleteCategory(id: Long, onDone: () -> Unit = {}) = run {
        if (demoMode) demoCheck(ledgerNow.categories.none { it.parentId == id }, "it has sub-categories: delete them first")
        else holding(id) { it.deleteHolding("categories", id) }
        updateLedger { l ->
            val parent = l.categories.firstOrNull { it.id == id }?.parentId
            l.copy(
                categories = l.categories.filter { it.id != id },
                transactions = l.transactions.map { if (it.categoryId == id) it.copy(categoryId = parent) else it },
            )
        }
        onDone()
    }

    /** Only one that holds no products; the server says so otherwise. */
    fun deleteInstitution(id: Long, onDone: () -> Unit = {}) = run {
        if (demoMode) demoCheck(ledgerNow.products.none { it.institutionId == id }, "it still holds products: move or delete them first")
        else holding(id) { it.deleteHolding("institutions", id) }
        updateLedger { l -> l.copy(institutions = l.institutions.filter { it.id != id }) }
        onDone()
    }

    fun deleteAssetClass(id: Long, onDone: () -> Unit = {}) = run {
        if (demoMode) demoCheck(ledgerNow.products.none { it.assetClassId == id }, "products are still in it: move them to another class first")
        else holding(id) { it.deleteHolding("asset_classes", id) }
        updateLedger { l -> l.copy(assetClasses = l.assetClasses.filter { it.id != id }) }
        onDone()
    }

    /** Its snapshots and transactions go with it. */
    fun deleteProduct(id: Long, onDone: () -> Unit = {}) = run {
        if (!demoMode) holding(id) { it.deleteHolding("products", id) }
        // The server deletes the goal sources it fed with it.
        goalsMayMove(id)
        updateLedger { l ->
            l.copy(
                goals = l.goals.map { g -> g.copy(sources = g.sources.filter { it.productId != id }) },
                products = l.products.filter { it.id != id },
                snapshots = l.snapshots.filter { it.productId != id },
                transactions = l.transactions.filter { it.productId != id },
            )
        }
        onDone()
    }

    fun deleteSnapshot(id: Long, onDone: () -> Unit = {}) = run {
        if (!demoMode) holding(id) { it.deleteHolding("snapshots", id) }
        ledgerNow.snapshots.firstOrNull { it.id == id }?.let { goalsMayMove(it.productId) }
        updateLedger { l -> l.copy(snapshots = l.snapshots.filter { it.id != id }) }
        onDone()
    }

    /** Undoes one of Nuo's changes on the server, then fetches the ledger without it. A demo only marks it. */
    fun revertRecord(id: Long) = run {
        if (!demoMode) try {
            server { it.revertRecord(id) }
        } catch (e: Unreachable) {
            // It may have gone through all the same.
            refresh()
            throw e
        } catch (e: ServerError) {
            // Undone already, from the chat or another phone: as asked.
            if (e.code != "already_reverted") throw e
        }
        updateLedger { l -> l.copy(records = l.records.map { if (it.id == id) it.copy(reverted = true) else it }) }
        refresh()
    }

    private val ledgerNow: Ledger get() = (finance as FinanceState.Loaded).ledger

    /**
     * A holdings call. A new row whose answer got lost may have been made, and
     * a row that is gone was removed elsewhere: either way the ledger is fetched
     * again, so what is on screen is what the server has.
     */
    private suspend fun <T> holding(id: Long, call: suspend (ServerApi) -> T): T = try {
        server(call)
    } catch (e: Unreachable) {
        if (id == 0L) refresh()
        throw e
    } catch (e: ServerError) {
        if (e.code == "holding_not_found") refresh()
        throw e
    }

    private fun demoCheck(ok: Boolean, why: String) {
        if (!ok) throw ServerError(409, "holding_conflict", why)
    }

    private fun nextId(ids: List<Long>) = (ids.maxOrNull() ?: 0) + 1

    private fun <T> List<T>.upsert(row: T, id: (T) -> Long): List<T> =
        if (any { id(it) == id(row) }) map { if (id(it) == id(row)) row else it } else this + row

    // Internals.

    /** Goes up with every change made here, so a refresh fetched before one can't undo it. */
    private var edits = 0

    private fun updateLedger(change: (Ledger) -> Ledger) {
        edits++
        // Once the changes settle, fetch the ledger again, so the one kept on the phone has them.
        if (!demoMode && phase == Phase.Ready) {
            resync?.cancel()
            resync = scope.launch {
                kotlinx.coroutines.delay(ResyncAfterMs)
                loadFinance()
            }
        }
        // A demo works out goals as the server would: any change can move what a goal has saved.
        (finance as? FinanceState.Loaded)?.let { finance = FinanceState.Loaded(change(it.ledger).let { l -> if (demoMode) GoalMath.recompute(l) else l.valued() }) }
        followCurrency()
    }

    /** Money shows in the ledger's main currency. */
    private fun followCurrency() {
        (finance as? FinanceState.Loaded)?.let { Money.main = it.ledger.currency }
    }

    private suspend fun keep(credentials: Credentials) {
        try {
            withContext(Dispatchers.IO) { store.write(credentials) }
        } catch (e: NeedsAuthentication) {
            // Writing under the Keystore key needs a recent authentication too.
            if (!authenticate("Keep Nuo paired")) throw NotKept()
            withContext(Dispatchers.IO) { store.write(credentials) }
        }
    }

    private suspend fun open(token: String, key: ByteArray) {
        api = ServerApi(address, token, KeptServerKey())
        masterKey = key
        phase = Phase.Ready
        // In the background: the app is open already, and actions shouldn't wait on a ledger of a few MB.
        // The one kept on the phone shows meanwhile, if there is one.
        scope.launch { showCached() }
        scope.launch { loadFinance() }
        chats.refreshList()
        chats.openMain()
        scope.launch { registerPush() }
    }

    /**
     * Tells the server where to push notifications, each time the app opens:
     * Firebase may have given the phone a new token since. A server from
     * before push says it doesn't know the call, which is fine.
     */
    private suspend fun registerPush() {
        if (demoMode) return
        val gen = generation
        val token = pushToken() ?: return
        if (gen != generation) return
        runCatching { api?.registerPushDevice(token) }
    }

    /** Shows the ledger kept on the phone, unless the server's came first. */
    private suspend fun showCached() {
        val gen = generation
        val key = masterKey?.copyOf() ?: return
        val cached = withContext(Dispatchers.IO) {
            try {
                cache.read(key)?.let { it.savedAt to LedgerJson.parse(it.json, currency = it.currency) }
            } catch (e: Exception) {
                null
            } finally {
                key.fill(0)
            }
        } ?: return
        if (gen != generation || finance is FinanceState.Loaded) return
        finance = FinanceState.Loaded(cached.second)
        ledgerAsOf = cached.first.takeIf { it > 0 }
        followCurrency()
    }

    /** Keeps what the server sent on the phone, for the next time the app opens. */
    private fun keepCached(json: JsonObject, currency: String) {
        val key = masterKey?.copyOf() ?: return
        val gen = generation
        val savedAt = System.currentTimeMillis()
        scope.launch(cacheWriter) {
            try {
                // Locked or forgotten since: nothing more is written.
                if (gen == generation) cache.write(key, CachedLedger(json, currency, savedAt))
            } catch (e: Exception) {
                // Only a head start is lost: the next open waits on the server instead.
            } finally {
                key.fill(0)
            }
        }
    }

    private val calendarKeeper = object : CalendarKeeper {
        override suspend fun read(): CalendarSnapshot? {
            val key = masterKey?.copyOf() ?: return null
            return withContext(Dispatchers.IO) { readCalendar(key) }
        }

        override fun leaveOut(calendar: Long) =
            rewriteCalendar { s -> s.copy(calendars = s.calendars.map { if (it.id == calendar) it.copy(hidden = true) else it }) }

        override fun keep(snapshot: CalendarSnapshot) {
            val key = masterKey?.copyOf() ?: return
            val gen = generation
            scope.launch(cacheWriter) {
                try {
                    // Locked or forgotten since: nothing more is written.
                    if (gen == generation) runCatching { calendarFile.write(CalendarSeal.seal(key, snapshot)) }
                    if (gen == generation) runCatching { shared?.publish(snapshot) }
                } finally {
                    key.fill(0)
                }
            }
        }
    }

    private val calendarFiles = object : CalendarFiles {
        override suspend fun copy() = read(calendarCopyFile, OfflineCalendarSeal.copy, CalendarCopy::parse)
        override suspend fun changes() = read(calendarChangesFile, OfflineCalendarSeal.changes, CalendarChanges::parse)
        override suspend fun keepCopy(copy: CalendarCopy) = write(calendarCopyFile, OfflineCalendarSeal.copy) { copy.json() }
        override suspend fun keepChanges(changes: CalendarChanges) = write(calendarChangesFile, OfflineCalendarSeal.changes) { changes.json() }
    }

    private val notesFiles = object : NotesFiles {
        override suspend fun copy() = read(notesCopyFile, OfflineNotesSeal.copy, NotesCopy::parse)
        override suspend fun changes() = read(notesChangesFile, OfflineNotesSeal.changes, NoteChanges::parse)
        override suspend fun keepCopy(copy: NotesCopy) = write(notesCopyFile, OfflineNotesSeal.copy) { copy.json() }
        override suspend fun keepChanges(changes: NoteChanges) = write(notesChangesFile, OfflineNotesSeal.changes) { changes.json() }
    }

        private suspend fun <T> read(file: SealedFile, seal: Seal, parse: (JsonObject) -> T): T? {
            val key = masterKey?.copyOf() ?: throw SignedOut()
            // In turn with the writes: after a quick lock and unlock, one may still be on its way.
            return withContext(cacheWriter) {
                try {
                    runCatching { file.read()?.let { seal.open(key, it) }?.let { parse(kotlinx.serialization.json.Json.parseToJsonElement(it.decodeToString()) as JsonObject) } }.getOrNull()
                } finally {
                    key.fill(0)
                }
            }
        }

        /** Written even if the app locks meanwhile: a change made just before is not to be lost. Forgetting the server clears after it. */
        private suspend fun write(file: SealedFile, seal: Seal, json: () -> JsonObject) {
            val key = masterKey?.copyOf() ?: throw SignedOut()
            withContext(cacheWriter + kotlinx.coroutines.NonCancellable) {
                try {
                    file.write(seal.seal(key, json().toString().toByteArray()))
                } finally {
                    key.fill(0)
                }
            }
        }

    /** Changes the calendar kept on the phone, and with it what the widget shows. */
    private fun rewriteCalendar(change: (CalendarSnapshot) -> CalendarSnapshot) {
        val key = masterKey?.copyOf() ?: return
        val gen = generation
        scope.launch(cacheWriter) {
            try {
                val now = readCalendar(key.copyOf())?.let(change) ?: return@launch
                if (gen == generation) runCatching { calendarFile.write(CalendarSeal.seal(key, now)) }
                if (gen == generation) runCatching { shared?.publish(now) }
            } finally {
                key.fill(0)
            }
        }
    }

    /** The calendar kept on the phone, null if there's none it can read. Wipes [key]. */
    private fun readCalendar(key: ByteArray): CalendarSnapshot? = try {
        runCatching { calendarFile.read()?.let { CalendarSeal.open(key, it) } }.getOrNull()
    } finally {
        key.fill(0)
    }

    /** Empties what the widget shows, after any write already on its way, and what other apps were handed. */
    private fun clearShared() {
        scope.launch(cacheWriter) { runCatching(clearHandedOver) }
        sharedNotes?.let { notesShared -> scope.launch(cacheWriter) { runCatching { notesShared.clear() } } }
        val shared = shared ?: return
        scope.launch(cacheWriter) { runCatching { shared.clear() } }
    }

    /**
     * Writes what the widget shows again from the calendar kept on the phone,
     * as when a widget has just been placed or its setting changed. While the
     * app is locked there's no key to read it with, so it waits for the next sync.
     */
    fun republish() {
        if (demoMode) return
        notes.republish()
        val key = masterKey?.copyOf() ?: return
        val gen = generation
        // Read in turn with the writes, so an older calendar can't replace a newer one.
        scope.launch(cacheWriter) {
            val kept = readCalendar(key)
            if (gen == generation) runCatching { if (kept != null) shared?.publish(kept) else shared?.clear() }
        }
    }

    /** A fetch after changes made here, so the ledger kept on the phone has them too. */
    private var resync: kotlinx.coroutines.Job? = null

    /** One fetch at a time, so overlapping refreshes can't finish out of order. */
    private val fetching = Mutex()

    /** Writes and clears of the ledger kept on the phone, one at a time and in order. */
    private val cacheWriter = Dispatchers.IO.limitedParallelism(1)

    private suspend fun loadFinance() {
        // Asked for before a lock or sign-out: by the time its turn comes, it is not wanted.
        val gen = generation
        fetching.withLock { if (gen == generation) fetchLedger() }
    }

    private suspend fun fetchLedger() {
        val gen = generation
        val editsBefore = edits
        // A refresh keeps showing the old ledger while the new one comes.
        if (finance !is FinanceState.Loaded) finance = FinanceState.Loading
        sync = LedgerSync.Syncing
        var json: JsonObject? = null
        var currency = "EUR"
        val loaded = try {
            // The main currency first: the ledger's totals are shown in it.
            // Without settings, the last main currency known still gets the ledger.
            val s = try { server { it.settings() } } catch (e: SignedOut) { throw e } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (s != null && gen == generation) settings = s
            currency = s?.currency ?: settings?.currency ?: (finance as? FinanceState.Loaded)?.ledger?.currency ?: "EUR"
            val raw = server { it.ledgerJson() }
            json = raw
            FinanceState.Loaded(withContext(Dispatchers.Default) { LedgerJson.parse(raw, currency = currency) })
        } catch (e: SignedOut) {
            return
        } catch (e: CancellationException) {
            // A newer resync took over: it says how things stand.
            throw e
        } catch (e: Exception) {
            FinanceState.Failed(describe(e))
        }
        if (gen != generation) return
        // Fetched before a change made here: it would undo it, so fetch again.
        if (edits != editsBefore) return fetchLedger()
        sync = if (loaded is FinanceState.Loaded) LedgerSync.Synced else LedgerSync.Failed
        syncProblem = (loaded as? FinanceState.Failed)?.message
        // A refresh that fails keeps the ledger on screen; the warning in the header says why.
        if (loaded is FinanceState.Failed && finance is FinanceState.Loaded) return
        finance = loaded
        followCurrency()
        if (loaded is FinanceState.Loaded) {
            // Nothing changed here since this fetch began: a resync still waiting would fetch the same.
            if (resync?.isActive == true && edits == editsBefore && resync !== kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]) {
                resync?.cancel()
                resync = null
            }
            loadedAt = System.currentTimeMillis()
            ledgerAsOf = loadedAt
            json?.let { keepCached(it, currency) }
        }
    }

    /**
     * Runs [call] against the server, unlocking it first if it restarted and
     * locked its vaults. A rejected token means another phone paired since:
     * this one goes back to pairing.
     */
    private suspend fun <T> server(call: suspend (ServerApi) -> T): T {
        val api = api ?: throw IllegalStateException("not paired")
        val gen = generation
        return try {
            call(api)
        } catch (e: ServerError) {
            val key = masterKey
            when {
                // Only if nothing locked the app meanwhile: a lock must not be undone by a load that was already on its way.
                e.code == "locked" && key != null && gen == generation -> { api.unlock(key); call(api) }
                e.code == "unauthorized" && gen == generation -> {
                    withContext(Dispatchers.IO) { store.clearCredentials() }
                    // Signed out from elsewhere, as when this phone was lost: the widget shows nothing more.
                    clearShared()
                    closeLocally()
                    phase = Phase.Pair(address, "Another phone was paired with this server, so this one was signed out. Enter the passphrase to pair it again.")
                    throw SignedOut()
                }
                else -> throw e
            }
        }
    }

    /** Runs an action on the main scope, with [busy] on while it runs and any failure in [error]. */
    private fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        // Started only once recorded: on Main.immediate a quick action would otherwise finish before [current] is set.
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val me = coroutineContext[kotlinx.coroutines.Job]
            try {
                action()
                retryAt = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancelled by a lock or sign-out: whatever it was doing no longer matters.
                throw e
            } catch (e: Cancelled) {
            } catch (e: NotKept) {
                error = "Nuo needs your fingerprint or screen lock to keep its key on this phone. Try again."
            } catch (e: SignedOut) {
            } catch (e: KeyInvalidated) {
                withContext(Dispatchers.IO) { store.clearCredentials() }
                phase = Phase.Pair(address, "Your fingerprints, face or screen lock changed, so Nuo needs the passphrase again.")
            } catch (e: Exception) {
                if (e is ServerError && e.code == "too_many_attempts") {
                    val secs = e.detail?.filter { it.isDigit() }?.toLongOrNull() ?: 1
                    retryAt = System.currentTimeMillis() + secs * 1000
                }
                error = describe(e)
            } finally {
                // A newer action may have started since this one was cancelled: only clear what is still ours.
                if (current === me) {
                    busy = false
                    current = null
                }
            }
        }
        current = job
        job.start()
    }

    /** Conversations with Nuo, through this session's server. */
    var chats: Chats = Chats(
        object : ChatBackend {
            // What comes from the server is kept on the phone as it comes, unless the app locked meanwhile.
            override suspend fun conversations() = keeping({ it.conversationsJson() }, chatCache::keepList).let(ChatJson::summaries)
            override suspend fun conversation(id: Long) = keeping({ it.conversationJson(id) }, chatCache::keep).let(ChatJson::conversation)
            override suspend fun main() = keeping({ it.mainConversationJson() }) { json -> json?.let(chatCache::keep) }?.let(ChatJson::conversation)
            private suspend fun <T> keeping(fetch: suspend (ServerApi) -> T, keep: (T) -> Unit): T {
                val gen = generation
                return server(fetch).also { if (gen == generation) keep(it) }
            }
            override suspend fun checks() = server { it.checks() }
            override suspend fun cancelCheck(id: Long) = server { it.cancelCheck(id) }
            override suspend fun tasks(closed: Boolean) = server { it.tasks(closed) }
            override suspend fun updateTask(id: Long, status: String?, note: String?, nextStep: String?, title: String?) =
                server { it.updateTask(id, status, note, nextStep, title) }
            override suspend fun markRead(id: Long, through: Long?) = server { it.markRead(id, through) }
            override suspend fun makeWay(id: Long, turn: Long) = server { it.makeWay(id, turn) }
            override suspend fun compact(id: Long) = server { it.compact(id) }
            override suspend fun reset(id: Long) = server { it.reset(id) }
            override suspend fun keepGoing(id: Long, turn: Long) = server { it.keepGoing(id, turn) }
            override suspend fun stop(id: Long, turn: Long) = server { it.stopTurn(id, turn) }
            override suspend fun search(query: String) = server { it.search(query) }
            override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean) =
                server { it.chat(conversationId, message, attachments, dictated) }
            override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit) =
                server { it.chatStream(conversationId, message, attachments, dictated, onEvent) }
            override suspend fun transcribe(audio: ByteArray, mediaType: String) = server { it.transcribe(audio, mediaType) }
            override suspend fun rename(id: Long, title: String) = server { it.renameConversation(id, title) }
            override suspend fun delete(id: Long) = server { it.deleteConversation(id) }
            override suspend fun file(conversationId: Long, fileId: Long) = server { it.file(conversationId, fileId) }
            override suspend fun memories(deleted: Boolean) = server { it.memories(deleted) }
            override suspend fun memory(id: Long) = server { it.memory(id) }
            override suspend fun createMemory(text: String, summary: String, pinned: Boolean, computers: Boolean?) = server { it.createMemory(text, summary, pinned, computers) }
            override suspend fun editMemory(id: Long, text: String, summary: String, pinned: Boolean, computers: Boolean?) = server { it.editMemory(id, text, summary, pinned, computers) }
            override suspend fun deleteMemory(id: Long) = server { it.deleteMemory(id) }
            override suspend fun restoreMemory(id: Long, versionId: Long) = server { it.restoreMemory(id, versionId) }
            override suspend fun skills(deleted: Boolean) = server { it.skills(deleted) }
            override suspend fun skill(id: Long) = server { it.skill(id) }
            override suspend fun createSkill(name: String, description: String, instructions: String, computers: Boolean?) = server { it.createSkill(name, description, instructions, computers) }
            override suspend fun editSkill(id: Long, name: String, description: String, instructions: String, computers: Boolean?) = server { it.editSkill(id, name, description, instructions, computers) }
            override suspend fun deleteSkill(id: Long) = server { it.deleteSkill(id) }
            override suspend fun restoreSkill(id: Long, versionId: Long) = server { it.restoreSkill(id, versionId) }
            override suspend fun proposal(id: Long) = server { it.proposal(id) }
            override suspend fun approve(id: Long) = server { it.approveProposal(id) }
            override suspend fun reject(id: Long, note: String?) = server { it.rejectProposal(id, note) }
            override suspend fun revertRecord(id: Long) = server { it.revertRecord(id) }
            override suspend fun revertCalendarRecord(id: Long) = server { it.revertCalendarRecord(id) }
        },
        scope,
        onLedgerChanged = { refresh() },
        onCalendarChanged = { calendar.reload(); notes.reload() },
        keeper = chatCache,
    )
        private set

    /** The Calendar tab's calendars and events, from the server's calendar vault. */
    var calendar: CalendarStore = CalendarStore(
        OfflineCalendar(
            object : ServerCalendarBackend() {
                override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block)
            },
            calendarFiles,
            home = { java.time.ZoneId.of(phoneZone()) },
        ),
        scope,
        { describe(it) },
        calendarKeeper,
        unlocked = { masterKey != null },
    )
        private set

    /** The Notes tab's notes, from the calendar vault, where they can be linked to events. */
    var notes: NotesStore = NotesStore(
        OfflineNotes(
            object : ServerNotesBackend() {
                override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block)
            },
            notesFiles,
            eventId = { calendar.settled(it) },
            eventsWaiting = { calendar.waiting > 0 },
        ),
        scope,
        { describe(it) },
        unlocked = { masterKey != null },
        onShown = ::publishNotes,
    )
        private set

    private val docFiles: SealedDocs? = docsDir?.let { dir ->
        SealedDocs(dir, ::DiskSealedFile) { use ->
            val key = masterKey?.copyOf() ?: throw SignedOut()
            withContext(cacheWriter + kotlinx.coroutines.NonCancellable) { try { use(key) } finally { key.fill(0) } }
        }
    }

    /** Waits for the changes just made to be on the disk. A write that hangs isn't waited for long: then it's false. */
    suspend fun written(): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(3_000) { while (calendar.saving || notes.saving || docs.saving) kotlinx.coroutines.delay(10) } != null

    /** The docs, written on the computer and read here. */
    var docs: DocsStore = DocsStore(
        OfflineDocs(
            object : ServerDocs() {
                override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block)
            },
            docFiles ?: MemoryDocsFiles(),
        ),
        scope,
        { describe(it) },
        unlocked = { masterKey != null },
    )
        private set

    /** Looks up a parcel on the link page. */
    var parcels: com.alayshoo.nuo.ui.parcels.ParcelLookup = object : ServerParcels() {
        override suspend fun <T> call(block: suspend (DeviceApi) -> T): T = server(block)
    }
        private set

    /** Hands the notes to the widget, in turn with the other writes and only while unlocked as now. */
    private fun publishNotes(list: List<com.alayshoo.nuo.ui.notes.Note>) {
        val shared = sharedNotes ?: return
        if (demoMode) return
        val gen = generation
        scope.launch(cacheWriter) { if (gen == generation) runCatching { shared.publish(list) } }
    }

    /** The action [run] is running, so a lock or sign-out can cancel it. */
    private var current: kotlinx.coroutines.Job? = null

    private class Cancelled : Exception()
    private class NotKept : Exception()

    companion object {
        const val MinPassphrase = 12
        /** The passphrase a [demo] session takes as the right one. */
        const val DemoPassphrase = "four random words here"
        /** How long after the last change made here the ledger is fetched again. */
        private const val ResyncAfterMs = 3_000L

        /** A session that is already open on [ledger], with no server behind it: for screenshots and previews. */
        fun demo(ledger: Ledger, models: List<AiModel> = emptyList(), chats: ChatBackend? = null, speechModels: List<AiModel> = emptyList()): Session = Session(MemoryCredentialStore("http://nuo-home:8740")).apply {
            this.speechModels = ModelsState.Loaded(speechModels)
            phase = Phase.Ready
            // Demo snapshots have no server ids: number them, so each can be edited on its own.
            finance = FinanceState.Loaded(ledger.copy(snapshots = ledger.snapshots.let { all -> val top = all.maxOfOrNull { it.id } ?: 0; all.mapIndexed { i, s -> if (s.id == 0L) s.copy(id = top + i + 1) else s } }))
            followCurrency()
            this.models = ModelsState.Loaded(models)
            demoMode = true
            notes = NotesStore(
                OfflineNotes(MemoryNotesServer(com.alayshoo.nuo.ui.notes.DemoNotes.notes(java.time.LocalDateTime.now())), MemoryNotesFiles()),
                scope,
                ::describe,
            )
            docs = DocsStore(OfflineDocs(com.alayshoo.nuo.ui.docs.DemoDocs.server(java.time.LocalDateTime.now()), MemoryDocsFiles()), scope, ::describe)
            parcels = DemoParcelLookup
            sync = LedgerSync.Synced
            calendar = CalendarStore(
                MemoryCalendarBackend { today, now -> com.alayshoo.nuo.ui.calendar.DemoCalendar.calendars(now) to com.alayshoo.nuo.ui.calendar.DemoCalendar.events(today) },
                scope,
                ::describe,
            )
            if (chats != null) {
                this.chats = Chats(chats, scope)
                this.chats.refreshList()
                this.chats.openMain()
            } else {
                this.chats = Chats(NoChats, scope)
                this.chats.refreshList()
            }
        }

        /** A demo with no conversations, where sending says chat isn't set up. */
        private object NoChats : ChatBackend {
            override suspend fun conversations() = emptyList<ConversationSummary>()
            override suspend fun conversation(id: Long): Conversation = throw ServerError(404, "conversation_not_found", null)
            override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean): ChatReply = throw ServerError(503, "agent_unavailable", null)
            override suspend fun rename(id: Long, title: String) {}
            override suspend fun delete(id: Long) {}
            override suspend fun file(conversationId: Long, fileId: Long): ByteArray = throw ServerError(404, "file_not_found", null)
        }

        /** What went wrong, in words for the user. */
        fun describe(e: Throwable): String = when (e) {
            is ServerError -> when (e.code) {
                "wrong_passphrase" -> "That passphrase doesn't match this server."
                "too_many_attempts" -> "Too many tries. Wait a moment, then try again."
                "already_initialized" -> "This server was set up already. Go back and pair instead."
                // An older server refuses settings it doesn't know.
                "invalid_settings" if e.detail == "not a settings object" ->
                    "Your server doesn't have this yet. Update it to the latest version, then try again."
                "invalid_goal", "invalid_settings", "invalid_holding", "holding_conflict", "revert_conflict" ->
                    e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
                "holding_not_found" -> "That isn't on the server any more. Showing what it has now."
                "record_not_found" -> "These changes aren't on the server any more."
                "not_revertable" -> "These changes can't be undone from here."
                else -> describeProblem(e)
            }
            else -> describeProblem(e)
        }
    }

    /** What the phone keeps of Health Connect. Only while the app is unlocked: locked, there's no key to open it with. */
    fun healthStore(): com.alayshoo.nuo.health.HealthStore {
        healthOpen?.let { return it }
        return healthKept?.let { open -> masterKey?.let(open) }?.also { healthOpen = it } ?: com.alayshoo.nuo.health.MemoryHealthStore()
    }

    /** The one store while the app is unlocked: a rotation goes on with it, rather than open the file twice. */
    private var healthOpen: com.alayshoo.nuo.health.HealthStore? = null

    /** Where the Health tab backs up to: the health vault, or for a demo, memory. */
    val healthBackup: com.alayshoo.nuo.health.HealthBackupServer = object : com.alayshoo.nuo.health.HealthBackupServer {
        override suspend fun backedUp(from: java.time.LocalDate, to: java.time.LocalDate) =
            if (demoMode) demoHealth.backedUp(from, to) else server { it.healthBackup(from, to) }

        override suspend fun upload(rows: List<com.alayshoo.nuo.health.BackupRow>) =
            if (demoMode) demoHealth.upload(rows) else server { it.uploadHealth(rows) }

        override suspend fun rows(from: java.time.LocalDate, to: java.time.LocalDate) =
            if (demoMode) demoHealth.rows(from, to) else server { it.healthRows(from, to) }

        override suspend fun forget(from: java.time.LocalDate, to: java.time.LocalDate, rows: List<Pair<String, String>>) =
            if (demoMode) demoHealth.forget(from, to, rows) else server { it.forgetHealth(from, to, rows) }
    }
    private val demoHealth = com.alayshoo.nuo.health.MemoryHealthBackup()

    /** A demo session has no server: goal changes apply to the ledger in memory. */
    private var demoMode = false
    val isDemo: Boolean get() = demoMode
}
