package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu

/** The size of the icons under an answer. */
internal val AnswerIcon = 18.dp

/** The i under a finished answer: tapped, it says which model gave it, what it cost, the chat's cost so far, and why it ended if it came back empty. */
@Composable
internal fun AnswerDetailsButton(details: AnswerDetails, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        NuoIconButton(
            R.drawable.ic_info,
            "Answer details",
            onClick = { open = true },
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            iconSize = AnswerIcon,
            modifier = Modifier.testTag("answer-details"),
        )
        NuoMenu(open, onDismiss = { open = false }) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (details.model != null) Text(details.model, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                Detail("This answer", details.cost)
                Detail("This chat so far", details.chatCost)
                if (details.finishReason != null) Detail("Finish reason", details.finishReason)
            }
        }
    }
}

@Composable
private fun Detail(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}
