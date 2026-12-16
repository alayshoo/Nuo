package com.alayshoo.nuo.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.server.ServerSettings
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Page

/** The thresholds offered, in tokens, with what each means. 0 is never. */
private val Thresholds = listOf(
    32_000L to "Cheaper turns",
    ServerSettings.DefaultCompactionTokens to "Recommended",
    100_000L to "More kept word for word",
    200_000L to "Needs a large-context model",
)

/**
 * When a long conversation is summarized: how long it gets, in tokens,
 * before its start is folded into a summary. Tapping one saves it.
 */
@Composable
fun CompactionPicker(session: Session, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val current = session.settings?.compactionTokens ?: ServerSettings.DefaultCompactionTokens
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    val selected = if (picked != null && session.busy) picked else current
    LaunchedEffect(Unit) { session.clearError() }
    fun choose(tokens: Long) {
        if (tokens == current) return onDone()
        picked = tokens
        session.saveSettings(mapOf("compaction_tokens" to tokens), onDone = onDone)
    }
    // One set some other way stays offered, so it can be seen and kept.
    val offered = Thresholds + listOfNotNull(current.takeIf { c -> c > 0 && Thresholds.none { it.first == c } }?.let { it to "Set before" })

    Page {
        item {
            Intro(
                "Each turn sends Nuo the whole conversation again, so a long one costs more every time, and models recall its middle less well. " +
                    "Once a conversation gets this long, Nuo summarizes its start and carries on from the summary and the latest messages. " +
                    "Every message stays here, and Nuo can still look up the exact words.",
            )
        }
        session.error?.let { item { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp)) } }
        item {
            Card {
                offered.sortedBy { it.first }.forEach { (tokens, about) ->
                    ModelRow(badge = null, title = tokensLabel(tokens), subtitle = "About ${wordsLabel(tokens)} words · $about", checked = tokens == selected) { choose(tokens) }
                }
                ModelRow(
                    badge = null, title = "Never",
                    subtitle = "Every turn sends the whole conversation",
                    checked = selected == 0L,
                ) { choose(0L) }
            }
        }
    }
}

/** "60K tokens", "2M tokens". */
internal fun tokensLabel(tokens: Long): String = when {
    tokens >= 1_000_000 && tokens % 100_000 == 0L -> "${(tokens / 100_000) / 10.0}".removeSuffix(".0") + "M tokens"
    tokens >= 1_000 -> "${tokens / 1_000}K tokens"
    else -> "$tokens tokens"
}

/** About three words to every four tokens, in English: "45,000". */
private fun wordsLabel(tokens: Long): String = "%,d".format(java.util.Locale.ENGLISH, tokens * 3 / 4 / 1_000 * 1_000)
