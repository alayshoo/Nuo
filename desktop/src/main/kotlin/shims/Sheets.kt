package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The page behind a card: dimmed, and a click on it closes the card. */
@Composable
internal fun Scrim(visible: Boolean, onDismiss: () -> Unit, fade: () -> Float = { 1f }) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(visible, enter = fadeIn(motion.defaultEffectsSpec()), exit = fadeOut(motion.defaultEffectsSpec())) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = fade() }
                .background(Color.Black.copy(alpha = 0.28f))
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        )
    }
}

private val CardShape = RoundedCornerShape(24.dp)

/**
 * What rises from the bottom on the phone is a card in the middle of the
 * window here, with the same content. With [fraction] its height is that
 * share of the window, up to a point; with [behind] another card is on top.
 */
@Composable
internal fun BottomSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    tag: String,
    fraction: Float? = null,
    behind: Boolean = false,
    /** The card's colour, when it isn't the page's. */
    color: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val back by animateFloatAsState(if (behind) 1f else 0f, spring(dampingRatio = 0.9f, stiffness = 380f), label = "behind")
    val motion = MaterialTheme.motionScheme
    BackHandler(enabled = visible && !behind, onBack = onDismiss)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val most = maxHeight * 0.92f
        val tall = fraction?.let { (maxHeight * it).coerceAtMost(720.dp).coerceAtMost(most) }
        Scrim(visible, onDismiss)
        AnimatedVisibility(
            visible,
            modifier = Modifier.align(Alignment.Center),
            enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.94f),
            exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.97f),
        ) {
            Column(
                Modifier
                    // Room for the shadow, which is cut off at the edge while the card fades.
                    .padding(40.dp)
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .then(if (tall != null) Modifier.height(tall) else Modifier.heightIn(max = most))
                    .graphicsLayer { val k = 1f - 0.04f * back; scaleX = k; scaleY = k }
                    .shadow(24.dp, CardShape, ambientColor = Color.Black.copy(alpha = 0.2f), spotColor = Color.Black.copy(alpha = 0.25f))
                    .clip(CardShape)
                    .background(color ?: MaterialTheme.colorScheme.surface)
                    .drawWithContent { drawContent(); if (back > 0.01f) drawRect(Color.Black.copy(alpha = 0.16f * back)) }
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .padding(top = 14.dp)
                    .testTag(tag),
            ) { content() }
        }
    }
}
