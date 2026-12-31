package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.finance.SyncBadge
import com.alayshoo.nuo.ui.finance.SyncProblem
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * A conversation with Nuo, through the server: the person's messages, and
 * Nuo's answers with what it did to get there.
 *
 * Voices: the person writes in Figtree inside a soft box; Nuo answers in
 * Crimson Pro with no box. Everything Nuo did to get there is folded into a
 * single expandable row above its answer, and files it made (charts, tables)
 * follow the answer.
 */
@Composable
fun ChatScreen(
    chats: Chats,
    modifier: Modifier = Modifier,
    onOpenMenu: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    ballSeed: Long? = null,
    /** A model's name as the person knows it, for under each answer. */
    modelName: (String) -> String = ::shortModelName,
    /** Opens a proposal's review beside the chat. */
    onReview: (com.alayshoo.nuo.server.Proposal) -> Unit = {},
    /** False when the server has no dictation model: the microphone says where to pick one. Null while unknown. */
    dictation: Boolean? = null,
    /** The microphone; the phone's own unless one is given (screenshots). */
    voiceInput: VoiceInput? = null,
    /** Starts listening by itself; [onDictated] once it has, or can't. */
    dictate: Boolean = false,
    onDictated: () -> Unit = {},
    /** Opens Nuo's side panel, with its checks; null on a server without them. */
    onChecks: (() -> Unit)? = null,
    /** Opens Nuo's side on task [id] (null: on the list). */
    onTask: (Long?) -> Unit = { onChecks?.invoke() },
) {
    var memoryShown by remember { mutableStateOf<com.alayshoo.nuo.server.MemoryChange?>(null) }
    var skillShown by remember { mutableStateOf<com.alayshoo.nuo.server.SkillChange?>(null) }
    var summaryShown by remember { mutableStateOf<com.alayshoo.nuo.server.Compaction?>(null) }
    // Why the sync failed, opened from the warning.
    var explaining by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(chats.syncProblem) { if (chats.syncProblem == null) explaining = false }
    var composerHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val exchanges = chats.exchanges
    val pendingHere = chats.pendingHere
    val liveHere = chats.liveHere
    val landed = chats.landed
    val compactions = chats.compactions
    val summarizing = chats.compactingHere
    val earlierCost = chats.earlierCostUsd
    // Only the answer being written changes with each word that streams in: the rest is worked out once.
    val settled = remember(exchanges, pendingHere, landed, compactions, summarizing, earlierCost) {
        turns(exchanges, pendingHere, null, landed, modelName, compactions, summarizing, earlierCost)
    }
    val turns = remember(settled, liveHere) { withLive(settled, liveHere) }

    val list = rememberLazyListState()
    // A thread opens with a line saying whose it is: one item before the turns.
    val thread = chats.openTaskId != null
    val head = if (thread) 1 else 0
    // Nuo lives under the latest answer, not under the proposals that may follow it.
    val lastTurn = turns.lastOrNull { it is Turn.Nuo || it is Turn.User || it is Turn.Failed }
    // One row per message and what came of it, so a message just sent can hold room for its answer.
    val exchangeRows = remember(turns) { exchangeGroups(turns) }
    val tail = remember { ConversationTail() }
    // The row last sent from here: it takes up the whole screen, however short its answer. Always the last row, so
    // the room it holds is never left as a gap between two messages: the next one sent goes right under the answer.
    var asked by remember { mutableStateOf<String?>(null) }
    // Known while composing, not a frame later: without that room the list would be too short for a moment, and jump.
    val holder = if (pendingHere != null) exchangeRows.lastOrNull()?.first()?.key else asked
    val joined = remember(chats.opened) { mutableSetOf<String>() }
    val groups = remember(exchangeRows, holder, joined) { gatheredFrom(holder, exchangeRows, joined) }
    // On its way to a message just sent: no need to offer the way down meanwhile.
    var gliding by remember { mutableStateOf(false) }

    // Goes up when the server's messages, coming in before the ones shown, cut a glide short: it starts over.
    var glides by remember { mutableIntStateOf(0) }
    // The last messages, kept on the phone, were on screen, and the server's took over: earlier ones may now come
    // before them. Settled before they are laid out, so a reader at the end is still there, on anything new, and
    // one further up still sees the same messages. The list alone only finds its place again among nearby rows.
    val caughtUp = chats.caughtUp
    val met = remember { intArrayOf(caughtUp) }
    androidx.compose.runtime.SideEffect {
        if (met[0] == caughtUp) return@SideEffect
        met[0] = caughtUp
        // Still as it was laid out before the server's came.
        val top = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex } ?: return@SideEffect
        val now = groups.indexOfFirst { it.first().key == top.key } + head
        when {
            gliding -> { list.requestScrollToItem(groups.lastIndex + head, Int.MAX_VALUE); glides++ }
            pendingHere == null && asked == null && list.belowEnd(tail) <= 0 -> list.requestScrollToItem(groups.lastIndex + head, Int.MAX_VALUE)
            now >= head && now != top.index -> list.requestScrollToItem(now, list.firstVisibleItemScrollOffset)
            // What was at the top is gone: the end, rather than wherever the old place now is.
            now < head && top.key != "thread" -> list.requestScrollToItem(groups.lastIndex + head, Int.MAX_VALUE)
        }
    }
    val end by androidx.compose.runtime.rememberUpdatedState(groups.lastIndex + head)

    // The list moves on its own only three times: to the end of a conversation just opened, to bring a message
    // just sent to the top, and to keep the end in view when the keyboard or the typing box would cover it.
    // Never as an answer streams in or lands: the reader stays where they are.
    LaunchedEffect(chats.opened) {
        // Opened at a message a search found: that is where it goes (below).
        if (groups.isEmpty() || pendingHere != null || chats.goTo != null) return@LaunchedEffect
        asked = null
        // To the very end, not the top of the last turn: a long answer (a table, say) would end up under the typing box.
        list.scrollToItem(groups.lastIndex + head, scrollOffset = Int.MAX_VALUE)
        // Answers with tables and charts take a moment to reach their full height.
        delay(300)
        // The server's messages may have come in since, so the end is where it is now.
        if (asked == null) list.scrollToItem(end, scrollOffset = Int.MAX_VALUE)
    }
    // To the message a search found, once the messages it is among are here.
    LaunchedEffect(chats.goTo, chats.opening, chats.sync, exchanges) {
        val target = chats.goTo ?: return@LaunchedEffect
        if (chats.opening || groups.isEmpty()) return@LaunchedEffect
        val turn = exchanges.firstOrNull { target in it.messageIds }?.turnId
        if (turn == null) {
            // Not among the ones kept on the phone: the server's are on their way, or it's gone.
            if (chats.sync == LedgerSync.Syncing) return@LaunchedEffect
            chats.wentTo()
            list.scrollToItem(groups.lastIndex + head, scrollOffset = Int.MAX_VALUE)
            return@LaunchedEffect
        }
        val key = "u" + (landed[turn]?.let { "p$it" } ?: "t$turn")
        val at = groups.indexOfFirst { g -> g.any { it.key == key } }
        asked = null
        if (at >= 0) {
            list.scrollToItem(at + head)
            // Again once what is above it has its height; a finger already moving the list has the last word.
            delay(300)
            try {
                list.scrollToItem(at + head)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Only the scroll was called off, or this whole wait was: then it isn't done.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
            }
        }
        chats.wentTo()
    }
    // Going back to a chat Nuo is still answering in, the message is there before the rest: wait for it all.
    // Keyed by the row, which outlives the wait: a quick answer, or a failure, doesn't stop it halfway.
    LaunchedEffect(holder, chats.opening, glides) {
        if (pendingHere == null || chats.opening || groups.isEmpty()) return@LaunchedEffect
        asked = groups.last().first().key
        gliding = true
        try { list.glideTo(groups.lastIndex + head) { it.offset + tail.lead } } finally { gliding = false }
    }
    // A dictated message's length is only known once its words are written in: if it turns out too long to show
    // whole, go on to its end, unless the reader has moved since.
    val spoken = chats.pendingHere?.takeIf { it.dictated && it.error == null && !it.transcribing }?.id
    LaunchedEffect(spoken) {
        if (spoken == null) return@LaunchedEffect
        delay(VoiceRevealMax + 300L)
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == asked }
        if (row != null && row.offset == 0 && tail.lead > 0) list.glideTo(row.index) { it.offset + tail.lead }
    }
    LaunchedEffect(list) { list.keepEndInView(tail) }

    fun send(text: String) {
        when (ChatCommand.of(text)) {
            // Files waiting stay for the next message.
            ChatCommand.Compact -> if (chats.compact()) chats.draft = ""
            null -> if (chats.send(text)) chats.draft = ""
        }
    }

    // Picked files are read off the main thread; what can't go is said above the typing box.
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var attachProblem by remember { mutableStateOf<String?>(null) }
    fun take(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        // Sending waits until these are read, so they go with the message they were picked for.
        chats.readingFiles++
        val gen = chats.generation
        scope.launch {
            val problems = mutableListOf<String>()
            try {
                val max = com.alayshoo.nuo.server.Chats.MaxAttachments
                if (uris.size > max) problems += "A message can carry $max files at most."
                val read = uris.take(max).mapNotNull { uri ->
                    try {
                        readAttachment(context, uri)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: AttachmentProblem) {
                        problems += e.message.orEmpty()
                        null
                    } catch (e: Exception) {
                        problems += "Couldn't open that file."
                        null
                    } catch (e: OutOfMemoryError) {
                        problems += "That file is too large to open on this phone."
                        null
                    }
                }
                // Counted here, after reading, so two quick picks can't go past the limits together.
                // Files picked before the app locked don't come back after it.
                if (gen != chats.generation) return@launch
                chats.attach(read)?.let { problems += it }
            } finally {
                if (gen == chats.generation) chats.readingFiles--
            }
            attachProblem = problems.firstOrNull()
        }
    }
    // The microphone: asked for once, on the first tap; what it hears stays in memory until it is sent.
    val voice = voiceInput ?: remember(scope) { MicRecorder(scope) }
    androidx.compose.runtime.DisposableEffect(voice) { onDispose { voice.cancel() } }
    // Leaving the app lets go of the microphone and of what it heard: Android stops
    // a background app from hearing anything, so the rest would be silence.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle, voice) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) voice.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    // Read as the microphone is tapped: a button may hold on to the first `mic` it was given.
    val canDictate by androidx.compose.runtime.rememberUpdatedState(dictation)
    fun listen() {
        // Always at once: a message that can't go yet waits in the queue, once it is said.
        attachProblem = when {
            canDictate == false -> "Dictation isn't set up yet. Pick a dictation model in Settings."
            voice.start() -> null
            else -> "Couldn't use the microphone. Another app may have it."
        }
    }
    val micPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) listen() else attachProblem = "Nuo needs the microphone to take dictation. You can allow it in the phone's settings."
    }
    fun mic() {
        if (canDictate == false) return listen()
        val allowed = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (allowed) listen() else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(dictate) {
        if (!dictate) return@LaunchedEffect
        // Nothing may cover the recording.
        memoryShown = null; skillShown = null; summaryShown = null; explaining = false; chats.closeView()
        onDictated()
        mic()
    }

    val photos = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(com.alayshoo.nuo.server.Chats.MaxAttachments),
    ) { take(it) }
    val documents = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
    ) { take(it) }

    // The conversation scrolls underneath the top bar, under its fade.
    Box(modifier.fillMaxSize()) {
        when {
            chats.opening -> Notice(NuoMood.Working, "Opening the conversation", null, ballSeed)
            chats.openError != null -> Notice(NuoMood.Idle, "Couldn't open this conversation", chats.openError, ballSeed, "Try again") {
                chats.retryOpen()
            }
            turns.isEmpty() && chats.onMain -> Welcome(ballSeed, onAsk = { chats.send(it) }, main = true, below = with(density) { composerHeight.toDp() })
            turns.isEmpty() -> Welcome(ballSeed, onAsk = { chats.send(it) }, below = with(density) { composerHeight.toDp() })
            else -> androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val above = TopBarBottom + 4.dp
                val below = with(density) { composerHeight.toDp() } + ComposerMargin * 2 + 8.dp
                val room = with(density) { constraints.maxHeight - above.roundToPx() - below.roundToPx() }.coerceAtLeast(0)
                // As the keyboard goes, the list is measured taller a frame before the row holding the room is. The
                // list has room to spare itself until then, or it would be too short for that frame and slide down.
                // Only with the row on screen: elsewhere it isn't measured, and the space would stay.
                val held = tail.held
                val missing = if (held == room) 0 else androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    if (holder != null && list.layoutInfo.visibleItemsInfo.any { it.key == holder }) room else 0
                }
                androidx.compose.runtime.SideEffect { tail.below = with(density) { below.roundToPx() } }
                LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxSize().testTag("conversation"),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = above, bottom = below + with(density) { missing.toDp() }),
                    verticalArrangement = Arrangement.spacedBy(TurnGap),
                ) {
                    if (thread) item(key = "thread") {
                        ThreadHeader(chats.tasks?.firstOrNull { it.id == chats.openTaskId }, onTask = { onTask(chats.openTaskId) })
                    }
                    items(groups, key = { it.first().key }) { group ->
                        val last = group === groups.last()
                        ExchangeRow(
                            room = if (group.first().key == holder) room else 0,
                            last = last,
                            tail = tail,
                        ) {
                            group.forEach { turn ->
                                androidx.compose.runtime.key(turn.key) {
                                    when (turn) {
                                    is Turn.Check -> CheckLine(turn.check, turn.at)
                                    is Turn.Wake -> WakeLine(turn.report, turn.text, turn.at)
                                    is Turn.User -> UserMessage(turn.text, turn.files, turn.dictated, turn.transcribing, onView = chats::view) { f -> chats.openId?.let { chats.bytes(it, f) } ?: f.data }
                                    is Turn.Nuo -> NuoMessage(
                                        turn = turn,
                                        isLatest = turn === lastTurn,
                                        ballSeed = ballSeed,
                                        files = { f -> chats.openId?.let { chats.bytes(it, f) } ?: f.data },
                                        onView = chats::view,
                                        onMemory = { memoryShown = it },
                                        onSkill = { skillShown = it },
                                        onProposal = onReview,
                                        onChecks = onChecks ?: {},
                                        onTask = onTask,
                                        // Its questions take a tap while they are the last thing said.
                                        choicesOpen = turn === lastTurn && !turn.working && turn.reply == null,
                                        onChoice = {
                                            chats.sendChoice(it).also { sent ->
                                                if (!sent) attachProblem = "One message at a time: you can answer once Nuo is ready."
                                            }
                                        },
                                    )
                                    is Turn.Summary -> SummaryDivider(onClick = { summaryShown = turn.compaction })
                                    is Turn.Summarizing -> SummarizingDivider()
                                    is Turn.Proposals -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        turn.proposals.forEach { p -> ProposalCard(p, onReview = { onReview(p) }) }
                                    }
                                    is Turn.Failed -> FailedMessage(
                                        turn,
                                        canRetry = !chats.unsynced,
                                        onRetry = chats::retry,
                                        onEdit = {
                                            asked = null
                                            // Its row goes: back to the end of what is left, not the start of a long answer.
                                            if (groups.size > 1) list.requestScrollToItem(groups.lastIndex - 1 + head, Int.MAX_VALUE)
                                            chats.discard()
                                        },
                                        onSettings = onOpenSettings,
                                    )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        NuoTopBar(
            title = chats.title ?: when {
                chats.opening && chats.openId == null -> "Nuo"
                chats.openId == null -> "New chat"
                else -> "Chat"
            },
            onOpenMenu = onOpenMenu,
            // Nuo wrote in the main chat on its own, and it isn't this one.
            badge = chats.mainUnread,
            actions = {
                // A new chat has nothing to sync yet, and one that didn't open says so on the screen.
                if (chats.openError == null && (chats.opening || chats.openId != null)) {
                    SyncBadge(chats.sync, { if (chats.sync == LedgerSync.Failed && chats.syncProblem != null) explaining = true else chats.resync() })
                }
                if (onChecks != null) {
                    com.alayshoo.nuo.ui.components.NuoIconButton(
                        icon = com.alayshoo.nuo.R.drawable.ic_panel_right, contentDescription = "Nuo's side", onClick = onChecks,
                    )
                }
            },
        )

        // The typing box floats at the bottom; messages fade out as they pass under it.
        val surface = MaterialTheme.colorScheme.surface
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            val slack = with(density) { 48.dp.roundToPx() }
            val moreBelow by remember(list, tail) { androidx.compose.runtime.derivedStateOf { list.belowEnd(tail) > slack } }
            AnimatedVisibility(
                visible = moreBelow && !gliding && turns.isNotEmpty() && !chats.opening && chats.openError == null,
                enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
                exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
            ) {
                JumpToLatest(onClick = {
                    scope.launch { list.glideTo(groups.lastIndex + head) { it.offset + tail.height - list.room(tail) } }
                })
            }
            val queued = chats.queuedHere
            // A line above the box needs the page solid behind it, or the conversation shows through its words.
            val fade = if (attachProblem != null || chats.compactProblem != null || queued.isNotEmpty()) Brush.verticalGradient(listOf(surface.copy(alpha = 0f), surface), endY = with(density) { 20.dp.toPx() })
            else Brush.verticalGradient(0f to surface.copy(alpha = 0f), 0.45f to surface, 1f to surface)
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(fade)
                    .padding(start = ComposerMargin, end = ComposerMargin, top = 20.dp, bottom = ComposerMargin)
                    // The lines above the box count too, so the end of the conversation stays clear of them.
                    .onSizeChanged { composerHeight = it.height },
            ) {
                attachProblem?.let { problem ->
                    Text(
                        problem,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                    )
                }
                chats.compactProblem?.let { problem ->
                    Text(
                        problem,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp).testTag("compact-problem"),
                    )
                }
                LaunchedEffect(chats.returned) { chats.returnProblem?.let { attachProblem = it } }
                chats.failedElsewhere?.let {
                    Text(
                        "A message in another chat didn't go. Tap to see it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = chats::openFailed)
                            .padding(horizontal = 8.dp, vertical = 12.dp).testTag("failed-elsewhere"),
                    )
                }
                QueuedMessages(
                    queued,
                    why = when {
                        chats.openError != null || chats.sync == LedgerSync.Failed -> "Will go once your server can be reached"
                        chats.opening || chats.unsynced -> "Will go once this chat is synced"
                        pendingHere?.error != null -> "Will go after the message above"
                        chats.busyElsewhere -> "Will go once Nuo is done in another chat"
                        queued.any { it.going } -> "Nuo will read this after the step it's on"
                        else -> "Next in line"
                    },
                    onRemove = chats::unqueue,
                )
                // Above the box, over whatever is there; not under a recording, which has the field's place.
                CommandMenu(if (voice.recording) "" else chats.draft, onPick = { chats.draft = it.word })
                Composer(
                    text = chats.draft,
                    onText = { chats.draft = it; attachProblem = null; chats.compactProblem = null },
                    onSend = {
                        attachProblem = if (chats.readingFiles > 0) "One moment: the files are still being read." else null
                        send(chats.draft)
                    },
                    files = chats.attachments,
                    onRemove = { attachProblem = null; chats.detach(it) },
                    onView = { chats.view(it.asFile(-1)) },
                    onPickPhotos = {
                        photos.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onPickFiles = { documents.launch(arrayOf("application/pdf", "image/*", "text/*")) },
                    voice = voice,
                    onMic = ::mic,
                    onCancelVoice = { voice.cancel() },
                    returned = chats.returned,
                    onStop = if (chats.canStop) chats::stop else null,
                    stopping = chats.stoppingHere,
                    onSendVoice = {
                        val audio = voice.stop()
                        attachProblem = if (audio == null || !chats.sendVoice(audio)) "Nothing was recorded." else null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        // A memory change, opened from its line in an answer.
        SheetLayer(memoryShown, onDismiss = { memoryShown = null }) { change ->
            MemoryChangeDetails(change, chats, onDone = { memoryShown = null })
        }
        // The summary of the start of the conversation, from its line.
        SheetLayer(summaryShown, onDismiss = { summaryShown = null }) { c -> SummaryDetails(c, modelName) }
        // A skill change, the same way.
        SheetLayer(skillShown, onDismiss = { skillShown = null }) { change ->
            SkillChangeDetails(change, chats, onDone = { skillShown = null })
        }
        // A picture tapped, over everything.
        chats.viewing?.let { v ->
            PictureViewer(v.file, bytes = { f -> v.conversationId?.let { chats.bytes(it, f) } ?: f.data }, onClose = chats::closeView)
        }
        SyncProblem(explaining && chats.syncProblem != null, chats.syncProblem, chats.asOf, onRetry = chats::resync, onDismiss = { explaining = false })
    }
}

/**
 * A new conversation: Nuo, a line to start from, and a few things it can be
 * asked. The main chat, before its first message, says what it is for.
 */
@Composable
private fun Welcome(ballSeed: Long?, onAsk: (String) -> Unit, main: Boolean = false, below: androidx.compose.ui.unit.Dp = 0.dp) = androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
    val colors = MaterialTheme.colorScheme
    // With the keyboard up, or on a small phone, it starts higher and scrolls, clear of the typing box ([below]).
    val above = (maxHeight * 0.22f).coerceIn(TopBarBottom, 180.dp)
    Column(
        Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState())
            .padding(start = 28.dp, end = 28.dp, top = above, bottom = below + ComposerMargin),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NuoBall(NuoMood.Idle, size = 56.dp, seed = ballSeed ?: remember { Random.nextLong() })
        Spacer(Modifier.height(28.dp))
        Text(
            if (main) "Your chat with Nuo" else "What would you like to know?",
            style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center,
        )
        if (main) {
            Spacer(Modifier.height(8.dp))
            Text(
                "One chat that goes on for good. Nuo keeps up with your days here and follows up on things. For a one-off question, start a side chat from the menu.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        Spacer(Modifier.height(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            (if (main) MainSuggestions else Suggestions).forEach { s ->
                Text(
                    s,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainer)
                        .clickable(role = Role.Button) { onAsk(s) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }
    }
}

private val MainSuggestions = listOf(
    "What's coming up this week?",
    "How am I doing on my goals?",
    "Where did my money go last month?",
)

private val Suggestions = listOf(
    "Where did my money go last month?",
    "How has my net worth changed this year?",
    "What could I cut back on?",
)

/** Nuo with a line or two in the middle of the screen: opening a conversation, or why it couldn't. */
@Composable
private fun Notice(mood: NuoMood, title: String, body: String?, ballSeed: Long?, action: String? = null, onAction: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().padding(horizontal = 32.dp).padding(top = 220.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NuoBall(mood, size = 52.dp, seed = ballSeed ?: remember { Random.nextLong() })
        Spacer(Modifier.height(28.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
        if (body != null) {
            Spacer(Modifier.height(8.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 340.dp))
        }
        if (action != null) {
            Spacer(Modifier.height(28.dp))
            NuoButton(action, onAction, Modifier.widthIn(max = 240.dp).fillMaxWidth())
        }
    }
}

/** A message that didn't go through: why, and what to do about it. */
@Composable
private fun FailedMessage(turn: Turn.Failed, canRetry: Boolean, onRetry: () -> Unit, onEdit: () -> Unit, onSettings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("failed")) {
        Text(turn.message, style = MaterialTheme.typography.bodyMedium, color = colors.error)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                turn.needsSetup -> Pill("Open settings", primary = true, onClick = onSettings)
                // Sending it again could have it answered twice: only look for the answer.
                turn.waiting -> Pill("Check again", primary = true, onClick = onRetry)
                // Dimmed until the chat is synced, like Send.
                else -> Pill("Try again", primary = true, enabled = canRetry, onClick = onRetry)
            }
            if (!turn.waiting) Pill(if (turn.unwritten) "Discard" else "Edit message", primary = false, onClick = onEdit)
        }
    }
}

@Composable
private fun Pill(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (primary) colors.onPrimary else colors.onSurface,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .clip(CircleShape)
            .background(if (primary) colors.primary else colors.surfaceContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/**
 * How a block opens and closes in the conversation: no overshoot, since text
 * that grows past its size and settles back jumps under the eye.
 */
private val Settle = androidx.compose.animation.core.spring<androidx.compose.ui.unit.IntSize>(
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
)
private val SettleFast = androidx.compose.animation.core.spring<androidx.compose.ui.unit.IntSize>(
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMedium,
)

/** The longest a dictated message takes to write itself in. */
private const val VoiceRevealMax = 1400

/** Space around the typing box. */
private val ComposerMargin = 12.dp

@Composable
private fun UserMessage(
    text: String,
    files: List<ChatFile>,
    dictated: Boolean = false,
    transcribing: Boolean = false,
    onView: (ChatFile) -> Unit,
    bytes: suspend (ChatFile) -> ByteArray?,
) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (files.isNotEmpty()) SentFiles(files, bytes, onView)
        // Several that went together show as they were sent: a box each.
        remember(text, dictated) { com.alayshoo.nuo.server.Bubbles.split(text, dictated) }.forEach { b ->
            if (b.dictated) Copyable(b.text.takeUnless { transcribing }) { held, hold -> VoiceBubble(b.text, transcribing, held, hold) }
            else if (b.text.isNotEmpty()) Copyable(b.text) { held, hold ->
                Text(
                    text = b.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .widthIn(max = 300.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(bubble(held))
                        .then(hold)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/** The person's message box, a shade stronger while it is held. */
@Composable
private fun bubble(held: Boolean) = MaterialTheme.colorScheme.run { if (held) secondaryContainer else surfaceContainer }

/**
 * The messages waiting to go, above the typing box: a line says what they
 * wait for, and each can be taken back. A long queue scrolls, so it doesn't
 * cover the chat.
 */
@Composable
private fun QueuedMessages(queued: List<com.alayshoo.nuo.server.Queued>, why: String, onRemove: (Long) -> Unit) {
    if (queued.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("queued"),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            why,
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(end = 8.dp),
        )
        Column(
            Modifier.heightIn(max = 176.dp).verticalScroll(androidx.compose.foundation.rememberScrollState()),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            queued.forEach { q ->
                androidx.compose.runtime.key(q.id) {
                    Row(
                        Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainer)
                            .padding(start = if (q.dictated) 12.dp else 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (q.dictated) {
                            Icon(painterResource(R.drawable.ic_mic), "Dictated", tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            com.alayshoo.nuo.server.Bubbles.plain(q.message).ifEmpty { if (q.audio != null) "Voice message" else q.attachments.joinToString { it.name } },
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                            maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).padding(vertical = 10.dp),
                        )
                        com.alayshoo.nuo.ui.components.NuoIconButton(
                            R.drawable.ic_close, "Edit instead of sending", onClick = { onRemove(q.id) },
                            tint = colors.onSurfaceVariant.copy(alpha = 0.7f), iconSize = 18.dp,
                            modifier = Modifier.testTag("unqueue"),
                        )
                    }
                }
            }
        }
    }
}

/**
 * A spoken message. While its words are on their way the box says so, with
 * a quiet waveform breathing in it; when they arrive the box grows to fit
 * and they write themselves in, left to right, line by line. Words that were
 * already there when the message came on screen show at once. Either way a
 * small microphone in the corner says it was dictated, not typed.
 */
@Composable
private fun VoiceBubble(text: String, transcribing: Boolean, held: Boolean, hold: Modifier) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    // Words that arrive while this box is on screen write themselves in; words already here don't.
    val reveal = remember { androidx.compose.animation.core.Animatable(if (transcribing || text.isEmpty()) 0f else 1f) }
    LaunchedEffect(text.isNotEmpty() && !transcribing) {
        if (text.isNotEmpty() && !transcribing && reveal.value < 1f) {
            reveal.animateTo(1f, tween((text.length * 14).coerceIn(450, VoiceRevealMax), easing = androidx.compose.animation.core.LinearEasing))
        }
    }
    Row(
        Modifier
            .widthIn(max = 300.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(bubble(held))
            .then(hold)
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            .testTag("voice-message"),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            painterResource(R.drawable.ic_mic), "Dictated",
            tint = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp).size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        when {
            transcribing -> Transcribing()
            text.isEmpty() -> Text("Voice message", style = style, color = colors.onSurfaceVariant)
            else -> {
                // Laid out in full from the start, so the box is as wide as it will be at once; it grows downwards
                // a line at a time as the words reach each line, and the words fill in left to right.
                val shown = (text.length * reveal.value).toInt()
                var lines by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                val ink = androidx.compose.ui.text.buildAnnotatedString {
                    append(text)
                    if (shown < text.length) {
                        // A short soft edge ahead of the written part, then nothing.
                        val edge = minOf(text.length, shown + 6)
                        addStyle(androidx.compose.ui.text.SpanStyle(color = colors.onSurface.copy(alpha = 0.35f)), shown, edge)
                        addStyle(androidx.compose.ui.text.SpanStyle(color = androidx.compose.ui.graphics.Color.Transparent), edge, text.length)
                    }
                }
                Text(
                    ink, style = style, color = colors.onSurface,
                    onTextLayout = { lines = it },
                    modifier = Modifier
                        .layout { m, c ->
                            val p = m.measure(c)
                            val l = lines
                            val h = if (l == null || shown >= text.length) p.height
                            else l.getLineBottom(l.getLineForOffset(shown.coerceIn(0, text.length - 1))).toInt().coerceAtMost(p.height)
                            layout(p.width, h) { p.place(0, 0) }
                        }
                        .clipToBounds(),
                )
            }
        }
    }
}

/** "Transcribing", with three bars rising and falling in turn. */
@Composable
private fun Transcribing() {
    val colors = MaterialTheme.colorScheme
    val wave = rememberInfiniteTransition(label = "transcribing")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Transcribing", style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        repeat(4) { i ->
            val h by wave.animateFloat(
                0.25f, 1f,
                infiniteRepeatable(tween(420, delayMillis = 0), RepeatMode.Reverse, initialStartOffset = androidx.compose.animation.core.StartOffset(i * 120)),
                label = "bar$i",
            )
            Box(
                Modifier
                    .padding(horizontal = 1.5.dp)
                    .width(3.dp)
                    .height(16.dp * h)
                    .clip(CircleShape)
                    .background(colors.onSurfaceVariant),
            )
        }
    }
}

@Composable
private fun NuoMessage(
    turn: Turn.Nuo,
    isLatest: Boolean,
    ballSeed: Long?,
    files: suspend (ChatFile) -> ByteArray?,
    onView: (ChatFile) -> Unit,
    onMemory: (com.alayshoo.nuo.server.MemoryChange) -> Unit = {},
    onSkill: (com.alayshoo.nuo.server.SkillChange) -> Unit = {},
    onProposal: (com.alayshoo.nuo.server.Proposal) -> Unit = {},
    onChecks: () -> Unit = {},
    onTask: (Long?) -> Unit = {},
    choicesOpen: Boolean = false,
    onChoice: (String) -> Boolean = { false },
) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    // No animateContentSize here: it clips, and Nuo's hops and squish draw outside its bounds.
    Column(Modifier.fillMaxWidth()) {
        if (turn.steps.isNotEmpty() || turn.working) {
            Steps(turn)
            Spacer(Modifier.height(8.dp))
        }
        // What the answer did along the way: memories it kept, changes already decided.
        if (turn.memoryChanges.isNotEmpty() || turn.skillChanges.isNotEmpty() || turn.decided.isNotEmpty() || turn.checkChanges.isNotEmpty() || turn.taskChanges.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                turn.taskChanges.forEach { c -> TaskChip(c, onClick = { onTask(c.taskId) }) }
                turn.checkChanges.forEach { c -> CheckChip(c, onClick = onChecks) }
                turn.memoryChanges.forEach { c -> MemoryChip(c, onClick = { onMemory(c) }) }
                turn.skillChanges.forEach { c -> SkillChip(c, onClick = { onSkill(c) }) }
                turn.decided.forEach { p -> ProposalChip(p, onClick = { onProposal(p) }) }
            }
            Spacer(Modifier.height(12.dp))
        }
        AnimatedVisibility(
            visible = turn.answer != null,
            // No sliding open: the text fades in from the top down as it is written, and nothing else moves.
            enter = EnterTransition.None,
            // Nothing to fade: the text is already gone when the answer empties.
            exit = ExitTransition.None,
        ) {
            // The answer, cut where it places its charts; charts it doesn't place come after it.
            val parts = remember(turn.answer, turn.charts) { answerParts(turn.answer.orEmpty(), turn.charts) }
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                parts.forEach { part ->
                    when (part) {
                        is AnswerPart.Text -> Markdown(part.text, Modifier.revealDown(streaming = turn.working))
                        is AnswerPart.Chart -> ChartCard(part.chart)
                    }
                }
            }
        }
        // A chart drawn before any words of the answer: it shows while the answer is written.
        if (turn.answer == null && turn.charts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { turn.charts.forEach { ChartCard(it) } }
        }
        turn.files.forEach { f ->
            Spacer(Modifier.height(12.dp))
            NuoFile(f, files, onView)
        }
        // Once the turn is done: while Nuo still writes, they aren't open yet.
        if (turn.questions.isNotEmpty() && !turn.working) {
            Spacer(Modifier.height(16.dp))
            Choices(turn.key, turn.questions, turn.reply, choicesOpen, onChoice)
        }
        if (turn.note != null) {
            Spacer(Modifier.height(8.dp))
            Text(turn.note, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        val copyable = turn.answer?.takeIf { it.isNotBlank() }
        if (!turn.working && (copyable != null || turn.details != null)) {
            // The touch targets are wider than their icons, and bring their own space above and below;
            // this lines the first icon itself up with the text above.
            Row(Modifier.offset(x = -(48.dp - AnswerIcon) / 2)) {
                if (copyable != null) CopyAnswer(copyable)
                // Pulled in a little, so the two icons sit together.
                if (turn.details != null) AnswerDetailsButton(turn.details, Modifier.offset(x = if (copyable != null) (-10).dp else 0.dp))
            }
        }
        // Nuo lives under the latest answer: hopping while it works, idling after.
        if (isLatest) {
            val mood = if (turn.working) NuoMood.Working else NuoMood.Idle
            Spacer(Modifier.height(4.dp))
            val seed = ballSeed ?: remember { Random.nextLong() }
            NuoBall(mood, size = 36.dp, seed = seed)
        }
    }
}

internal fun size(bytes: Long): String = when {
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes bytes"
}

/**
 * Every step of one answer gathered into a single quiet row:
 * "Reasoning" / "Using health.sleep" while working, then
 * "Reasoned, used 2 tools" with a chevron to open the details.
 */
@Composable
private fun Steps(turn: Turn.Nuo) {
    var open by rememberSaveable(turn.key) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val chevron by animateFloatAsState(if (open) 90f else 0f, motion.fastSpatialSpec(), label = "chevron")

    // While working, the label breathes so it reads as "in progress". Read only as it is drawn: the row isn't
    // composed again for each frame of it.
    val pulse = if (turn.working) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(1f, 0.45f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha")
    } else {
        null
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .clip(CircleShape)
                .toggleable(value = open, enabled = turn.steps.isNotEmpty(), onValueChange = { open = it }, role = Role.Button)
                .padding(vertical = 6.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = summary(turn),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { alpha = pulse?.value ?: 1f },
            )
            if (turn.steps.isNotEmpty()) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    painterResource(R.drawable.ic_chevron), contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.graphicsLayer { rotationZ = chevron },
                )
            }
        }
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(Settle),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(SettleFast),
        ) {
            Column(
                Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainer)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                turn.steps.forEachIndexed { i, step -> StepRow(step, key = "${turn.key}-$i") }
            }
        }
    }
}

