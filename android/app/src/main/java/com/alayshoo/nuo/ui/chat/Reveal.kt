package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest

/** How tall the soft edge is that new lines fade in under: about two lines of Nuo's voice. */
private val RevealBand = 56.dp

/** How fast that edge moves down to catch up with the text, per second. */
private val RevealSpeed = 220.dp

/**
 * Text written as it streams in shows up from the top down: the newest lines
 * fade in under a soft edge that follows the text down the page. Nothing
 * moves or slides, and the list stays where the reader left it.
 *
 * Text that was already written when it came on screen shows at once, so
 * nothing already read hides again when the answer is scrolled or switched back to. The
 * edge is painted in the page's colour over the text, not cut out of it, so a
 * table that runs [bleed] past either side is covered too and never clipped.
 */
@Composable
fun Modifier.revealDown(streaming: Boolean, bleed: Dp = 20.dp): Modifier {
    val density = LocalDensity.current
    val surface = MaterialTheme.colorScheme.surface
    val band = with(density) { RevealBand.toPx() }
    val speed = with(density) { RevealSpeed.toPx() } / 1000f
    val side = with(density) { bleed.toPx() }
    val writing by rememberUpdatedState(streaming)
    // Where the fully shown text ends. Nothing is kept between visits: what is already written whenever the
    // answer comes on screen (opened, scrolled back to, back from another tab) shows at once, and only what
    // arrives while it is in view fades in.
    val edge = remember { Animatable(Float.POSITIVE_INFINITY) }
    val height = remember { mutableFloatStateOf(0f) }
    val seeded = remember { mutableStateOf(false) }
    LaunchedEffect(edge) {
        var was = 0f
        snapshotFlow { height.floatValue to writing }.collectLatest { (h, stillWriting) ->
            if (h == 0f) {
                // The answer emptied while Nuo used a tool: what it writes next starts from the top again.
                if (stillWriting && was > 0f) edge.snapTo(0f)
                was = h
                return@collectLatest
            }
            if (!seeded.value) {
                // First measured. Just begun (a line or two) while Nuo writes: fade it in. More than that was
                // written before it came into view, so it shows as it is.
                edge.snapTo(if (stillWriting && h <= band) 0f else h + band)
                seeded.value = true
            }
            was = h
            // Once written, the answer is shown in full for good, even if it re-wraps as it lands.
            if (!stillWriting) { edge.snapTo(Float.POSITIVE_INFINITY); return@collectLatest }
            // Past the bottom by a whole band, so the last line ends fully shown, not half faded.
            val target = h + band
            if (edge.value < target) {
                val ms = ((target - edge.value) / speed).toInt().coerceIn(120, 900)
                edge.animateTo(target, tween(ms, easing = LinearEasing))
            }
        }
    }
    return this
        .onSizeChanged { height.floatValue = it.height.toFloat() }
        .drawWithContent {
            drawContent()
            // Until first measured, the same choice as above, so a just-begun answer never shows for a frame.
            val e = if (seeded.value) edge.value else if (writing && size.height <= band) 0f else Float.POSITIVE_INFINITY
            if (e - band >= size.height) return@drawWithContent
            val top = (e - band).coerceAtLeast(0f)
            drawRect(
                Brush.verticalGradient(0f to surface.copy(alpha = 0f), 1f to surface, startY = e - band, endY = e),
                topLeft = Offset(-side, top),
                size = Size(size.width + side * 2, size.height - top),
            )
        }
}
