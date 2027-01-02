package com.alayshoo.nuo.server

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where chats come from: the server, or a scripted demo. */
interface ChatBackend {
    suspend fun conversations(): List<ConversationSummary>
    suspend fun conversation(id: Long): Conversation
    /** The main chat, made the first time it's asked for; null where there is none (a server from before it). */
    suspend fun main(): Conversation? = null
    /** The checks waiting, soonest first; a server from before them has none to list. */
    suspend fun checks(): List<Check> = throw ServerError(404, "not_found", null)
    suspend fun cancelCheck(id: Long): Unit = throw ServerError(404, "check_not_found", null)
    suspend fun tasks(closed: Boolean): List<NuoTask> = throw ServerError(404, "not_found", null)
    suspend fun updateTask(id: Long, status: String?, note: String?, nextStep: String?, title: String?): NuoTask =
        throw ServerError(404, "task_not_found", null)
    /** What checks wrote in conversation [id] is read now. */
    suspend fun markRead(id: Long, through: Long?) {}
    /** Another message waits for conversation [id]: Nuo stops after the step it is on. A server from before it has no such thing. */
    suspend fun makeWay(id: Long, turn: Long): Unit = throw ServerError(404, "not_found", null)
    /** The message [makeWay] was for was taken back: Nuo goes on, unless it has stopped already. */
    suspend fun keepGoing(id: Long, turn: Long): Unit = throw ServerError(404, "not_found", null)
    /** The person pressed stop: turn [turn] of conversation [id] ends there, keeping what it did and wrote. */
    suspend fun stop(id: Long, turn: Long): Unit = throw ServerError(404, "not_found", null)
    /** The conversations whose messages match [query], best first. */
    suspend fun search(query: String): List<ChatFound> = throw ServerError(404, "not_found", null)
    /**
     * Summarizes the start of conversation [id] now, however long it is; false when there is nothing to
     * summarize yet. The conversation says when it's done. A server from before it has no such thing.
     */
    suspend fun compact(id: Long): Boolean = throw ServerError(404, "not_found", null)
    /**
     * Starts the main chat [id] over: from the next message on, Nuo sees nothing said before. Null when
     * nothing was said since the last time. A server from before it has no such thing.
     */
    suspend fun reset(id: Long): Reset? = throw ServerError(404, "not_found", null)
    /** One turn; [dictated] says the person spoke [message] rather than typed it. */
    suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment> = emptyList(), dictated: Boolean = false): ChatReply
    /** [chat], telling [onEvent] what Nuo does as it does it. Without streaming, nothing is told until the end. */
    suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment> = emptyList(), dictated: Boolean = false, onEvent: (TurnEvent) -> Unit): ChatReply =
        chat(conversationId, message, attachments, dictated)
    /** What a recording says, written out by the server's transcription model. The recording is kept nowhere. */
    suspend fun transcribe(audio: ByteArray, mediaType: String): String = throw ServerError(409, "transcription_unavailable", null)
    suspend fun rename(id: Long, title: String)
    suspend fun delete(id: Long)
    suspend fun file(conversationId: Long, fileId: Long): ByteArray

    // Memories and proposals: a backend without them says so.
    suspend fun memories(deleted: Boolean = false): List<Memory> = throw ServerError(404, "not_found", null)
    suspend fun memory(id: Long): MemoryHistory = throw ServerError(404, "memory_not_found", null)
    // [computers]: whether the chats started on a computer have it; null leaves it as it is.
    suspend fun createMemory(text: String, summary: String, pinned: Boolean, computers: Boolean?): Memory = throw ServerError(404, "not_found", null)
    suspend fun editMemory(id: Long, text: String, summary: String, pinned: Boolean, computers: Boolean?): Memory = throw ServerError(404, "memory_not_found", null)
    suspend fun deleteMemory(id: Long): Unit = throw ServerError(404, "memory_not_found", null)
    suspend fun restoreMemory(id: Long, versionId: Long): Memory = throw ServerError(404, "memory_not_found", null)
    suspend fun skills(deleted: Boolean = false): List<UserSkill> = throw ServerError(404, "not_found", null)
    suspend fun skill(id: Long): SkillHistory = throw ServerError(404, "skill_not_found", null)
    suspend fun createSkill(name: String, description: String, instructions: String, computers: Boolean?): UserSkill = throw ServerError(404, "not_found", null)
    suspend fun editSkill(id: Long, name: String, description: String, instructions: String, computers: Boolean?): UserSkill = throw ServerError(404, "skill_not_found", null)
    suspend fun deleteSkill(id: Long): Unit = throw ServerError(404, "skill_not_found", null)
    suspend fun restoreSkill(id: Long, versionId: Long): UserSkill = throw ServerError(404, "skill_not_found", null)
    suspend fun proposal(id: Long): Proposal = throw ServerError(404, "proposal_not_found", null)
    suspend fun approve(id: Long): Proposal = throw ServerError(404, "proposal_not_found", null)
    suspend fun reject(id: Long, note: String?): Proposal = throw ServerError(404, "proposal_not_found", null)
    suspend fun revertRecord(id: Long): Unit = throw ServerError(404, "record_not_found", null)
    /** Undoes what an approved calendar proposal did. */
    suspend fun revertCalendarRecord(id: Long): Unit = throw ServerError(404, "record_not_found", null)
}

/** Nuo's memories, as the memories page lists them. */
/** The checks Nuo has waiting, as the checks page lists them. */
sealed interface ChecksState {
    data object Loading : ChecksState
    data class Loaded(val checks: List<Check>) : ChecksState
    data class Failed(val message: String) : ChecksState
}

sealed interface MemoriesState {
    data object Loading : MemoriesState
    data class Loaded(val live: List<Memory>, val deleted: List<Memory>) : MemoriesState
    data class Failed(val message: String) : MemoriesState
}

/** The user's skills, as the skills page lists them. */
sealed interface SkillsState {
    data object Loading : SkillsState
    data class Loaded(val live: List<UserSkill>, val deleted: List<UserSkill>) : SkillsState
    data class Failed(val message: String) : SkillsState
}

sealed interface ChatListState {
    data object Loading : ChatListState
    data class Loaded(val chats: List<ConversationSummary>) : ChatListState
    data class Failed(val message: String) : ChatListState
}

/** A picture opened from a chat, and the conversation it is in (null: not on the server yet). */
data class Viewing(val conversationId: Long?, val file: ChatFile)

/** A message sent and not yet answered, or one that didn't go through. */
data class Pending(
    /** Which send this is: two sends of the same words are still two. */
    val id: Long,
    /** The conversation it went to; null for a new one. */
    val conversationId: Long?,
    val message: String,
    /** Files sent with it. */
    val attachments: List<Attachment> = emptyList(),
    /** Why it failed, in words; null while Nuo is answering. */
    val error: String? = null,
    /** Chat isn't set up: the way out is Settings, not trying again. */
    val needsSetup: Boolean = false,
    /**
     * The connection dropped after the message went: the server may still be
     * answering, and will keep the answer. The app watches for it, and won't
     * send the message again meanwhile, which would be a second, paid answer.
     */
    val lost: Boolean = false,
    /** The newest turn of that conversation when it was sent, 0 with none there, -1 if that isn't known: an answer is a turn after it. */
    val after: Long = -1,
    /** For a new conversation: the ones known to exist when it was sent. */
    val known: Set<Long> = emptySet(),
    /** When it was sent, on the phone's clock. */
    val sentAt: Long = System.currentTimeMillis(),
    /** Spoken, not typed: [message] is what the recording said. */
    val dictated: Boolean = false,
    /**
     * The recording, while it is being written out (or that failed): held in
     * memory only, so trying again needn't ask the person to say it again,
     * and dropped as soon as the words are back.
     */
    val audio: ByteArray? = null,
) {
    /** The recording is still being written out: there are no words to show yet. */
    val transcribing: Boolean get() = audio != null && error == null
}

/**
 * A message sent while it couldn't go yet (the chat still syncing, the
 * server away, Nuo at work): it goes by itself, in turn, once it can.
 */
data class Queued(
    val id: Long,
    /** Where it goes; null for the main chat while its id isn't known ([toMain]), or for a new chat. */
    val conversationId: Long?,
    val toMain: Boolean,
    val message: String,
    val attachments: List<Attachment> = emptyList(),
    val dictated: Boolean = false,
    /** The recording, until its words are back; in memory only. */
    val audio: ByteArray? = null,
    /** The newest turn known in its conversation: its answer is one after it. */
    val after: Long = -1,
    /** Why the recording couldn't be written out: said when its turn comes, to be tried again there. */
    val problem: String? = null,
    val needsSetup: Boolean = false,
    /** Nuo was asked to stop for it. */
    val going: Boolean = false,
    /** Times the connection dropped while its recording was being written out. */
    val tries: Int = 0,
)

