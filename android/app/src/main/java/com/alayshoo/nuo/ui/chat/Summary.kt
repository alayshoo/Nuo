package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Compaction
import com.alayshoo.nuo.server.CompactionError
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.SheetTitle

/**
 * Where Nuo's summary of the conversation begins to stand in for it: a quiet
 * line across the chat, after the last message it covers. Tapping it shows
 * the summary.
 */
@Composable
internal fun SummaryDivider(onClick: () -> Unit) {
    Divided {
        SummaryPill("Earlier messages summarized", Modifier.clickable(role = Role.Button, onClickLabel = "Show the summary", onClick = onClick).testTag("summary"))
    }
}

/** Where the person started the chat over: Nuo sees nothing above this line. */
@Composable
internal fun StartedOverDivider() {
    Divided { SummaryPill("Nuo starts fresh from here", Modifier.testTag("started-over"), icon = R.drawable.ic_refresh) }
}

/** The start of the conversation being summarized now, after an answer. */
@Composable
internal fun SummarizingDivider() {
    val pulse by rememberInfiniteTransition(label = "summarizing").animateFloat(
        0.45f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "pulse",
    )
    Divided { SummaryPill("Summarizing earlier messages…", Modifier.testTag("summarizing"), iconAlpha = pulse) }
}

/** The start of the conversation couldn't be summarized. Tapping it says why. */
@Composable
internal fun SummaryFailedDivider(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Divided {
        SummaryPill(
            "Couldn't write the summary",
            Modifier.clickable(role = Role.Button, onClickLabel = "Show what went wrong", onClick = onClick).testTag("summary-failed"),
            icon = R.drawable.ic_warning, fill = colors.errorContainer, ink = colors.onErrorContainer,
        )
    }
}

@Composable
private fun Divided(content: @Composable () -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(1.dp).background(line))
        Spacer(Modifier.width(10.dp))
        content()
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).height(1.dp).background(line))
    }
}

@Composable
private fun SummaryPill(
    text: String,
    modifier: Modifier,
    iconAlpha: Float = 1f,
    icon: Int = R.drawable.ic_summary,
    fill: Color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.7f),
    ink: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Row(
        Modifier
            .clip(CircleShape)
            .background(fill)
            .then(modifier)
            .padding(start = 10.dp, end = 14.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = ink, modifier = Modifier.size(16.dp).alpha(iconAlpha))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium), color = ink, maxLines = 1)
    }
}

/** The summary itself, in a sheet: what Nuo now reads in place of the messages above the line. */
@Composable
internal fun SummaryDetails(compaction: Compaction, modelName: (String) -> String) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconBadge(R.drawable.ic_summary, 40.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("Summary so far", style = SheetTitle, color = colors.primary)
            Text(
                listOfNotNull(
                    compaction.model.takeIf { it.isNotBlank() }?.let(modelName),
                    usd(compaction.costUsd),
                    compaction.createdAt.takeIf { it > 0 }?.let { moment(it) },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    Text(
        "Nuo now reads this in place of the messages above the line, along with the latest ones. " +
            "Every message is still here, and Nuo can look up the exact words when it needs them.",
        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
    )
    Spacer(Modifier.height(6.dp))
    Markdown(compaction.summary)
}

/** Why there is no summary, in a sheet. The reason can be selected, to look it up or pass it on. */
@Composable
internal fun SummaryErrorDetails(error: CompactionError, modelName: (String) -> String) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(colors.errorContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_warning), null, tint = colors.onErrorContainer, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("Couldn't write the summary", style = SheetTitle, color = colors.primary)
            val by = listOfNotNull(error.model.takeIf { it.isNotBlank() }?.let(modelName), error.at.takeIf { it > 0 }?.let { moment(it) })
            if (by.isNotEmpty()) Text(by.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
        }
    }
    Spacer(Modifier.height(14.dp))
    SelectionContainer {
        Text(
            error.reason, style = MaterialTheme.typography.bodyMedium, color = colors.onErrorContainer,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.errorContainer)
                .padding(horizontal = 16.dp, vertical = 12.dp).testTag("summary-error"),
        )
    }
    Spacer(Modifier.height(14.dp))
    Text(
        "Nothing is lost: this chat stays as it was, and Nuo still reads all it read before. Send /compact to try again.",
        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
    )
}
