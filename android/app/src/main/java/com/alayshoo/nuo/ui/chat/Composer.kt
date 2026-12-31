package com.alayshoo.nuo.ui.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import com.alayshoo.nuo.server.Attachment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.components.NuoMenu
import kotlinx.coroutines.delay
import kotlin.math.abs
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

/** With files waiting: space above them, and between them and the text. */
private val FilesTop = 12.dp
private val FilesGap = 10.dp

/** The most lines shown at once; longer text scrolls inside the box. */
private const val MaxLines = 6

/**
 * The typing box. Empty, it is a capsule: attach on the left, the field, and
 * the microphone on the right. Once there is text or a file it grows upwards:
 * files along the top, the text across the whole width, and the buttons in a
 * row along the bottom, where the microphone has become a send arrow.
 *
 * While [voice] is recording it stays a capsule: a cross on the left throws
 * the recording away, the waveform moves with the voice in the middle, and
 * the send arrow on the right sends it to be written out.
 *
 * While Nuo answers, a stop button comes in at the right end, pushing the
 * microphone to its left. With something typed, or under a recording, it is
 * the send arrow instead, for a message that goes in next.
 */
@Composable
fun Composer(
    text: String,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    /** Files waiting to go with the message, shown along the top of the box. */
    files: List<Attachment> = emptyList(),
    onRemove: (Attachment) -> Unit = {},
    /** A photo waiting in the box was tapped. */
    onView: (Attachment) -> Unit = {},
    /** Opens the picker for photos, or for any file. */
    onPickPhotos: () -> Unit = {},
    onPickFiles: () -> Unit = {},
    /** The microphone; recording while [VoiceInput.recording]. */
    voice: VoiceInput? = null,
    onMic: () -> Unit = {},
    onCancelVoice: () -> Unit = {},
    onSendVoice: () -> Unit = {},
    /** Goes up when a message comes back to be edited: the cursor goes to the box. */
    returned: Int = 0,
    /** Stops Nuo, while it is answering here; null when there is nothing to stop. */
    onStop: (() -> Unit)? = null,
    /** Nuo was told to stop, and is finishing the step it's on. */
    stopping: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val hasText = text.isNotBlank() || files.isNotEmpty()
    val recording = voice?.recording == true
    var menu by remember { mutableStateOf(false) }
    // 0 = capsule, 1 = expanded. One spring drives every position, so it all moves as one.
    val expanded by animateFloatAsState(
        if (!recording && (text.isNotEmpty() || files.isNotEmpty())) 1f else 0f,
        MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "expand",
    )
    // How far the microphone has moved over for the stop button: 0 = at the end, 1 = beside it.
    val asideTo = if (onStop != null) 1f else 0f
    val aside by animateFloatAsState(asideTo, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "aside")
    // The room they take from the field. A recording's waveform has the microphone's.
    val beside by animateFloatAsState(if (onStop != null && !recording) 1f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "beside")
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    val shape = RoundedCornerShape(Corner)
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val popSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // Text put in the box rather than typed (a command picked, a message back to be edited) leaves the cursor after it.
    var typed by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = if (typed.text == text) typed else TextFieldValue(text, TextRange(text.length))
    androidx.compose.runtime.SideEffect { if (typed.text != text) typed = value }
    val returnedBefore = remember { intArrayOf(returned) }
    LaunchedEffect(returned) {
        if (returned == returnedBefore[0]) return@LaunchedEffect
        returnedBefore[0] = returned
        // Not under a recording, which has the field's place.
        if (!recording) { focus.requestFocus(); keyboard?.show() }
    }

    Layout(
        modifier = modifier
            .shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = 0.10f), spotColor = Color.Black.copy(alpha = 0.16f))
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            // The whole box is the field, not just its line of text: a tap anywhere in it starts typing.
            .pointerInput(recording) {
                if (!recording) detectTapGestures { focus.requestFocus(); keyboard?.show() }
            },
        contents = listOf(
            {
                Box {
                    AnimatedContent(
                        targetState = recording,
                        transitionSpec = {
                            (fadeIn(fadeSpec) + scaleIn(popSpec, initialScale = 0.6f))
                                .togetherWith(fadeOut(fadeSpec) + scaleOut(popSpec, targetScale = 0.6f))
                        },
                        contentAlignment = Alignment.Center,
                        label = "lead",
                    ) { rec ->
                        if (rec) NuoIconButton(R.drawable.ic_close, "Cancel recording", onClick = onCancelVoice, tint = colors.onSurfaceVariant, modifier = Modifier.testTag("voice-cancel"))
                        else NuoIconButton(R.drawable.ic_plus, "Attach", onClick = { menu = true }, tint = colors.onSurfaceVariant, modifier = Modifier.testTag("attach"))
                    }
                    AttachMenu(
                        open = menu,
                        onDismiss = { menu = false },
                        onPhotos = { menu = false; onPickPhotos() },
                        onFiles = { menu = false; onPickFiles() },
                    )
                }
            },
            {
                if (recording && voice != null) Recording(voice, Modifier.height(Height - 16.dp)) else BasicTextField(
                    value = value,
                    onValueChange = {
                        // Told of what is written, not of the cursor moving.
                        val changed = it.text != typed.text || it.text != text
                        typed = it
                        if (changed) onText(it.text)
                    },
                    textStyle = textStyle,
                    cursorBrush = SolidColor(colors.onSurface),
                    maxLines = MaxLines,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.focusRequester(focus).testTag("composer"),
                    decorationBox = { field ->
                        Box {
                            if (text.isEmpty()) Text("Ask Nuo", style = textStyle.copy(color = colors.onSurfaceVariant))
                            field()
                        }
                    },
                )
            },
            {
                // Gone once there is something to send; it can't be tapped while it slides, when a tap was meant for the stop button.
                AnimatedVisibility(
                    !recording && !hasText,
                    enter = fadeIn(fadeSpec) + scaleIn(popSpec, initialScale = 0.6f),
                    exit = fadeOut(fadeSpec) + scaleOut(popSpec, targetScale = 0.6f),
                ) {
                    NuoIconButton(R.drawable.ic_mic, "Dictate", onClick = { if (abs(aside - asideTo) < 0.05f) onMic() }, tint = colors.onSurfaceVariant, modifier = Modifier.testTag("mic"))
                }
            },
            {
                RoundAction(
                    when {
                        recording || hasText -> Round.Send
                        onStop != null -> Round.Stop
                        else -> null
                    },
                    sendLabel = if (recording) "Send recording" else "Send",
                    stopping = stopping,
                    onSend = { if (recording) onSendVoice() else onSend() },
                    onStop = { onStop?.invoke() },
                )
            },
            {
                if (files.isNotEmpty()) WaitingFiles(files, onRemove, onView)
            },
        ),
    ) { (plusM, fieldM, micM, actionM, filesM), constraints ->
        val w = constraints.maxWidth
        val inset = ButtonInset.roundToPx()
        val button = ButtonSize.roundToPx()
        val p = expanded

        // The field narrows between the buttons when collapsed and runs edge to edge when expanded.
        val micW = (button * beside.coerceIn(0f, 1f)).roundToInt()
        val collapsedFieldW = w - 2 * (inset + button) - micW
        val expandedFieldW = w - 2 * TextInsetH.roundToPx()
        val fieldW = lerp(collapsedFieldW, expandedFieldW, p.coerceIn(0f, 1f)).coerceAtLeast(0)
        val field = fieldM.first().measure(Constraints(minWidth = fieldW, maxWidth = fieldW))
        val plus = plusM.first().measure(Constraints.fixed(button, button))
        val action = actionM.firstOrNull()?.measure(Constraints(maxWidth = button, maxHeight = button))
        val mic = micM.firstOrNull()?.measure(Constraints(maxWidth = button, maxHeight = button))

        // Files run the full width of the box, above the text.
        val strip = filesM.firstOrNull()?.measure(Constraints(maxWidth = w))
        val stripH = strip?.height?.takeIf { it > 0 }?.plus(FilesGap.roundToPx()) ?: 0

        val collapsedH = Height.roundToPx()
        val top = if (stripH > 0) FilesTop.roundToPx() else TextInsetTop.roundToPx()
        val expandedH = top + stripH + field.height + button + inset
        val h = lerp(collapsedH.toFloat(), expandedH.toFloat(), p).roundToInt().coerceAtLeast(collapsedH)

        layout(w, h) {
            // Buttons: centred in the capsule, or along the bottom row once expanded.
            val buttonY = h - inset - button
            plus.place(inset, buttonY)
            mic?.place(w - inset - button - (button * aside).roundToInt(), buttonY)
            action?.place(w - inset - button, buttonY)
            // Field: between the buttons and vertically centred, or across the top.
            val fieldX = lerp((inset + button).toFloat(), TextInsetH.toPx(), p).roundToInt()
            val fieldY = lerp((collapsedH - field.height) / 2f, (top + stripH).toFloat(), p.coerceIn(0f, 1f)).roundToInt()
            field.place(fieldX, fieldY)
            strip?.place(0, top)
        }
    }
}

