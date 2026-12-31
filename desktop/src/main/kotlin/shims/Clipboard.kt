package com.alayshoo.nuo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

// Another program may be holding the clipboard, or it may have no text: then nothing happens.

@Composable
internal fun rememberCopy(): (String) -> Unit = remember {
    { text -> runCatching { StringSelection(text).let { Toolkit.getDefaultToolkit().systemClipboard.setContents(it, it) } } }
}

@Composable
internal fun rememberPaste(onText: (String) -> Unit): () -> Unit = {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String }.getOrNull()?.takeIf { it.isNotBlank() }?.let(onText)
}
