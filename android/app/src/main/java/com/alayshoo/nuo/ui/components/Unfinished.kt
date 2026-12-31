package com.alayshoo.nuo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What's being written on the pages up now, for when the app is about to be
 * closed under them, as an update does: what can be kept by itself is, through
 * [KeptBeforeClosing], and what can't says so, through [LostIfClosed].
 */
class Unfinished {
    private val keepers = LinkedHashMap<Any, suspend () -> Unit>()
    private val lost = LinkedHashMap<Any, String>()

    /** What would be lost, in a sentence. */
    val why: String? get() = lost.values.firstOrNull()

    /** Whether the page up keeps what's typed on it. */
    val kept: Boolean get() = keepers.isNotEmpty()

    /** False if something couldn't be kept in time. */
    suspend fun keep(): Boolean = withTimeoutOrNull(3_000) { keepers.values.toList().forEach { it() } } != null

    internal fun keeper(key: Any, keep: (suspend () -> Unit)?) { if (keep == null) keepers -= key else keepers[key] = keep }
    internal fun lost(key: Any, why: String?) { if (why == null) lost -= key else lost[key] = why }
}

val LocalUnfinished = staticCompositionLocalOf { Unfinished() }

/** [keep] is run before the app is closed, for as long as this is shown. */
@Composable
fun KeptBeforeClosing(keep: suspend () -> Unit) {
    val unfinished = LocalUnfinished.current
    val latest by rememberUpdatedState(keep)
    DisposableEffect(unfinished) {
        val key = Any()
        unfinished.keeper(key) { latest() }
        onDispose { unfinished.keeper(key, null) }
    }
}

/** Closing the app now would lose something, while [open]: [why] says what. */
@Composable
fun LostIfClosed(open: Boolean, why: String) {
    val unfinished = LocalUnfinished.current
    val key = remember { Any() }
    DisposableEffect(unfinished, open, why) {
        if (open) unfinished.lost(key, why)
        onDispose { unfinished.lost(key, null) }
    }
}
