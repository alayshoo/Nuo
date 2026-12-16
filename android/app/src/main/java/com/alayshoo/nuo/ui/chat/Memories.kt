package com.alayshoo.nuo.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.MemoriesState
import com.alayshoo.nuo.server.Memory
import com.alayshoo.nuo.server.MemoryChange
import com.alayshoo.nuo.server.MemoryHistory
import com.alayshoo.nuo.server.MemoryVersion
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Section
import com.alayshoo.nuo.ui.finance.SheetTitle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

// The memories page.

/**
 * Everything Nuo remembers between chats: pinned memories first (they go
 * into every chat in full), then the rest, then the recently deleted, which
 * can be brought back. A memory opens on its own page, to edit, delete, or
 * put back as any earlier version.
 */
@Composable
fun MemoriesScreen(chats: Chats, onBack: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { chats.refreshMemories() }
    // "" is the list; "m<id>" one memory; "new" a memory being written.
    var at by rememberSaveable { mutableStateOf("") }
    BackHandler { if (at.isEmpty()) onBack() else at = "" }
    AnimatedContent(
        targetState = at,
        transitionSpec = {
            val dir = if (targetState.isNotEmpty()) 1 else -1
            val slide = spring<IntOffset>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow)
            (fadeIn() + slideInHorizontally(slide) { dir * it / 10 }) togetherWith (fadeOut() + slideOutHorizontally(slide) { -dir * it / 10 })
        },
        modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
        label = "memories",
    ) { page ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            when {
                page.isEmpty() -> MemoryList(chats, onOpen = { at = it })
                page == "new" -> MemoryPage(chats, null, onDone = { at = "" })
                else -> MemoryPage(chats, page.drop(1).toLongOrNull(), onDone = { at = "" })
            }
            NuoTopBar(
                title = when { page.isEmpty() -> "Memories"; page == "new" -> "New memory"; else -> "Memory" },
                onOpenMenu = { if (page.isEmpty()) onBack() else at = "" },
                icon = R.drawable.ic_back, iconDescription = "Back",
                actions = { if (page.isEmpty()) NuoIconButton(R.drawable.ic_plus, "New memory", onClick = { at = "new" }) },
            )
        }
    }
}

