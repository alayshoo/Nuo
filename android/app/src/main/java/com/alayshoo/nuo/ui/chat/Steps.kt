package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import androidx.compose.foundation.clickable

/**
 * How a block opens and closes in the conversation: no overshoot, since text
 * that grows past its size and settles back jumps under the eye.
 */
private val Settle = androidx.compose.animation.core.spring<androidx.compose.ui.unit.IntSize>(
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
)
private val SettleFast = androidx.compose.animation.core.spring<androidx.compose.ui.unit.IntSize>(
    dampingRatio = androidx.compose.animation.core.Spring.DampingRatioNoBouncy,
    stiffness = androidx.compose.animation.core.Spring.StiffnessMedium,
)

/**
 * Every step of one answer gathered into a single quiet row:
 * "Reasoning" / "Using health.sleep" while working, then
 * "Reasoned, used 2 tools" with a chevron to open the details.
 */
@Composable
internal fun Steps(turn: Turn.Nuo) {
    var open by rememberSaveable(turn.key) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val chevron by animateFloatAsState(if (open) 90f else 0f, motion.fastSpatialSpec(), label = "chevron")

    // While working, the label breathes so it reads as "in progress". Read only as it is drawn: the row isn't
    // composed again for each frame of it.
    val pulse = if (turn.working) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(1f, 0.45f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha")
    } else {
        null
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .clip(CircleShape)
                .toggleable(value = open, enabled = turn.steps.isNotEmpty(), onValueChange = { open = it }, role = Role.Button)
                .padding(vertical = 6.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = summary(turn),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { alpha = pulse?.value ?: 1f },
            )
            if (turn.steps.isNotEmpty()) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    painterResource(R.drawable.ic_chevron), contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.graphicsLayer { rotationZ = chevron },
                )
            }
        }
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(Settle),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(SettleFast),
        ) {
            Column(
                Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainer)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                turn.steps.forEachIndexed { i, step -> StepRow(step, key = "${turn.key}-$i") }
            }
        }
    }
}

/**
 * One step, itself folded: just "Reasoned" or "Used ledger.search" until
 * opened, since a step's detail (reasoning, tool arguments and results)
 * can run long.
 */
@Composable
private fun StepRow(step: Step, key: String) {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val chevron by animateFloatAsState(if (open) 90f else 0f, motion.fastSpatialSpec(), label = "chevron")
    // A search still under way has nothing to show yet.
    val openable = (step.kind != Step.Kind.Search && step.kind != Step.Kind.Read) || step.detail.isNotEmpty() || step.sources.isNotEmpty()
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .toggleable(value = open && openable, onValueChange = { open = it }, enabled = openable, role = Role.Button)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (step.kind) {
                    Step.Kind.Reasoning -> step.label
                    Step.Kind.Tool -> "Used ${step.label}"
                    Step.Kind.Search -> step.heading ?: "Searched the web"
                    Step.Kind.Read -> step.heading ?: "Read a file"
                },
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSecondaryContainer,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (openable) {
                Spacer(Modifier.width(2.dp))
                Icon(
                    painterResource(R.drawable.ic_chevron), contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevron },
                )
            }
        }
        AnimatedVisibility(
            visible = open && openable,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(Settle),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(SettleFast),
        ) {
            if (step.kind == Step.Kind.Search) SearchDetail(step)
            else Text(
                text = step.detail,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
            )
        }
    }
}

/**
 * What a web search found: its short answer, then each page it came from,
 * by title and site, opening in the browser when tapped.
 */
@Composable
private fun SearchDetail(step: Step) {
    val colors = MaterialTheme.colorScheme
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val code = androidx.compose.ui.text.SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, background = colors.surfaceContainerHigh)
    val link = androidx.compose.ui.text.SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline)
    Column(Modifier.padding(top = 2.dp, bottom = 4.dp)) {
        if (step.detail.isNotEmpty()) {
            Text(
                text = inlineMarkdown(plainBlocks(step.detail), code, link),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        if (step.sources.isNotEmpty()) {
            Text(
                if (step.sources.size == 1) "Source" else "Sources",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSecondaryContainer,
                modifier = Modifier.padding(top = 10.dp, bottom = 2.dp),
            )
            step.sources.forEach { source ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClickLabel = "Open ${source.site}", role = Role.Button) { runCatching { uri.openUri(source.url) } }
                        .heightIn(min = 48.dp)
                        .padding(vertical = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        source.title.ifEmpty { source.site },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    if (source.title.isNotEmpty()) {
                        Text(source.site, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** Block Markdown in a search answer, made plain for one small text: headings lose their marks, list items get bullets. */
private fun plainBlocks(text: String): String = text.lines().joinToString("\n") { line ->
    val t = line.trimStart()
    when {
        Regex("^#{1,6} ").containsMatchIn(t) -> t.trimStart('#').trim()
        t.startsWith("- ") || t.startsWith("* ") || t.startsWith("+ ") -> "• " + t.drop(2)
        else -> line
    }
}

private fun summary(turn: Turn.Nuo): String {
    // While it works: what it is doing, when the server says; that it is, when it doesn't.
    if (turn.working) return turn.activity ?: "Working on it"
    val reasoned = turn.steps.any { it.kind == Step.Kind.Reasoning }
    if (turn.steps.isEmpty()) return ""
    val searched = turn.steps.any { it.kind == Step.Kind.Search }
    val read = turn.steps.filter { it.kind == Step.Kind.Read }.mapNotNull { it.heading }.distinct().size
    val readText = when (read) {
        0 -> null
        1 -> "read 1 file"
        else -> "read $read files"
    }
    val tools = turn.steps.count { it.kind == Step.Kind.Tool }
    val toolText = when (tools) {
        0 -> null
        1 -> "used 1 tool"
        else -> "used $tools tools"
    }
    return listOfNotNull(if (reasoned) "Thought it through" else null, readText, if (searched) "searched the web" else null, toolText)
        .joinToString(", ")
        .replaceFirstChar { it.uppercase() }
}
