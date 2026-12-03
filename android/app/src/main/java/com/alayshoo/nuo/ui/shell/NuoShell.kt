package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.ui.chat.ChatScreen

/** The brainstorm's sheet has 28 dp bottom corners: M3's extra-large shape. */
private val SheetShape = RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)

// Material motion tokens for fade-through.
private const val FadeOutMs = 90
private const val FadeInMs = 210
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/**
 * The app frame: a light content sheet with rounded bottom corners, resting on
 * the darker dock surface. Nuo opens the chat mock-up; the rest are placeholders.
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
 * Switching tabs uses Material's fade-through pattern for peer destinations,
 * with its published timings: the old page fades out over 90 ms, then the new
 * one fades in over 210 ms while settling from 92% scale. The two never
 * overlap, so there is no double image. One deviation: the scale is anchored
 * top-start rather than centre, so the page title does not drift.
 */
@Composable
private fun DestinationContent(current: Destination) {
    AnimatedContent(
        targetState = current,
        transitionSpec = {
            (fadeIn(tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate)) +
                scaleIn(
                    tween(FadeInMs, delayMillis = FadeOutMs, easing = EmphasizedDecelerate),
                    initialScale = 0.92f,
                    transformOrigin = TransformOrigin(0f, 0f),
                ))
                .togetherWith(fadeOut(tween(FadeOutMs, easing = EmphasizedAccelerate)))
        },
        label = "destination",
    ) { destination ->
        when (destination) {
            Destination.Nuo -> ChatScreen()
            else -> Placeholder(destination)
        }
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