@Composable
private fun MemoryList(chats: Chats, onOpen: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp).testTag("memories"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Intro("What Nuo remembers from one chat to the next. Pinned memories go into every chat in full; Nuo looks the others up when they matter.")
        when (val s = chats.memories) {
            MemoriesState.Loading -> Intro("Loading memories")
            is MemoriesState.Failed -> Text(s.message, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp))
            is MemoriesState.Loaded -> {
                val pinned = s.live.filter { it.pinned }
                val rest = s.live.filterNot { it.pinned }.sortedByDescending { it.updatedAt }
                if (s.live.isEmpty()) Intro("Nothing yet. Nuo saves things as you chat, or add one yourself with the plus.")
                if (pinned.isNotEmpty()) {
                    Section("Pinned")
                    Card { pinned.forEach { MemoryRow(it, onClick = { onOpen("m${it.id}") }) } }
                }
                if (rest.isNotEmpty()) {
                    Section("Remembered")
                    Card { rest.forEach { MemoryRow(it, onClick = { onOpen("m${it.id}") }) } }
                }
                if (s.deleted.isNotEmpty()) {
                    Section("Recently deleted")
                    Card { s.deleted.take(10).forEach { MemoryRow(it, onClick = { onOpen("m${it.id}") }) } }
                }
                Text(
                    "${s.live.size} of 50 memories",
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** A memory in the list: its summary, the start of what it says, and when it last changed. */
@Composable
private fun MemoryRow(m: Memory, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val gone = m.deletedAt != null
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IconBadge(if (m.pinned) R.drawable.ic_pin else R.drawable.ic_brain, 36.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                m.summary,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = if (gone) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(m.text, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(
                if (gone) "Deleted ${moment(m.deletedAt!!)}" else "Changed ${moment(m.updatedAt)}",
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
            )
        }
    }
}

/**
 * One memory, editable in place, with its history underneath. A deleted
 * memory reads as it was, with the way to bring it back.
 */
@Composable
private fun MemoryPage(chats: Chats, id: Long?, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<MemoryHistory?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(id, reloads) {
        if (id == null) return@LaunchedEffect
        chats.memoryHistory(id).onSuccess { history = it; loadError = null }.onFailure { loadError = Chats.describe(it) }
    }
    val m = history?.memory
    var summary by rememberSaveable(id) { mutableStateOf("") }
    var text by rememberSaveable(id) { mutableStateOf("") }
    var pinned by rememberSaveable(id) { mutableStateOf(false) }
    // The fields take the memory as it loads, and again after each save; an edit in progress survives rotation.
    var seeded by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    if (m != null && seeded != m.updatedAt) {
        seeded = m.updatedAt
        summary = m.summary; text = m.text; pinned = m.pinned
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val gone = m?.deletedAt != null
    val dirty = id == null || m != null && (summary.trim() != m.summary || text.trim() != m.text || pinned != m.pinned)
    val ready = !busy && summary.isNotBlank() && text.isNotBlank() && dirty && !gone && (id == null || m != null)

    fun act(block: suspend () -> Result<*>, after: () -> Unit = { reloads++ }) {
        busy = true
        error = null
        scope.launch {
            block().onSuccess { after() }.onFailure { error = Chats.describe(it) }
            busy = false
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp).testTag("memory"),
    ) {
        if (id != null && m == null) {
            Intro(loadError ?: "Loading the memory")
            return@Column
        }
        if (gone) {
            Banner("Deleted ${moment(m!!.deletedAt!!)}. Nuo no longer sees it. Bring it back to use it again.")
            Spacer(Modifier.height(12.dp))
        }
        FieldLabel("Summary")
        MemoryField(summary, { summary = it.replace('\n', ' ').take(150) }, "One line Nuo sees in every chat", singleLine = true, enabled = !gone)
        FieldLabel("What Nuo remembers")
        MemoryField(text, { text = it.take(4000) }, "The details, in plain words", singleLine = false, enabled = !gone)
        Spacer(Modifier.height(12.dp))
        PinRow(pinned, enabled = !gone) { pinned = it }
        if (error != null) {
            Spacer(Modifier.height(12.dp))
            Text(error!!, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp))
        }
        Spacer(Modifier.height(20.dp))
        if (gone) {
            val last = history!!.versions.lastOrNull { !it.deleted }
            ActionPill(if (busy) "Bringing it back…" else "Bring it back", primary = true, enabled = !busy && last != null) {
                act({ chats.restoreMemory(id!!, last!!.id) })
            }
        } else {
            ActionPill(if (busy) "Saving…" else if (id == null) "Add memory" else "Save", primary = true, enabled = ready) {
                act({ chats.saveMemory(id, text.trim(), summary.trim(), pinned) }, after = { if (id == null) onDone() else reloads++ })
            }
            if (id != null) {
                Spacer(Modifier.height(8.dp))
                ConfirmPill("Delete memory", "Nuo will forget it.", enabled = !busy) { act({ chats.deleteMemory(id) }, after = onDone) }
            }
        }
        val versions = history?.versions.orEmpty()
        if (versions.size > 1 || versions.any { it.byNuo }) {
            Spacer(Modifier.height(20.dp))
            Section("History")
            Spacer(Modifier.height(8.dp))
            Card {
                versions.asReversed().forEachIndexed { i, v ->
                    val before = versions.getOrNull(versions.size - 2 - i)
                    VersionRow(v, before, current = i == 0, busy = busy, onRestore = { act({ chats.restoreMemory(id!!, v.id) }) })
                }
            }
        }
    }
}

/** One state in a memory's history: who made it, when, and what it said, with the way back to it. */
@Composable
private fun VersionRow(v: MemoryVersion, before: MemoryVersion?, current: Boolean, busy: Boolean, onRestore: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${if (v.byNuo) "Nuo" else "You"} ${verb(v, before)}",
                style = MaterialTheme.typography.labelLarge, color = colors.onSurface, modifier = Modifier.weight(1f),
            )
            Text(moment(v.at), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        if (!v.deleted) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (before != null && !before.deleted) diffAfter(before.text, v.text, colors.primary) else AnnotatedString(v.text),
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!current) {
            Spacer(Modifier.height(6.dp))
            Text(
                if (v.deleted) "Delete it again" else "Restore this version",
                style = MaterialTheme.typography.labelMedium, color = colors.primary,
                modifier = Modifier.clip(CircleShape).background(colors.surfaceContainer)
                    .clickable(enabled = !busy, role = Role.Button, onClick = onRestore).padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

private fun verb(v: MemoryVersion, before: MemoryVersion?): String = when {
    v.deleted -> "deleted it"
    before == null -> "saved it"
    before.deleted -> "brought it back"
    before.pinned != v.pinned && before.text == v.text && before.summary == v.summary -> if (v.pinned) "pinned it" else "unpinned it"
    else -> "changed it"
}

// In the chat.

/** "Remembered", "Updated memory", "Forgot": what a turn did to a memory, in a word or two. */
internal fun MemoryChange.label(): String = when (action) {
    MemoryChange.Action.Created -> "Remembered"
    MemoryChange.Action.Updated -> "Updated memory"
    MemoryChange.Action.Deleted -> "Forgot"
}

/** Who did it, said the way a byline reads: "Updated by Nuo". */
private fun MemoryChange.byline(): String = when (action) {
    MemoryChange.Action.Created -> "Remembered"
    MemoryChange.Action.Updated -> "Updated"
    MemoryChange.Action.Deleted -> "Forgotten"
} + " by " + (if (author == "agent") "Nuo" else "you")

/** A quiet line in Nuo's answer: the brain, what happened, and to which memory. Opens the details. */
@Composable
internal fun MemoryChip(change: MemoryChange, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(role = Role.Button, onClickLabel = "Show the memory", onClick = onClick)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .testTag("memory-change"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_brain), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)) { append(change.label()) }
                withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  ·  ") }
                withStyle(SpanStyle(color = colors.onSurfaceVariant, textDecoration = if (change.action == MemoryChange.Action.Deleted) TextDecoration.LineThrough else null)) { append(change.summary) }
            },
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A sheet from the bottom of the chat, over a dimmed backdrop: tapping the
 * backdrop or going back closes it. It keeps what it last showed while it
 * slides away.
 */
@Composable
internal fun <T> SheetLayer(item: T?, onDismiss: () -> Unit, content: @Composable ColumnScope.(T) -> Unit) {
    val motion = MaterialTheme.motionScheme
    var shown by remember { mutableStateOf(item) }
    if (item != null) shown = item
    BackHandler(enabled = item != null, onBack = onDismiss)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(item != null, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
        }
        AnimatedVisibility(
            item != null,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(motion.defaultSpatialSpec()) { it },
            exit = slideOutVertically(motion.fastSpatialSpec()) { it },
        ) {
            val s = shown ?: return@AnimatedVisibility
            val colors = MaterialTheme.colorScheme
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 680.dp)
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(colors.surface)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .navigationBarsPadding()
                    .testTag("sheet"),
            ) {
                Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 14.dp).size(36.dp, 4.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = 0.4f)))
                Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
                    key(s) { content(s) }
                }
            }
        }
    }
}

