package com.alayshoo.nuo.server

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where chats come from: the server, or a scripted demo. */
interface ChatBackend {
    suspend fun conversations(): List<ConversationSummary>
    suspend fun conversation(id: Long): Conversation
    suspend fun chat(conversationId: Long?, message: String): ChatReply
    suspend fun rename(id: Long, title: String)
    suspend fun delete(id: Long)
    suspend fun file(conversationId: Long, fileId: Long): ByteArray
}

sealed interface ChatListState {
    data object Loading : ChatListState
    data class Loaded(val chats: List<ConversationSummary>) : ChatListState
    data class Failed(val message: String) : ChatListState
}

/** A message sent and not yet answered, or one that didn't go through. */
data class Pending(
    /** The conversation it went to; null for a new one. */
    val conversationId: Long?,
    val message: String,
    /** Why it failed, in words; null while Nuo is answering. */
    val error: String? = null,
    /** Chat isn't set up: the way out is Settings, not trying again. */
    val needsSetup: Boolean = false,
    /** The connection dropped: the server may still be answering, and the app keeps checking. */
    val lost: Boolean = false,
    /** The newest turn of that conversation when it was sent: an answer is a turn after it. */
    val after: Long = -1,
    /** For a new conversation: the ones that existed when it was sent. */
    val known: Set<Long> = emptySet(),
)

/**
 * The chats: the list in the menu, the conversation on screen, a message on
 * its way, and what is typed. One message is answered at a time; switching
 * conversations while Nuo works is fine, and the answer lands in the
 * conversation it belongs to. Everything it does runs in a scope that
 * [reset] cancels, so nothing comes back once the app locks.
 */
@Stable
class Chats(private val backend: ChatBackend, private val parent: CoroutineScope) {
    var list: ChatListState by mutableStateOf(ChatListState.Loading)
        private set

    /** The conversation on screen; null for a new one. */
    var openId: Long? by mutableStateOf(null)
        private set
    var title: String? by mutableStateOf(null)
        private set
    var exchanges: List<Exchange> by mutableStateOf(emptyList())
        private set

    /** Opening a conversation: its exchanges are on their way. */
    var opening by mutableStateOf(false)
        private set
    var openError: String? by mutableStateOf(null)
        private set

    var pending: Pending? by mutableStateOf(null)
        private set

    /** What is typed, kept across conversations and rotation. */
    var draft by mutableStateOf("")

    /** A rename or delete that didn't work, for the menu to say. Cleared by the next one. */
    var notice: String? by mutableStateOf(null)
        private set

    /** Bumped by [reset]: anything cached under an older one belongs to a locked session. */
    var generation by mutableIntStateOf(0)
        private set

    /** Nuo is answering a message, here or in another conversation, or the app is still finding out whether it did. */
    val answering: Boolean get() = pending?.let { it.error == null || it.lost } == true

    /** The pending message if it belongs to what is on screen. */
    val pendingHere: Pending? get() = pending?.takeIf { it.conversationId == openId }

    /** Whether a message can go now. */
    val canSend: Boolean get() = !answering && !opening && openError == null

    private var job = SupervisorJob(parent.coroutineContext[Job])
    private var scope = CoroutineScope(parent.coroutineContext + job)
    private var openJob: Job? = null
    private val files = HashMap<Pair<Long, Long>, ByteArray>()