/**
 * One step, itself folded: just "Reasoned" or "Used ledger.search" until
 * opened, since a step's detail (reasoning, tool arguments and results)
 * can run long.
 */
@Composable
private fun StepRow(step: Step, key: String) {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val chevron by animateFloatAsState(if (open) 90f else 0f, motion.fastSpatialSpec(), label = "chevron")
    // A search still under way has nothing to show yet.
    val openable = (step.kind != Step.Kind.Search && step.kind != Step.Kind.Read) || step.detail.isNotEmpty() || step.sources.isNotEmpty()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .toggleable(value = open && openable, onValueChange = { open = it }, enabled = openable, role = Role.Button)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (step.kind) {
                    Step.Kind.Reasoning -> step.label
                    Step.Kind.Tool -> "Used ${step.label}"
                    Step.Kind.Search -> step.heading ?: "Searched the web"
                    Step.Kind.Read -> step.heading ?: "Read a file"
                },
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSecondaryContainer,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (openable) {
                Spacer(Modifier.width(2.dp))
                Icon(
                    painterResource(R.drawable.ic_chevron), contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevron },
                )
            }
        }
        AnimatedVisibility(
            visible = open && openable,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(Settle),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(SettleFast),
        ) {
            if (step.kind == Step.Kind.Search) SearchDetail(step)
            else Text(
                text = step.detail,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
            )
        }
    }
}

