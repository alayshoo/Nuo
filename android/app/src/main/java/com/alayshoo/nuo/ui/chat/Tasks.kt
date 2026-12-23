package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.ConversationSummary
import com.alayshoo.nuo.server.NuoTask
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.GroupLabelStyle
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.launch

private fun local(ms: Long) = LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault())

/**
 * In place of the person's message, when Nuo started the turn itself: in the
 * main chat its threads reported back; in a thread the main chat handed it
 * work. A branch mark, when, and what came in.
 */
@Composable
internal fun WakeLine(report: Boolean, text: String, at: Long, today: LocalDate = LocalDate.now()) {
    val colors = MaterialTheme.colorScheme
    val heading = listOfNotNull(
        if (report) "Its threads reported back" else "Handed over from the main chat",
        at.takeIf { it > 0 }?.let { checkTime(local(it), today) },
    ).joinToString("  ·  ")
    Row(Modifier.fillMaxWidth().testTag("wake-line"), verticalAlignment = Alignment.Top) {
        Icon(
            painterResource(R.drawable.ic_thread), null,
            tint = colors.onSecondaryContainer, modifier = Modifier.padding(top = 1.dp).size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(heading, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            if (text.isNotBlank()) {
                Text(
                    text.trim(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = if (report) 4 else 6, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** At the top of a thread: whose it is and what it works on, so it isn't taken for one of the person's chats. */
@Composable
internal fun ThreadHeader(task: NuoTask?, onTask: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(enabled = task != null, onClickLabel = "Show the task", onClick = onTask)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .testTag("thread-header"),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(painterResource(R.drawable.ic_thread), null, tint = colors.onSecondaryContainer, modifier = Modifier.padding(top = 1.dp).size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("Nuo's thread", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
            Text(
                buildAnnotatedString {
                    append("Nuo works here on its own")
                    if (task != null) {
                        append(" on ")
                        withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.Medium)) { append(task.title) }
                    }
                    append(", and reports back in the main chat. You can step in.")
                },
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
        }
    }
}

/** Under an answer: what it did to a task or its thread. Opens Nuo's side. */
@Composable
internal fun TaskChip(change: TaskChange, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = when (change.kind) {
        TaskChange.Kind.Added -> "Added a task"
        TaskChange.Kind.Updated -> "Updated a task"
        TaskChange.Kind.Waiting -> "Waiting on a task"
        TaskChange.Kind.Done -> "Finished a task"
        TaskChange.Kind.Dropped -> "Dropped a task"
        TaskChange.Kind.Reopened -> "Reopened a task"
        TaskChange.Kind.Handed -> "Handed to a thread"
        TaskChange.Kind.Messaged -> "Wrote to a thread"
        TaskChange.Kind.Ended -> "Ended a thread"
    }
    val thread = change.kind in setOf(TaskChange.Kind.Handed, TaskChange.Kind.Messaged, TaskChange.Kind.Ended)
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(role = Role.Button, onClickLabel = "Show Nuo's tasks", onClick = onClick)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp)
            .testTag("task-change"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (thread) Icon(painterResource(R.drawable.ic_thread), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        else StatusMark(
            when (change.kind) {
                TaskChange.Kind.Done -> "done"
                TaskChange.Kind.Dropped -> "dropped"
                TaskChange.Kind.Waiting -> "waiting"
                else -> "open"
            },
            size = 16,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.onSecondaryContainer, fontWeight = FontWeight.Medium)) { append(label) }
                change.title?.takeIf { it.isNotBlank() }?.let {
                    withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("  ·  $it") }
                }
            },
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A task's state at a glance: an open ring, a clock while it waits, a filled
 * tick once done, a struck ring once dropped.
 */
@Composable
internal fun StatusMark(status: String, size: Int = 18) {
    val colors = MaterialTheme.colorScheme
    val m = Modifier.size(size.dp)
    when (status) {
        "waiting" -> Icon(painterResource(R.drawable.ic_clock), "Waiting", tint = colors.tertiary, modifier = m)
        "done" -> Box(m.clip(CircleShape).background(colors.primary), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_check), "Done", tint = colors.onPrimary, modifier = Modifier.size((size * 0.7f).dp))
        }
        "dropped" -> Box(m.border(1.8.dp, colors.outline, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_minus), "Dropped", tint = colors.outline, modifier = Modifier.size((size * 0.7f).dp))
        }
        else -> Box(m.padding((size / 12f).dp).border(1.8.dp, colors.onSecondaryContainer, CircleShape))
    }
}

@Composable
private fun SectionLabel(text: String, intro: String, tag: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        text, style = GroupLabelStyle, color = colors.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp).testTag(tag),
    )
    Text(
        intro, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
    )
}

