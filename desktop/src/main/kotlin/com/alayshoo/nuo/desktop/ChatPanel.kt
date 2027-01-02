package com.alayshoo.nuo.desktop

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CompactionError
import com.alayshoo.nuo.server.Bubbles
import com.alayshoo.nuo.server.ChatListState
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.ConversationSummary
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.server.Proposal
import com.alayshoo.nuo.ui.chat.ChatNuo
import com.alayshoo.nuo.ui.chat.ChatNuoBall
import com.alayshoo.nuo.ui.chat.LeavesWith
import com.alayshoo.nuo.ui.chat.AnswerDetailsButton
import com.alayshoo.nuo.ui.chat.ChatCommand
import com.alayshoo.nuo.ui.chat.Choices
import com.alayshoo.nuo.ui.chat.CommandMenu
import com.alayshoo.nuo.ui.chat.Markdown
import com.alayshoo.nuo.ui.chat.MemoryChip
import com.alayshoo.nuo.ui.chat.ProposalCard
import com.alayshoo.nuo.ui.chat.ProposalChip
import com.alayshoo.nuo.ui.chat.ProposalReview
import com.alayshoo.nuo.ui.chat.SkillChip
import com.alayshoo.nuo.ui.chat.Steps
import com.alayshoo.nuo.ui.chat.Turn
import com.alayshoo.nuo.ui.chat.moment
import com.alayshoo.nuo.ui.chat.revealDown
import com.alayshoo.nuo.ui.chat.turns
import com.alayshoo.nuo.ui.chat.withLive
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu
import com.alayshoo.nuo.ui.components.rememberCopy
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import com.alayshoo.nuo.ui.theme.Poppins
import kotlinx.coroutines.delay
import kotlin.random.Random

private val PanelTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)
/** On either side of what's said; tables too wide for the column may grow into it. */
private val Side = 18.dp

/**
 * A chat with Nuo about the calendar, the notes and the docs, beside whatever page is
 * up. It shows the chats started on a computer and starts more of them; the
 * phone has them too. [asked] goes up each time it's opened, and
 * [over] is whether it's over the page rather than beside it. [up] is false while it slides away: then it takes no keys.
 */
@Composable
internal fun ChatPanel(chats: Chats, keys: Shortcuts, asked: Int, over: Boolean, up: Boolean, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var listing by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf<Proposal?>(null) }
    val place = remember(chats.opened) { Reading() }
    // As it stands now, once it's decided or fetched again.
    val review = reviewing?.let { r -> chats.exchanges.flatMap { it.proposals }.firstOrNull { it.id == r.id } ?: r }
    LaunchedEffect(chats) { chats.refreshList() }
    LaunchedEffect(chats.openId) { reviewing = null }
    DisposableEffect(keys) { onDispose { keys.typing = false } }
    // First, so it goes last: Escape closes the chat, not something on the page that can't be seen under it.
    BackHandler(up && over, onClose)
    BackHandler(up && listing) { listing = false }
    BackHandler(up && review != null) { reviewing = null }

    // Over a page, a click on it isn't one on what's under it.
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        review, modifier.pointerInput(Unit) {}.onFocusChanged { keys.typing = it.hasFocus }.testTag("chat"),
        transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using null },
        contentKey = { it?.id }, label = "review",
    ) { reviewed -> Column(Modifier.fillMaxSize()) {
        if (reviewed != null) {
            ProposalReview(reviewed, chats, ledger = null, onClose = { reviewing = null }, beside = false)
            return@Column
        }
        Row(Modifier.toolRow(start = Side, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (listing) "Your chats" else chats.title ?: if (chats.openId == null) "New chat" else "",
                style = PanelTitle, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (chats.sync == LedgerSync.Failed && chats.openError == null) NuoIconButton(
                R.drawable.ic_refresh, "Sync again", chats::resync, Modifier.size(36.dp), tint = colors.error, iconSize = 18.dp,
            )
            NuoIconButton(
                R.drawable.ic_clock, if (listing) "Back to the chat" else "Your chats", { listing = !listing; if (listing) chats.refreshList() },
                Modifier.size(36.dp).clip(CircleShape).background(if (listing) colors.secondaryContainer else Color.Transparent), iconSize = 18.dp,
            )
            NuoIconButton(R.drawable.ic_plus, "New chat", { listing = false; chats.newChat() }, Modifier.size(36.dp), iconSize = 18.dp)
            NuoIconButton(R.drawable.ic_close, "Close the chat", onClose, Modifier.size(36.dp), iconSize = 18.dp)
        }
        chats.notice?.let { said ->
            LaunchedEffect(said) { delay(8_000); chats.clearNotice() }
            Text(said, style = MaterialTheme.typography.bodySmall, color = colors.error, modifier = Modifier.padding(horizontal = Side, vertical = 4.dp))
        }
        if (!listing && chats.openError == null) chats.syncProblem?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error, modifier = Modifier.padding(horizontal = Side, vertical = 4.dp))
        }
        AnimatedContent(
            listing, Modifier.weight(1f),
            transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using null },
            label = "listing",
        ) { list ->
            if (list) ChatList(chats, Modifier.fillMaxSize(), onOpen = { listing = false; chats.open(it) })
            else Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) { Conversation(chats, place, onReview = { reviewing = it }) }
                Composer(chats, asked)
            }
        }
    } }
}

