package com.alayshoo.nuo.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.alayshoo.nuo.server.MemoryChange
import com.alayshoo.nuo.server.SkillChange
import com.alayshoo.nuo.server.SkillHistory
import com.alayshoo.nuo.server.SkillVersion
import com.alayshoo.nuo.server.SkillsState
import com.alayshoo.nuo.server.UserSkill
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Section
import com.alayshoo.nuo.ui.finance.SheetTitle
import kotlinx.coroutines.launch

// The user's skills: how Nuo does a task the way they want it done.

/** The server's limits, so the fields stop where it would refuse. */
private const val MaxSkills = 30
private const val MaxName = 40
private const val MaxDescription = 200
private const val MaxInstructions = 6000

/** "monthly_review" as a person reads it: "Monthly review". */
internal fun skillTitle(name: String): String =
    name.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }.ifEmpty { name }

/** The first [n] characters as the server counts them (code points), never half an emoji. */
private fun String.upTo(n: Int): String =
    if (codePointCount(0, length) <= n) this else substring(0, offsetByCodePoints(0, n))

/** What can go in a name as it is typed: lowercase, with spaces and dashes turned into `_`. */
private fun nameInput(s: String): String =
    s.lowercase().map { if (it == ' ' || it == '-') '_' else it }.filter { it.isLetterOrDigit() && it.code < 128 || it == '_' }.joinToString("").take(MaxName)

/**
 * The user's skills: the ones in use, then the recently deleted, which can
 * be brought back. A skill opens on its own page, to edit, delete, or put
 * back as any earlier version.
 */
@Composable
fun SkillsScreen(chats: Chats, onBack: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { chats.refreshSkills() }
    // "" is the list; "s<id>" one skill; "new" a skill being written.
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
        label = "skills",
    ) { page ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            when {
                page.isEmpty() -> SkillList(chats, onOpen = { at = it })
                page == "new" -> SkillPage(chats, null, onDone = { at = "" })
                else -> SkillPage(chats, page.drop(1).toLongOrNull(), onDone = { at = "" })
            }
            NuoTopBar(
                title = when { page.isEmpty() -> "Skills"; page == "new" -> "New skill"; else -> "Skill" },
                onOpenMenu = { if (page.isEmpty()) onBack() else at = "" },
                icon = R.drawable.ic_back, iconDescription = "Back",
                actions = { if (page.isEmpty()) NuoIconButton(R.drawable.ic_plus, "New skill", onClick = { at = "new" }) },
            )
        }
    }
}