/**
 * What a memory change was: what Nuo saved, what it changed (the earlier
 * and the new wording, with the difference marked), or what it forgot.
 * From here the change can be undone, or the memory edited another way.
 */
@Composable
internal fun MemoryChangeDetails(change: MemoryChange, chats: Chats, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<MemoryHistory?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        chats.memoryHistory(change.memoryId).onSuccess { history = it; loadError = null }.onFailure { loadError = Chats.describe(it) }
    }
    var editing by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf<String?>(null) }

    val versions = history?.versions.orEmpty()
    val version = versions.firstOrNull { it.id == change.versionId }
    val before = versions.lastOrNull { it.id < change.versionId }
    val latest = versions.lastOrNull()
    val memory = history?.memory

    Row(verticalAlignment = Alignment.CenterVertically) {
        IconBadge(R.drawable.ic_brain, 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(change.summary, style = SheetTitle, color = colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${change.byline()} · ${moment(change.at)}",
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
            )
        }
    }
    Spacer(Modifier.height(18.dp))

    if (history == null) {
        Intro(loadError ?: "Loading the memory")
        return
    }

    if (editing && memory != null && memory.deletedAt == null) {
        var summary by rememberSaveable { mutableStateOf(memory.summary) }
        var text by rememberSaveable { mutableStateOf(memory.text) }
        var pinned by rememberSaveable { mutableStateOf(memory.pinned) }
        FieldLabel("Summary")
        MemoryField(summary, { summary = it.replace('\n', ' ').take(150) }, "One line Nuo sees in every chat", singleLine = true)
        FieldLabel("What Nuo remembers")
        MemoryField(text, { text = it.take(4000) }, "The details, in plain words", singleLine = false)
        Spacer(Modifier.height(12.dp))
        PinRow(pinned) { pinned = it }
        error?.let { Spacer(Modifier.height(10.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
        Spacer(Modifier.height(18.dp))
        val dirty = summary.trim() != memory.summary || text.trim() != memory.text || pinned != memory.pinned
        ActionPill(if (busy) "Saving…" else "Save", primary = true, enabled = !busy && dirty && summary.isNotBlank() && text.isNotBlank()) {
            busy = true; error = null
            scope.launch {
                chats.saveMemory(memory.id, text.trim(), summary.trim(), pinned)
                    .onSuccess { editing = false; done = "Saved. Nuo will use the new wording from now on."; reloads++ }
                    .onFailure { error = Chats.describe(it) }
                busy = false
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionPill("Cancel", primary = false, enabled = !busy) { editing = false; error = null }
        return
    }

    when (change.action) {
        MemoryChange.Action.Created -> TextBlock("What Nuo saved", AnnotatedString(version?.text ?: memory?.text.orEmpty()))
        MemoryChange.Action.Updated -> {
            if (before != null && version != null) {
                TextBlock("Before", diffBefore(before.text, version.text, colors.error), muted = true)
                Spacer(Modifier.height(10.dp))
                TextBlock("After", diffAfter(before.text, version.text, colors.primary))
                if (before.summary != version.summary) {
                    Spacer(Modifier.height(8.dp))
                    Text("Summary was “${before.summary}”", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                }
            } else {
                TextBlock("Now", AnnotatedString(version?.text ?: memory?.text.orEmpty()))
            }
        }
        MemoryChange.Action.Deleted -> TextBlock("What Nuo forgot", AnnotatedString(before?.text ?: version?.text.orEmpty()), muted = true)
    }

    // The memory moved on since: say where it stands, so undoing isn't a surprise.
    if (latest != null && latest.id != change.versionId) {
        Spacer(Modifier.height(12.dp))
        Banner(
            when {
                latest.deleted -> "This memory was deleted since."
                else -> "This memory changed since. Undoing this change also undoes what came after."
            },
        )
    }
    done?.let { Spacer(Modifier.height(12.dp)); Banner(it) }
    error?.let { Spacer(Modifier.height(10.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
    Spacer(Modifier.height(20.dp))

    // Undoing: a new memory is forgotten, an edit goes back to before, a deletion is brought back.
    val undone = when (change.action) {
        MemoryChange.Action.Created -> memory?.deletedAt != null
        MemoryChange.Action.Updated -> latest != null && before != null && latest.id != change.versionId && !latest.deleted && latest.text == before.text && latest.summary == before.summary && latest.pinned == before.pinned
        MemoryChange.Action.Deleted -> memory?.deletedAt == null
    }
    val undoLabel = when (change.action) {
        MemoryChange.Action.Created -> "Forget this memory"
        MemoryChange.Action.Updated -> if (memory?.deletedAt != null) "Bring back the earlier wording" else "Put back the earlier wording"
        MemoryChange.Action.Deleted -> "Bring it back"
    }
    if (memory?.deletedAt == null) {
        ActionPill("Edit memory", primary = !undone && change.action != MemoryChange.Action.Deleted, enabled = !busy) { editing = true; done = null }
        Spacer(Modifier.height(8.dp))
    }
    if (undone) {
        Text(if (change.action == MemoryChange.Action.Created) "Already forgotten" else "Undone", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp))
    } else {
        ActionPill(if (busy) "Undoing…" else undoLabel, primary = change.action == MemoryChange.Action.Deleted, enabled = !busy) {
            busy = true; error = null
            scope.launch {
                chats.revertMemoryChange(change)
                    .onSuccess {
                        done = when (change.action) {
                            MemoryChange.Action.Created -> "Forgotten. You can bring it back from Memories."
                            MemoryChange.Action.Updated -> "Back to the earlier wording."
                            MemoryChange.Action.Deleted -> "Back, as it was before Nuo deleted it."
                        }
                        reloads++
                    }
                    .onFailure { error = Chats.describe(it) }
                busy = false
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    ActionPill("Close", primary = false, enabled = true, onClick = onDone, quiet = true)
}

// Pieces.

@Composable
internal fun TextBlock(label: String, text: AnnotatedString, muted: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(if (muted) colors.surfaceContainer else colors.surfaceContainerHigh).padding(16.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = if (muted) colors.onSecondaryContainer else colors.onSurface)
    }
}

@Composable
internal fun Banner(text: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        text, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.secondaryContainer.copy(alpha = 0.6f)).padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

@Composable
internal fun FieldLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 8.dp),
    )
}

/** A text box on the field colour: one line for a summary, growing with the text for the memory itself. */
@Composable
internal fun MemoryField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    singleLine: Boolean,
    enabled: Boolean = true,
    tag: String = if (singleLine) "memory-summary" else "memory-text",
    minHeight: androidx.compose.ui.unit.Dp = if (singleLine) 56.dp else 120.dp,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.Sentences,
    mono: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(
        color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
        fontFamily = if (mono) androidx.compose.ui.text.font.FontFamily.Monospace else MaterialTheme.typography.bodyLarge.fontFamily,
    )
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = singleLine,
        enabled = enabled,
        textStyle = style,
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(capitalization = capitalization, autoCorrectEnabled = !mono),
        modifier = Modifier.fillMaxWidth().testTag(tag),
        decorationBox = { field ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = minHeight)
                    .clip(if (singleLine) CircleShape else RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 20.dp, vertical = if (singleLine) 16.dp else 16.dp),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty()) Text(hint, style = style.copy(color = colors.onSurfaceVariant))
                field()
            }
        },
    )
}

@Composable
private fun PinRow(pinned: Boolean, enabled: Boolean = true, onPinned: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(colors.surfaceContainerHigh)
            .clickable(enabled = enabled, role = Role.Switch) { onPinned(!pinned) }.padding(start = 18.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_pin), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Pinned", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            Text("In every chat in full, not only when it matters", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
        }
        Switch(
            checked = pinned, onCheckedChange = null, enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary, uncheckedTrackColor = colors.surfaceContainer, uncheckedBorderColor = colors.onSurfaceVariant.copy(alpha = 0.5f)),
        )
    }
}

