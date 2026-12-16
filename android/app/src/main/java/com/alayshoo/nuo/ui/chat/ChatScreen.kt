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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import kotlin.random.Random
import kotlinx.coroutines.delay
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
) {
    var memoryShown by remember { mutableStateOf<com.alayshoo.nuo.server.MemoryChange?>(null) }
    var skillShown by remember { mutableStateOf<com.alayshoo.nuo.server.SkillChange?>(null) }
    var composerHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val exchanges = chats.exchanges
    val pendingHere = chats.pendingHere
    val liveHere = chats.liveHere
    val landed = chats.landed
    val turns = remember(exchanges, pendingHere, liveHere, landed) { turns(exchanges, pendingHere, liveHere, landed, modelName) }

    val list = rememberLazyListState()
    // Nuo lives under the latest answer, not under the proposals that may follow it.
    val lastTurn = turns.lastOrNull { it !is Turn.Proposals }
    // As the typing box grows or shrinks, keep the end of the conversation just above it.
    LaunchedEffect(composerHeight) {
        if (turns.isNotEmpty()) list.scrollToItem(turns.lastIndex, scrollOffset = Int.MAX_VALUE)
    }

    // The list moves on its own only twice: to the end of a conversation just opened, and to a message just
    // sent. Never as an answer streams in or lands: the reader stays where they are.
    LaunchedEffect(chats.opened) {
        if (turns.isEmpty()) return@LaunchedEffect
        // To the very end, not the top of the last turn: a long answer (a table, say) would end up under the typing box.
        list.scrollToItem(turns.lastIndex, scrollOffset = Int.MAX_VALUE)
        // Answers with tables and charts take a moment to reach their full height.
        delay(300)
        list.scrollToItem(turns.lastIndex, scrollOffset = Int.MAX_VALUE)
    }
    val sending = chats.pendingHere?.takeIf { it.error == null }?.id
    LaunchedEffect(sending) {
        if (sending != null && turns.isNotEmpty()) list.animateScrollToItem(turns.lastIndex, scrollOffset = Int.MAX_VALUE)
    }

    fun send(text: String) {
        if (chats.send(text)) chats.draft = ""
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
                chats.openId?.let { chats.open(it) }
            }
            turns.isEmpty() -> Welcome(ballSeed, onAsk = { chats.send(it) })
            else -> LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().testTag("conversation"),
                contentPadding = PaddingValues(
                    start = 20.dp, end = 20.dp, top = TopBarBottom + 4.dp,
                    bottom = with(density) { composerHeight.toDp() } + ComposerMargin * 2 + 8.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                items(turns, key = { it.key }) { turn ->
                    when (turn) {
                        is Turn.User -> UserMessage(turn.text, turn.files) { f -> chats.openId?.let { chats.bytes(it, f) } ?: f.data }
                        is Turn.Nuo -> NuoMessage(
                            turn = turn,
                            isLatest = turn === lastTurn,
                            ballSeed = ballSeed,
                            files = { f -> chats.openId?.let { chats.bytes(it, f) } ?: f.data },
                            onMemory = { memoryShown = it },
                            onSkill = { skillShown = it },
                            onProposal = onReview,
                        )
                        is Turn.Proposals -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            turn.proposals.forEach { p -> ProposalCard(p, onReview = { onReview(p) }) }
                        }
                        is Turn.Failed -> FailedMessage(
                            turn,
                            onRetry = chats::retry,
                            onEdit = chats::discard,
                            onSettings = onOpenSettings,
                        )
                    }
                }
            }
        }
        NuoTopBar(title = chats.title ?: if (chats.openId == null) "New chat" else "Chat", onOpenMenu = onOpenMenu)

        // The typing box floats at the bottom; messages fade out as they pass under it.
        val surface = MaterialTheme.colorScheme.surface
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to surface.copy(alpha = 0f), 0.45f to surface, 1f to surface))
                .padding(start = ComposerMargin, end = ComposerMargin, top = 20.dp, bottom = ComposerMargin),
        ) {
            attachProblem?.let { problem ->
                Text(
                    problem,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                )
            }
            if (chats.busyElsewhere) {
                Text(
                    "Nuo is answering in another chat. You can send this once it's done.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                )
            }
            Composer(
                text = chats.draft,
                onText = { chats.draft = it },
                // One message at a time: while Nuo answers, what is typed waits in the box.
                onSend = {
                    attachProblem = if (chats.readingFiles > 0) "One moment: the files are still being read." else null
                    send(chats.draft)
                },
                files = chats.attachments,
                onRemove = { attachProblem = null; chats.detach(it) },
                onPickPhotos = {
                    photos.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onPickFiles = { documents.launch(arrayOf("application/pdf", "image/*", "text/*")) },
                modifier = Modifier.fillMaxWidth().onSizeChanged { composerHeight = it.height },
            )
        }
        // A memory change, opened from its line in an answer.
        SheetLayer(memoryShown, onDismiss = { memoryShown = null }) { change ->
            MemoryChangeDetails(change, chats, onDone = { memoryShown = null })
        }
        // A skill change, the same way.
        SheetLayer(skillShown, onDismiss = { skillShown = null }) { change ->
            SkillChangeDetails(change, chats, onDone = { skillShown = null })
        }
    }
}

