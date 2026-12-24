package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

private val CardShape = RoundedCornerShape(24.dp)
private val SmallShape = RoundedCornerShape(18.dp)

/**
 * Nuo's questions under its answer: a card each, the question and then its
 * answers one to a line, the last always "Other" to type one's own. A pick
 * folds the card down to the question and the answer; with several
 * questions, the message goes once each has one, and a folded card can be
 * opened again until then.
 *
 * Once sent, or once the conversation has moved on, each card stays folded
 * as a record of what was answered.
 */
@Composable
internal fun Choices(
    key: String,
    questions: List<NuoQuestion>,
    /** What the person sent next, if anything: the answers are read from it. */
    reply: String?,
    /** The questions can still be answered: the latest answer, and a message can go. */
    open: Boolean,
    onSend: (String) -> Unit,
) {
    // Each question's answer so far, as the message will carry it; and which card is unfolded.
    var picked by rememberSaveable(key) { mutableStateOf(questions.map { emptyList<String>() }) }
    var editing by rememberSaveable(key) { mutableStateOf<Int?>(null) }
    val sent = answersIn(questions, reply)
    fun answer(qi: Int, now: List<String>) {
        val all = picked.toMutableList().also { it[qi] = now }
        picked = all
        editing = null
        if (all.all { it.isNotEmpty() }) onSend(choiceMessage(questions, all))
    }
    val motion = MaterialTheme.motionScheme
    Column(Modifier.testTag("choices"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        questions.forEachIndexed { qi, q ->
            val answered = if (open) picked[qi].takeIf { it.isNotEmpty() }?.joinToString(", ") else sent[qi]
            val folded = !open || (answered != null && editing != qi)
            AnimatedContent(
                targetState = folded,
                transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using SizeTransform(clip = false) },
                label = "fold",
            ) { isFolded ->
                if (isFolded) Answered(q.question, answered, onClick = if (open) ({ editing = qi }) else null)
                else QuestionCard(key = "$key-$qi", question = q, picked = picked[qi], onAnswer = { answer(qi, it) })
            }
        }
    }
}

/** A question waiting: its answers one to a line, then "Other". */
@Composable
private fun QuestionCard(key: String, question: NuoQuestion, picked: List<String>, onAnswer: (List<String>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var ticked by rememberSaveable(key) { mutableStateOf(picked) }
    var typing by rememberSaveable(key) { mutableStateOf(false) }
    var own by rememberSaveable(key) { mutableStateOf(picked.singleOrNull()?.takeIf { it !in question.choices }.orEmpty()) }
    Column(Modifier.fillMaxWidth().clip(CardShape).background(colors.surfaceContainer).testTag("question")) {
        Text(
            question.question, style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = if (question.multiple) 2.dp else 8.dp),
        )
        if (question.multiple) {
            Text("Pick any", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 18.dp, bottom = 8.dp))
        }
        question.choices.forEach { choice ->
            val on = choice in ticked
            Line(
                text = choice,
                selected = on,
                square = question.multiple,
                recommended = choice == question.recommended,
                onClick = {
                    if (question.multiple) ticked = if (on) ticked - choice else ticked + choice
                    else onAnswer(listOf(choice))
                },
            )
            Divider()
        }
        if (typing) {
            OwnAnswer(own, onText = { own = it }, onDone = {
                val text = own.trim().replace(Regex("\\s*\\n\\s*"), " ")
                if (text.isNotEmpty()) onAnswer(if (question.multiple) ticked + text else listOf(text))
            })
        } else {
            Line(text = "Other", selected = false, square = question.multiple, recommended = false, quiet = true, onClick = { typing = true })
        }
        if (question.multiple && !typing) {
            Divider()
            val ready = ticked.isNotEmpty()
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterEnd) {
                Text(
                    "Done",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (ready) colors.onPrimary else colors.onSurfaceVariant,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (ready) colors.primary else colors.surfaceContainerHigh)
                        .clickable(enabled = ready, role = Role.Button) { onAnswer(ticked) }
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                        .testTag("question-done"),
                )
            }
        } else if (!typing) {
            Spacer(Modifier.size(6.dp))
        }
    }
}

@Composable
private fun Divider() = HorizontalDivider(
    Modifier.padding(start = 54.dp, end = 18.dp), thickness = 1.dp,
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
)

/** One answer: a ring (or a box, when any can go) that fills when picked, its words, and the recommendation. */
@Composable
private fun Line(text: String, selected: Boolean, square: Boolean, recommended: Boolean, onClick: () -> Unit, quiet: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = if (square) Role.Checkbox else Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 52.dp)
            .padding(horizontal = 18.dp, vertical = 12.dp)
            .testTag("choice-$text"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val shape = if (square) RoundedCornerShape(6.dp) else CircleShape
        Box(
            Modifier
                .size(20.dp)
                .clip(shape)
                .then(if (selected) Modifier.background(colors.onSurface) else Modifier.border(1.5.dp, colors.outline, shape)),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(painterResource(R.drawable.ic_check), null, tint = colors.surface, modifier = Modifier.size(14.dp))
            else if (quiet) Icon(painterResource(R.drawable.ic_edit), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(12.dp))
        }
        Spacer(Modifier.width(16.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = if (quiet) colors.onSurfaceVariant else colors.onSurface, modifier = Modifier.weight(1f))
        if (recommended) {
            Spacer(Modifier.width(8.dp))
            Text(
                "Recommended", style = MaterialTheme.typography.labelSmall, color = colors.primary,
                modifier = Modifier.clip(CircleShape).background(colors.primary.copy(alpha = 0.1f)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

/** "Other", opened: a line to type on, sent with the arrow or the keyboard's own key. */
@Composable
private fun OwnAnswer(text: String, onText: (String) -> Unit, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(
        Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp, top = 6.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
        BasicTextField(
            value = text,
            onValueChange = onText,
            textStyle = style,
            cursorBrush = SolidColor(colors.onSurface),
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onDone() }),
            modifier = Modifier.weight(1f).focusRequester(focus).testTag("choice-own"),
            decorationBox = { field ->
                Box(
                    Modifier.clip(SmallShape).background(colors.surfaceContainerLowest).padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    if (text.isEmpty()) Text("Your answer", style = style.copy(color = colors.onSurfaceVariant))
                    field()
                }
            },
        )
        Spacer(Modifier.width(8.dp))
        val ready = text.isNotBlank()
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (ready) colors.primary else colors.surfaceContainerHigh)
                .clickable(enabled = ready, role = Role.Button, onClickLabel = "Send", onClick = onDone)
                .testTag("choice-own-send"),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_arrow_up), "Send", tint = if (ready) colors.onPrimary else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** A question answered, folded small: the question, and the answer under it. Tapped, it opens again while it can change. */
@Composable
private fun Answered(question: String, answer: String?, onClick: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .widthIn(max = 360.dp)
            .clip(SmallShape)
            .background(colors.surfaceContainer)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = "Change", onClick = onClick) else Modifier)
            .padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp)
            .testTag("answered"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(24.dp).clip(CircleShape).background(if (answer != null) colors.onSurface else colors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (answer != null) Icon(painterResource(R.drawable.ic_check), null, tint = colors.surface, modifier = Modifier.size(14.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(question, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text(
                answer ?: "Not answered",
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = if (answer != null) FontWeight.SemiBold else FontWeight.Normal),
                color = if (answer != null) colors.onSurface else colors.onSurfaceVariant,
            )
        }
    }
}