/** A full-width pill: the main action filled, the others on the container colour, or just text when [quiet]. */
@Composable
internal fun ActionPill(label: String, primary: Boolean, enabled: Boolean, quiet: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = when {
            !enabled && primary -> colors.onSurfaceVariant
            primary -> colors.onPrimary
            danger -> colors.error
            quiet -> colors.onSurfaceVariant
            else -> colors.primary
        },
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(
                when {
                    quiet -> Color.Transparent
                    primary && enabled -> colors.primary
                    else -> colors.surfaceContainer
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 15.dp, horizontal = 16.dp),
    )
}

/** Asks once more: the first tap turns it into the question. */
@Composable
internal fun ConfirmPill(label: String, question: String, enabled: Boolean, onConfirm: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var armed by rememberSaveable { mutableStateOf(false) }
    Text(
        if (armed) "$question Tap again to confirm" else label,
        style = MaterialTheme.typography.labelLarge,
        color = colors.error,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .then(if (armed) Modifier.background(colors.errorContainer) else Modifier)
            .clickable(enabled = enabled, role = Role.Button) { if (armed) onConfirm() else armed = true }
            .padding(vertical = 15.dp, horizontal = 16.dp),
    )
}

// Words that changed.

/** Words, with the spaces after them, so the pieces put back together read as the text. */
private fun words(s: String): List<String> = Regex("""\S+\s*|\s+""").findAll(s).map { it.value }.toList()

