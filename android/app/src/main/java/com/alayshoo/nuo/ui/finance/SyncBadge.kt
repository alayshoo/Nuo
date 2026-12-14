package com.alayshoo.nuo.ui.finance

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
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

/**
 * Where the ledger on screen stands, opposite the title: a turning arc while
 * a fresh one comes, a tick on a pink disc once it has, a warning if the server couldn't be
 * reached. A tap syncs again.
 */
@Composable
fun SyncBadge(sync: LedgerSync, onSync: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val label = when (sync) {
        LedgerSync.Syncing -> "Syncing with your server"
        LedgerSync.Synced -> "Up to date. Sync again"
        LedgerSync.Failed -> "Couldn't reach your server. Try again"
    }
    Box(
        modifier
            .size(40.dp)
            .testTag("sync")
            .semantics { contentDescription = label }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                enabled = sync != LedgerSync.Syncing,
                onClick = onSync,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val motion = MaterialTheme.motionScheme
        val enterEffects = motion.defaultEffectsSpec<Float>()
        val enterScale = motion.fastSpatialSpec<Float>()
        val exitEffects = motion.fastEffectsSpec<Float>()
        AnimatedContent(
            sync,
            transitionSpec = {
                (fadeIn(enterEffects) + scaleIn(enterScale, initialScale = 0.6f)).togetherWith(fadeOut(exitEffects))
            },
            contentAlignment = Alignment.Center,
            label = "sync",
        ) { s ->
            when (s) {
                LedgerSync.Syncing -> Spinner(Modifier.size(18.dp))
                // A pink disc the size of the arc, with Nuo's ink for the tick.
                LedgerSync.Synced -> Box(Modifier.size(18.dp).background(NuoPalette.Pink, CircleShape), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_check), null, Modifier.size(12.dp), tint = NuoPalette.Ink)
                }
                LedgerSync.Failed -> Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(20.dp), tint = colors.error)
            }
        }
    }
}

/** A rounded arc that turns, drawn at the weight of the app's line icons. */
@Composable
private fun Spinner(modifier: Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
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
                topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2),
                size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}
