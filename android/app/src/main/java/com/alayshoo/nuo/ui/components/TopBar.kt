package com.alayshoo.nuo.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import kotlin.math.PI
import kotlin.math.cos

/** The row the burger and title sit in, right under the status bar. */
val TopBarHeight = 48.dp

/** The solid part, under the row's title and icon. */
private val TopSolid = 44.dp

/** Then a short fade, so content softens as it slides under rather than being cut. */
private val TopFade = 28.dp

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
    /** A dot on the icon: something new behind it. */
    badge: Boolean = false,
    /** Makes the title a button, marked with a small arrow, that opens [titleMenu]. */
    onTitle: (() -> Unit)? = null,
    /** What a tap on the title does, for a screen reader. */
    titleAction: String? = null,
    titleOpen: Boolean = false,
    titleMenu: @Composable () -> Unit = {},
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
            Box {
                NuoIconButton(icon = icon, contentDescription = if (badge) "$iconDescription, new from Nuo" else iconDescription, onClick = onOpenMenu)
                if (badge) UnreadDot(Modifier.align(Alignment.TopEnd).padding(top = 10.dp, end = 10.dp))
            }
            Spacer(Modifier.width(4.dp))
            Box(Modifier.weight(1f)) {
                Row(
                    // As tall as the row, so the whole of it takes the tap.
                    if (onTitle == null) Modifier else Modifier
                        .height(TopBarHeight)
                        .clickable(remember { MutableInteractionSource() }, indication = null, onClickLabel = titleAction, role = Role.Button, onClick = onTitle),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (onTitle != null) {
                        // Points down at rest, and up while its menu is open.
                        val turn by animateFloatAsState(if (titleOpen) 270f else 90f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "titleArrow")
                        Icon(
                            painterResource(R.drawable.ic_chevron), null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp, end = 12.dp).size(16.dp).graphicsLayer { rotationZ = turn },
                        )
                    }
                }
                titleMenu()
            }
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

/** Something new from Nuo: a small dot in its pink. */
@Composable
fun UnreadDot(modifier: Modifier = Modifier) {
    Box(modifier.size(9.dp).clip(androidx.compose.foundation.shape.CircleShape).background(com.alayshoo.nuo.ui.theme.NuoPalette.Pink))
}