// The list.

@Composable
private fun ChatList(chats: Chats, modifier: Modifier, onOpen: (Long) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var renaming by remember { mutableStateOf<Long?>(null) }
    when (val l = chats.list) {
        ChatListState.Loading -> Quiet("Fetching your chats", modifier)
        is ChatListState.Failed -> Quiet(l.message, modifier, "Try again", chats::refreshList)
        is ChatListState.Loaded -> if (l.chats.isEmpty()) Quiet("No chats yet. The ones you start here, or on another computer, are listed here and on your phone.", modifier)
        else LazyColumn(modifier.fillMaxWidth().testTag("chat-list"), contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 12.dp)) {
            items(l.chats, key = { it.id }) { c ->
                Box(Modifier.animateItem()) {
                    if (renaming == c.id) RenameRow(c.title) { new -> renaming = null; if (new != null && new != c.title) chats.rename(c.id, new) }
                    else ChatRow(c, c.id == chats.openId, onOpen = { onOpen(c.id) }, onRename = { renaming = c.id }, onDelete = { chats.delete(c.id) })
                }
            }
            item(key = "scope") {
                Text(
                    "Only chats started on a computer are here. Your phone has these too.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.animateItem().padding(horizontal = 12.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@Composable
private fun ChatRow(c: ConversationSummary, open: Boolean, onOpen: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menu by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(RoundedCornerShape(16.dp))
            .background(if (open || menu) colors.secondaryContainer else if (hovered) colors.onSurface.copy(alpha = 0.05f) else Color.Transparent)
            .hoverable(interaction).clickable(onClickLabel = "Open", onClick = onOpen)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp).testTag("chat-${c.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(c.title, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(moment(c.updatedAt), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        Box {
            NuoIconButton(R.drawable.ic_more, "Rename or delete ${c.title}", { confirming = false; menu = true }, Modifier.size(34.dp), tint = colors.onSurfaceVariant, iconSize = 18.dp)
            NuoMenu(menu, onDismiss = { menu = false }, alignEnd = true) {
                if (!confirming) {
                    DropdownMenuItem({ Text("Rename", style = MaterialTheme.typography.bodyMedium) }, { menu = false; onRename() })
                    DropdownMenuItem({ Text("Delete", style = MaterialTheme.typography.bodyMedium, color = colors.error) }, { confirming = true })
                } else {
                    Text("Delete this chat for good?", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    DropdownMenuItem({ Text("Delete it", style = MaterialTheme.typography.bodyMedium, color = colors.error) }, { menu = false; onDelete() })
                    DropdownMenuItem({ Text("Keep it", style = MaterialTheme.typography.bodyMedium) }, { menu = false })
                }
            }
        }
    }
}

/** A chat's title, being changed: Enter or a click elsewhere keeps it, Escape doesn't. */
@Composable
private fun RenameRow(title: String, onDone: (String?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var text by remember { mutableStateOf(TextFieldValue(title, TextRange(0, title.length))) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    fun finish(new: String?) { if (!done) { done = true; onDone(new?.trim()?.ifEmpty { null }) } }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler { finish(null) }
    BasicTextField(
        text, { text = it },
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainer).padding(horizontal = 12.dp, vertical = 14.dp)
            .focusRequester(focus)
            .onFocusChanged { if (it.isFocused) focused = true else if (focused) finish(text.text) }
            .onPreviewKeyEvent { e -> (e.key == Key.Enter && e.type == KeyEventType.KeyDown).also { if (it) finish(text.text) } }
            .testTag("chat-rename"),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
    )
}

/** A line or two in the middle of the panel, with a way on if there is one. */
@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Column(modifier.fillMaxSize().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer, textAlign = TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(14.dp)); Pill(action, onAction, primary = true) }
    }
}

@Composable
private fun Pill(label: String, onClick: () -> Unit, primary: Boolean = false, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Text(
        label, style = MaterialTheme.typography.labelLarge,
        color = if (!enabled) colors.onSurfaceVariant else if (primary) colors.onPrimary else colors.onSurface,
        modifier = Modifier.clip(CircleShape).background(if (primary && enabled) colors.primary else colors.surfaceContainer)
            .clickable(enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

// The chat.

/** Where the reader is in the chat on screen, kept while a review or the list of chats is over it. */
private class Reading {
    val list = LazyListState()
    val nuo = ChatNuo()
    /** The end stays in view as an answer is written, until the reader scrolls away from it. */
    var follow by mutableStateOf(true)
    /** The message last sent, which brought the end into view. */
    var sent: Any? = null
}

@Composable
private fun Conversation(chats: Chats, place: Reading, onReview: (Proposal) -> Unit) {
    val settled = remember(chats.exchanges, chats.pendingHere, chats.landed, chats.compactions, chats.compactingHere, chats.compactionError) {
        turns(chats.exchanges, chats.pendingHere, null, chats.landed, compactions = chats.compactions, summarizing = chats.compactingHere, summaryError = chats.compactionError)
    }
    val turns = remember(settled, chats.liveHere) { withLive(settled, chats.liveHere) }
    val problem = chats.openError
    when {
        chats.opening -> return Quiet("Opening the chat")
        problem != null -> return Quiet(problem, action = "Try again", onAction = chats::retryOpen)
        turns.isEmpty() -> return Welcome(onAsk = { chats.send(it) })
    }
    val list = place.list
    LaunchedEffect(chats.pendingHere?.id) {
        // Once for each message, not again as the chat comes back from under a review.
        chats.pendingHere?.id?.let { if (it != place.sent) { place.sent = it; place.follow = true } }
    }
    LaunchedEffect(place) { snapshotFlow { list.isScrollInProgress }.collect { if (!it) place.follow = !list.canScrollForward || place.follow && !list.lastScrolledBackward } }
    LaunchedEffect(place, turns, place.follow) {
        if (place.follow) snapshotFlow { list.canScrollForward && !list.isScrollInProgress }.collect { behind ->
            // Asked again: the scroll that just ended may have been the reader's, away from the end.
            if (behind && place.follow) list.scrollToItem(list.layoutInfo.totalItemsCount - 1, Int.MAX_VALUE)
        }
    }
    val lastTurn = turns.lastOrNull { it is Turn.Nuo || it is Turn.User || it is Turn.Failed }
    SideEffect { if (lastTurn is Turn.Failed) place.nuo.gone() }
    LazyColumn(
        Modifier.fillMaxSize().testTag("conversation"), list,
        contentPadding = PaddingValues(start = Side, end = Side, top = 4.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        items(turns, key = { it.key }) { turn ->
            when (turn) {
                is Turn.User -> Said(turn)
                is Turn.Nuo -> Answer(turn, latest = turn === lastTurn, place.nuo, chats, onReview)
                is Turn.Proposals -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { turn.proposals.forEach { p -> ProposalCard(p, onReview = { onReview(p) }) } }
                is Turn.Failed -> Failed(turn, chats)
                is Turn.Summary -> Aside("Nuo reads a summary of what's above")
                is Turn.Summarizing -> Aside("Summarizing what's above")
                is Turn.SummaryFailed -> SummaryFailed(turn.error)
                // Nuo starts nothing on its own in these chats.
                is Turn.Check, is Turn.Wake -> {}
                // Nor is the main chat here, the only one started over.
                is Turn.StartedOver -> {}
            }
        }
    }
}

private val Suggestions = listOf("What's on this week?", "Which evening is free for dinner?", "What's still open in my lists?")

@Composable
private fun Welcome(onAsk: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        NuoBall(NuoMood.Idle, size = 48.dp, seed = remember { Random.nextLong() })
        Spacer(Modifier.height(22.dp))
        Text("Ask about your days and notes", style = MaterialTheme.typography.titleMedium, color = colors.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            "In the chats you start here, Nuo has your calendar, your notes and what you let computers see of its memories. You can go on with them on your phone.",
            style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 280.dp),
        )
        Spacer(Modifier.height(20.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) { Suggestions.forEach { s -> Pill(s, { onAsk(s) }) } }
    }
}

@Composable
private fun Said(turn: Turn.User) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // Files come from the phone, and stay there: here they're a name.
        turn.files.forEach { f -> Bubble { Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_file), "File", tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text(f.name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
        } } }
        remember(turn) { Bubbles.split(turn.text, turn.dictated) }.filter { it.text.isNotEmpty() }.forEach { b ->
            Bubble { SelectionContainer { Text(b.text, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface) } }
        }
    }
}

@Composable
private fun Bubble(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.widthIn(max = 420.dp).padding(start = 36.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 14.dp, vertical = 9.dp), content = content)

@Composable
private fun Answer(turn: Turn.Nuo, latest: Boolean, nuo: ChatNuo, chats: Chats, onReview: (Proposal) -> Unit) {
    val colors = MaterialTheme.colorScheme
    LeavesWith(nuo, turn.key)
    Column(Modifier.fillMaxWidth()) {
        if (turn.steps.isNotEmpty() || turn.working) { Steps(turn); Spacer(Modifier.height(4.dp)) }
        if (turn.decided.isNotEmpty() || turn.memoryChanges.isNotEmpty() || turn.skillChanges.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // To look into or undo on the phone, where they're kept.
                turn.memoryChanges.forEach { MemoryChip(it, onClick = null) }
                turn.skillChanges.forEach { SkillChip(it, onClick = null) }
                turn.decided.forEach { p -> ProposalChip(p, onClick = { onReview(p) }) }
            }
            Spacer(Modifier.height(10.dp))
        }
        turn.answer?.let { SelectionContainer { Markdown(it, Modifier.revealDown(streaming = turn.working, bleed = Side), bleed = Side) } }
        if (turn.questions.isNotEmpty() && !turn.working) {
            Spacer(Modifier.height(14.dp))
            Choices(turn.key, turn.questions, turn.reply, open = latest && turn.reply == null, onSend = chats::sendChoice)
        }
        turn.note?.let { Spacer(Modifier.height(8.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) }
        if (!turn.working) Row(Modifier.offset(x = (-8).dp)) {
            turn.answer?.takeIf { it.isNotBlank() }?.let { CopyButton(it) }
            turn.details?.let { AnswerDetailsButton(it, Modifier.size(32.dp)) }
        }
        if (latest) { Spacer(Modifier.height(4.dp)); ChatNuoBall(nuo, turn.key, if (turn.working) NuoMood.Working else NuoMood.Idle, size = 30.dp) }
    }
}

@Composable
private fun CopyButton(text: String) {
    val copy = rememberCopy()
    var copied by remember { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) { delay(1_500); copied = false }
    NuoIconButton(
        if (copied) R.drawable.ic_check else R.drawable.ic_copy, if (copied) "Copied" else "Copy the answer",
        { copy(text); copied = true },
        Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant, iconSize = 16.dp,
    )
}

/** A message that didn't go through: why, and what to do about it. */
@Composable
private fun Failed(turn: Turn.Failed, chats: Chats) {
    Column(Modifier.fillMaxWidth().testTag("failed")) {
        Text(
            // The key and the model are the phone's to set.
            if (turn.needsSetup) "Chat isn't set up yet. Add your OpenRouter key and pick a chat model in Nuo's settings on your phone." else turn.message,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (turn.waiting) "Check again" else "Try again", chats::retry, primary = true, enabled = turn.waiting || !chats.unsynced)
            if (!turn.waiting) Pill("Edit message", chats::discard)
        }
    }
}