@Composable
private fun SkillList(chats: Chats, onOpen: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp).testTag("skills"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Intro("How Nuo does the things you ask for again, the way you like them. Nuo writes a skill once you've worked out a task together, or when you correct it, and follows it next time in any chat.")
        when (val s = chats.skills) {
            SkillsState.Loading -> Intro("Loading skills")
            is SkillsState.Failed -> Text(s.message, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp))
            is SkillsState.Loaded -> {
                if (s.live.isEmpty()) Intro("Nothing yet. Nuo writes skills as you chat, or add one yourself with the plus.")
                if (s.live.isNotEmpty()) {
                    Section("Your skills")
                    Card { s.live.sortedByDescending { it.updatedAt }.forEach { SkillRow(it, onClick = { onOpen("s${it.id}") }) } }
                }
                if (s.deleted.isNotEmpty()) {
                    Section("Recently deleted")
                    Card { s.deleted.take(10).forEach { SkillRow(it, onClick = { onOpen("s${it.id}") }) } }
                }
                Text(
                    "${s.live.size} of $MaxSkills skills",
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** A skill in the list: its name, when Nuo uses it, and when it last changed. */
@Composable
private fun SkillRow(s: UserSkill, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val gone = s.deletedAt != null
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        IconBadge(R.drawable.ic_skill, 36.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                skillTitle(s.name),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = if (gone) colors.onSurfaceVariant else colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(s.description, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(
                if (gone) "Deleted ${moment(s.deletedAt!!)}" else "Changed ${moment(s.updatedAt)}",
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
            )
        }
    }
}

/** The three fields of a skill, as one form: the name, when to use it, and the instructions. */
@Composable
private fun SkillFields(
    name: String, onName: (String) -> Unit,
    description: String, onDescription: (String) -> Unit,
    instructions: String, onInstructions: (String) -> Unit,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    FieldLabel("Name")
    MemoryField(
        name, { onName(nameInput(it)) }, "monthly_review", singleLine = true, enabled = enabled,
        tag = "skill-name", capitalization = KeyboardCapitalization.None, mono = true,
    )
    Hint("What Nuo loads it by: lowercase letters, digits and _")
    FieldLabel("When Nuo uses it")
    MemoryField(
        description, { onDescription(it.map { c -> if (c.isISOControl()) ' ' else c }.joinToString("").upTo(MaxDescription)) }, "One line Nuo sees in every chat",
        singleLine = false, enabled = enabled, tag = "skill-description", minHeight = 56.dp,
    )
    FieldLabel("Instructions")
    MemoryField(
        instructions, { onInstructions(it.upTo(MaxInstructions)) }, "How the task should go, step by step",
        singleLine = false, enabled = enabled, tag = "skill-instructions", minHeight = 220.dp,
    )
    Text(
        "%,d of %,d characters".format(instructions.codePointCount(0, instructions.length), MaxInstructions),
        style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
        textAlign = TextAlign.End, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, end = 8.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 6.dp),
    )
}

/**
 * One skill, editable in place, with its history underneath. A deleted
 * skill reads as it was, with the way to bring it back.
 */
@Composable
private fun SkillPage(chats: Chats, id: Long?, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<SkillHistory?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(id, reloads) {
        if (id == null) return@LaunchedEffect
        chats.skillHistory(id).onSuccess { history = it; loadError = null }.onFailure { loadError = Chats.describe(it) }
    }
    val s = history?.skill
    var name by rememberSaveable(id) { mutableStateOf("") }
    var description by rememberSaveable(id) { mutableStateOf("") }
    var instructions by rememberSaveable(id) { mutableStateOf("") }
    // The fields take the skill as it loads, and again after each save; an edit in progress survives rotation.
    var seeded by rememberSaveable(id) { mutableStateOf<Long?>(null) }
    if (s != null && seeded != s.updatedAt) {
        seeded = s.updatedAt
        name = s.name; description = s.description; instructions = s.instructions
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val gone = s?.deletedAt != null
    val dirty = id == null || s != null && (name.trim() != s.name || description.trim() != s.description || instructions.trim() != s.instructions)
    val ready = !busy && name.isNotBlank() && description.isNotBlank() && instructions.isNotBlank() && dirty && !gone && (id == null || s != null)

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
            .padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 24.dp).testTag("skill"),
    ) {
        if (id != null && s == null) {
            Intro(loadError ?: "Loading the skill")
            return@Column
        }
        if (gone) {
            Banner("Deleted ${moment(s!!.deletedAt!!)}. Nuo no longer uses it. Bring it back to use it again.")
            Spacer(Modifier.height(4.dp))
        }
        SkillFields(name, { name = it }, description, { description = it }, instructions, { instructions = it }, enabled = !gone)
        if (error != null) {
            Spacer(Modifier.height(12.dp))
            Text(error!!, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp))
        }
        Spacer(Modifier.height(20.dp))
        if (gone) {
            val last = history!!.versions.lastOrNull { !it.deleted }
            ActionPill(if (busy) "Bringing it back…" else "Bring it back", primary = true, enabled = !busy && last != null) {
                act({ chats.restoreSkill(id!!, last!!.id) })
            }
        } else {
            ActionPill(if (busy) "Saving…" else if (id == null) "Add skill" else "Save", primary = true, enabled = ready) {
                act({ chats.saveSkill(id, name.trim(), description.trim(), instructions.trim()) }, after = { if (id == null) onDone() else reloads++ })
            }
            if (id != null) {
                Spacer(Modifier.height(8.dp))
                ConfirmPill("Delete skill", "Nuo will stop using it.", enabled = !busy) { act({ chats.deleteSkill(id) }, after = onDone) }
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
                    // Not over unsaved edits: restoring refills the form.
                    SkillVersionRow(v, before, current = i == 0, busy = busy || (dirty && id != null), onRestore = { act({ chats.restoreSkill(id!!, v.id) }) })
                }
            }
        }
    }
}

