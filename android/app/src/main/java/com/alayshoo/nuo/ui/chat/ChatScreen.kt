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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The conversation with Nuo (mock-up: a scripted conversation, no input yet).
 *
 * Voices: the person writes in Figtree inside a soft box; Nuo answers in
 * Crimson Pro with no box. Everything Nuo did to get there is folded into a
 * single expandable row above its answer.
 */
@Composable
fun ChatScreen(
    modifier: Modifier = Modifier,
    onOpenMenu: () -> Unit = {},
    ballSeed: Long? = null,
) {
    val chat = remember { DemoChat() }
    var replays by remember { mutableIntStateOf(0) }
    LaunchedEffect(replays) {
        chat.resetLive()
        chat.playLive()
    }

    var draft by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var composerHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    val list = rememberLazyListState()
    val lastTurn = chat.turns.lastOrNull()
    // As the typing box grows or shrinks, keep the end of the conversation just above it.
    LaunchedEffect(composerHeight) {
        if (chat.turns.isNotEmpty()) list.scrollToItem(chat.turns.lastIndex, scrollOffset = Int.MAX_VALUE)
    }

    // Keep the newest content in view as the conversation grows.
    LaunchedEffect(chat.turns.size, (lastTurn as? Turn.Nuo)?.answer, (lastTurn as? Turn.Nuo)?.steps?.size) {
        // To the very end, not the top of the last turn: a long answer (a table, say) would end up under the typing box.
        if (chat.turns.isEmpty()) return@LaunchedEffect
        list.animateScrollToItem(chat.turns.lastIndex, scrollOffset = Int.MAX_VALUE)
        // A new answer expands in over a few hundred ms; follow it once it has its full height.
        delay(700)
        list.animateScrollToItem(chat.turns.lastIndex, scrollOffset = Int.MAX_VALUE)
    }

    // The conversation scrolls underneath the top bar, which fades it out.
    Box(modifier.fillMaxSize()) {
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp, top = TopBarBottom + 4.dp,
                bottom = with(density) { composerHeight.toDp() } + ComposerMargin * 2 + 8.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            items(chat.turns, key = { it.id }) { turn ->
                when (turn) {
                    is Turn.User -> UserMessage(turn.text)
                    is Turn.Nuo -> NuoMessage(
                        turn = turn,
                        isLatest = turn === lastTurn,
                        ballSeed = ballSeed,
                        onBallClick = { replays++ },
                    )
                }
            }
        }
        TopBar(title = chat.title, onOpenMenu = onOpenMenu)

        // The typing box floats at the bottom; messages fade out as they pass under it.
        val surface = MaterialTheme.colorScheme.surface
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to surface.copy(alpha = 0f), 0.45f to surface, 1f to surface))
                .padding(start = ComposerMargin, end = ComposerMargin, top = 20.dp, bottom = ComposerMargin),
        ) {
            Composer(
                text = draft,
                onText = { draft = it },
                onSend = {
                    val text = draft
                    if (text.isNotBlank()) {
                        draft = ""
                        scope.launch { chat.send(text) }
                    }
                },
                modifier = Modifier.fillMaxWidth().onSizeChanged { composerHeight = it.height },
            )
        }
    }
}

private val TopBarHeight = 64.dp

/** Space around the typing box. */
private val ComposerMargin = 12.dp

/** Solid background ends here, just under the title. */
private val TopSolid = 52.dp

/** Then fades out over this distance; messages only reach it once scrolled. */
private val TopFade = 24.dp

/** Where the bar's fade ends. The first message starts just below, so at rest nothing sits under it. */
private val TopBarBottom = TopSolid + TopFade

/**
 * Burger and the conversation's generated title, over a gradient from the
 * background colour to transparent, so messages fade out as they scroll under.
 */
@Composable
private fun TopBar(title: String, onOpenMenu: () -> Unit) {
    val surface = MaterialTheme.colorScheme.surface
    Box(
        Modifier
            .fillMaxWidth()
            .height(TopBarBottom)
            .background(
                Brush.verticalGradient(
                    0f to surface,
                    TopSolid / TopBarBottom to surface,
                    1f to surface.copy(alpha = 0f),
                ),
            ),
    ) {
        Row(
            Modifier.fillMaxWidth().height(TopBarHeight).padding(start = 8.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NuoIconButton(icon = R.drawable.ic_menu, contentDescription = "Menu", onClick = onOpenMenu)
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun UserMessage(text: String) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun NuoMessage(turn: Turn.Nuo, isLatest: Boolean, ballSeed: Long?, onBallClick: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    // No animateContentSize here: it clips, and Nuo's hops and squish draw outside its bounds.
    Column(Modifier.fillMaxWidth()) {
        if (turn.steps.isNotEmpty()) {
            Steps(turn)
            Spacer(Modifier.height(8.dp))
        }
        AnimatedVisibility(
            visible = turn.answer != null,
            enter = fadeIn(motion.slowEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec()),
        ) {
            Markdown(turn.answer.orEmpty())
        }
        // Nuo lives under the latest answer: hopping while it works, idling after.
        if (isLatest) {
            val mood = if (turn.working) NuoMood.Working else NuoMood.Idle
            Spacer(Modifier.height(4.dp))
            val seed = ballSeed ?: remember { Random.nextLong() }
            NuoBall(mood, size = 36.dp, seed = seed, onClick = onBallClick)
        }
    }
}

/**
 * Every step of one answer gathered into a single quiet row:
 * "Reasoning" / "Using health.sleep" while working, then
 * "Reasoned, used 2 tools" with a chevron to open the details.
 */
@Composable
private fun Steps(turn: Turn.Nuo) {
    var open by rememberSaveable(turn.id) { mutableStateOf(false) }
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val chevron by animateFloatAsState(if (open) 90f else 0f, motion.fastSpatialSpec(), label = "chevron")

    // While working, the label breathes so it reads as "in progress".
    val pulse = if (turn.working) {
        val t = rememberInfiniteTransition(label = "pulse")
        t.animateFloat(1f, 0.45f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "alpha").value
    } else {
        1f
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .clip(CircleShape)
                .toggleable(value = open, onValueChange = { open = it }, role = Role.Button)
                .padding(vertical = 6.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = summary(turn),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { alpha = pulse },
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                painterResource(R.drawable.ic_chevron), contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { rotationZ = chevron },
            )
        }
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec()),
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
                turn.steps.forEachIndexed { i, step -> StepRow(step, key = "${turn.id}-$i") }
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
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .toggleable(value = open, onValueChange = { open = it }, role = Role.Button)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when (step.kind) {
                    Step.Kind.Reasoning -> step.label
                    Step.Kind.Tool -> "Used ${step.label}"
                },
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSecondaryContainer,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(2.dp))
            Icon(
                painterResource(R.drawable.ic_chevron), contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = chevron },
            )
        }
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec()),
        ) {
            Text(
                text = step.detail,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
            )
        }
    }
}

private fun summary(turn: Turn.Nuo): String {
    if (turn.working) {
        val current = turn.steps.last()
        return when (current.kind) {
            Step.Kind.Reasoning -> "Reasoning"
            Step.Kind.Tool -> "Using ${current.label}"
        }
    }
    val reasoned = turn.steps.any { it.kind == Step.Kind.Reasoning }
    val tools = turn.steps.count { it.kind == Step.Kind.Tool }
    val toolText = when (tools) {
        0 -> null
        1 -> "used 1 tool"
        else -> "used $tools tools"
    }
    return listOfNotNull(if (reasoned) "Reasoned" else null, toolText)
        .joinToString(", ")
        .replaceFirstChar { it.uppercase() }
}
