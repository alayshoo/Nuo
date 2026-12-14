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
 * Where the ledger on screen stands, opposite the title. While a fresh one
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
        LedgerSync.Failed -> "Couldn't reach your server. Try again"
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

/** The tick starts once the pill has mostly closed. */
private const val TickDelayMs = 180
private const val TickMs = 320