/** One state in a skill's history: who made it, when, and what changed, with the way back to it. */
@Composable
private fun SkillVersionRow(v: SkillVersion, before: SkillVersion?, current: Boolean, busy: Boolean, onRestore: () -> Unit) {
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
            val was = before?.takeUnless { it.deleted }
            if (was != null && was.name != v.name) Small("Was ${skillTitle(was.name)}")
            if (was != null && was.description != v.description) Small("Now used: ${v.description}")
            if (was == null || was.instructions != v.instructions) {
                Spacer(Modifier.height(4.dp))
                Text(
                    if (was != null) diffAfter(was.instructions, v.instructions, colors.primary) else AnnotatedString(v.instructions),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                    maxLines = 4, overflow = TextOverflow.Ellipsis,
                )
            }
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

@Composable
private fun Small(text: String) {
    Spacer(Modifier.height(4.dp))
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun verb(v: SkillVersion, before: SkillVersion?): String = when {
    v.deleted -> "deleted it"
    before == null -> "wrote it"
    before.deleted -> "brought it back"
    before.name != v.name && before.instructions == v.instructions && before.description == v.description -> "renamed it"
    else -> "changed it"
}

// In the chat.

/** "Learned a skill", "Updated skill", "Deleted skill": what a turn did to a skill, in a word or two. */
private fun SkillChange.label(): String = when (action) {
    MemoryChange.Action.Created -> "Learned a skill"
    MemoryChange.Action.Updated -> "Updated skill"
    MemoryChange.Action.Deleted -> "Deleted skill"
}

private fun SkillChange.byline(): String = when (action) {
    MemoryChange.Action.Created -> "Written"
    MemoryChange.Action.Updated -> "Updated"
    MemoryChange.Action.Deleted -> "Deleted"
} + " by " + (if (author == "agent") "Nuo" else "you")

/** A quiet line in Nuo's answer: the book, what happened, and to which skill. Opens the details. */
@Composable
internal fun SkillChip(change: SkillChange, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(role = Role.Button, onClickLabel = "Show the skill", onClick = onClick)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .testTag("skill-change"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_skill), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)) { append(change.label()) }
                withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  ·  ") }
                withStyle(SpanStyle(color = colors.onSurfaceVariant, textDecoration = if (change.action == MemoryChange.Action.Deleted) TextDecoration.LineThrough else null)) { append(skillTitle(change.name)) }
            },
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * What a skill change was: the skill Nuo wrote, what it changed (the earlier
 * and the new instructions, with the difference marked), or what it deleted.
 * From here the change can be undone, or the skill edited another way.
 */