private enum class Round { Send, Stop }

private const val StopSettlesMs = 400L

/**
 * The round button at the right end of the box, when [kind] says there is
 * one. Between the send arrow and the stop button it stays the same circle:
 * its colour turns and one icon gives way to the other.
 */
@Composable
private fun RoundAction(kind: Round?, sendLabel: String, stopping: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    // What it last was, to leave as.
    val last = remember { arrayOf(kind) }
    if (kind != null) last[0] = kind
    // Just turned into the stop button, it takes no tap for a moment: a second one on the arrow would stop Nuo.
    val settled = remember { booleanArrayOf(false) }
    LaunchedEffect(kind) {
        settled[0] = false
        delay(StopSettlesMs)
        settled[0] = true
    }
    AnimatedVisibility(
        kind != null,
        enter = fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.6f),
        exit = fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f),
    ) {
        val shown = last[0] ?: return@AnimatedVisibility
        val send = shown == Round.Send
        val fill by animateColorAsState(if (send) colors.primary else colors.secondaryContainer, motion.defaultEffectsSpec(), label = "fill")
        val interaction = remember { MutableInteractionSource() }
        val pressed by interaction.collectIsPressedAsState()
        val press by animateFloatAsState(if (pressed) 0.9f else 1f, motion.fastSpatialSpec(), label = "press")
        Box(
            Modifier
                .size(ButtonSize)
                .graphicsLayer { scaleX = press; scaleY = press }
                // On its way out, a tap does nothing.
                .clickable(interaction, indication = null, enabled = kind != null, role = Role.Button) {
                    if (send) onSend() else if (!stopping && settled[0]) onStop()
                }
                .semantics { contentDescription = if (send) sendLabel else if (stopping) "Stopping" else "Stop Nuo" }
                .testTag(if (send) "send" else "stop"),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(40.dp).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
                AnimatedContent(
                    shown,
                    transitionSpec = {
                        (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.4f))
                            .togetherWith(fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.4f))
                    },
                    contentAlignment = Alignment.Center,
                    label = "round",
                ) { k ->
                    if (k == Round.Send) Icon(painterResource(R.drawable.ic_arrow_up), null, tint = colors.onPrimary)
                    else Icon(painterResource(R.drawable.ic_stop), null, tint = colors.onSecondaryContainer.copy(alpha = if (stopping) 0.4f else 1f))
                }
            }
        }
    }
}