/** Which words of [a] and [b] the two share, in order: the longest common subsequence, by word. */
private fun common(a: List<String>, b: List<String>): Pair<BooleanArray, BooleanArray> {
    val keepA = BooleanArray(a.size)
    val keepB = BooleanArray(b.size)
    // Long memories aren't compared word by word: the whole text is marked as it is.
    if (a.size.toLong() * b.size > 400_000) return keepA to keepB
    val n = a.size
    val m = b.size
    val t = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
        t[i][j] = if (a[i].trim() == b[j].trim()) t[i + 1][j + 1] + 1 else maxOf(t[i + 1][j], t[i][j + 1])
    }
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            a[i].trim() == b[j].trim() -> { keepA[i] = true; keepB[j] = true; i++; j++ }
            t[i + 1][j] >= t[i][j + 1] -> i++
            else -> j++
        }
    }
    return keepA to keepB
}

/** The earlier text, with the words that went struck through. */
internal fun diffBefore(before: String, after: String, mark: Color): AnnotatedString {
    val a = words(before)
    val (keep, _) = common(a, words(after))
    return marked(a, keep, SpanStyle(color = mark, textDecoration = TextDecoration.LineThrough, background = mark.copy(alpha = 0.10f)))
}

/** The new text, with the words that came in marked. */
internal fun diffAfter(before: String, after: String, mark: Color): AnnotatedString {
    val b = words(after)
    val (_, keep) = common(words(before), b)
    return marked(b, keep, SpanStyle(color = mark, fontWeight = FontWeight.SemiBold, background = mark.copy(alpha = 0.10f)))
}

/** [ws] put back together, each run of words not kept marked as one span, spaces inside it included. */
private fun marked(ws: List<String>, keep: BooleanArray, style: SpanStyle): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < ws.size) {
        if (keep[i] || ws[i].isBlank()) { append(ws[i]); i++; continue }
        var j = i
        while (j + 1 < ws.size && !keep[j + 1] && ws[j + 1].isNotBlank()) j++
        val run = ws.subList(i, j + 1).joinToString("")
        withStyle(style) { append(run.trimEnd()) }
        append(run.drop(run.trimEnd().length))
        i = j + 1
    }
}

// Times.

private val TimeOfDay = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
private val DayMonth = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
private val DayMonthYear = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.UK)

/** "today at 14:02", "yesterday", "3 Dec", "3 Dec 2025". */
internal fun moment(ms: Long, today: LocalDate = LocalDate.now()): String {
    val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val d = t.toLocalDate()
    return when {
        d == today -> "today at ${TimeOfDay.format(t)}"
        d == today.minusDays(1) -> "yesterday"
        d.year == today.year -> DayMonth.format(t)
        else -> DayMonthYear.format(t)
    }
}