@Composable
private fun Quiet(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

/** What a thread is doing, in a few words. */
private fun threadLine(state: String?, updatedAt: Long, today: LocalDate): String = when (state) {
    "working" -> "Working now"
    "queued" -> "Starting soon"
    else -> if (updatedAt > 0) "Last wrote " + checkTime(local(updatedAt), today).replaceFirstChar { it.lowercase() } else "Quiet"
}

/**
 * Nuo's to-do list in its sidebar: open and waiting tasks, each with what
 * comes next; the closed ones folded underneath. Tapping one opens it.
 */
@Composable
internal fun TasksSection(chats: Chats, onOpen: (NuoTask) -> Unit, today: LocalDate = LocalDate.now()) {
    var closedShown by rememberSaveable { mutableStateOf(false) }
    val all = chats.tasks
    Column(Modifier.fillMaxWidth().testTag("tasks")) {
        SectionLabel("Tasks", "What Nuo is working through for you.", "tasks-label")
        when {
            all == null -> Quiet("Loading tasks")
            all.isEmpty() -> Quiet("Nothing on the list. Ask Nuo to take something on and it shows here.")
            else -> {
                val open = all.filter { it.active }
                val closed = all.filterNot { it.active }
                if (open.isEmpty()) Quiet("All clear.")
                open.forEach { t -> TaskRow(t, today, onClick = { onOpen(t) }) }
                if (closed.isNotEmpty()) {
                    val colors = MaterialTheme.colorScheme
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .clickable(onClickLabel = if (closedShown) "Hide them" else "Show them") { closedShown = !closedShown }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("tasks-closed"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Done and dropped  ·  ${closed.size}",
                            style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            painterResource(if (closedShown) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down), null,
                            tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp),
                        )
                    }
                    if (closedShown) closed.forEach { t -> TaskRow(t, today, onClick = { onOpen(t) }) }
                }
            }
        }
    }
}

@Composable
private fun TaskRow(t: NuoTask, today: LocalDate, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClickLabel = "Open it", onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("task-${t.id}"),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.padding(top = 2.dp)) { StatusMark(t.status) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                t.title, style = MaterialTheme.typography.bodyMedium,
                color = if (t.active) colors.onSurface else colors.onSurfaceVariant,
                textDecoration = if (t.status == "dropped") TextDecoration.LineThrough else null,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val sub = when {
                !t.active -> (if (t.status == "done") "Done " else "Dropped ") +
                    (t.closedAt ?: t.updatedAt).let { checkTime(local(it), today).replaceFirstChar { c -> c.lowercase() } }
                t.status == "waiting" -> t.nextStep?.let { "Waiting on $it" } ?: "Waiting"
                else -> t.nextStep?.let { "Next: $it" }
            }
            sub?.let {
                Spacer(Modifier.height(2.dp))
                Text(it, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (t.active && t.threadState != null) {
                Spacer(Modifier.height(4.dp))
                ThreadState(t.threadState)
            }
        }
    }
}

/** A small branch mark and what the thread is doing; a dot while it works. */
@Composable
private fun ThreadState(state: String?) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_thread), null, tint = colors.primary, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(4.dp))
        Text(
            if (state == "working") "Its thread is working" else "Its thread starts soon",
            style = MaterialTheme.typography.labelSmall, color = colors.primary,
        )
        if (state == "working") {
            Spacer(Modifier.width(6.dp))
            Box(Modifier.size(6.dp).clip(CircleShape).background(colors.primary))
        }
    }
}

/**
 * Nuo's threads: its own conversations, one per task it handed off. Not the
 * person's side chats, which live in the menu; opening one reads along.
 */
@Composable
internal fun ThreadsSection(chats: Chats, onOpenThread: (Long) -> Unit, today: LocalDate = LocalDate.now()) {
    val threads = chats.threads
    val tasks = chats.tasks.orEmpty().associateBy { it.id }
    Column(Modifier.fillMaxWidth().testTag("threads")) {
        SectionLabel("Threads", "Nuo's own conversations, each working on one task. Open one to read along.", "threads-label")
        if (threads.isEmpty()) Quiet("None running. When Nuo hands a task off, its thread shows here.")
        threads.forEach { c -> ThreadRow(c, tasks[c.taskId], today, onClick = { onOpenThread(c.id) }) }
    }
}

@Composable
private fun ThreadRow(c: ConversationSummary, task: NuoTask?, today: LocalDate, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    // The task's thread moves on once it ends: an older thread is just a record.
    val current = task?.threadId == c.id
    val state = if (current) task?.threadState else null
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClickLabel = "Open the thread", onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("thread-${c.id}"),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_thread), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(task?.title ?: c.title, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state == "working") {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(colors.primary))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    if (task != null && !current) "Ended" + "  ·  " + threadLine(null, c.updatedAt, today) else threadLine(state, c.updatedAt, today),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state == "working") colors.primary else colors.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * One task, in the sidebar: its state, what comes next, its log, and what
 * the person can do about it. Whatever they change, Nuo hears before its
 * next turn.
 */
