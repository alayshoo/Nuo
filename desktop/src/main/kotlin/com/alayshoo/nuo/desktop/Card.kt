package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.calendar.Scrim

/** Turned to face the other way: the arrow going on as one going back. */
internal fun Modifier.mirrored() = graphicsLayer { scaleX = -1f }

/** A phone's full page as a card over the window, for as long as [what] isn't null. */
@Composable
internal fun <T : Any> BoxScope.Card(what: T?, onDismiss: () -> Unit, content: @Composable (T, close: () -> Unit) -> Unit) {
    val motion = MaterialTheme.motionScheme
    // Kept while it closes, so it doesn't empty as it goes.
    var last by remember { mutableStateOf(what) }
    if (what != null) last = what
    Scrim(what != null, onDismiss)
    AnimatedVisibility(
        what != null,
        Modifier.align(Alignment.Center),
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.95f),
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.97f),
    ) {
        val shape = RoundedCornerShape(24.dp)
        Box(
            Modifier.padding(40.dp).widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 760.dp).fillMaxHeight()
                .shadow(24.dp, shape).clip(shape).background(MaterialTheme.colorScheme.surface),
        ) { last?.let { content(it, onDismiss) } }
    }
}
