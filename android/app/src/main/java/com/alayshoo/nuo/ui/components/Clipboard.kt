package com.alayshoo.nuo.ui.components

import android.content.ClipData
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

// The computer's own are in desktop/src/main/kotlin/shims/Clipboard.kt.

/** Puts text on the phone's clipboard, as ordinary text: the system shows it in its preview. */
@Composable
internal fun rememberCopy(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { text ->
            val clip = ClipData.newPlainText("Nuo", text)
            scope.launch { clipboard.setClipEntry(ClipEntry(clip)) }
        }
    }
}

/** Reads the text on the clipboard, and hands it on if there's any. */
@Composable
internal fun rememberPaste(onText: (String) -> Unit): () -> Unit {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return {
        scope.launch {
            val clip = clipboard.getClipEntry()?.clipData ?: return@launch
            if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(context).toString().takeIf { it.isNotBlank() }?.let(onText)
        }
    }
}
