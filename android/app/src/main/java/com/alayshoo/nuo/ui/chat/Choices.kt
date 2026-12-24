package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

/**
 * Nuo's questions under its answer, each choice a pill to tap. With one
 * question of one answer, a tap sends it; otherwise the picks wait for Send.
 * "Other" puts the cursor in the typing box, for an answer of their own.
 *
 * Once answered, or once the conversation has moved on, the pills stay as a
 * record: the ones picked filled, the rest faded, nothing to tap.
 */
@Composable
internal fun Choices(
    key: String,
    questions: List<NuoQuestion>,
    /** What the person sent next, if anything: the picks are read from it. */
    reply: String?,
    /** The questions can still be answered: the latest answer, and a message can go. */
    open: Boolean,
    onSend: (String) -> Unit,
    onOther: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val instant = questions.size == 1 && !questions[0].multiple
    var picked by rememberSaveable(key) { mutableStateOf(questions.map { emptyList<String>() }) }
    val answered = answeredChoices(questions, reply)
    Column(Modifier.testTag("choices"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        questions.forEachIndexed { qi, q ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(q.question, style = MaterialTheme.typography.labelLarge, color = colors.onSecondaryContainer)
                if (q.multiple && open) Text("Pick any", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    q.choices.forEach { choice ->
                        val on = if (open) choice in picked[qi] else choice in answered[qi]
                        ChoicePill(
                            text = choice,
                            selected = on,
                            recommended = choice == q.recommended,
                            enabled = open,
                            // Closed, what wasn't picked steps back.
                            faded = !open && !on,
                            onClick = {
                                val now = when {
                                    q.multiple -> if (choice in picked[qi]) picked[qi] - choice else picked[qi] + choice
                                    else -> listOf(choice)
                                }
                                picked = picked.toMutableList().also { it[qi] = now }
                                if (instant) onSend(choiceMessage(questions, picked))
                            },
                        )
                    }
                    if (open) OtherPill(onOther)
                }
            }
        }
        if (open && !instant) {
            val ready = picked.all { it.isNotEmpty() }
            Text(
                "Send",
                style = MaterialTheme.typography.labelLarge,
                color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (ready) colors.primary else colors.surfaceContainerHigh)
                    .clickable(enabled = ready, role = Role.Button) { onSend(choiceMessage(questions, picked)) }
                    .padding(horizontal = 22.dp, vertical = 11.dp)
                    .testTag("choices-send"),
            )
        }
    }
}

@Composable
private fun ChoicePill(text: String, selected: Boolean, recommended: Boolean, enabled: Boolean, faded: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (selected) colors.onSurface else colors.surfaceContainer, MaterialTheme.motionScheme.fastEffectsSpec(), label = "fill")
    val ink by animateColorAsState(if (selected) colors.surface else colors.onSurface, MaterialTheme.motionScheme.fastEffectsSpec(), label = "ink")
    Row(
        Modifier
            .alpha(if (faded) 0.45f else 1f)
            .clip(CircleShape)
            .background(fill)
            .then(if (recommended && !selected) Modifier.border(1.5.dp, colors.primary.copy(alpha = 0.55f), CircleShape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 40.dp)
            .padding(horizontal = 16.dp, vertical = 9.dp)
            .testTag("choice-$text"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Icon(painterResource(R.drawable.ic_check), null, tint = ink, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, color = ink)
        if (recommended) {
            Spacer(Modifier.width(8.dp))
            Text("Recommended", style = MaterialTheme.typography.labelSmall, color = if (selected) ink.copy(alpha = 0.7f) else colors.primary)
        }
    }
}

/** An answer of their own: the cursor goes to the typing box. */
@Composable
private fun OtherPill(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .clip(CircleShape)
            .border(1.dp, colors.outlineVariant, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(horizontal = 14.dp, vertical = 9.dp)
            .testTag("choice-other"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_edit), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text("Other", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
}