    /** Runs [block], dropping a sign-out (the session handles it) and handing other failures to [failed]. */
    private fun launch(failed: (Exception) -> Unit = {}, block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Session.SignedOut) {
        } catch (e: Exception) {
            failed(e)
        }
    }

    fun refreshList() {
        launch({ e -> if (list !is ChatListState.Loaded) list = ChatListState.Failed(describe(e)) }) {
            list = ChatListState.Loaded(backend.conversations())
        }
    }

    /** Opens a past conversation. */
    fun open(id: Long) {
        if (id == openId && openError == null && !opening) return
        openJob?.cancel()
        dropFailed()
        openId = id
        title = (list as? ChatListState.Loaded)?.chats?.firstOrNull { it.id == id }?.title
        exchanges = emptyList()
        openError = null
        opening = true
        openJob = launch({ e -> if (openId == id) { openError = describe(e); opening = false } }) {
            val c = backend.conversation(id)
            if (openId != id) return@launch
            title = c.title
            exchanges = c.exchanges
            opening = false
            // The answer may already be stored while its reply is still on the way: show it once.
            pending?.takeIf { it.conversationId == id && it.error == null }?.let { p ->
                if (answered(c, p) != null) pending = null
            }
        }
    }

    /** A fresh conversation: an empty screen until the first message. */
    fun newChat() {
        openJob?.cancel()
        dropFailed()
        openId = null
        title = null
        exchanges = emptyList()
        openError = null
        opening = false
    }

    /** Sends [text] to the conversation on screen. False if it can't go now. */
    fun send(text: String): Boolean {
        val message = text.trim()
        if (message.isEmpty() || !canSend) return false
        val to = openId
        val p = Pending(
            to, message,
            after = exchanges.lastOrNull()?.turnId ?: -1,
            known = if (to == null) (list as? ChatListState.Loaded)?.chats?.map { it.id }?.toSet().orEmpty() else emptySet(),
        )
        pending = p
        launch({ e -> failed(p, e) }) {
            val reply = backend.chat(to, message)
            if (pending == p) pending = null
            land(to, reply)
        }
        return true
    }

    /** Sends the failed message again, unless the server turns out to have answered it after all. */
    fun retry() {
        val p = pending?.takeIf { it.error != null && it.conversationId == openId } ?: return
        if (p.lost) {
            // Check before sending again: a second send would be a second, paid answer.
            pending = p.copy(error = null, lost = false)
            launch({ e -> failed(p, e) }) {
                if (!found(p)) {
                    pending = null
                    send(p.message)
                }
            }
            return
        }
        pending = null
        send(p.message)
    }

    /** Drops the failed message, putting its text back where it can be edited. */
    fun discard() {
        val p = pending?.takeIf { it.error != null } ?: return
        pending = null
        keep(p.message)
    }

    fun rename(id: Long, newTitle: String) {
        val t = newTitle.trim().take(200).ifEmpty { return }
        notice = null
        launch({ e -> notice = "Couldn't rename that chat. ${describe(e)}" }) {
            backend.rename(id, t)
            if (openId == id) title = t
            list = ChatListState.Loaded(backend.conversations())
        }
    }

    fun delete(id: Long) {
        notice = null
        launch({ e ->
            notice = if (e is ServerError && e.code == "conversation_busy") "Nuo is still answering in that chat. Delete it once it's done."
            else "Couldn't delete that chat. ${describe(e)}"
        }) {
            backend.delete(id)
            if (openId == id) newChat()
            (list as? ChatListState.Loaded)?.let { l -> list = ChatListState.Loaded(l.chats.filter { it.id != id }) }
            list = ChatListState.Loaded(backend.conversations())
        }
    }

    fun clearNotice() { notice = null }

    /** A file's bytes: sent with the answer, or fetched once and kept for this session. */
    suspend fun bytes(conversationId: Long, file: ChatFile): ByteArray? {
        file.data?.let { return it }
        files[conversationId to file.id]?.let { return it }
        val gen = generation
        return try {
            backend.file(conversationId, file.id).also {
                if (gen != generation) return@also
                if (files.size >= 32) files.clear()
                files[conversationId to file.id] = it
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Forgets everything and stops all work: the app locked, or the phone was signed out. */
    fun reset() {
        job.cancel()
        job = SupervisorJob(parent.coroutineContext[Job])
        scope = CoroutineScope(parent.coroutineContext + job)
        generation++
        list = ChatListState.Loading
        openId = null
        title = null
        exchanges = emptyList()
        opening = false
        openError = null
        pending = null
        draft = ""
        notice = null
        files.clear()
    }

    private fun failed(p: Pending, e: Exception) {
        if (pending != p && pending?.message != p.message) return
        val lost = e is Unreachable || (e is ServerError && e.code == "conversation_busy")
        pending = p.copy(error = describe(e), needsSetup = e is ServerError && e.code == "agent_unavailable", lost = lost)
        // The server goes on with a turn whose phone went away, and stores it: watch for it.
        if (lost) launch { watch(p) }
    }

    /** Checks every few seconds, for as long as a turn can run, whether the server answered [p] after all. */
    private suspend fun watch(p: Pending) {
        repeat(WatchTries) {
            delay(WatchEveryMs)
            if (pending?.message != p.message || pending?.lost != true) return
            if (runCatching { found(p) }.getOrDefault(false)) return
        }
    }

    /** Whether the server stored an answer to [p]; if so, shows it and clears the pending message. */
    private suspend fun found(p: Pending): Boolean {
        val id = p.conversationId ?: run {
            // A new conversation: one the list didn't have, that starts with this message.
            val fresh = backend.conversations().filter { it.id !in p.known }
            fresh.firstOrNull { c -> backend.conversation(c.id).exchanges.firstOrNull()?.message == p.message }?.id
        } ?: return false
        val c = backend.conversation(id)
        answered(c, p) ?: return false
        pending = null
        if (openId == p.conversationId) {
            openId = id
            title = c.title
            exchanges = c.exchanges
        }
        list = ChatListState.Loaded(backend.conversations())
        return true
    }

    /** The turn in [c] that answers [p]: newer than what was there when it was sent, with its message. */
    private fun answered(c: Conversation, p: Pending): Exchange? =
        c.exchanges.firstOrNull { it.turnId > p.after && it.message == p.message }

    private suspend fun land(to: Long?, reply: ChatReply) {
        // Still looking at that conversation (or the new one it became): show the answer there, once.
        if (openId == to && exchanges.none { it.turnId == reply.exchange.turnId }) {
            openId = reply.conversationId
            exchanges = exchanges + reply.exchange
        }
        // A new conversation is named by the server from its first message.
        val chats = runCatching { backend.conversations() }.getOrNull()
        if (chats != null) list = ChatListState.Loaded(chats)
        if (openId == reply.conversationId && title == null) {
            title = chats?.firstOrNull { it.id == reply.conversationId }?.title ?: reply.exchange.message.lineSequence().first().take(60)
        }
    }

    /** A failed message left behind by moving on: its text goes back to the box rather than away. */
    private fun dropFailed() {
        val p = pending?.takeIf { it.error != null && !it.lost } ?: return
        pending = null
        keep(p.message)
    }

    private fun keep(text: String) {
        draft = if (draft.isBlank()) text else if (draft.contains(text)) draft else "$text\n\n$draft"
    }

    companion object {
        private const val WatchEveryMs = 5_000L
        /** About six minutes: longer than the server lets a turn run. */
        private const val WatchTries = 72

        /** A chat failure, in words for the user. */
        fun describe(e: Throwable): String = when {
            e is ServerError && e.code == "agent_unavailable" -> "Chat isn't set up yet. Add your OpenRouter key and pick a chat model in Settings."
            e is ServerError && e.code == "llm_error" -> "The model couldn't answer" + (e.detail?.let { ": $it" } ?: ".")
            e is ServerError && e.code == "conversation_busy" -> "Nuo is still answering an earlier message here. This chat will update when it's done."
            e is ServerError && e.code == "conversation_not_found" -> "This conversation is gone from the server."
            e is ServerError && e.code == "bad_request" -> "The server couldn't take that message. It may be too long."
            e is Unreachable -> "Lost touch with the server while Nuo was answering. It may still finish: this chat will update when it does."
            else -> Session.describe(e)
        }
    }
}
