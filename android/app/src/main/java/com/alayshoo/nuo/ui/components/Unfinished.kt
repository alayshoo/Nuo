package com.alayshoo.nuo.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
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

    /** False if something couldn't be kept in time. */
    suspend fun keep(): Boolean = withTimeoutOrNull(3_000) { keepers.values.toList().forEach { it() } } != null

    /** The pages are gone, and won't come back as they were: the app has locked. */
    internal fun clear() { lost.clear() }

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

/**
 * Closing the app now would lose something, while [open]: [why] says what.
 * With [lasting], a name for it, that still holds once this has left the
 * screen, for a page that comes back as it was: until it's shown again.
 */
@Composable
fun LostIfClosed(open: Boolean, why: String, lasting: String? = null) {
    val unfinished = LocalUnfinished.current
    val key = remember(lasting) { lasting ?: Any() }
    DisposableEffect(unfinished, key, open, why) {
        unfinished.lost(key, why.takeIf { open })
        onDispose { if (lasting == null) unfinished.lost(key, null) }
    }
}

/** A field's [onValue], which marks what's typed there as lost if the app closes, while it's up and not empty. */
@Composable
fun lostIfClosed(value: String, onValue: (String) -> Unit): (String) -> Unit {
    // Kept as long as what was typed is: through a rotation, or a page left and come back to.
    var typed by rememberSaveable { mutableStateOf(false) }
    LostIfClosed(typed && value.isNotEmpty(), "What you're writing isn't saved.")
    return { typed = true; onValue(it) }
}
