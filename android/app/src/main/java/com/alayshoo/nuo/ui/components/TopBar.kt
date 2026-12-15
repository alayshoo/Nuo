package com.alayshoo.nuo.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlin.math.PI
import kotlin.math.cos
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

/** The row the burger and title sit in, right under the status bar. */
val TopBarHeight = 48.dp

/** The bar's solid band, a little deeper than its row, so the title has room below it too. */
private val TopSolid = 54.dp

/** Then a short fade, so content softens as it slides under rather than being cut. */
private val TopFade = 16.dp

/** Where content starts at rest: where the fade ends, so nothing sits under it. */
val TopBarBottom = TopSolid + TopFade

/**
 * Burger and the screen's title on a solid band of the background colour,
 * ending in a short fade that content scrolls under.
 */
@Composable
fun NuoTopBar(
    title: String,
    onOpenMenu: () -> Unit,
    icon: Int = R.drawable.ic_menu,
    iconDescription: String = "Menu",
    /** Controls on the right end, such as an edit pencil. */
    actions: @Composable () -> Unit = {},
) {
    val surface = MaterialTheme.colorScheme.surface
    Box(
        Modifier
            .fillMaxWidth()
            .height(TopBarBottom)
            .drawBehind { drawBand(surface) },
    ) {
        Row(
            Modifier.fillMaxWidth().height(TopBarHeight).padding(start = 8.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NuoIconButton(icon = icon, contentDescription = iconDescription, onClick = onOpenMenu)
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            actions()
        }
    }
}


/**
 * The solid band, then two fades laid over each other: a long one across the
 * whole fade and a short one in its first part. Each eases in and out (a
 * half cosine), so neither has a kink where it starts or ends: the band melts
 * into the fade with no line to see, drops fastest midway, and trails off.
 * Band and fades are drawn as one gradient, so there is no seam between them.
 */
private fun DrawScope.drawBand(surface: Color) {
    val solid = TopSolid.toPx()
    val fade = TopFade.toPx()
    val total = solid + fade
    fun ease(t: Float) = if (t >= 1f) 0f else 0.5f * (1f + cos(PI.toFloat() * t.coerceAtLeast(0f)))
    val stops = Array(EaseSteps + 2) { i ->
        if (i == 0) return@Array 0f to surface
        val t = (i - 1) / EaseSteps.toFloat()
        // Two layers over each other: what shows through is what both let through.
        val alpha = 1f - (1f - ease(t)) * (1f - ease(t / ShortLayer))
        (solid + fade * t) / total to surface.copy(alpha = alpha)
    }
    drawRect(Brush.verticalGradient(*stops, startY = 0f, endY = total), size = Size(size.width, total))
}

/** How far into the fade the short layer reaches. */
private const val ShortLayer = 0.55f

private const val EaseSteps = 16
