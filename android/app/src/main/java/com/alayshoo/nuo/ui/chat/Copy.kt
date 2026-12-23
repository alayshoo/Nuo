package com.alayshoo.nuo.ui.chat

import android.content.ClipData
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.components.NuoIconButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Puts text on the phone's clipboard, marked private: chats hold health and money, so the system doesn't show it in its preview. */
@Composable
private fun rememberCopy(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { text ->
            val clip = ClipData.newPlainText("Nuo", text)
            // ClipDescription.EXTRA_IS_SENSITIVE, by its value: the constant is newer than the oldest Android the app runs on.
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            scope.launch { clipboard.setClipEntry(ClipEntry(clip)) }
        }
    }
}

/**
 * The person's own message: held, it offers to copy [text]. The message is
 * given whether its menu is open, to show it is the one being held, and the
 * modifier that listens for the hold. Without [text] there is nothing to copy.
 */
@Composable
internal fun Copyable(text: String?, message: @Composable (held: Boolean, hold: Modifier) -> Unit) {
    if (text.isNullOrBlank()) return message(false, Modifier)
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val copy = rememberCopy()
    var menu by remember { mutableStateOf(false) }
    Box {
        message(
            menu,
            // Not a clickable: a tap does nothing, so it shouldn't be announced or ripple as if it did.
            Modifier
                .pointerInput(Unit) {
                    detectTapGestures(onLongPress = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menu = true
                    })
                }
                .semantics(mergeDescendants = true) { onLongClick("Message options") { menu = true; true } },
        )
        // Hung from the message's bottom right corner, where the person's messages line up.
        Box(Modifier.align(Alignment.BottomEnd)) {
            DropdownMenu(
                expanded = menu,
                onDismissRequest = { menu = false },
                shape = RoundedCornerShape(20.dp),
                containerColor = colors.surfaceContainerHigh,
                offset = DpOffset(0.dp, 4.dp),
            ) {
                DropdownMenuItem(
                    text = { Text("Copy", style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_copy), null, tint = colors.onSurfaceVariant) },
                    onClick = {
                        menu = false
                        copy(text)
                        // From Android 13 the system itself says something was copied.
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.testTag("copy-message"),
                )
            }
        }
    }
}

/** Copies an answer, as the Markdown it was written in; a tick takes the icon's place for a moment. */
@Composable
internal fun CopyAnswer(answer: String) {
    val copy = rememberCopy()
    // Counted, so copying again while the tick shows keeps it up for its full time.
    var copies by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copies) {
        if (copies == 0) return@LaunchedEffect
        copied = true
        delay(1_500)
        copied = false
    }
    NuoIconButton(
        if (copied) R.drawable.ic_check else R.drawable.ic_copy,
        if (copied) "Copied" else "Copy answer",
        onClick = { copy(answer); copies++ },
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        iconSize = CopyIcon,
        // The touch target is wider than the icon; this lines the icon itself up with the text above.
        modifier = Modifier.offset(x = -(48.dp - CopyIcon) / 2),
    )
}

private val CopyIcon = 18.dp