@Composable
internal fun TaskDetail(chats: Chats, task: NuoTask, onBack: () -> Unit, onOpenThread: (Long) -> Unit, today: LocalDate = LocalDate.now()) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var note by rememberSaveable(task.id) { mutableStateOf("") }
    var editing by rememberSaveable(task.id) { mutableStateOf<String?>(null) }
    fun change(status: String? = null, note: String? = null, nextStep: String? = null, title: String? = null, after: () -> Unit = {}) {
        problem = null
        scope.launch {
            chats.updateTask(task.id, status, note, nextStep, title)
                .onSuccess { after() }
                .onFailure { e -> problem = "Couldn't change the task. ${Session.describe(e)}" }
        }
    }
    Column(Modifier.fillMaxWidth().testTag("task-detail")) {
        Row(
            Modifier
                .clip(CircleShape)
                .clickable(onClickLabel = "Back to Nuo's side", onClick = onBack)
                .padding(start = 8.dp, end = 14.dp, top = 8.dp, bottom = 8.dp)
                .testTag("task-back"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_back), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Tasks", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.Top) {
                Box(Modifier.padding(top = 4.dp)) { StatusMark(task.status, size = 20) }
                Spacer(Modifier.width(12.dp))
                Text(task.title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                when (task.status) {
                    "waiting" -> "Waiting"
                    "done" -> "Done"
                    "dropped" -> "Dropped"
                    else -> "Open"
                } + "  ·  added " + checkTime(local(task.createdAt), today).replaceFirstChar { it.lowercase() },
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
            )
            if (task.active && task.threadState != null) {
                Spacer(Modifier.height(6.dp))
                ThreadState(task.threadState)
            }

            Spacer(Modifier.height(16.dp))
            Text(if (task.status == "waiting") "Waiting on" else "Next", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            Spacer(Modifier.height(4.dp))
            val draft = editing
            if (draft != null) {
                Field(draft, onChange = { editing = it }, placeholder = "What comes next", tag = "task-next-field", onDone = {
                    change(nextStep = draft.trim(), after = { editing = null })
                })
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill("Save", primary = true, tag = "task-next-save") { change(nextStep = draft.trim(), after = { editing = null }) }
                    Pill("Cancel") { editing = null }
                }
            } else {
                Text(
                    task.nextStep ?: "Nothing set",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (task.nextStep != null) colors.onSurface else colors.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClickLabel = "Change it") { editing = task.nextStep.orEmpty() }
                        .padding(vertical = 4.dp)
                        .testTag("task-next"),
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (task.active) {
                    Pill("Mark done", primary = true, tag = "task-done") { change(status = "done") }
                    Pill("Drop it", tag = "task-drop") { change(status = "dropped") }
                } else {
                    Pill("Reopen", primary = true, tag = "task-reopen") { change(status = "open") }
                }
            }
            task.threadId?.let { id ->
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(colors.surfaceContainer)
                        .clickable(onClickLabel = "Open the thread") { onOpenThread(id) }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("task-thread"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_thread), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Open its thread", style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer, modifier = Modifier.weight(1f))
                    Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
            }
            problem?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error)
            }

            Spacer(Modifier.height(20.dp))
            Text("Log", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            Spacer(Modifier.height(6.dp))
            if (task.notes.isEmpty()) Text("Nothing yet.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            task.notes.asReversed().forEach { n ->
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(
                        (if (n.byUser) "You" else "Nuo") + "  ·  " + checkTime(local(n.createdAt), today),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (n.byUser) colors.tertiary else colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(n.text, style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                }
            }
            Spacer(Modifier.height(10.dp))
            Field(note, onChange = { note = it }, placeholder = "Add a note for Nuo", tag = "task-note-field", onDone = {
                if (note.isNotBlank()) change(note = note.trim(), after = { note = "" })
            })
            if (note.isNotBlank()) {
                Row(Modifier.padding(top = 6.dp)) {
                    Pill("Add note", primary = true, tag = "task-note-add") { change(note = note.trim(), after = { note = "" }) }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, placeholder: String, tag: String, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        value, onChange,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().testTag(tag),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainer)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                if (value.isEmpty()) Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                inner()
            }
        },
    )
}

@Composable
private fun Pill(text: String, primary: Boolean = false, tag: String? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = if (primary) colors.onPrimary else colors.onSurface,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (primary) colors.primary else colors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
    )
}
