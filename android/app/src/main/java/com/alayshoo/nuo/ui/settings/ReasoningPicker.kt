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
import com.alayshoo.nuo.server.ReasoningLevels
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.server.effortLabel
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Page

/**
 * How hard a model thinks before answering: the levels it lists on OpenRouter,
 * or its own default. Tapping one saves it. [levels] is null when the model
 * isn't in OpenRouter's list; then only the default and the level set are offered.
 */
@Composable
fun ReasoningPicker(session: Session, use: ModelUse, levels: ReasoningLevels?, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val key = use.reasoningKey
    val current = when (use) {
        ModelUse.Chat -> session.settings?.chatReasoning
        ModelUse.Title -> session.settings?.titleReasoning
        ModelUse.Search -> session.settings?.searchReasoning
        ModelUse.Reading -> session.settings?.readingReasoning
        ModelUse.Compaction -> session.settings?.compactionReasoning
        ModelUse.Transcription -> null
    }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = if (picked != null && session.busy) picked?.ifEmpty { null } else current
    LaunchedEffect(Unit) { session.clearError() }
    fun choose(effort: String?) {
        picked = effort ?: ""
        session.saveSettings(mapOf(key to effort), onDone = onDone)
    }
    val efforts = (levels?.efforts.orEmpty() + listOfNotNull(current)).distinct()

    Page {
        item {
            Intro(
                when (use) {
                    ModelUse.Title -> "How much the title model thinks before naming a conversation. Off or low is plenty, and quicker."
                    ModelUse.Search -> "How much the search model thinks before summing up what it found. Off or low is plenty, and quicker."
                    ModelUse.Compaction -> "How much the summary model thinks before writing a summary. Off or low is usually plenty."
                    ModelUse.Reading -> "How much the reading model thinks before writing out a picture. Off or low is plenty, and quicker."
                    ModelUse.Chat -> "How much the chat model thinks before answering. Higher is slower and costs more, since thinking is billed as output."
                    ModelUse.Transcription -> ""
                },
            )
        }
        session.error?.let { item { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp)) } }
        item {
            Card {
                ModelRow(
                    badge = null, title = "Model default",
                    subtitle = levels?.default?.let { "${effortLabel(it)}, as the model chooses" } ?: "As the model chooses",
                    checked = selected == null,
                ) { choose(null) }
                efforts.forEach { e ->
                    ModelRow(badge = null, title = effortLabel(e), subtitle = describe(e), checked = e == selected) { choose(e) }
                }
            }
        }
    }
}

private fun describe(effort: String): String = when (effort) {
    "max", "xhigh" -> "Thinks longest, for the hardest questions"
    "high" -> "Thinks it through"
    "medium" -> "A balance of depth and speed"
    "low" -> "A quick think"
    "minimal" -> "Barely thinks"
    "none" -> "Answers straight away"
    else -> ""
}