/**
 * What a web search found: its short answer, then each page it came from,
 * by title and site, opening in the browser when tapped.
 */
@Composable
private fun SearchDetail(step: Step) {
    val colors = MaterialTheme.colorScheme
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val code = androidx.compose.ui.text.SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, background = colors.surfaceContainerHigh)
    val link = androidx.compose.ui.text.SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)
    Column(Modifier.padding(top = 2.dp, bottom = 4.dp)) {
        if (step.detail.isNotEmpty()) {
            Text(
                text = inlineMarkdown(plainBlocks(step.detail), code, link),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (step.sources.isNotEmpty()) {
            Text(
                if (step.sources.size == 1) "Source" else "Sources",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSecondaryContainer,
                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
            )
            step.sources.forEach { source ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClickLabel = "Open ${source.site}", role = Role.Button) { runCatching { uri.openUri(source.url) } }
                        .heightIn(min = 48.dp)
                        .padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        source.title.ifEmpty { source.site },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    if (source.title.isNotEmpty()) {
                        Text(source.site, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** Block Markdown in a search answer, made plain for one small text: headings lose their marks, list items get bullets. */
private fun plainBlocks(text: String): String = text.lines().joinToString("\n") { line ->
    val t = line.trimStart()
    when {
        Regex("^#{1,6} ").containsMatchIn(t) -> t.trimStart('#').trim()
        t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ") -> "• " + t.drop(2)
        else -> line
    }
}

private fun summary(turn: Turn.Nuo): String {
    // While it works: what it is doing, when the server says; that it is, when it doesn't.
    if (turn.working) return turn.activity ?: "Working on it"
    val reasoned = turn.steps.any { it.kind == Step.Kind.Reasoning }
    if (turn.steps.isEmpty()) return ""
    val searched = turn.steps.any { it.kind == Step.Kind.Search }
    val read = turn.steps.filter { it.kind == Step.Kind.Read }.mapNotNull { it.heading }.distinct().size
    val readText = when (read) {
        0 -> null
        1 -> "read 1 file"
        else -> "read $read files"
    }
    val tools = turn.steps.count { it.kind == Step.Kind.Tool }
    val toolText = when (tools) {
        0 -> null
        1 -> "used 1 tool"
        else -> "used $tools tools"
    }
    return listOfNotNull(if (reasoned) "Thought it through" else null, readText, if (searched) "searched the web" else null, toolText)
        .joinToString(", ")
        .replaceFirstChar { it.uppercase() }
}

/** An image, scaled down on the way in (to [max] on a side, and [pixels] in all) so a large chart can't run the phone out of memory. */
internal fun decode(bytes: ByteArray, max: Int = 2048, pixels: Long = Long.MAX_VALUE): android.graphics.Bitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (
        bounds.outWidth / sample > max || bounds.outHeight / sample > max ||
        (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > pixels
    ) sample *= 2
    return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
}
