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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

/** The row the burger and title sit in, right under the status bar. */
private val TopBarHeight = 48.dp

/** The bar's solid band, a little deeper than its row, so the title has room below it too. */
private val TopSolid = 60.dp

/** Where content starts at rest: just under the bar's hard edge, with a little air. */
val TopBarBottom = TopSolid + 10.dp

/**
 * Burger and the screen's title on a solid band of the background colour,
 * ending in a hard edge that content scrolls under.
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
    Box(
        Modifier
            .fillMaxWidth()
            .height(TopSolid)
            .background(MaterialTheme.colorScheme.surface),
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

