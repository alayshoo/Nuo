package com.alayshoo.nuo.server

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.alayshoo.nuo.finance.Goal
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
) {
    var phase: Phase by mutableStateOf(Phase.Starting)
        private set
    var busy by mutableStateOf(false)
        private set
    /** What went wrong with the last action, in words for the user. */
    var error: String? by mutableStateOf(null)
        private set
    /** After too many wrong passphrases, when the server takes the next one (epoch ms). */
    var retryAt: Long? by mutableStateOf(null)
        private set
    var finance: FinanceState by mutableStateOf(FinanceState.Loading)
        private set
    var settings: ServerSettings? by mutableStateOf(null)
        private set
    var models: ModelsState by mutableStateOf(ModelsState.Loading)
        internal set

    val address: String get() = store.address.orEmpty()

    /** Set when the app starts locked, so the unlock prompt shows by itself once rather than after every lock. */
    var promptOnLocked = false

    private var api: ServerApi? = null
    /** Held only while the app is unlocked, to unlock the server again after it restarts. */
    private var masterKey: ByteArray? = null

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
        val api = ServerApi(address)
        api.healthy()
        val kdf = api.kdf()
        store.address = api.base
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
        val api = ServerApi(address)
        val params = KdfParams.fresh()
        val key = withContext(Dispatchers.Default) { params.masterKey(passphrase, argon2) }
        val token = api.setup(params, key)
        keep(Credentials(token, key))
        open(token, key)
    }

    /** Pairs this phone with a server that is already set up, and opens the app. */
    fun pair(passphrase: String) = run {
        val api = ServerApi(address)
        val params = api.kdf()
        if (params == null) {
            // Set up from scratch since: offer setup instead.
            phase = Phase.Setup(address)
            return@run
        }
        val key = withContext(Dispatchers.Default) { params.masterKey(passphrase, argon2) }
        val token = api.pair(key)
        keep(Credentials(token, key))
        open(token, key)
    }

    /** Opens the stored credentials with a fingerprint, face or the screen lock. */
    fun unlock() = run {
        val credentials = try {
            store.read()
        } catch (e: NeedsAuthentication) {
            if (!authenticate("Unlock Nuo")) return@run
            store.read()
        }
        open(credentials.token, credentials.masterKey)
    }

    /** Fetches the ledger again if it is more than a few minutes old. */
    fun refreshIfStale() {
        if (System.currentTimeMillis() - loadedAt > 5 * 60_000) refresh()
    }

    private var loadedAt = 0L

    /** Fetches the ledger again. */
    fun refresh() {
        if (phase != Phase.Ready) return
        scope.launch { loadFinance() }
    }

    /** Locks every vault on the server and the app with them; a fingerprint opens both again. */
    fun lockServer() = run {
        if (!demoMode) api?.lock()
        masterKey?.fill(0)
        masterKey = null
        finance = FinanceState.Loading
        settings = null
        phase = Phase.Locked
    }

    /** Forgets the server and this phone's pairing; the address screen comes back. */
    fun forget() {
        store.clearCredentials()
        store.address = null
        masterKey?.fill(0)
        masterKey = null
        api = null
        settings = null
        finance = FinanceState.Loading
        error = null
        phase = Phase.Connect("")
    }

    fun loadSettings() = run {
        settings = if (demoMode) settings ?: ServerSettings(false, null, null) else server { it.settings() }
    }

    /** Saves the fields given; a null value clears that field. Calls [onDone] once saved. */
    fun saveSettings(changes: Map<String, String?>, onDone: () -> Unit = {}) = run {
        settings = if (demoMode) {
            val s = settings ?: ServerSettings(false, null, null)
            ServerSettings(
                apiKeySet = if ("openrouter_api_key" in changes) changes["openrouter_api_key"] != null else s.apiKeySet,
                chatModel = if ("chat_model" in changes) changes["chat_model"] else s.chatModel,
                titleModel = if ("title_model" in changes) changes["title_model"] else s.titleModel,
            )
        } else server { it.updateSettings(changes) }
        onDone()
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

    fun createGoal(name: String, target: BigDecimal, series: Series, onDone: () -> Unit = {}) = run {
        val goal = if (demoMode) {
            val goals = (finance as? FinanceState.Loaded)?.ledger?.goals.orEmpty()
            Goal((goals.maxOfOrNull { it.id } ?: 0) + 1, name, target, BigDecimal.ZERO, series)
        } else server { it.createGoal(name, target, series) }
        updateLedger { it.copy(goals = it.goals + goal) }
        onDone()
    }

    fun deleteGoal(id: Long) = run {
        if (!demoMode) server { it.deleteGoal(id) }
        updateLedger { l -> l.copy(goals = l.goals.filter { it.id != id }) }
    }

    // Internals.

    private fun updateLedger(change: (Ledger) -> Ledger) {
        (finance as? FinanceState.Loaded)?.let { finance = FinanceState.Loaded(change(it.ledger)) }
    }

    private suspend fun keep(credentials: Credentials) {
        try {
            store.write(credentials)
        } catch (e: NeedsAuthentication) {
            // Writing under the Keystore key needs a recent authentication too.
            if (!authenticate("Keep Nuo paired")) throw Cancelled()
            store.write(credentials)
        }
    }

    private suspend fun open(token: String, key: ByteArray) {
        api = ServerApi(address, token)
        masterKey = key
        phase = Phase.Ready
        loadFinance()
    }

    private suspend fun loadFinance() {
        // A refresh keeps showing the old ledger while the new one comes.
        if (finance !is FinanceState.Loaded) finance = FinanceState.Loading
        finance = try {
            FinanceState.Loaded(server { it.ledger() }).also { loadedAt = System.currentTimeMillis() }
        } catch (e: SignedOut) {
            return
        } catch (e: Exception) {
            FinanceState.Failed(describe(e))
        }
    }

    /**
     * Runs [call] against the server, unlocking it first if it restarted and
     * locked its vaults. A rejected token means another phone paired since:
     * this one goes back to pairing.
     */
    private suspend fun <T> server(call: suspend (ServerApi) -> T): T {
        val api = api ?: throw IllegalStateException("not paired")
        return try {
            call(api)
        } catch (e: ServerError) {
            when {
                e.code == "locked" && masterKey != null -> { api.unlock(masterKey!!); call(api) }
                e.code == "unauthorized" -> {
                    store.clearCredentials()
                    masterKey = null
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
        scope.launch {
            busy = true
            error = null
            try {
                action()
                retryAt = null
            } catch (e: Cancelled) {
            } catch (e: SignedOut) {
            } catch (e: KeyInvalidated) {
                store.clearCredentials()
                phase = Phase.Pair(address, "Your fingerprints, face or screen lock changed, so Nuo needs the passphrase again.")
            } catch (e: Exception) {
                if (e is ServerError && e.code == "too_many_attempts") {
                    val secs = e.detail?.filter { it.isDigit() }?.toLongOrNull() ?: 1
                    retryAt = System.currentTimeMillis() + secs * 1000
                }
                error = describe(e)
            } finally {
                busy = false
            }
        }
    }

    private class Cancelled : Exception()
    private class SignedOut : Exception()

    companion object {
        const val MinPassphrase = 12

        /** A session that is already open on [ledger], with no server behind it: for screenshots and previews. */
        fun demo(ledger: Ledger, models: List<AiModel> = emptyList()): Session = Session(MemoryCredentialStore("http://nuo-home:8740")).apply {
            phase = Phase.Ready
            finance = FinanceState.Loaded(ledger)
            this.models = ModelsState.Loaded(models)
            demoMode = true
        }

        /** What went wrong, in words for the user. */
        fun describe(e: Throwable): String = when (e) {
            is Unreachable -> "Couldn't reach the server. Check the address, and that Tailscale is on."
            is ModelsUnavailable -> "Couldn't reach OpenRouter for its list of models."
            is NoScreenLock -> "Set a screen lock on this phone first: Nuo keeps its key behind it."
            is ServerError -> when (e.code) {
                "wrong_passphrase" -> "That passphrase doesn't match this server."
                "too_many_attempts" -> "Too many tries. Wait a moment, then try again."
                "already_initialized" -> "This server was set up already. Go back and pair instead."
                "invalid_goal", "invalid_settings" -> e.detail?.replaceFirstChar { it.uppercase() } ?: "The server didn't accept that."
                "locked" -> "The server is locked."
                else -> "The server answered ${e.status} (${e.code}${e.detail?.let { ": $it" } ?: ""})."
            }
            else -> e.message ?: "Something went wrong."
        }
    }

    /** A demo session has no server: goal changes apply to the ledger in memory. */
    private var demoMode = false
    val isDemo: Boolean get() = demoMode
}
