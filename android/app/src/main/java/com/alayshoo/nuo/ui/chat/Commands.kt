package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

/**
 * What the typing box takes besides messages: a slash and a name, alone in
 * the box, does something to the chat instead of being said to Nuo. A new
 * one goes here, and in ChatScreen, where each is run.
 */
enum class ChatCommand(val word: String, val about: String, val icon: Int, val mainOnly: Boolean = false) {
    Compact("/compact", "Summarize the earlier messages in this chat", R.drawable.ic_summary),
    Reset("/reset", "Start over: Nuo no longer sees the messages above", R.drawable.ic_refresh, mainOnly = true);

    companion object {
        /** The command [text] is, if it is one and nothing else. */
        fun of(text: String): ChatCommand? = text.trim().let { t -> entries.firstOrNull { it.word.equals(t, ignoreCase = true) } }

        /**
         * The commands [text] may be the start of: all of them for a lone slash, none once one is written out.
         * Those only for the [main] chat are listed only there.
         */
        fun startingWith(text: String, main: Boolean): List<ChatCommand> =
            if (!text.startsWith("/") || of(text) != null) emptyList()
            else entries.filter { (main || !it.mainOnly) && it.word.startsWith(text, ignoreCase = true) }
    }
}

/**
 * The commands that go with what is being typed, on a card floating just
 * above the typing box. It takes no room in the layout, so the conversation
 * doesn't move as it comes and goes, and no focus, so the keyboard stays.
 */
@Composable
internal fun CommandMenu(typed: String, onPick: (ChatCommand) -> Unit, modifier: Modifier = Modifier, main: Boolean = false) {
    val found = ChatCommand.startingWith(typed, main)
    // What it last had, while it fades out.
    val last = remember { arrayOf<Pair<String, List<ChatCommand>>>("" to emptyList()) }
    if (found.isNotEmpty()) last[0] = typed to found
    val (start, commands) = last[0]
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val origin = TransformOrigin(0.1f, 1f)
    AnimatedVisibility(
        visible = found.isNotEmpty(),
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), 0.9f, origin),
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), 0.9f, origin),
        modifier = modifier.layout { measurable, constraints ->
            val card = measurable.measure(constraints.copy(minHeight = 0))
            layout(card.width, 0) { card.place(0, -card.height - 8.dp.roundToPx()) }
        },
    ) {
        val shape = RoundedCornerShape(20.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.16f))
                .clip(shape)
                .background(colors.surfaceContainerHigh)
                // Taps between its rows don't reach the conversation behind.
                .pointerInput(Unit) { detectTapGestures { } }
                .heightIn(max = 280.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp)
                .testTag("commands"),
        ) {
            commands.forEach { c ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button, onClickLabel = "Write ${c.word}") { onPick(c) }
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                        .testTag("command-${c.word}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(c.icon), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        val typedLength = start.length.coerceAtMost(c.word.length)
                        Text(
                            buildAnnotatedString {
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(c.word.take(typedLength)) }
                                append(c.word.drop(typedLength))
                            },
                            style = MaterialTheme.typography.bodyLarge, color = colors.onSurface,
                        )
                        Text(c.about, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