@Composable
private fun Aside(text: String) =
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())

/** What's above couldn't be summarized; clicked, it says why. */
@Composable
private fun SummaryFailed(error: CompactionError) {
    val colors = MaterialTheme.colorScheme
    var open by remember(error) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.errorContainer).clickable { open = !open }
            .padding(horizontal = 14.dp, vertical = 8.dp).testTag("summary-failed"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Couldn't write the summary", style = MaterialTheme.typography.labelMedium, color = colors.onErrorContainer, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        if (open) Text(listOf(error.model, error.reason).filter { it.isNotBlank() }.joinToString(": "), style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
    }
}

// The typing box.

/** Enter sends, Shift+Enter starts a line. What can't go yet waits above the box. */
@Composable
private fun Composer(chats: Chats, asked: Int) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    var text by remember { mutableStateOf(TextFieldValue(chats.draft, TextRange(chats.draft.length))) }
    // Put there by something else: a message taken back to be edited.
    if (text.text != chats.draft) text = TextFieldValue(chats.draft, TextRange(chats.draft.length))
    // For what the person did, not for a new chat's first answer landing: they may be typing in a note by then.
    LaunchedEffect(asked, chats.returned, chats.opened) { focus.requestFocus() }
    LaunchedEffect(chats.openId == null) { if (chats.openId == null) focus.requestFocus() }
    fun send() {
        val went = when (ChatCommand.of(text.text)) {
            ChatCommand.Compact -> chats.compact()
            // Only the main chat's, which isn't here: it says so.
            ChatCommand.Reset -> chats.startOver()
            null -> chats.send(text.text)
        }
        if (went) { chats.draft = ""; text = TextFieldValue("") }
    }

    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
        chats.failedElsewhere?.let {
            Text(
                "A message in another chat didn't go. Click to see it.", style = MaterialTheme.typography.bodySmall, color = colors.error,
                modifier = Modifier.clickable(role = Role.Button, onClick = chats::openFailed).padding(horizontal = 6.dp, vertical = 8.dp),
            )
        }
        chats.compactProblem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error, modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)) }
        val queued = chats.queuedHere
        if (queued.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("queued"), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                if (chats.openError != null || chats.sync == LedgerSync.Failed) "Will go once your server can be reached" else if (chats.busyElsewhere) "Will go once Nuo is done in another chat" else "Next in line",
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp),
            )
            queued.forEach { q ->
                key(q.id) {
                    Row(Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainer).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(Bubbles.plain(q.message), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).padding(vertical = 8.dp))
                        NuoIconButton(R.drawable.ic_close, "Edit instead of sending", { chats.unqueue(q.id) }, Modifier.size(32.dp), tint = colors.onSurfaceVariant, iconSize = 14.dp)
                    }
                }
            }
        }
        CommandMenu(text.text, onPick = { chats.draft = it.word; focus.requestFocus() })
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(colors.surfaceContainer).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.Bottom) {
            BasicTextField(
                text, { if (it.text != text.text) chats.compactProblem = null; text = it; chats.draft = it.text },
                Modifier.weight(1f).heightIn(max = 160.dp).padding(vertical = 12.dp).focusRequester(focus)
                    .onPreviewKeyEvent { e ->
                        // Not while a word is still being put together, as in Japanese: Enter is that word's.
                        val sends = (e.key == Key.Enter || e.key == Key.NumPadEnter) && !e.isShiftPressed && text.composition == null
                        if (sends && e.type == KeyEventType.KeyDown) send()
                        sends
                    }
                    .testTag("chat-text"),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { field ->
                    if (text.text.isEmpty()) Text("Ask Nuo", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    field()
                },
            )
            Spacer(Modifier.width(6.dp))
            val stop = chats.canStop && text.text.isBlank()
            val ready = stop && !chats.stoppingHere || text.text.isNotBlank()
            Box(
                Modifier.padding(vertical = 5.dp).size(34.dp).clip(CircleShape).background(if (ready) colors.primary else colors.secondaryContainer)
                    .clickable(ready, onClickLabel = if (stop) "Stop Nuo" else "Send", role = Role.Button) { if (stop) chats.stop() else send() }.testTag("chat-send"),
                contentAlignment = Alignment.Center,
            ) { Icon(painterResource(if (stop) R.drawable.ic_stop else R.drawable.ic_arrow_up), if (stop) "Stop Nuo" else "Send", tint = if (ready) colors.onPrimary else colors.onSurfaceVariant, modifier = Modifier.size(18.dp)) }
        }
    }
}
