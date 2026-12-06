package com.alayshoo.nuo.server

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
)

/**
 * The chats: the list in the menu, the conversation on screen, and a message
 * on its way. One message is answered at a time; switching conversations
 * while Nuo works is fine, and the answer lands in the conversation it
 * belongs to.
 */
@Stable
class Chats(private val backend: ChatBackend, private val scope: CoroutineScope) {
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

    /** Nuo is answering a message, here or in another conversation. */
    val answering: Boolean get() = pending?.let { it.error == null } == true

    /** The pending message if it belongs to what is on screen. */
    val pendingHere: Pending? get() = pending?.takeIf { it.conversationId == openId }

    private var openJob: Job? = null
    private var sendJob: Job? = null
    private val files = HashMap<Pair<Long, Long>, ByteArray>()

    fun refreshList() {
        scope.launch {
            list = try {
                ChatListState.Loaded(backend.conversations())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (list is ChatListState.Loaded) return@launch
                ChatListState.Failed(Session.describe(e))
            }
        }
    }

    /** Opens a past conversation. */
    fun open(id: Long) {
        if (id == openId && openError == null && !opening) return
        openJob?.cancel()
        openId = id
        title = (list as? ChatListState.Loaded)?.chats?.firstOrNull { it.id == id }?.title
        exchanges = emptyList()
        openError = null
        opening = true
        if (pending?.error != null && pending?.conversationId != id) pending = null
        openJob = scope.launch {
            try {
                val c = backend.conversation(id)
                if (openId != id) return@launch
                title = c.title
                exchanges = c.exchanges
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (openId == id) openError = Session.describe(e)
            } finally {
                if (openId == id) opening = false
            }
        }
    }

    /** A fresh conversation: an empty screen until the first message. */
    fun newChat() {
        openJob?.cancel()
        openId = null
        title = null
        exchanges = emptyList()
        openError = null
        opening = false
        if (pending?.error != null) pending = null
    }

    /** Sends [text] to the conversation on screen. False if it can't go now: Nuo is still answering another. */
    fun send(text: String): Boolean {
        val message = text.trim()
        if (message.isEmpty() || answering) return false
        val to = openId
        pending = Pending(to, message)
        sendJob = scope.launch {
            val before = exchanges.size.takeIf { openId == to } ?: -1
            try {
                val reply = backend.chat(to, message)
                pending = null
                land(to, reply)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The connection can drop while the server keeps going: it stores the answer anyway.
                if (e is Unreachable && to != null && recovered(to, message, before)) return@launch
                pending = Pending(to, message, error = describe(e), needsSetup = e is ServerError && e.code == "agent_unavailable")
                // A new conversation may exist on the server all the same.
                if (to == null) refreshList()
            }
        }
        return true
    }

    /** Sends the failed message again. */
    fun retry() {
        val p = pending?.takeIf { it.error != null } ?: return
        pending = null
        if (p.conversationId == openId) send(p.message)
    }

    /** Drops the failed message, handing its text back to edit. */
    fun discard(): String? {
        val p = pending?.takeIf { it.error != null } ?: return null
        pending = null
        return p.message
    }

    fun rename(id: Long, newTitle: String) {
        val t = newTitle.trim().take(200).ifEmpty { return }
        scope.launch {
            try {
                backend.rename(id, t)
                if (openId == id) title = t
                refreshList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (openId == id) openError = Session.describe(e)
            }
        }
    }

    fun delete(id: Long) {
        scope.launch {
            try {
                backend.delete(id)
                if (openId == id) newChat()
                (list as? ChatListState.Loaded)?.let { l -> list = ChatListState.Loaded(l.chats.filter { it.id != id }) }
                refreshList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                list = (list as? ChatListState.Loaded) ?: ChatListState.Failed(Session.describe(e))
            }
        }
    }

    /** A file's bytes: sent with the answer, or fetched once and kept for this session. */
    suspend fun bytes(conversationId: Long, file: ChatFile): ByteArray? {
        file.data?.let { return it }
        files[conversationId to file.id]?.let { return it }
        return try {
            backend.file(conversationId, file.id).also { files[conversationId to file.id] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Forgets everything: the app locked, or the phone was signed out. */
    fun reset() {
        openJob?.cancel()
        sendJob?.cancel()
        list = ChatListState.Loading
        openId = null
        title = null
        exchanges = emptyList()
        opening = false
        openError = null
        pending = null
        files.clear()
    }

    private fun land(to: Long?, reply: ChatReply) {
        // Still looking at that conversation (or the new one it became): show the answer there.
        if (openId == to) {
            openId = reply.conversationId
            exchanges = exchanges + reply.exchange
            if (to == null) title = null
        }
        refreshList()
        // A new conversation gets its title from the server, named from the first message.
        if (to == null) scope.launch {
            val chats = runCatching { backend.conversations() }.getOrNull() ?: return@launch
            list = ChatListState.Loaded(chats)
            if (openId == reply.conversationId) title = chats.firstOrNull { it.id == reply.conversationId }?.title
        }
    }

    /** After a dropped connection: whether the server finished the turn anyway, and if so, shows it. */
    private suspend fun recovered(id: Long, message: String, before: Int): Boolean {
        val c = runCatching { backend.conversation(id) }.getOrNull() ?: return false
        val last = c.exchanges.lastOrNull() ?: return false
        if (last.message != message || (before >= 0 && c.exchanges.size <= before)) return false
        pending = null
        if (openId == id) {
            exchanges = c.exchanges
            title = c.title
        }
        refreshList()
        return true
    }

    companion object {
        /** A chat failure, in words for the user. */
        fun describe(e: Throwable): String = when {
            e is ServerError && e.code == "agent_unavailable" -> "Chat isn't set up yet. Add your OpenRouter key and pick a chat model in Settings."
            e is ServerError && e.code == "llm_error" -> "The model couldn't answer" + (e.detail?.let { ": $it" } ?: ".")
            e is ServerError && e.code == "conversation_busy" -> "Nuo is still answering an earlier message here. Try again in a moment."
            e is ServerError && e.code == "conversation_not_found" -> "This conversation is gone from the server."
            e is Unreachable -> "Lost touch with the server before Nuo answered. Check Tailscale, then try again."
            else -> Session.describe(e)
        }
    }
}