/** A new conversation: Nuo, a line to start from, and a few things it can be asked. */
@Composable
private fun Welcome(ballSeed: Long?, onAsk: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().padding(horizontal = 28.dp).padding(top = 180.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NuoBall(NuoMood.Idle, size = 56.dp, seed = ballSeed ?: remember { Random.nextLong() })
        Spacer(Modifier.height(28.dp))
        Text("What would you like to know?", style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            "Nuo reads your finances on your server and works the numbers out there.",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 320.dp),
        )
        Spacer(Modifier.height(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Suggestions.forEach { s ->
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
private fun FailedMessage(turn: Turn.Failed, onRetry: () -> Unit, onEdit: () -> Unit, onSettings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("failed")) {
        Text(turn.message, style = MaterialTheme.typography.bodyMedium, color = colors.error)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                turn.needsSetup -> Pill("Open settings", primary = true, onClick = onSettings)
                // Sending it again could have it answered twice: only look for the answer.
                turn.waiting -> Pill("Check again", primary = true, onClick = onRetry)
                else -> Pill("Try again", primary = true, onClick = onRetry)
            }
            if (!turn.waiting) Pill("Edit message", primary = false, onClick = onEdit)
        }
    }
}

@Composable
private fun Pill(label: String, primary: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = if (primary) colors.onPrimary else colors.onSurface,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .background(if (primary) colors.primary else colors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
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

/** Space around the typing box. */
private val ComposerMargin = 12.dp

@Composable
private fun UserMessage(text: String, files: List<ChatFile>, bytes: suspend (ChatFile) -> ByteArray?) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (files.isNotEmpty()) SentFiles(files, bytes)
        if (text.isNotEmpty()) Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun NuoMessage(
    turn: Turn.Nuo,
    isLatest: Boolean,
    ballSeed: Long?,
    files: suspend (ChatFile) -> ByteArray?,
    onMemory: (com.alayshoo.nuo.server.MemoryChange) -> Unit = {},
    onSkill: (com.alayshoo.nuo.server.SkillChange) -> Unit = {},
    onProposal: (com.alayshoo.nuo.server.Proposal) -> Unit = {},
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
        if (turn.memoryChanges.isNotEmpty() || turn.skillChanges.isNotEmpty() || turn.decided.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
            Markdown(turn.answer.orEmpty(), Modifier.revealDown(streaming = turn.working))
        }
        turn.files.forEach { f ->
            Spacer(Modifier.height(12.dp))
            FileView(f, files)
        }
        if (turn.note != null) {
            Spacer(Modifier.height(8.dp))
            Text(turn.note, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (turn.footer != null && !turn.working) {
            Spacer(Modifier.height(10.dp))
            Text(turn.footer, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, modifier = Modifier.testTag("footer"))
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

/** A file Nuo made: a chart shown as itself, anything else as its name and size. */
@Composable
private fun FileView(file: ChatFile, bytes: suspend (ChatFile) -> ByteArray?) {
    val colors = MaterialTheme.colorScheme
    if (file.isImage) {
        val image by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, file.id) {
            value = bytes(file)?.let { b -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { decode(b)?.asImageBitmap() } }
        }
        val img = image
        if (img != null) {
            androidx.compose.foundation.Image(
                img, contentDescription = "Image from Nuo: ${file.name}",
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(img.width.toFloat() / img.height.coerceAtLeast(1))
                    .clip(RoundedCornerShape(16.dp))
                    .background(androidx.compose.ui.graphics.Color.White),
            )
            return
        }
    }
    Row(
        Modifier.clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainer).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_holdings), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(file.name, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(size(file.size), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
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

    // While working, the label breathes so it reads as "in progress".
    val pulse = if (turn.working) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(1f, 0.45f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha").value
    } else {
        1f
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
                modifier = Modifier.graphicsLayer { alpha = pulse },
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

/** An image, scaled down on the way in so a large chart can't run the phone out of memory. */
internal fun decode(bytes: ByteArray, max: Int = 2048): android.graphics.Bitmap? {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > max || bounds.outHeight / sample > max) sample *= 2
    return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
}
