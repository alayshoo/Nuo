package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import kotlin.math.roundToInt

/** Collapsed, the box is a 56 dp capsule; its 28 dp radius stays as it grows, so it never changes shape. */
private val Height = 56.dp
private val Corner = Height / 2

/** Buttons sit 4 dp in, so each one's centre is also the centre of the corner around it. */
private val ButtonInset = 4.dp
private val ButtonSize = 48.dp

/** Text inset when the box has expanded and the text runs the full width. */
private val TextInsetH = 20.dp
private val TextInsetTop = 16.dp

/** The most lines shown at once; longer text scrolls inside the box. */
private const val MaxLines = 6

/**
 * The typing box. Empty, it is a capsule: attach on the left, the field, and
 * the microphone on the right. Once there is text it grows upwards: the text
 * takes the whole width and the buttons move to a row along the bottom, where
 * the microphone has become a send arrow.
 */
@Composable
fun Composer(
    text: String,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val hasText = text.isNotBlank()
    // 0 = capsule, 1 = expanded. One spring drives every position, so it all moves as one.
    val expanded by animateFloatAsState(
        if (text.isNotEmpty()) 1f else 0f,
        MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "expand",
    )
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    val shape = RoundedCornerShape(Corner)
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val popSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()

    Layout(
        modifier = modifier
            .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.16f))
            .clip(shape)
            .background(colors.surfaceContainerHigh),
        contents = listOf(
            {
                NuoIconButton(R.drawable.ic_plus, "Attach", onClick = {}, tint = colors.onSurfaceVariant)
            },
            {
                BasicTextField(
                    value = text,
                    onValueChange = onText,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(colors.onSurface),
                    maxLines = MaxLines,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.testTag("composer"),
                    decorationBox = { field ->
                        Box {
                            if (text.isEmpty()) Text("Ask Nuo", style = textStyle.copy(color = colors.onSurfaceVariant))
                            field()
                        }
                    },
                )
            },
            {
                AnimatedContent(
                    targetState = hasText,
                    transitionSpec = {
                        (fadeIn(fadeSpec) + scaleIn(popSpec, initialScale = 0.6f))
                            .togetherWith(fadeOut(fadeSpec) + scaleOut(popSpec, targetScale = 0.6f))
                    },
                    contentAlignment = Alignment.Center,
                    label = "action",
                ) { send ->
                    if (send) {
                        Box(Modifier.size(ButtonSize), contentAlignment = Alignment.Center) {
                            NuoIconButton(
                                R.drawable.ic_arrow_up, "Send", onSend,
                                tint = colors.onPrimary,
                                modifier = Modifier.size(40.dp).clip(CircleShape).background(colors.primary),
                            )
                        }
                    } else {
                        NuoIconButton(R.drawable.ic_mic, "Voice", onClick = {}, tint = colors.onSurfaceVariant)
                    }
                }
            },
        ),
    ) { (plusM, fieldM, actionM), constraints ->
        val w = constraints.maxWidth
        val inset = ButtonInset.roundToPx()
        val button = ButtonSize.roundToPx()
        val p = expanded

        // The field narrows between the buttons when collapsed and runs edge to edge when expanded.
        val collapsedFieldW = w - 2 * (inset + button)
        val expandedFieldW = w - 2 * TextInsetH.roundToPx()
        val fieldW = lerp(collapsedFieldW, expandedFieldW, p.coerceIn(0f, 1f)).coerceAtLeast(0)
        val field = fieldM.first().measure(Constraints(minWidth = fieldW, maxWidth = fieldW))
        val plus = plusM.first().measure(Constraints.fixed(button, button))
        val action = actionM.first().measure(Constraints.fixed(button, button))

        val collapsedH = Height.roundToPx()
        val top = TextInsetTop.roundToPx()
        val expandedH = top + field.height + button + inset
        val h = lerp(collapsedH.toFloat(), expandedH.toFloat(), p).roundToInt().coerceAtLeast(collapsedH)

        layout(w, h) {
            // Buttons: centred in the capsule, or along the bottom row once expanded.
            val buttonY = h - inset - button
            plus.place(inset, buttonY)
            action.place(w - inset - button, buttonY)
            // Field: between the buttons and vertically centred, or across the top.
            val fieldX = lerp((inset + button).toFloat(), TextInsetH.toPx(), p).roundToInt()
            val fieldY = lerp((collapsedH - field.height) / 2f, top.toFloat(), p.coerceIn(0f, 1f)).roundToInt()
            field.place(fieldX, fieldY)
        }
    }
}
