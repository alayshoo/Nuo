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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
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
private val TopSolid = 56.dp

/** Then a short fade, so content softens as it slides under rather than being cut. */
private val TopFade = 14.dp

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
 * The solid band, then two fades laid over each other: a long, even one over
 * the whole fade, and a short one in its first part. Together they drop fast
 * just under the band and trail off gently, which reads as a soft edge rather
 * than the flat, banded wash of a single linear fade.
 */
private fun DrawScope.drawBand(surface: Color) {
    val solid = TopSolid.toPx()
    val fade = TopFade.toPx()
    drawRect(surface, size = Size(size.width, solid))
    drawRect(
        Brush.verticalGradient(0f to surface.copy(alpha = 0.7f), 1f to surface.copy(alpha = 0f), startY = solid, endY = solid + fade),
        topLeft = Offset(0f, solid),
        size = Size(size.width, fade),
    )
    drawRect(
        Brush.verticalGradient(0f to surface, 1f to surface.copy(alpha = 0f), startY = solid, endY = solid + fade * 0.4f),
        topLeft = Offset(0f, solid),
        size = Size(size.width, fade * 0.4f),
    )
}
