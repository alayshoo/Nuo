package com.alayshoo.nuo.ui.components

import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

private val TopBarHeight = 64.dp

/** Solid background ends here, just under the title. */
private val TopSolid = 52.dp

/** Then fades out over this distance; messages only reach it once scrolled. */
private val TopFade = 24.dp

/** Where the bar's fade ends. The first message starts just below, so at rest nothing sits under it. */
val TopBarBottom = TopSolid + TopFade

/**
 * Burger and the conversation's generated title, over a gradient from the
 * background colour to transparent, so messages fade out as they scroll under.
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

