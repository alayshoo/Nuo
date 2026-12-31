package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.MemoryChange
import com.alayshoo.nuo.server.SkillChange

// What a turn did to Nuo's memories and the user's skills, as its answer says it.

/** "Remembered", "Updated memory", "Forgot": what a turn did to a memory, in a word or two. */
internal fun MemoryChange.label(): String = when (action) {
    MemoryChange.Action.Created -> "Remembered"
    MemoryChange.Action.Updated -> "Updated memory"
    MemoryChange.Action.Deleted -> "Forgot"
}

/** "Learned a skill", "Updated skill", "Deleted skill": what a turn did to a skill, in a word or two. */
internal fun SkillChange.label(): String = when (action) {
    MemoryChange.Action.Created -> "Learned a skill"
    MemoryChange.Action.Updated -> "Updated skill"
    MemoryChange.Action.Deleted -> "Deleted skill"
}

/** "monthly_review" as a person reads it: "Monthly review". */
internal fun skillTitle(name: String): String =
    name.replace('_', ' ').trim().replaceFirstChar { it.uppercase() }.ifEmpty { name }

/** A quiet line in Nuo's answer: the brain, what happened, and to which memory. Opens the details, where there are any: on the phone. */
@Composable
internal fun MemoryChip(change: MemoryChange, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(enabled = onClick != null, role = Role.Button, onClickLabel = "Show the memory") { onClick?.invoke() }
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
            modifier = Modifier.weight(1f, fill = false),
        )
        if (change.computers) OnComputers()
    }
}

/** A quiet line in Nuo's answer: the book, what happened, and to which skill. Opens the details. */
@Composable
internal fun SkillChip(change: SkillChange, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .background(colors.surfaceContainer.copy(alpha = 0.7f))
            .clickable(enabled = onClick != null, role = Role.Button, onClickLabel = "Show the skill") { onClick?.invoke() }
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
            modifier = Modifier.weight(1f, fill = false),
        )
        if (change.computers) OnComputers()
    }
}

/** The mark of what computers' chats have too, so what Nuo adds to it doesn't get there unnoticed. */
@Composable
private fun OnComputers() {
    Spacer(Modifier.width(8.dp))
    Icon(
        painterResource(R.drawable.ic_computer), "On your computers",
        tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(16.dp).testTag("on-computers"),
    )
}
