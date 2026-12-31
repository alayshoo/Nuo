package com.alayshoo.nuo.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.TopBand
import com.alayshoo.nuo.ui.components.Unfinished
import com.alayshoo.nuo.ui.settings.megabytes
import com.alayshoo.nuo.update.Updates
import com.alayshoo.nuo.update.Updates.Stage
import kotlinx.coroutines.delay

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
                    // Set aside with the sheet, it isn't there for a screen reader either.
                    UpdateBanner(updates, if (cover == null) Modifier else Modifier.clearAndSetSemantics { testTag = "update-banner" })
                    if (cover != null) Box(Modifier.matchParentSize().then(cover))
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), content = pages)
    }
}

/** Before an update closes Nuo: keeps what the page up can, and says what would be lost. */
@Composable
internal fun HoldUpdates(updates: Updates, session: Session, unfinished: Unfinished) {
    DisposableEffect(updates, session, unfinished) {
        val hold: suspend () -> String? = {
            // Said by the notes when one can't be written down.
            val before = session.notes.unsaved
            val kept = unfinished.keep() && session.written() && session.notes.unsaved == before
            when {
                !kept -> "What you're writing couldn't be saved."
                unfinished.why != null -> unfinished.why
                session.chats.unsent -> "A message in the chat isn't sent."
                else -> null
            }
        }
        updates.beforeClosing = hold
        onDispose { if (updates.beforeClosing === hold) updates.beforeClosing = null; unfinished.clear() }
    }
    // Android takes a few seconds to close Nuo: what's written on the page meanwhile is kept too.
    val installing = updates.stage is Stage.Installing
    LaunchedEffect(updates, unfinished, installing) { while (installing) { delay(1_000); unfinished.keep() } }
}

/** A newer version, and the button that downloads and installs it. */
@Composable
internal fun UpdateBanner(updates: Updates, modifier: Modifier = Modifier) {
    // Kept while it goes, so it doesn't change first.
    var last by remember { mutableStateOf(updates.offer to updates.stage) }
    updates.offer?.let { last = it to updates.stage }
    val (release, stage) = last
    if (release == null) return
    val colors = MaterialTheme.colorScheme
    val busy = updates.busy
    // Beside the text, or under it where that's too large for both.
    val under = !busy && LocalDensity.current.fontScale > 1.3f
    val buttons = @Composable {
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .clip(CircleShape)
                .background(colors.primary)
                .clickable(role = Role.Button) { updates.update() }
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                when (stage) { is Stage.Ready -> "Install"; is Stage.Failed -> "Try again"; else -> "Update" },
                style = MaterialTheme.typography.labelLarge, color = colors.onPrimary, maxLines = 1,
            )
        }
        NuoIconButton(R.drawable.ic_close, "Later", updates::later, iconSize = 18.dp)
    }
    Column(
        modifier
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainer)
            .padding(start = 18.dp, top = 8.dp, end = if (busy) 18.dp else 4.dp, bottom = 8.dp)
            .testTag("update-banner"),
    ) {
        Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Nuo ${release.version} is out", style = MaterialTheme.typography.titleSmall, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        stage is Stage.Installing -> "Installing. Nuo closes while it does."
                        busy -> "Downloading…"
                        stage is Stage.Ready -> stage.held?.let { "$it Install anyway?" } ?: "Downloaded. Nuo closes to install it."
                        stage is Stage.Failed -> "${stage.why.trimEnd('.')}."
                        else -> "${megabytes(release.files["apk"]?.size ?: 0)}. Nuo closes to install it."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stage is Stage.Failed && !busy) colors.error else colors.onSecondaryContainer,
                    // Android's own words can go on: Settings has them all.
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
            if (!busy && !under) { Spacer(Modifier.width(12.dp)); buttons() }
        }
        if (under) Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) { buttons() }
    }
}