/** What Nuo has done so far on the message being answered, as the server streams it. */
data class Live(
    val pendingId: Long,
    val rounds: List<LiveRound> = emptyList(),
    /** The message waits while the start of its conversation is summarized. */
    val compacting: Boolean = false,
    /** The message waits while a check Nuo scheduled runs in its conversation. */
    val checkRunning: Boolean = false,
    /** The server's name for the turn, to ask it to make way; null when it can't be asked. */
    val turn: Long? = null,
    /** Whether that turn can be stopped outright; a server from before it can't. */
    val stoppable: Boolean = false,
) {
    /** This, with [e] taken in. */
    fun with(e: TurnEvent): Live = when (e) {
        TurnEvent.Compacting -> copy(compacting = true)
        TurnEvent.CheckRunning -> copy(checkRunning = true)
        is TurnEvent.Round -> round(e.round) { it }.copy(compacting = false, checkRunning = false, turn = e.turn, stoppable = e.stoppable)
        is TurnEvent.Text -> round(e.round) { it.copy(text = it.text + e.text) }
        is TurnEvent.Reasoning -> round(e.round) { it.copy(reasoning = it.reasoning + e.text) }
        is TurnEvent.ToolStart -> round(e.round) { it.copy(tools = it.tools + LiveTool(e.callId, e.tool, e.arguments)) }
        is TurnEvent.ToolEnd -> copy(
            rounds = rounds.map { r ->
                r.copy(tools = r.tools.map { t -> if (t.callId == e.callId) t.copy(done = true, ok = e.ok, error = e.error, result = e.result) else t })
            },
        )
    }

    private fun round(n: Int, change: (LiveRound) -> LiveRound): Live =
        if (rounds.any { it.round == n }) copy(rounds = rounds.map { if (it.round == n) change(it) else it })
        else copy(rounds = rounds + change(LiveRound(n)))
}

/** One model call: what it wrote, and the tools it called. */
data class LiveRound(val round: Int, val text: String = "", val tools: List<LiveTool> = emptyList(), val reasoning: String = "")

data class LiveTool(
    val callId: String,
    val tool: String,
    val arguments: kotlinx.serialization.json.JsonElement?,
    val done: Boolean = false,
    val ok: Boolean = true,
    val error: String? = null,
    val result: String? = null,
)

/**
 * The chats: the list in the menu, the conversation on screen, a message on
 * its way, and what is typed. One message is answered at a time; switching
 * conversations while Nuo works is fine, and the answer lands in the
 * conversation it belongs to. Everything it does runs in a scope that
 * [reset] cancels, so nothing comes back once the app locks.
 */
