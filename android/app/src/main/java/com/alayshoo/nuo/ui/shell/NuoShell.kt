package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** The brainstorm's sheet has 28 dp bottom corners: M3's extra-large shape. */
private val SheetShape = RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)

/**
 * The app frame: a light content sheet with rounded bottom corners, resting on
 * the darker dock surface. Destinations are placeholders for now.
 */
@Composable
fun NuoShell(
    modifier: Modifier = Modifier,
    initial: Destination = Destination.Home,
) {
    var current by rememberSaveable { mutableStateOf(initial) }

    // Back from any other tab returns home before leaving the app.
    BackHandler(enabled = current != Destination.Home) { current = Destination.Home }

    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(SheetShape)
                .background(MaterialTheme.colorScheme.surface)
                .statusBarsPadding(),
        ) {
            DestinationContent(current)
        }
        Dock(
            selected = current,
            onSelect = { current = it },
            modifier = Modifier.navigationBarsPadding(),
        )
    }
}

/**
 * Switching tabs uses Material's fade-through pattern for peer destinations:
 * the old page fades out quickly, the new one fades in while settling from
 * 92% scale. Springs come from the expressive motion scheme.
 */
@Composable
private fun DestinationContent(current: Destination) {
    val motion = MaterialTheme.motionScheme
    AnimatedContent(
        targetState = current,
        transitionSpec = {
            (fadeIn(motion.defaultEffectsSpec()) +
                scaleIn(motion.defaultSpatialSpec(), initialScale = 0.92f))
                .togetherWith(fadeOut(motion.fastEffectsSpec()))
        },
        label = "destination",
    ) { destination ->
        Placeholder(destination)
    }
}

@Composable
private fun Placeholder(destination: Destination) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp)) {
        Text(
            text = stringResource(destination.label),
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}
