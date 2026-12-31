package com.alayshoo.nuo.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.TopBand
import com.alayshoo.nuo.ui.settings.megabytes
import com.alayshoo.nuo.update.Updates
import com.alayshoo.nuo.update.Updates.Stage

/** The sheet's pages, moved down while an update is offered above them. */
@Composable
internal fun UnderBanner(
    updates: Updates?,
    band: TopBand,
    /** Takes the banner's touches while the sheet is set aside; null while it's in front. */
    cover: Modifier?,
    modifier: Modifier = Modifier,
    pages: @Composable BoxScope.() -> Unit,
) {
    Column(modifier) {
        if (updates != null) {
            val motion = MaterialTheme.motionScheme
            AnimatedVisibility(
                updates.offer != null,
                enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
                exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
            ) {
                // What colours the band under the status bar goes on behind the banner, down to the page.
                Box(Modifier.drawBehind { band.colors.forEach { drawRect(it) } }) {
                    UpdateBanner(updates)
                    if (cover != null) Box(Modifier.matchParentSize().then(cover))
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), content = pages)
    }
}

/** A newer version, and the button that downloads and installs it. */
@Composable
internal fun UpdateBanner(updates: Updates) {
    // Kept while it goes, so it doesn't change first.
    var last by remember { mutableStateOf(updates.offer to updates.stage) }
    updates.offer?.let { last = it to updates.stage }
    val (release, stage) = last
    if (release == null) return
    val colors = MaterialTheme.colorScheme
    val busy = stage is Stage.Downloading || stage is Stage.Installing
    Row(
        Modifier
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainer)
            .padding(start = 18.dp, top = 8.dp, end = if (busy) 18.dp else 4.dp, bottom = 8.dp)
            .heightIn(min = 48.dp)
            .testTag("update-banner"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Nuo ${release.version} is out", style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text(
                when (stage) {
                    is Stage.Downloading -> "Downloading…"
                    is Stage.Installing -> "Installing. Nuo closes while it does."
                    is Stage.Ready -> "Downloaded. Nuo closes to install it."
                    is Stage.Failed -> "${stage.why.trimEnd('.')}."
                    else -> "${megabytes(release.files["apk"]?.size ?: 0)}. Nuo closes to install it."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (stage is Stage.Failed) colors.error else colors.onSecondaryContainer,
            )
        }
        if (!busy) {
            Box(
                Modifier
                    .padding(start = 12.dp)
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .background(colors.primary)
                    .clickable(role = Role.Button) { updates.update() }
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    when (stage) { is Stage.Ready -> "Install"; is Stage.Failed -> "Try again"; else -> "Update" },
                    style = MaterialTheme.typography.labelLarge, color = colors.onPrimary,
                )
            }
            NuoIconButton(R.drawable.ic_close, "Later", updates::later, iconSize = 18.dp)
        }
    }
}