@Composable
internal fun SkillChangeDetails(change: SkillChange, chats: Chats, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<SkillHistory?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        chats.skillHistory(change.skillId).onSuccess { history = it; loadError = null }.onFailure { loadError = Chats.describe(it) }
    }
    var editing by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf<String?>(null) }

    val versions = history?.versions.orEmpty()
    val version = versions.firstOrNull { it.id == change.versionId }
    val before = versions.lastOrNull { it.id < change.versionId }
    val latest = versions.lastOrNull()
    val skill = history?.skill

    Row(verticalAlignment = Alignment.CenterVertically) {
        IconBadge(R.drawable.ic_skill, 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(skillTitle(change.name), style = SheetTitle, color = colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${change.byline()} · ${moment(change.at)}",
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
            )
        }
    }
    Spacer(Modifier.height(18.dp))

    if (history == null) {
        Intro(loadError ?: "Loading the skill")
        return
    }

    if (editing && skill != null && skill.deletedAt == null) {
        var name by rememberSaveable { mutableStateOf(skill.name) }
        var description by rememberSaveable { mutableStateOf(skill.description) }
        var instructions by rememberSaveable { mutableStateOf(skill.instructions) }
        SkillFields(name, { name = it }, description, { description = it }, instructions, { instructions = it })
        error?.let { Spacer(Modifier.height(10.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
        Spacer(Modifier.height(18.dp))
        val dirty = name.trim() != skill.name || description.trim() != skill.description || instructions.trim() != skill.instructions
        ActionPill(if (busy) "Saving…" else "Save", primary = true, enabled = !busy && dirty && name.isNotBlank() && description.isNotBlank() && instructions.isNotBlank()) {
            busy = true; error = null
            scope.launch {
                chats.saveSkill(skill.id, name.trim(), description.trim(), instructions.trim())
                    .onSuccess { editing = false; done = "Saved. Nuo will follow the new instructions from now on."; reloads++ }
                    .onFailure { error = Chats.describe(it) }
                busy = false
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionPill("Cancel", primary = false, enabled = !busy) { editing = false; error = null }
        return
    }

    val shown = if (change.action == MemoryChange.Action.Deleted) before ?: version else version
    TextBlock("When Nuo uses it", AnnotatedString(shown?.description ?: change.description), muted = true)
    Spacer(Modifier.height(10.dp))
    when (change.action) {
        MemoryChange.Action.Created -> TextBlock("What Nuo wrote down", AnnotatedString(version?.instructions ?: skill?.instructions.orEmpty()))
        MemoryChange.Action.Updated -> {
            if (before != null && version != null && !before.deleted) {
                if (before.instructions != version.instructions) {
                    TextBlock("Before", diffBefore(before.instructions, version.instructions, colors.error), muted = true)
                    Spacer(Modifier.height(10.dp))
                    TextBlock("After", diffAfter(before.instructions, version.instructions, colors.primary))
                } else {
                    TextBlock("Instructions", AnnotatedString(version.instructions))
                }
                if (before.name != version.name || before.description != version.description) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        listOfNotNull(
                            "Was called ${skillTitle(before.name)}".takeIf { before.name != version.name },
                            "Was used “${before.description}”".takeIf { before.description != version.description },
                        ).joinToString(". "),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            } else {
                TextBlock("Now", AnnotatedString(version?.instructions ?: skill?.instructions.orEmpty()))
            }
        }
        MemoryChange.Action.Deleted -> TextBlock("What Nuo deleted", AnnotatedString(before?.instructions ?: version?.instructions.orEmpty()), muted = true)
    }

    // The skill moved on since: say where it stands, so undoing isn't a surprise.
    if (latest != null && latest.id != change.versionId) {
        Spacer(Modifier.height(12.dp))
        Banner(if (latest.deleted) "This skill was deleted since." else "This skill changed since. Undoing this change also undoes what came after.")
    }
    done?.let { Spacer(Modifier.height(12.dp)); Banner(it) }
    error?.let { Spacer(Modifier.height(10.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
    Spacer(Modifier.height(20.dp))

    // Undoing: a new skill is deleted, an edit goes back to before, a deletion is brought back.
    val undone = when (change.action) {
        MemoryChange.Action.Created -> skill?.deletedAt != null
        MemoryChange.Action.Updated -> latest != null && before != null && latest.id != change.versionId && !latest.deleted &&
            latest.name == before.name && latest.description == before.description && latest.instructions == before.instructions
        MemoryChange.Action.Deleted -> skill?.deletedAt == null
    }
    val undoLabel = when (change.action) {
        MemoryChange.Action.Created -> "Delete this skill"
        MemoryChange.Action.Updated -> if (skill?.deletedAt != null) "Bring back the earlier version" else "Put back the earlier version"
        MemoryChange.Action.Deleted -> "Bring it back"
    }
    if (skill?.deletedAt == null) {
        ActionPill("Edit skill", primary = !undone && change.action != MemoryChange.Action.Deleted, enabled = !busy) { editing = true; done = null }
        Spacer(Modifier.height(8.dp))
    }
    if (undone) {
        Text(if (change.action == MemoryChange.Action.Created) "Already deleted" else "Undone", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp))
    } else {
        ActionPill(if (busy) "Undoing…" else undoLabel, primary = change.action == MemoryChange.Action.Deleted, enabled = !busy) {
            busy = true; error = null
            scope.launch {
                chats.revertSkillChange(change)
                    .onSuccess {
                        done = when (change.action) {
                            MemoryChange.Action.Created -> "Deleted. You can bring it back from Skills."
                            MemoryChange.Action.Updated -> "Back to the earlier version."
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