@Stable
class Chats(
    private val backend: ChatBackend,
    private val parent: CoroutineScope,
    /** An approved or reverted proposal changed the ledger: fetch it again. */
    private val onLedgerChanged: () -> Unit = {},
    /** An approved or reverted proposal changed the calendar: read it again. */
    private val onCalendarChanged: () -> Unit = {},
    /** The chats kept on the phone, shown while the server's come; null where there are none. */
    private val keeper: ChatKeeper? = null,
) {
    /** The data [p] changes was changed: what shows it fetches it again. */
    private fun changed(p: Proposal) = if (p.domain == "calendar") onCalendarChanged() else onLedgerChanged()

    /** Nuo changes a single event without asking: once an answer that did [came], the calendar is read again. */
    private fun calendarAfter(came: List<Exchange>) {
        if (came.any { e -> e.proposals.any { it.domain == "calendar" && it.status == Proposal.Status.Applied } }) onCalendarChanged()
    }

    /** The answers in [c] that aren't on screen yet, when some of the conversation is. */
    private fun newIn(c: Conversation): List<Exchange> =
        if (exchanges.isEmpty()) emptyList() else c.exchanges.filter { e -> exchanges.none { it.turnId == e.turnId } }

    var list: ChatListState by mutableStateOf(ChatListState.Loading)
        private set

    /** The main chat's id, once known; null before then, and on a server from before it. */
    var mainId: Long? by mutableStateOf(null)
        private set

    /** Whether the main chat is on screen. */
    val onMain: Boolean get() = openId != null && openId == mainId

    /** The conversation on screen; null for a new one. */
    var openId: Long? by mutableStateOf(null)
        private set
    var title: String? by mutableStateOf(null)
        private set
    var exchanges: List<Exchange> by mutableStateOf(emptyList())
        private set

    /** The times the start of the conversation on screen was summarized, oldest first. */
    var compactions: List<Compaction> by mutableStateOf(emptyList())
        private set

    /** The times the conversation on screen was started over, oldest first. */
    var resets: List<Reset> by mutableStateOf(emptyList())
        private set

    /** What turns before [exchanges] cost, while only the last ones, kept on the phone, are on screen. */
    var earlierCostUsd by mutableStateOf(0.0)
        private set

    /** How the conversation on screen stands against the server's. */
    var sync by mutableStateOf(LedgerSync.Synced)
        private set
    /** Why the last fetch failed, in words for the user. */
    var syncProblem: String? by mutableStateOf(null)
        private set
    /** When what is on screen came from the server (epoch ms), if known. */
    var asOf: Long? by mutableStateOf(null)
        private set

    /** Why the last summary of the conversation on screen failed, asked for or not; null once another starts. */
    var compactionError: CompactionError? by mutableStateOf(null)
        private set

    /** Conversations whose start the server is summarizing now, as far as the app knows. */
    var compacting: Set<Long> by mutableStateOf(emptySet())
        private set

    /** Whether the conversation on screen is being summarized. */
    val compactingHere: Boolean get() = openId?.let { it in compacting } == true

    /** Opening a conversation: its exchanges are on their way. */
    var opening by mutableStateOf(false)
        private set
    var openError: String? by mutableStateOf(null)
        private set

    var pending: Pending? by mutableStateOf(null)
        private set

    /** What Nuo has done so far on the pending message, streamed as it happens. */
    var live: Live? by mutableStateOf(null)
        private set

    /**
     * Which sent message each answered turn came from (turn id to pending
     * id), so the screen keeps the same rows when a message on its way
     * becomes a stored turn, instead of swapping them under the reader.
     */
    var landed: Map<Long, Long> by mutableStateOf(emptyMap())
        private set

    /** Counts conversations finished opening: the screen goes to the end of one just opened, and only then. */
    var opened by mutableIntStateOf(0)
        private set

    /**
     * Counts the times the server's messages took over from the ones kept on
     * the phone after those were shown: earlier ones may now come before them,
     * and newer ones after, and the screen has its place to keep.
     */
    var caughtUp by mutableIntStateOf(0)
        private set

    /** What is on screen is what the phone kept: only the last messages. */
    private var fromKept = false

    /** What is typed, kept across conversations and rotation. */
    var draft by mutableStateOf("")

    /** The picture filling the screen, kept across rotation: turning the phone is how a wide one is looked at. */
    var viewing: Viewing? by mutableStateOf(null)
        private set

    fun view(file: ChatFile) { viewing = Viewing(openId, file) }

    fun closeView() { viewing = null }

    /** Files waiting in the typing box, to go with the next message. */
    var attachments: List<Attachment> by mutableStateOf(emptyList())
        private set

    /** Picked files still being read off the phone; the message waits for them. */
    var readingFiles by mutableStateOf(0)

    /**
     * Adds files to the next message, up to [MaxAttachments] files and
     * [MaxAttachmentTotal] in all; the same file twice is kept once. Says why,
     * when some were left out.
     */
    fun attach(files: List<Attachment>): String? {
        var kept = attachments
        var problem: String? = null
        for (f in files) {
            if (f in kept) continue
            when {
                kept.size >= MaxAttachments -> problem = problem ?: "A message can carry $MaxAttachments files at most."
                kept.sumOf { it.size } + f.size > MaxAttachmentTotal ->
                    problem = problem ?: "${f.name} didn't fit: a message's files can weigh 30 MB together."
                else -> kept = kept + f
            }
        }
        attachments = kept
        return problem
    }

    fun detach(file: Attachment) {
        attachments = attachments - file
    }

    /** A rename or delete that didn't work, for the menu to say. Cleared by the next one. */
    var notice: String? by mutableStateOf(null)
        private set

    /** Bumped by [reset]: anything cached under an older one belongs to a locked session. */
    var generation by mutableIntStateOf(0)
        private set

    /** Nuo is answering a message, here or in another conversation, or the app is still finding out whether it did. */
    val answering: Boolean get() = pending?.let { it.error == null || it.lost } == true

    /**
     * Messages that didn't go, for a chat that isn't on screen, or while
     * another chat's go: each waits in its own chat to be tried again.
     */
    private var held: List<Pending> by mutableStateOf(emptyList())

    private fun here(p: Pending) = p.conversationId == openId && !(openId == null && (opening || blankMain))

    /** The pending message if it belongs to what is on screen, or the one that didn't go there. */
    val pendingHere: Pending? get() = pending?.takeIf(::here) ?: held.firstOrNull(::here)

    /** A message that didn't go in a chat that isn't on screen. */
    val failedElsewhere: Pending? get() = held.firstOrNull { !here(it) }

    /** Something written or spoken here that the server doesn't have yet, and that goes if the app closes. */
    val unsent: Boolean
        get() = draft.isNotBlank() || attachments.isNotEmpty() || readingFiles > 0 || queue.isNotEmpty() || held.any { !it.lost } ||
            // On its way, it's there once the server has said anything about it.
            pending?.let { p -> p.audio != null || if (p.error != null) !p.lost else live == null || live == Live(p.id) } == true

    /** Opens the chat of [failedElsewhere]. */
    fun openFailed() {
        val p = failedElsewhere ?: return
        p.conversationId?.let(::open) ?: newChat()
    }

    /** [p] didn't go: it shows in its chat, and holds up only what waits for that one. */
    private fun didntGo(p: Pending) {
        live = null
        if (p.lost || here(p)) {
            pending = p
        } else {
            pending = null
            held = held + p
        }
        pump()
    }

    /** [live], if it belongs to the message being answered on screen. */
    val liveHere: Live? get() = live?.takeIf { l -> pendingHere?.let { it.id == l.pendingId && it.error == null } == true }

    /** The message Nuo was told to stop answering ([Pending.id]), until it has. */
    private var stopping: Long? by mutableStateOf(null)

    /** Nuo was told to stop answering here, and is about to: a tool it was running finishes first. */
    val stoppingHere: Boolean get() = stopping != null && stopping == pendingHere?.id

    /** Whether Nuo can be stopped here: it is at work on a turn the server lets go of. */
    val canStop: Boolean get() = pendingHere?.conversationId != null && liveHere?.let { it.stoppable && it.turn != null } == true

    /** Stops Nuo where it is. What it did and wrote so far lands as its answer; what waits in the queue then goes. */
    fun stop() {
        if (!canStop || stoppingHere) return
        val p = pendingHere ?: return
        val to = p.conversationId ?: return
        val turn = liveHere?.turn ?: return
        stopping = p.id
        // Not reached: it goes on, and stop can be pressed again.
        launch({ if (stopping == p.id) stopping = null }) { backend.stop(to, turn) }
    }

    /** Whether a message can go now: only to a conversation that is as the server has it. */
    val canSend: Boolean get() = !answering && !opening && openError == null && !unsynced && !startingOver

    /** The conversation on screen may be behind the server's: a fetch is on its way, or the last one failed. */
    val unsynced: Boolean get() = sync != LedgerSync.Synced

    /** Why a message can't go now, when the reason is somewhere else: Nuo is busy in another chat. */
    val busyElsewhere: Boolean get() = answering && pendingHere == null

    /** Messages waiting to go, first in line first. Gone with everything else when the app locks. */
    var queue: List<Queued> by mutableStateOf(emptyList())
        private set

    /** The blank screen is the main chat's, whose id isn't known yet; otherwise it is a new chat's. */
    private var blankMain by mutableStateOf(false)

    /** [queue], as far as it is for what is on screen. */
    val queuedHere: List<Queued> get() = queue.filter { q ->
        if (openId == null) q.conversationId == null && q.toMain == blankMain else target(q) == openId
    }

    /** The message Nuo was asked to stop answering, and the recording being written out. */
    private var stopped: Long? = null

    /** The waiting message Nuo was asked to stop for. */
    private var stoppedFor: Long? = null

    /** The server answered since a recording last failed to reach it: only then is it worth trying again. */
    private var heard = true

    /** Asking Nuo to stop, or not to, one at a time and in order. */
    private var asking = kotlinx.coroutines.sync.Mutex()
    private var writing: Long? = null

    private fun target(q: Queued): Long? = if (q.toMain) mainId else q.conversationId

    /** Puts a message at the end of the queue, for what is on screen. */
    private fun enqueue(message: String, files: List<Attachment> = emptyList(), audio: ByteArray? = null) {
        queue = queue + Queued(
            ++nextPending, openId, toMain = openId == null && blankMain, message, files,
            dictated = audio != null, audio = audio, after = newestHere() ?: -1,
        )
        pump()
    }

    /** Counts messages back in the box to be edited: the screen puts the cursor there. */
    var returned by mutableIntStateOf(0)
        private set

    /** A recording taken back while it was being written out: its words go to the box. */
    private var toBox: Long? = null

    /** Why some of what was given back didn't fit in the box, until the next. */
    var returnProblem: String? by mutableStateOf(null)
        private set

    private fun giveBack(text: String, files: List<Attachment> = emptyList()) {
        val waiting = attachments
        attachments = emptyList()
        returnProblem = attach(files + waiting)
        // Always added, even if the box says the same: it was a message of its own.
        val back = Bubbles.plain(text)
        if (back.isNotEmpty()) draft = if (draft.isBlank()) back else "$back\n\n$draft"
        returned++
    }

    /**
     * Takes a waiting message back into the box, to be edited or dropped. A
     * recording comes back as its words; one the server hasn't been reached
     * for has none yet, and is let go.
     */
    fun unqueue(id: Long) {
        val q = queue.firstOrNull { it.id == id } ?: return
        queue = queue - q
        // Nuo needn't stop for it any more; the next in line, if there is one, asks again.
        if (q.id == stoppedFor) {
            stopped = null
            stoppedFor = null
            val turn = live?.turn
            val to = target(q)
            if (turn != null && to != null) launch { asking.withLock { backend.keepGoing(to, turn) } }
        }
        if (q.message.isNotEmpty() || q.attachments.isNotEmpty()) giveBack(q.message, q.attachments)
        else if (writing == q.id) toBox = q.id
        pump()
    }

    /**
     * Moves the queue along: writes out the next recording, sends what waits
     * for the first chat that can take it, all together, and if only Nuo's work in its chat is in the
     * way, asks Nuo to stop for it after the step it is on. One that didn't
     * go holds up its own chat's, not the others'.
     */
    private fun pump() {
        writeOut()
        val stuck = pending?.takeIf { it.error != null && !it.lost }
        val failed = held + listOfNotNull(stuck)
        val q = queue.firstOrNull { q ->
            // The main chat's wait until it is known, without holding up the others.
            !(q.toMain && mainId == null) && failed.none { it.conversationId == target(q) }
        } ?: return
        // Its words first: a recording that can't be written out mustn't stop Nuo.
        if (q.audio != null && q.problem == null) return
        val to = target(q)
        val p = pending
        if (p != null && p !== stuck) {
            val turn = live?.takeIf { it.pendingId == p.id }?.turn
            if (q.problem == null && p.error == null && to != null && p.conversationId == to && turn != null) stopFor(q, p, to, turn)
            return
        }
        if (!canSend) return
        // One just spoken is about to have its words: they go together.
        if (q.problem == null && heard && queue.any { it.audio != null && it.problem == null && it.tries == 0 && sameChat(it, q) }) return
        if (stuck != null) {
            pending = null
            held = held + stuck
        }
        val together = if (q.problem != null) listOf(q) else together(q)
        queue = queue - together.toSet()
        val after = maxOf(together.maxOf { it.after }, if (to == openId) newestHere() ?: -1 else -1)
        if (q.problem != null) {
            didntGo(Pending(q.id, to, "", after = after, known = knownIds(to), dictated = true, audio = q.audio, error = q.problem, needsSetup = q.needsSetup))
        } else {
            sendTo(
                to, Bubbles.join(together.filter { it.message.isNotEmpty() }.flatMap { Bubbles.split(it.message, it.dictated) }), together.flatMap { it.attachments }.distinct(), after,
                dictated = together.any { it.dictated }, id = q.id,
            )
        }
    }

    private fun sameChat(a: Queued, b: Queued) = target(a) == target(b) && (target(a) != null || a.toMain == b.toMain)

    /**
     * [first] and what waits behind it for the same chat, to go as one
     * message (see [Bubbles]): as many as one may carry, up to a recording without its words.
     */
    private fun together(first: Queued): List<Queued> {
        var chars = 0
        var files = emptyList<Attachment>()
        return queue.filter { sameChat(it, first) }.takeWhile { q ->
            chars += q.message.length + Bubbles.Extra
            files = (files + q.attachments).distinct()
            q.audio == null && (q === first || chars <= MaxMessageChars && files.size <= MaxAttachments && files.sumOf { it.size } <= MaxAttachmentTotal)
        }
    }

    /**
     * Asks Nuo to stop answering [p] for [q], and again every few seconds
     * while [q] waits: the server forgets it soon, so a phone that is gone
     * doesn't leave Nuo's work half done.
     */
    private fun stopFor(q: Queued, p: Pending, to: Long, turn: Long) {
        if (stopped == p.id) return
        stopped = p.id
        stoppedFor = q.id
        fun going(yes: Boolean) { queue = queue.map { if (it.id == q.id) it.copy(going = yes) else it } }
        going(true)
        launch {
            while (true) {
                asking.withLock {
                    if (pending?.let { it.id == p.id && it.error == null } != true || queue.none { it.id == q.id }) return@launch
                    try {
                        backend.makeWay(to, turn)
                        going(true)
                    } catch (e: ServerError) {
                        going(false)
                    } catch (e: Unreachable) {
                        going(false)
                    }
                }
                delay(AskAgainMs)
            }
        }
    }

    /** Writes out the first recording waiting, one at a time, once the server can be reached. */
    private fun writeOut() {
        if (writing != null || unsynced || opening || !heard) return
        val q = queue.firstOrNull { it.audio != null && it.problem == null } ?: return
        writing = q.id
        fun written(change: (Queued) -> Queued) {
            writing = null
            if (toBox == q.id) {
                toBox = null
                change(q).message.takeIf { it.isNotEmpty() }?.let { giveBack(it) }
            }
            queue = queue.map { if (it.id == q.id) change(it) else it }
            pump()
        }
        launch({ e ->
            // The connection only: it stays in line, and is tried again once the server answers. Not for ever, as each try may be paid for.
            if (e is Unreachable && q.tries + 1 < WriteOutTries) {
                writing = null
                heard = false
                if (toBox == q.id) toBox = null
                queue = queue.map { if (it.id == q.id) it.copy(tries = it.tries + 1) else it }
                // What was written before it needn't wait for another try.
                pump()
            }
            else written { it.copy(problem = describeVoice(e), needsSetup = e is ServerError && e.code == "transcription_unavailable") }
        }) {
            val text = backend.transcribe(q.audio!!, "audio/wav").trim()
            written { if (text.isEmpty()) it.copy(problem = NoWords) else it.copy(message = text, audio = null) }
        }
    }

    private var job = SupervisorJob(parent.coroutineContext[Job])
    private var scope = CoroutineScope(parent.coroutineContext + job)
    private var openJob: Job? = null
    private val files = HashMap<Pair<Long, Long>, ByteArray>()
    private var nextPending = 0L
    private var listAsked = 0L
    private var listShown = 0L

    /** Runs [block], dropping a sign-out (the session handles it) and handing other failures to [failed]. */
    private fun launch(failed: (Exception) -> Unit = {}, block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SignedOut) {
        } catch (e: Exception) {
            failed(e)
        }
    }

    /** Fetches the list; an answer older than one already shown is dropped, so the menu never goes back in time. */
    private suspend fun fetchList(): List<ConversationSummary> {
        val asked = ++listAsked
        val chats = backend.conversations()
        // The main chat's id, known from the list too: a first openMain() that failed or was cut short leaves it unknown.
        if (mainId == null) chats.firstOrNull { it.main }?.let { mainId = it.id }
        // Nuo wrote on its own in the main chat, or in a thread of its own, while it was on screen: show it, and it's read.
        val written = chats.firstOrNull { (it.main || it.taskId != null) && it.unread > 0 && it.id == openId }
        if (asked > listShown) {
            listShown = asked
            list = ChatListState.Loaded(chats)
        }
        // The server answers again: what couldn't be fetched can be now.
        if (sync == LedgerSync.Failed) resync()
        heard = true
        if (openError != null && queue.isNotEmpty()) retryOpen()
        pump()
        keepLatest()
        if (written != null && visible && !opening && pending == null) {
            quietly {
                val c = backend.conversation(written.id)
                // Read only what was fetched, and only if it's still what's on screen.
                if (openId != written.id || opening || pending != null) return@quietly
                if (fromKept) arrived(c)
                else {
                    calendarAfter(newIn(c))
                    exchanges = merge(c.exchanges, exchanges)
                    compactions = c.compactions
                    resets = c.resets
                    compactionError = c.compactionError
                    if (c.compacting) summarizing(c.id)
                    read(written.id, c.exchanges.lastOrNull()?.turnId)
                }
            }
        }
        return chats
    }

    private var keeping: Job? = null

    /** Fetches the latest chats whose copy on the phone is missing or behind; the backend keeps what it fetches. */
    private fun keepLatest() {
        val keeper = keeper ?: return
        if (keeping?.isActive == true) return
        // The one on screen first: its own fetch keeps it.
        keeping = launch { openJob?.join(); for (id in keeper.behind()) quietly { backend.conversation(id) } }
    }

    fun refreshList() {
        // The list kept on the phone, until the server's comes.
        if (keeper != null && list !is ChatListState.Loaded) launch {
            val kept = keeper.list() ?: return@launch
            if (list !is ChatListState.Loaded) list = ChatListState.Loaded(kept)
        }
        launch({ e -> if (list !is ChatListState.Loaded) list = ChatListState.Failed(describe(e)) }) { fetchList() }
    }

    /** Opens a past conversation: on what the phone kept of it, if anything, while the server's comes. */
    fun open(id: Long) {
        if (id == openId && openError == null && !opening) return
        val known = (list as? ChatListState.Loaded)?.chats?.firstOrNull { it.id == id }
        // A thread's look comes with it from the start, and a user chat's doesn't keep the last thread's.
        clear(id, known?.title, known?.taskId)
        opening = true
        sync = LedgerSync.Syncing
        openJob = launch(::fetchFailed) {
            showKept(id)
            arrived(asDecided { backend.conversation(id) })
        }
    }

    /** The message to go to in the conversation on screen, as a search found it, until the screen is there ([wentTo]). */
    var goTo: Long? by mutableStateOf(null)
        private set

    /** Opens conversation [id] at message [messageId]. */
    fun openAt(id: Long, messageId: Long) {
        open(id)
        goTo = messageId
        // Already open, but the message has only just landed: its id comes with the server's copy.
        if (!opening && exchanges.none { messageId in it.messageIds }) resync()
    }

    /** The screen went to [goTo], or it isn't in the conversation after all. */
    fun wentTo() { goTo = null }

    /** The conversations whose messages match [query], best first; a failure says why in words. Nuo's own threads are left out. */
    suspend fun search(query: String): Result<List<ChatFound>> = attempt {
        val threads = (list as? ChatListState.Loaded)?.chats.orEmpty().filter { it.taskId != null }.map { it.id }.toSet()
        backend.search(query).filter { it.conversationId !in threads }
    }

    /**
     * Opens the main chat: where the app starts, and where it goes back to when
     * the open chat is deleted. The first time, it is asked for from the server,
     * which makes it if need be. A server from before the main chat has none:
     * that leaves a new chat, as before.
     */
    fun openMain() {
        mainId?.let { open(it); return }
        clear(null)
        blankMain = true
        opening = true
        sync = LedgerSync.Syncing
        openJob = launch(::fetchFailed) {
            showKept(null)
            val c = asDecided { backend.main() }
            if (c == null) {
                // One kept from when the server had it goes too.
                openId?.let { keeper?.forget(it) }
                mainId = null
                // What was meant for the main chat goes to the new one instead.
                queue = queue.map { if (it.toMain) it.copy(toMain = false) else it }
                clear(null)
                pump()
                return@launch
            }
            mainId = c.id
            openId = c.id
            arrived(c)
            // Made just now, it isn't in the menu's list yet.
            if ((list as? ChatListState.Loaded)?.chats?.none { it.id == c.id } != false) quietly { fetchList() }
        }
    }

    /** An empty screen for conversation [id], or for none; whatever was opening stops. */
    private fun clear(id: Long?, title: String? = null, taskId: Long? = null) {
        openJob?.cancel()
        dropFailed()
        openId = id
        viewing = null
        goTo = null
        blankMain = false
        this.title = title
        openTaskId = taskId
        exchanges = emptyList()
        compactions = emptyList()
        resets = emptyList()
        compactionError = null
        compactProblem = null
        earlierCostUsd = 0.0
        openError = null
        opening = false
        sync = LedgerSync.Synced
        syncProblem = null
        asOf = null
        fromKept = false
    }

    /** Shows what the phone kept of conversation [id], or of the main chat when null. */
    private suspend fun showKept(id: Long?) {
        val (c, savedAt) = keeper?.chat(id) ?: return
        if (openId != id || !opening) return
        if (c.main) mainId = c.id
        openId = c.id
        // Renamed since, the menu knows.
        show(c.copy(title = title ?: c.title))
        asOf = savedAt.takeIf { it > 0 }
        fromKept = true
        opening = false
        opened++
    }

    /** Goes up with each proposal decided or undone here. */
    private var decisions = 0

    /** What [fetch] gets, asked for again if a proposal was decided meanwhile: it may still show that one waiting. */
    private suspend fun <T> asDecided(fetch: suspend () -> T): T {
        while (true) {
            val before = decisions
            val got = fetch()
            if (before == decisions) return got
        }
    }

    /**
     * The server's copy of the conversation on screen came: it takes over from
     * the one kept, if that was shown. It counts as read only if it is [seen].
     */
    private fun arrived(c: Conversation, seen: Boolean = true) {
        val id = c.id
        if (openId != id) return
        if (c.main) mainId = id
        if (seen && (c.unread > 0 || listsUnread(id))) read(id, c.exchanges.lastOrNull()?.turnId)
        show(c)
        if (c.compacting) summarizing(id)
        synced()
        if (opening) {
            opening = false
            opened++
        } else if (fromKept) {
            caughtUp++
        }
        fromKept = false
        // The answer may already be stored while its reply is still on the way: show it once.
        pending?.takeIf { it.conversationId == id && (it.error == null || it.lost) }?.let { p ->
            // In the row it already has, so the screen doesn't lose it.
            answered(c, p)?.let { landed = landed + (it.turnId to p.id); pending = null; live = null }
        }
        pump()
    }

    /** Puts [c] on screen. An answer that landed while it was on its way may be newer than what it has. */
    private fun show(c: Conversation) {
        title = c.title
        openTaskId = c.taskId
        calendarAfter(newIn(c))
        exchanges = merge(c.exchanges, exchanges)
        compactions = c.compactions
        resets = c.resets
        compactionError = c.compactionError
        earlierCostUsd = c.earlierCostUsd
    }

    private fun synced() {
        sync = LedgerSync.Synced
        syncProblem = null
        asOf = System.currentTimeMillis()
    }

    /** The conversation on screen couldn't be fetched: what the phone kept stays, with a warning; without it, the screen says why. */
    private fun fetchFailed(e: Exception) {
        val gone = e is ServerError && e.code == "conversation_not_found"
        if (gone) openId?.let { id ->
            keeper?.forget(id)
            // Nothing can go there any more, and its screen shows no messages: they go back to the box.
            val failed = (held + listOfNotNull(pending?.takeIf { it.error != null && !it.lost })).filter { it.conversationId == id }
            val waiting = queue.filter { target(it) == id }
            held = held - failed.toSet()
            if (pending in failed) pending = null
            queue = queue - waiting.toSet()
            waiting.asReversed().forEach { giveBack(it.message, it.attachments) }
            failed.asReversed().forEach { giveBack(it.message, it.attachments) }
        }
        sync = LedgerSync.Failed
        syncProblem = describe(e)
        if (opening || gone) {
            exchanges = emptyList()
            openError = describe(e)
        }
        opening = false
    }

    /** Fetches the conversation on screen again. */
    fun resync() {
        val id = openId ?: return
        if (opening || openError != null || sync == LedgerSync.Syncing) return
        openJob?.cancel()
        sync = LedgerSync.Syncing
        openJob = launch(::fetchFailed) {
            val c = asDecided { backend.conversation(id) }
            // Behind another tab, what Nuo wrote stays unread until the chat is back on screen.
            arrived(c, seen = visible)
        }
    }

    /** Fetches again if the last fetch is more than a few minutes old, as when the app comes back. */
    fun refreshIfStale() {
        // A message on its way brings the conversation up to date itself.
        if (!answering && System.currentTimeMillis() - (asOf ?: return) > StaleAfterMs) resync()
    }

    /** Tries again to open what didn't open: the conversation on screen, or else the main chat. */
    fun retryOpen() {
        openId?.let { open(it) } ?: openMain()
    }

    /** Why [compact] or [startOver] couldn't be asked for, for the screen to say; cleared by the next, or by leaving the chat. */
    var compactProblem: String? by mutableStateOf(null)

    /**
     * The user asked to summarize the start of the chat on screen now. False,
     * with [compactProblem] saying why, if it can't be asked for as things are.
     */
    fun compact(): Boolean {
        val id = openId
        compactProblem = when {
            opening || openError != null || unsynced -> "This chat can be summarized once it's synced."
            id == null || exchanges.isEmpty() -> NothingToSummarize
            pendingHere?.let { it.error == null || it.lost } == true || queuedHere.isNotEmpty() -> "Nuo is still answering. Summarize once it's done."
            else -> null
        }
        if (compactProblem != null || id == null) return false
        if (id in compacting) return true
        fun refused(text: String) {
            if (openId == id) compactProblem = text
        }
        launch({ e ->
            when {
                // It may be under way all the same: the chat says so, or that no summary came.
                e is Unreachable && e.maybeSent -> summarizing(id)
                e is ServerError && e.code == "conversation_busy" -> refused("Nuo is busy in this chat. Summarize once it's done.")
                else -> refused(describe(e))
            }
        }) {
            if (backend.compact(id)) summarizing(id) else refused(NothingToSummarize)
        }
        return true
    }

    /** The server is being asked to start the main chat over: a message sent meanwhile waits, or it could get there first. */
    private var startingOver by mutableStateOf(false)

    /**
     * The user asked to start the main chat over: Nuo sees nothing said so
     * far from the next message on, while all of it stays on screen. False,
     * with [compactProblem] saying why, if it can't be asked for as things are.
     */
    fun startOver(): Boolean {
        val id = openId
        compactProblem = when {
            !onMain && !blankMain -> OnlyMainStartsOver
            opening || openError != null || unsynced -> "This chat can be reset once it's synced."
            exchanges.isEmpty() || resets.lastOrNull()?.afterTurnId == exchanges.last().turnId -> NothingToReset
            pendingHere?.let { it.error == null || it.lost } == true || queuedHere.isNotEmpty() -> "Nuo is still answering. Reset once it's done."
            compactingHere -> "Earlier messages are being summarized. Reset once that's done."
            else -> null
        }
        if (compactProblem != null || id == null) return false
        if (startingOver) return true
        fun refused(text: String) {
            if (openId == id) compactProblem = text
        }
        startingOver = true
        launch({ e ->
            startingOver = false
            pump()
            refused(if (e is ServerError && e.code == "conversation_busy") "Nuo is busy in this chat. Reset once it's done." else describe(e))
        }) {
            val reset = backend.reset(id)
            startingOver = false
            if (openId == id) {
                if (reset == null) refused(NothingToReset)
                else {
                    if (resets.none { it.id == reset.id }) resets = resets + reset
                    compactionError = null
                }
                // For the phone's copy to have it too, and anything Nuo wrote meanwhile.
                resync()
            }
            pump()
        }
        return true
    }

    /** A fresh conversation: an empty screen until the first message. Nothing exists on the server until then. */
    fun newChat() { clear(null); pump() }

    /**
     * Sends [text] to the conversation on screen, or queues it until it can
     * go. False if there is nothing to send, or its files are still being read.
     */
    fun send(text: String): Boolean {
        val message = text.trim()
        val files = attachments
        if ((message.isEmpty() && files.isEmpty()) || readingFiles > 0) return false
        attachments = emptyList()
        compactProblem = null
        if (!canSend || queue.isNotEmpty() || pendingHere != null) {
            enqueue(message, files)
            return true
        }
        sendTo(openId, message, files, after = newestHere() ?: -1)
        return true
    }

    /**
     * Sends the answers tapped on Nuo's questions: as a message of its own,
     * leaving the composer's text and files for the person's next message.
     * False if it can't go now.
     */
    fun sendChoice(text: String): Boolean {
        val message = text.trim()
        if (message.isEmpty() || !canSend || queuedHere.isNotEmpty()) return false
        // A recording that wasn't written out is dealt with first; a typed one goes back to the box.
        if (pendingHere?.audio != null) return false
        compactProblem = null
        discard()
        // Behind another chat's, which may be going or stuck.
        if (!canSend || queue.isNotEmpty()) {
            enqueue(message)
            return true
        }
        sendTo(openId, message, emptyList(), after = newestHere() ?: -1)
        return true
    }

    /**
     * Sends a spoken message to the conversation on screen: [audio] (a WAV
     * recording) is written out first, then goes as a message of its own,
     * marked as dictated. Queued until it can go; false if nothing was recorded.
     */
    fun sendVoice(audio: ByteArray): Boolean {
        if (audio.isEmpty()) return false
        compactProblem = null
        if (!canSend || queue.isNotEmpty() || pendingHere != null) {
            enqueue("", audio = audio)
            return true
        }
        transcribeThen(
            Pending(++nextPending, openId, "", after = newestHere() ?: -1, known = knownIds(openId), dictated = true, audio = audio),
        )
        return true
    }

    private fun knownIds(to: Long?): Set<Long> =
        if (to == null) (list as? ChatListState.Loaded)?.chats?.map { it.id }?.toSet().orEmpty() else emptySet()

    /** Writes [p]'s recording out, then sends what it says. */
    private fun transcribeThen(p: Pending) {
        val audio = p.audio ?: return
        pending = p
        live = null
        launch({ e ->
            if (pending?.id == p.id) {
                didntGo(p.copy(error = describeVoice(e), needsSetup = e is ServerError && e.code == "transcription_unavailable"))
            }
        }) {
            val text = backend.transcribe(audio, "audio/wav").trim()
            if (pending?.id != p.id) return@launch
            if (text.isEmpty()) {
                didntGo(p.copy(error = NoWords))
                return@launch
            }
            // The words replace the recording, which is let go here.
            sendTo(p.conversationId, text, emptyList(), p.after, dictated = true, id = p.id, known = p.known)
        }
    }

    private fun sendTo(
        to: Long?,
        message: String,
        files: List<Attachment>,
        after: Long,
        dictated: Boolean = false,
        id: Long = ++nextPending,
        known: Set<Long> = knownIds(to),
    ) {
        val p = Pending(id, to, message, files, after = after, known = known, dictated = dictated)
        pending = p
        live = Live(p.id)
        stopped = null
        stoppedFor = null
        val here = scope
        launch({ e -> failed(p, e) }) {
            val reply = backend.chatStream(to, message, files, dictated) { e ->
                // Heard on the network's thread; taken in on this scope's, in order. Gone once the app locks.
                here.launch { live?.takeIf { it.pendingId == p.id }?.let { live = it.with(e) }; pump() }
            }
            if (pending?.id == p.id) {
                pending = null
                live = null
            }
            land(to, reply, p)
        }
    }

    /**
     * Sends the failed message again. One whose connection dropped is only
     * checked on: the server may still be answering it, and sending it again
     * would be answered, and paid for, twice.
     */
    fun retry() {
        val p = pendingHere?.takeIf { it.error != null } ?: return
        if (p.lost) {
            launch { runCatching { found(p) } }
            return
        }
        // Like any message, it waits for the conversation to be as the server has it.
        if (unsynced) return
        if (p in held) {
            // Another chat's may be going: it is next.
            held = held - p
            queue = listOf(Queued(p.id, p.conversationId, false, p.message, p.attachments, p.dictated, p.audio, p.after)) + queue
            pump()
            return
        }
        pending = null
        val after = if (p.conversationId == openId) newestHere() ?: p.after else p.after
        // A recording that wasn't written out is tried again as it is: nothing to say twice.
        if (p.audio != null) return transcribeThen(p.copy(error = null, needsSetup = false, after = after))
        sendTo(p.conversationId, p.message, p.attachments, after = after, dictated = p.dictated)
    }

    /** Drops the failed message, putting its text back where it can be edited. Not while it may still be answered. */
    fun discard() {
        val p = pendingHere?.takeIf { it.error != null && !it.lost } ?: return
        if (p in held) held = held - p else pending = null
        keep(p.message, p.attachments)
        pump()
    }

    fun rename(id: Long, newTitle: String) {
        val t = newTitle.trim().take(200).ifEmpty { return }
        notice = null
        launch({ e -> notice = "Couldn't rename that chat. ${describe(e)}" }) {
            backend.rename(id, t)
            if (openId == id) title = t
            fetchList()
        }
    }

    fun delete(id: Long) {
        notice = null
        launch({ e ->
            notice = if (e is ServerError && e.code == "conversation_busy") "Nuo is still answering in that chat. Delete it once it's done."
            else if (e is ServerError && e.code == "main_conversation") "The main chat goes on for good, so it can't be deleted."
            else "Couldn't delete that chat. ${describe(e)}"
        }) {
            backend.delete(id)
            keeper?.forget(id)
            // Whatever was waiting on it went with it.
            if (pending?.conversationId == id) pending = null
            queue = queue.filter { target(it) != id }
            held = held.filter { it.conversationId != id }
            if (openId == id) openMain()
            pump()
            (list as? ChatListState.Loaded)?.let { l -> list = ChatListState.Loaded(l.chats.filter { it.id != id }) }
            fetchList()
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

    var memories: MemoriesState by mutableStateOf(MemoriesState.Loading)
        private set

    var checks: ChecksState by mutableStateOf(ChecksState.Loading)
        private set

    fun refreshChecks() {
        launch({ e -> if (checks !is ChecksState.Loaded) checks = ChecksState.Failed(describe(e)) }) { fetchChecks() }
    }

    /** False once the server turned out to have no checks (one from before them). */
    var checksSupported: Boolean? by mutableStateOf(null)
        private set

    private suspend fun fetchChecks() {
        val gen = generation
        val list = try {
            backend.checks()
        } catch (e: ServerError) {
            if (e.status != 404 || gen != generation) throw e
            checksSupported = false
            checks = ChecksState.Loaded(emptyList())
            return
        }
        if (gen != generation) return
        checksSupported = true
        checks = ChecksState.Loaded(list)
    }

    /** Cancels a waiting check: it won't run. */
    suspend fun cancelCheck(id: Long): Result<Unit> = attempt {
        try {
            backend.cancelCheck(id)
        } catch (e: ServerError) {
            // Ran or cancelled meanwhile: either way it's no longer waiting.
            if (e.code != "check_not_found") throw e
        }
        (checks as? ChecksState.Loaded)?.let { l -> checks = ChecksState.Loaded(l.checks.filter { it.id != id }) }
        quietly { fetchChecks() }
        Unit
    }

    /** Nuo's own tasks, open first, then closed; null until fetched, or on a server without them. */
    var tasks: List<NuoTask>? by mutableStateOf(null)
        private set

    /** False on a server from before Nuo's task list. */
    var tasksSupported: Boolean? by mutableStateOf(null)
        private set

    fun refreshTasks() {
        launch({ }) { fetchTasks() }
    }

    private suspend fun fetchTasks() {
        val gen = generation
        val list = try {
            backend.tasks(closed = true)
        } catch (e: ServerError) {
            if (e.status != 404 || gen != generation) throw e
            tasksSupported = false
            return
        }
        if (gen != generation) return
        tasksSupported = true
        tasks = list.sortedWith(compareByDescending<NuoTask> { it.active }.thenByDescending { it.updatedAt })
    }

    /** Changes a task as the person; the list takes the answer. */
    suspend fun updateTask(
        id: Long, status: String? = null, note: String? = null, nextStep: String? = null, title: String? = null,
    ): Result<NuoTask> = attempt {
        val t = backend.updateTask(id, status, note, nextStep, title)
        tasks = tasks?.map { if (it.id == t.id) t else it }
        t
    }

    /** Nuo's threads, most recent first: its own conversations, not the person's chats. */
    val threads: List<ConversationSummary> get() =
        (list as? ChatListState.Loaded)?.chats.orEmpty().filter { it.taskId != null }

    /** The task the open conversation is a thread of, if it is one. */
    var openTaskId: Long? by mutableStateOf(null)
        private set

    /** Whether Nuo wrote in the main chat on its own since it was last open, and it isn't on screen. */
    val mainUnread: Boolean get() =
        !onMain && (list as? ChatListState.Loaded)?.chats?.any { it.main && it.unread > 0 } == true

    private fun listsUnread(id: Long) = (list as? ChatListState.Loaded)?.chats?.any { it.id == id && it.unread > 0 } == true

    /** What checks wrote in [id] has been seen: the server and the menu are told. */
    private fun read(id: Long, through: Long?) {
        (list as? ChatListState.Loaded)?.let { l ->
            if (l.chats.none { it.id == id && it.unread > 0 }) return@let
            list = ChatListState.Loaded(l.chats.map { if (it.id == id) it.copy(unread = 0) else it })
        }
        // One at a time, and never back: a late call for an older turn would bring the mark back.
        launch {
            reading.withLock {
                val sent = readThrough[id]
                if (through != null && sent != null && through <= sent) return@withLock
                backend.markRead(id, through)
                if (through != null) readThrough[id] = through
            }
        }
    }

    private val reading = kotlinx.coroutines.sync.Mutex()
    private val readThrough = mutableMapOf<Long, Long>()

    /** Whether the chat is on screen (its tab shown, the app in front): only then is what lands in it read. */
    var visible: Boolean = true

    fun refreshMemories() {
        launch({ e -> if (memories !is MemoriesState.Loaded) memories = MemoriesState.Failed(describe(e)) }) { fetchMemories() }
    }

    private suspend fun fetchMemories() {
        val gen = generation
        val live = backend.memories()
        val deleted = quietly { backend.memories(deleted = true) } ?: emptyList()
        if (gen != generation) return
        memories = MemoriesState.Loaded(live, deleted.sortedByDescending { it.deletedAt ?: it.updatedAt })
    }

    /** [block]'s value, or null if it failed; cancellation still cancels. */
    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** A memory with every state it has been in. */
    suspend fun memoryHistory(id: Long): Result<MemoryHistory> = attempt { backend.memory(id) }

    /** The cards on screen say whether computers have a memory as it is now; none have a deleted one. */
    private fun markMemory(id: Long, computers: Boolean) {
        exchanges = exchanges.map { e -> if (e.memoryChanges.none { it.memoryId == id }) e else e.copy(memoryChanges = e.memoryChanges.map { if (it.memoryId == id) it.copy(computers = computers) else it }) }
    }

    private fun marked(m: Memory) = markMemory(m.id, m.computers && m.deletedAt == null)

    private fun markSkill(id: Long, computers: Boolean) {
        exchanges = exchanges.map { e -> if (e.skillChanges.none { it.skillId == id }) e else e.copy(skillChanges = e.skillChanges.map { if (it.skillId == id) it.copy(computers = computers) else it }) }
    }

    private fun marked(s: UserSkill) = markSkill(s.id, s.computers && s.deletedAt == null)

    /** Saves a memory written or edited by the person: a new one when [id] is null. */
    suspend fun saveMemory(id: Long?, text: String, summary: String, pinned: Boolean, computers: Boolean? = null): Result<Memory> = attempt {
        (if (id == null) backend.createMemory(text, summary, pinned, computers) else backend.editMemory(id, text, summary, pinned, computers))
            .also { marked(it); quietly { fetchMemories() } }
    }

    suspend fun deleteMemory(id: Long): Result<Unit> = attempt {
        backend.deleteMemory(id)
        markMemory(id, false)
        quietly { fetchMemories() }
        Unit
    }

    /** Puts a memory back as one of its versions left it; a deleted version deletes it. */
    suspend fun restoreMemory(id: Long, versionId: Long): Result<Memory> = attempt {
        backend.restoreMemory(id, versionId).also { marked(it); quietly { fetchMemories() } }
    }

    /**
     * Undoes what [change] did: a memory Nuo made is deleted, an edit or a
     * deletion goes back to the version before it.
     */
    suspend fun revertMemoryChange(change: MemoryChange): Result<Unit> = attempt {
        if (change.action == MemoryChange.Action.Created) {
            backend.deleteMemory(change.memoryId)
            markMemory(change.memoryId, false)
        } else {
            val versions = backend.memory(change.memoryId).versions
            val before = versions.lastOrNull { it.id < change.versionId } ?: throw ServerError(404, "memory_not_found", null)
            marked(backend.restoreMemory(change.memoryId, before.id))
        }
        quietly { fetchMemories() }
        Unit
    }

    var skills: SkillsState by mutableStateOf(SkillsState.Loading)
        private set

    fun refreshSkills() {
        launch({ e -> if (skills !is SkillsState.Loaded) skills = SkillsState.Failed(describe(e)) }) { fetchSkills() }
    }

    private suspend fun fetchSkills() {
        val gen = generation
        val live = backend.skills()
        val deleted = quietly { backend.skills(deleted = true) } ?: emptyList()
        if (gen != generation) return
        skills = SkillsState.Loaded(live, deleted.sortedByDescending { it.deletedAt ?: it.updatedAt })
    }

    /** A skill with every state it has been in. */
    suspend fun skillHistory(id: Long): Result<SkillHistory> = attempt { backend.skill(id) }

    /** Saves a skill written or edited by the person: a new one when [id] is null. */
    suspend fun saveSkill(id: Long?, name: String, description: String, instructions: String, computers: Boolean? = null): Result<UserSkill> = attempt {
        (if (id == null) backend.createSkill(name, description, instructions, computers) else backend.editSkill(id, name, description, instructions, computers))
            .also { marked(it); quietly { fetchSkills() } }
    }

    suspend fun deleteSkill(id: Long): Result<Unit> = attempt {
        backend.deleteSkill(id)
        markSkill(id, false)
        quietly { fetchSkills() }
        Unit
    }

    /** Puts a skill back as one of its versions left it; a deleted version deletes it. */
    suspend fun restoreSkill(id: Long, versionId: Long): Result<UserSkill> = attempt {
        backend.restoreSkill(id, versionId).also { marked(it); quietly { fetchSkills() } }
    }

    /** Undoes what [change] did: a skill Nuo wrote is deleted, an edit or a deletion goes back to the version before it. */
    suspend fun revertSkillChange(change: SkillChange): Result<Unit> = attempt {
        if (change.action == MemoryChange.Action.Created) {
            backend.deleteSkill(change.skillId)
            markSkill(change.skillId, false)
        } else {
            val versions = backend.skill(change.skillId).versions
            val before = versions.lastOrNull { it.id < change.versionId } ?: throw ServerError(404, "skill_not_found", null)
            marked(backend.restoreSkill(change.skillId, before.id))
        }
        quietly { fetchSkills() }
        Unit
    }

    /** The proposal as the server has it now, for a review opened later. */
    suspend fun proposal(id: Long): Result<Proposal> = attempt { fetchProposal(id) }

    /** Approves or rejects a proposal; the conversation shows the outcome. */
    suspend fun decide(p: Proposal, approve: Boolean, note: String? = null): Result<Proposal> {
        // All of it in this scope: the review closing midway still leaves the chat and the ledger right.
        return attempt {
            orRecheck(p.id) { if (approve) backend.approve(p.id) else backend.reject(p.id, note?.trim()?.ifEmpty { null }) }
                .also { keepProposal(it); keepAgain(it); if (it.status == Proposal.Status.Applied) changed(it) }
        }
    }

    /** Undoes an applied proposal's changes to the ledger. */
    suspend fun revert(p: Proposal): Result<Proposal> {
        val record = p.recordId ?: return Result.failure(ServerError(422, "not_revertable", null))
        return attempt {
            orRecheck(p.id) {
                try {
                    if (p.domain == "calendar") backend.revertCalendarRecord(record) else backend.revertRecord(record)
                } catch (e: ServerError) {
                    if (e.code != "already_reverted") throw e
                }
            }
            changed(p)
            keepAgain(p)
            quietly { backend.proposal(p.id) }?.also(::keepProposal) ?: p.copy(status = Proposal.Status.Reverted).also(::keepProposal)
        }
    }

    /** Runs [block]; if it fails (decided elsewhere, out of date, lost on the way), shows the proposal as it is now, then fails. */
    private suspend fun <T> orRecheck(id: Long, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        quietly { fetchProposal(id) }
        throw e
    }

    /** The proposal from the server, shown in the chat; the ledger follows when it was applied or undone since. */
    private suspend fun fetchProposal(id: Long): Proposal {
        val gen = generation
        val p = backend.proposal(id)
        if (gen != generation) return p
        val was = exchanges.firstNotNullOfOrNull { e -> e.proposals.firstOrNull { it.id == id } }?.status
        keepProposal(p)
        // Its newer version isn't here yet: the conversation has it.
        if (p.status == Proposal.Status.Replaced) resync()
        if (was != null && was != p.status && p.status in setOf(Proposal.Status.Applied, Proposal.Status.Reverted)) changed(p)
        return p
    }

    /** [p] was decided or undone: the copy on the phone of its conversation says so too, once fetched again. */
    private fun keepAgain(p: Proposal) {
        decisions++
        if (keeper != null) launch { backend.conversation(p.conversationId) }
    }

    /** Proposals the server said a newer version replaced, which may not be here yet. */
    private val corrected = mutableSetOf<Long>()

    /** Proposal [id] left the chat because Nuo corrected it. */
    fun wasCorrected(id: Long): Boolean = id in corrected || exchanges.any { e -> e.proposals.any { id in it.replaces } }

    /** Puts [p] in the exchange it came from, in place of what was there. */
    private fun keepProposal(p: Proposal) {
        if (p.conversationId != openId) return
        if (p.status == Proposal.Status.Replaced) corrected += p.id
        exchanges = withoutReplaced(exchanges.map { e ->
            if (e.proposals.none { it.id == p.id }) e else e.copy(proposals = e.proposals.map { if (it.id == p.id) p else it })
        })
    }

    /**
     * Runs [block] for a screen that waits on it: a failure comes back as its words. It runs in this
     * scope, so a screen closing midway doesn't stop a change half made. Gone once the app locks.
     */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> {
        val gen = generation
        return try {
            val v = scope.async { block() }.await()
            if (gen != generation) Result.failure(CancellationException("locked")) else Result.success(v)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Unreachable) {
            Result.failure(if (e.maybeSent) Uncertain(e) else e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Forgets everything and stops all work: the app locked, or the phone was signed out. */
    fun reset() {
        job.cancel()
        job = SupervisorJob(parent.coroutineContext[Job])
        scope = CoroutineScope(parent.coroutineContext + job)
        openJob = null
        generation++
        list = ChatListState.Loading
        listShown = listAsked
        openId = null
        viewing = null
        goTo = null
        stopping = null
        mainId = null
        title = null
        openTaskId = null
        exchanges = emptyList()
        compactions = emptyList()
        resets = emptyList()
        compactionError = null
        compacting = emptySet()
        startingOver = false
        compactProblem = null
        earlierCostUsd = 0.0
        sync = LedgerSync.Synced
        syncProblem = null
        asOf = null
        fromKept = false
        keeping = null
        opening = false
        openError = null
        pending = null
        queue = emptyList()
        blankMain = false
        stopped = null
        stoppedFor = null
        heard = true
        asking = kotlinx.coroutines.sync.Mutex()
        writing = null
        toBox = null
        held = emptyList()
        live = null
        landed = emptyMap()
        draft = ""
        attachments = emptyList()
        readingFiles = 0
        notice = null
        memories = MemoriesState.Loading
        checks = ChecksState.Loading
        checksSupported = null
        readThrough.clear()
        tasks = null
        tasksSupported = null
        skills = SkillsState.Loading
        files.clear()
    }

    private fun failed(p: Pending, e: Exception) {
        if (pending?.id != p.id) return
        val lost = when (e) {
            is Unreachable -> e.maybeSent
            // The server's own refusals mean the turn never ran; anything else in front of it (a proxy's 502 or 504) may not.
            is ServerError -> e.code == "conversation_busy" || e.code.startsWith("http_5")
            is SignedOut -> false
            // A reply that came back and couldn't be read: the turn ran.
            else -> true
        }
        live = null
        queue = queue.map { it.copy(going = false) }
        didntGo(p.copy(
            error = if (lost) Lost else describe(e),
            needsSetup = e is ServerError && e.code == "agent_unavailable",
            lost = lost,
        ))
        // The server goes on with a turn whose phone went away, and stores it: watch for it.
        if (lost) launch { watch(pending!!) }
    }

    /** Checks every few seconds, for as long as a turn can run, whether the server answered [p] after all. */
    private suspend fun watch(p: Pending) {
        repeat(WatchTries) {
            delay(WatchEveryMs)
            if (pending?.id != p.id) return
            if (runCatching { found(p) }.getOrDefault(false)) return
        }
        // Longer than any turn runs: it isn't coming. Now it can be sent again.
        if (pending?.id == p.id) didntGo(p.copy(lost = false, error = "Nuo didn't get to answer this one. Try again, or edit it."))
    }

    /** Whether the server stored an answer to [p]; if so, shows it and clears the pending message. */
    private suspend fun found(p: Pending): Boolean {
        val id = p.conversationId ?: run {
            // A new conversation: one made since it was sent (allowing for the clocks differing), starting with this message.
            val fresh = backend.conversations()
                .filter { it.id !in p.known && it.createdAt >= p.sentAt - ClockSlackMs }
                .sortedBy { it.createdAt }
            fresh.firstOrNull { c -> backend.conversation(c.id).exchanges.firstOrNull { it.check == null && it.wake == null }?.message == p.message }?.id
        } ?: return false
        val c = backend.conversation(id)
        val answer = answered(c, p) ?: return false
        if (pending?.id != p.id) return true
        pending = null
        landed = landed + (answer.turnId to p.id)
        calendarAfter(listOf(answer))
        if (openId == p.conversationId && !opening) {
            openId = id
            title = c.title
            openTaskId = c.taskId
            exchanges = merge(c.exchanges, exchanges)
            compactions = c.compactions
            resets = c.resets
            compactionError = c.compactionError
            if (c.compacting) summarizing(id)
        }
        settled(p.conversationId, id, answer.turnId)
        fetchList()
        return true
    }

    /**
     * The server is summarizing the start of conversation [id]: says so until
     * the server says it is done, checking every few seconds for as long as
     * one can take, and shows the summary it stored, if any (one that fails
     * leaves the conversation as it was). A check that doesn't get through is
     * tried again at the next. One already being watched goes on being watched.
     * If none came, whether the user asked for it or not, the screen says so,
     * and why: the line that said it was under way never just goes.
     */
    private fun summarizing(id: Long) {
        if (id in compacting) return
        compacting = compacting + id
        // The summary it had: still the last one at the end, none was written. Unknown for a chat not on screen.
        val known = openId == id
        val before = compactions.lastOrNull()?.id
        if (known) compactionError = null
        fun failed(error: CompactionError) { if (openId == id) compactionError = error }
        launch {
            try {
                repeat(SummaryTries) {
                    delay(SummaryEveryMs)
                    val c = try {
                        backend.conversation(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SignedOut) {
                        throw e
                    } catch (e: ServerError) {
                        // The conversation is gone: nothing more to watch.
                        if (e.code == "conversation_not_found") return@launch
                        null
                    } catch (e: Exception) {
                        null
                    } ?: return@repeat
                    if (!c.compacting) {
                        if (openId == id && !opening) compactions = c.compactions
                        val error = c.compactionError
                        // A server from before it, or started again meanwhile, doesn't say why.
                        if (error != null || known && c.compactions.lastOrNull()?.id == before) {
                            failed(error ?: CompactionError("", "The server didn't say why. It may have restarted while the summary was being written.", System.currentTimeMillis(), c.exchanges.lastOrNull()?.turnId))
                        }
                        return@launch
                    }
                }
                failed(CompactionError("", "The server didn't say in time whether the summary was written. Open this chat again to see.", System.currentTimeMillis(), exchanges.lastOrNull()?.turnId))
            } finally {
                compacting = compacting - id
            }
        }
    }

    /** The newest turn of the conversation on screen, 0 if it has none; null for a new one, or while the server's hasn't come. */
    private fun newestHere(): Long? =
        exchanges.lastOrNull()?.turnId ?: 0L.takeIf { openId != null && !opening && openError == null && !unsynced }

    /**
     * The turn in [c] that answers [p]: newer than what was there when it was
     * sent, with its message. Sent before its chat had opened, what was there
     * isn't known: then the turn's own time tells an old one with the same words.
     */
    private fun answered(c: Conversation, p: Pending): Exchange? =
        c.exchanges.firstOrNull {
            it.turnId > p.after && it.check == null && it.wake == null && it.message == p.message &&
                (p.conversationId == null || p.after >= 0 || it.startedAt <= 0 || it.startedAt >= p.sentAt - ClockSlackMs)
        }

    private suspend fun land(to: Long?, reply: ChatReply, p: Pending) {
        landed = landed + (reply.exchange.turnId to p.id)
        calendarAfter(listOf(reply.exchange))
        // The files sent are already here: no need to fetch them back to show them.
        reply.exchange.uploads.zip(p.attachments).forEach { (f, a) ->
            if (files.size >= 32) files.clear()
            files[reply.conversationId to f.id] = a.bytes
        }
        // Still looking at that conversation (or the new one it became): show the answer there, once.
        // A new chat's answer doesn't land on the main chat while it is still loading.
        if (openId == to && !(to == null && opening) && exchanges.none { it.turnId == reply.exchange.turnId }) {
            openId = reply.conversationId
            exchanges = withoutReplaced(exchanges + reply.exchange)
            // Earlier cards of the same ones too: forgotten, no computer has it any more.
            reply.exchange.memoryChanges.forEach { markMemory(it.memoryId, it.computers) }
            reply.exchange.skillChanges.forEach { markSkill(it.skillId, it.computers) }
            if (sync == LedgerSync.Synced) asOf = System.currentTimeMillis()
        }
        // Nuo is done here, and there is more to summarize: whatever was in the way may not be any more.
        if (openId == reply.conversationId) compactProblem = null
        if (reply.compacting) summarizing(reply.conversationId)
        settled(to, reply.conversationId, reply.exchange.turnId)
        // The reply doesn't say which model answered; the stored turn does.
        if (reply.exchange.model == null) {
            launch {
                val stored = backend.conversation(reply.conversationId).exchanges.firstOrNull { it.turnId == reply.exchange.turnId } ?: return@launch
                if (openId == reply.conversationId) {
                    exchanges = exchanges.map { if (it.turnId == stored.turnId) it.copy(model = stored.model, costUsd = stored.costUsd) else it }
                }
            }
        }
        // A new conversation is named by the server from its first message.
        val chats = runCatching { fetchList() }.getOrNull()
        if (openId == reply.conversationId && title == null) {
            title = chats?.firstOrNull { it.id == reply.conversationId }?.title ?: reply.exchange.message.lineSequence().first().take(60)
        }
    }

    /** A message to [to] was answered by [turn], in conversation [id]: what waits for the same one follows it there. */
    private fun settled(to: Long?, id: Long, turn: Long) {
        queue = queue.map { it.copy(going = false) }.map { q ->
            when {
                to == null && q.conversationId == null && !q.toMain -> q.copy(conversationId = id, after = turn)
                target(q) == id -> q.copy(after = maxOf(q.after, turn))
                else -> q
            }
        }
        pump()
    }

    /** A failed message left behind by moving on: its text goes back to the box rather than away. A recording, or one others wait behind, waits in its chat. */
    private fun dropFailed() {
        val p = pending?.takeIf { it.error != null && !it.lost } ?: return
        pending = null
        // What waits behind it needs it to go first.
        if (p.audio != null || queue.any { it.conversationId == p.conversationId && !it.toMain || p.conversationId != null && target(it) == p.conversationId }) held = held + p
        else keep(p.message, p.attachments)
    }

    private fun keep(text: String, sent: List<Attachment> = emptyList()) {
        if (sent.isNotEmpty()) {
            val waiting = attachments
            attachments = emptyList()
            attach(sent + waiting)
        }
        val back = Bubbles.plain(text)
        draft = if (draft.isBlank()) back else if (draft.contains(back)) draft else "$back\n\n$draft"
    }

    companion object {
        /** Well within what the server takes a request to make way for. */
        private const val AskAgainMs = 5_000L

        private const val WriteOutTries = 3

        /** The longest message the server takes. */
        private const val MaxMessageChars = 100_000

        /** Files one message may carry. */
        const val MaxAttachments = 10

        /** The most the files of one message may weigh together; the server takes no more. */
        const val MaxAttachmentTotal = 30 * 1024 * 1024
        private const val StaleAfterMs = 5 * 60_000L
        private const val WatchEveryMs = 5_000L
        /** About sixteen minutes: longer than the server lets a turn run. */
        private const val WatchTries = 192
        private const val ClockSlackMs = 10 * 60_000L

        /** How often, and how many times, a summary being written is checked on: as long as the server waits for one. */
        const val SummaryEveryMs = 4_000L
        const val SummaryTries = 75

        /** Fetched exchanges, then any held here that are newer: an answer that landed after the fetch left. */
        internal fun merge(fetched: List<Exchange>, local: List<Exchange>): List<Exchange> {
            val newest = fetched.maxOfOrNull { it.turnId } ?: Long.MIN_VALUE
            return withoutReplaced(fetched + local.filter { it.turnId > newest })
        }

        /** [exchanges] without the proposals a newer version took the place of: only that one is there to decide on. */
        internal fun withoutReplaced(exchanges: List<Exchange>): List<Exchange> {
            val gone = exchanges.flatMap { e -> e.proposals.flatMap { it.replaces } }.toSet()
            fun out(p: Proposal) = p.id in gone || p.status == Proposal.Status.Replaced
            return exchanges.map { e -> if (e.proposals.none(::out)) e else e.copy(proposals = e.proposals.filterNot(::out)) }
        }

        /** A change sent to the server whose answer never came back. */
        class Uncertain(cause: Throwable) : Exception(cause)

        /** The proposal under review gave way to a newer version. */
        const val Corrected = "Nuo has corrected this proposal. Review the new version."

        const val NothingToSummarize = "There's nothing to summarize yet: the latest answer always stays as it is."

        const val NothingToReset = "There's nothing to reset: Nuo already starts fresh from here."

        const val OnlyMainStartsOver = "Only the main chat can be reset. Here, start a new chat instead."

        const val NoWords = "Nuo didn't catch any words in that recording."

        const val Lost = "Lost touch with the server while Nuo was answering. It may still finish: this chat will update when it does."

        /** A recording that couldn't be written out, in words for the user. */
        fun describeVoice(e: Throwable): String = when {
            e is ServerError && e.code == "transcription_unavailable" -> "Dictation isn't set up yet. Pick a dictation model in Settings."
            e is ServerError && e.code == "transcription_error" -> "The dictation model couldn't write that out" + (e.detail?.let { ": $it" } ?: ".")
            e is ServerError && e.code == "invalid_audio" -> e.detail?.replaceFirstChar { it.uppercase() }?.let { "The server couldn't take that recording: $it." } ?: "The server couldn't take that recording."
            e is ServerError && e.code == "http_413" -> "That recording is too long for the server. Try a shorter one."
            // A server from before dictation has no such route.
            e is ServerError && (e.code == "http_404" || e.code == "not_found") -> "Your server can't take dictation yet. Update it to the latest version."
            e is OtherServer -> describeProblem(e)
            e is Unreachable -> "Lost touch with the server before the recording was written out. Try again."
            else -> describe(e)
        }

        /** A chat failure, in words for the user. */
        fun describe(e: Throwable): String = when {
            e is ServerError && e.code == "agent_unavailable" -> "Chat isn't set up yet. Add your OpenRouter key and pick a chat model in Settings."
            e is ServerError && e.code == "llm_error" -> "The model couldn't answer" + (e.detail?.let { ": $it" } ?: ".")
            e is ServerError && e.code == "conversation_busy" -> "Nuo is still answering an earlier message here. This chat will update when it's done."
            e is ServerError && e.code == "conversation_not_found" -> "This conversation is gone from the server."
            e is ServerError && e.code == "bad_request" -> "The server couldn't take that message. It may be too long."
            e is ServerError && e.code == "invalid_attachment" -> e.detail?.replaceFirstChar { it.uppercase() }?.let { "Couldn't send the files: $it." } ?: "The server couldn't take those files."
            e is ServerError && e.code == "http_413" -> "The server couldn't take files this large. If it hasn't been updated lately, update it to the latest version."
            // A server from before files in chat refuses a message that carries some.
            e is ServerError && e.code == "http_422" -> "The server couldn't take that message. If it had files, update your server to the latest version."
            e is ServerError && e.code in setOf("invalid_memory", "invalid_skill", "proposal_stale", "revert_conflict") ->
                e.detail?.replaceFirstChar { it.uppercase() }?.let { if (e.code == "proposal_stale") "Things changed since Nuo proposed this: $it" else it }
                    ?: "The server didn't accept that."
            e is ServerError && e.code == "proposal_decided" && e.detail == "replaced" -> Corrected
            e is ServerError && e.code == "proposal_decided" -> "This was already decided."
            e is ServerError && e.code == "record_not_found" -> "These changes aren't on the server any more."
            e is Uncertain -> "Lost touch with the server, so this may or may not have gone through. Check again in a moment."
            e is ServerError && e.code == "memory_not_found" -> "That memory isn't on the server any more."
            e is ServerError && e.code == "skill_not_found" -> "That skill isn't on the server any more."
            e is ServerError && e.code == "proposal_not_found" -> "That proposal isn't on the server any more."
            e is ServerError && e.code == "already_reverted" -> "These changes were already undone."
            e is ServerError && e.code == "not_revertable" -> "These changes can't be undone from here."
            e is ServerError && (e.code == "not_found" || e.code == "http_404") -> "Your server doesn't know about this yet. Update it to the latest version."
            e is Unreachable && e.maybeSent -> Lost
            else -> describeProblem(e)
        }
    }
}
