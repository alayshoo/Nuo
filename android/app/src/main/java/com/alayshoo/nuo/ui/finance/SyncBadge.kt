package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextAlign
import com.alayshoo.nuo.ui.components.NuoButton
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.LedgerSync
import com.alayshoo.nuo.ui.theme.NuoPalette

/** The disc's size, which is the pill's height too: it collapses into a circle. */
private val Disc = 28.dp

/**
 * Where the ledger, calendar or chat on screen stands, opposite the title. While a fresh one
 * comes, a pink pill reads "Syncing…" beside a turning arc; once it has,
 * the pill collapses into a disc and a tick draws itself over it. If the
 * server couldn't be reached, the disc shows a warning instead. A tap syncs
 * again.
 */
@Composable
fun SyncBadge(sync: LedgerSync, onSync: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val label = when (sync) {
        LedgerSync.Syncing -> "Syncing with your server"
        LedgerSync.Synced -> "Up to date. Sync again"
        LedgerSync.Failed -> "Couldn't sync. See why"
    }
    val fill by animateColorAsState(if (sync == LedgerSync.Failed) colors.errorContainer else NuoPalette.Pink, motion.defaultEffectsSpec(), label = "fill")
    val ink = if (sync == LedgerSync.Failed) colors.onErrorContainer else NuoPalette.Ink
    val slotIn = motion.defaultEffectsSpec<Float>()
    val slotOut = motion.fastEffectsSpec<Float>()
    Row(
        modifier
            .height(Disc)
            .testTag("sync")
            .semantics { contentDescription = label }
            .clip(CircleShape)
            .background(fill)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                enabled = sync != LedgerSync.Syncing,
                onClick = onSync,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(
            sync == LedgerSync.Syncing,
            enter = expandHorizontally(motion.defaultSpatialSpec(), expandFrom = Alignment.End) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkHorizontally(motion.defaultSpatialSpec(), shrinkTowards = Alignment.End) + fadeOut(motion.fastEffectsSpec()),
        ) {
            Text(
                "Syncing…",
                style = MaterialTheme.typography.labelLarge,
                color = NuoPalette.Ink,
                maxLines = 1,
                modifier = Modifier.padding(start = 14.dp, end = 2.dp),
            )
        }
        AnimatedContent(
            sync,
            transitionSpec = { fadeIn(slotIn).togetherWith(fadeOut(slotOut)) },
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(Disc),
            label = "sync",
        ) { s ->
            Box(Modifier.size(Disc), contentAlignment = Alignment.Center) {
                when (s) {
                    LedgerSync.Syncing -> Spinner(NuoPalette.Ink, Modifier.size(15.dp))
                    LedgerSync.Synced -> Tick(ink, Modifier.size(16.dp))
                    LedgerSync.Failed -> Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(17.dp), tint = ink)
                }
            }
        }
    }
}

/** A rounded arc that turns. */
@Composable
private fun Spinner(color: Color, modifier: Modifier) {
    val turn = rememberInfiniteTransition(label = "spin")
    val angle by turn.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart), label = "angle")
    Canvas(modifier) {
        val stroke = 2.2.dp.toPx()
        rotate(angle) {
            drawArc(
                color = color,
                startAngle = 0f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset(stroke / 2, stroke / 2),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}

/** The app's tick, drawn stroke by stroke from its short arm to its long one. */
@Composable
private fun Tick(color: Color, modifier: Modifier) {
    val drawn = remember { Animatable(0f) }
    LaunchedEffect(Unit) { drawn.animateTo(1f, tween(TickMs, delayMillis = TickDelayMs)) }
    Canvas(modifier) {
        // ic_check's path, on its 24-unit grid.
        val u = size.width / 24f
        val path = Path().apply {
            moveTo(5f * u, 12.5f * u)
            lineTo(10f * u, 17.5f * u)
            lineTo(19f * u, 7.5f * u)
        }
        val measure = PathMeasure().apply { setPath(path, false) }
        val part = Path()
        measure.getSegment(0f, measure.length * drawn.value, part, true)
        drawPath(part, color, style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/**
 * What went wrong with the last sync, opened from the warning over a dimmed
 * screen: why, how old what is on screen is, and a way to try again.
 */
@Composable
fun SyncProblem(visible: Boolean, problem: String?, asOf: Long?, onRetry: () -> Unit, onDismiss: () -> Unit, title: String = "Couldn't sync", retry: String = "Try again") {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    // Kept while it closes, so the card doesn't empty on its way out.
    var shown by remember { mutableStateOf(problem) }
    if (problem != null) shown = problem
    androidx.activity.compose.BackHandler(enabled = visible, onBack = onDismiss)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.fastEffectsSpec())) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.32f))
                    .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
            )
        }
        AnimatedVisibility(
            visible,
            enter = fadeIn(motion.defaultEffectsSpec()) + scaleIn(motion.defaultSpatialSpec(), initialScale = 0.9f),
            exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.95f),
        ) {
            Column(
                Modifier
                    .padding(horizontal = 28.dp)
                    .widthIn(max = 400.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(colors.surface)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .testTag("sync-problem")
                    .padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(52.dp).background(colors.errorContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(26.dp), tint = colors.onErrorContainer)
                }
                Spacer(Modifier.height(18.dp))
                Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(shown.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                Text(
                    asOf?.let { "What you see is from your last sync, ${since(it)}." } ?: "What you see is from your last sync.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                NuoButton(retry, { onDismiss(); onRetry() })
                Text(
                    "Close",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                )
            }
        }
    }
}

/** "today at 14:05", "yesterday at 09:12", or "on 3 Dec at 18:40". */
private fun since(epochMs: Long, now: java.time.LocalDate = java.time.LocalDate.now()): String {
    val at = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
    val time = at.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
    return when (at.toLocalDate()) {
        now -> "today at $time"
        now.minusDays(1) -> "yesterday at $time"
        else -> "on ${at.format(java.time.format.DateTimeFormatter.ofPattern(if (at.year == now.year) "d MMM" else "d MMM yyyy"))} at $time"
    }
}

/** The tick starts once the pill has mostly closed. */
private const val TickDelayMs = 180
private const val TickMs = 320