/**
 * What the typing box shows while listening: a pulsing dot and the time on
 * the left, and the voice as bars, newest on the right, moving left as it
 * goes on. Before there is any sound, a row of dots waits where bars will be.
 */
@Composable
private fun Recording(voice: VoiceInput, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val pulse = rememberInfiniteTransition(label = "pulse")
    val dot by pulse.animateFloat(1f, 0.35f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dot")
    Row(modifier.fillMaxWidth().testTag("recording"), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).graphicsLayer { alpha = dot }.clip(CircleShape).background(colors.error))
        Spacer(Modifier.width(8.dp))
        Text(
            clock(voice.elapsedMs),
            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurface,
        )
        Spacer(Modifier.width(12.dp))
        // As far from the send arrow as from the time.
        Waveform(voice.levels, Modifier.weight(1f).fillMaxHeight().padding(end = 12.dp))
    }
}

/** "0:07", "1:42". */
private fun clock(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

/**
 * Loudness as rounded bars, the newest on the right. Each new bar grows from
 * nothing as it arrives, so the shape moves with the voice instead of
 * jumping a step at a time; the oldest fade towards the left edge.
 */
@Composable
internal fun Waveform(levels: List<Float>, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    // Eases the newest bar in between samples.
    val grow = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(levels.size, levels.lastOrNull()) {
        grow.snapTo(0f)
        grow.animateTo(1f, tween(90))
    }
    Canvas(modifier) {
        val bar = 3.dp.toPx()
        val gap = 3.dp.toPx()
        val step = bar + gap
        val count = (size.width / step).toInt().coerceAtLeast(1)
        val shown = levels.takeLast(count)
        val minH = bar
        val mid = size.height / 2
        for (i in 0 until count) {
            // Right-aligned: slot count - 1 is the newest.
            val fromEnd = count - 1 - i
            val x = size.width - (fromEnd + 1) * step + gap
            val level = shown.getOrNull(shown.size - 1 - fromEnd)
            if (level == null) {
                drawCircle(quiet, radius = bar / 2, center = Offset(x + bar / 2, mid))
                continue
            }
            val scale = if (fromEnd == 0) grow.value else 1f
            val h = (minH + (size.height - minH) * level * scale).coerceAtLeast(minH)
            // Older bars fade a little towards the left, so the eye stays on what is being said now.
            val age = fromEnd.toFloat() / count
            drawRoundRect(
                color.copy(alpha = 1f - 0.55f * age),
                topLeft = Offset(x, mid - h / 2),
                size = Size(bar, h),
                cornerRadius = CornerRadius(bar / 2),
            )
        }
    }
}

/** What the plus offers: a photo from the gallery, or any file (a PDF, a CSV). */
@Composable
private fun AttachMenu(open: Boolean, onDismiss: () -> Unit, onPhotos: () -> Unit, onFiles: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    NuoMenu(open, onDismiss, gap = 8.dp) {
        DropdownMenuItem(
            text = { Text("Photos", style = MaterialTheme.typography.bodyLarge) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_image), null, tint = colors.onSurfaceVariant) },
            onClick = onPhotos,
            modifier = Modifier.testTag("attach-photos"),
        )
        DropdownMenuItem(
            text = { Text("Files", style = MaterialTheme.typography.bodyLarge) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_file), null, tint = colors.onSurfaceVariant) },
            onClick = onFiles,
            modifier = Modifier.testTag("attach-files"),
        )
    }
}
