package com.alayshoo.nuo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key

/**
 * The keyboard's way to what's on screen. The page in front says what each
 * key does while it's up; the window passes the keys on.
 */
class Shortcuts {
    /** With Ctrl held: these work even while typing. */
    val withControl = mutableMapOf<Pair<Key, Boolean>, () -> Unit>()
    /** With Ctrl held, on the page that's up: before [withControl]. */
    val onPage = mutableMapOf<Pair<Key, Boolean>, () -> Unit>()
    /** A key alone, when nothing is being typed. */
    val alone = mutableMapOf<Key, () -> Unit>()
    /**
     * Keeps the note being written, before the app locks, closes or loses the
     * front, then does what it's given. If the note can't be kept it doesn't:
     * the page says why, with the words still on it.
     */
    var keep: (then: (() -> Unit)?) -> Unit = Nothing

    fun nothingOpen() { keep = Nothing }

    /** An event is being filled in, which only its form can save. */
    var filling = false
    /** Something is being typed beside the page, in a chat: a key alone is a letter there. */
    var typing = false
    /** Why something asked for didn't happen, said for a moment. */
    var notice: String? by mutableStateOf(null)
    private var held = 0L

    /** Whether the page can be left: not while an event is being filled in, and it's said why. */
    fun free(): Boolean {
        if (filling) notice = "Save or close the event first."
        return !filling
    }

    /** Before closing or locking on request: what isn't kept holds it back, once. Asked again within a minute, it goes without. */
    fun leaving(then: () -> Unit) {
        val at = System.currentTimeMillis()
        if (at - held < 60_000) { keep(null); then(); return }
        held = at
        if (filling) { notice = "The event isn't saved. Do that again to go without it."; return }
        keep { held = 0; then() }
    }

    private companion object {
        val Nothing: ((() -> Unit)?) -> Unit = { it?.invoke() }
    }

    fun control(e: KeyEvent): Boolean {
        if (!e.isCtrlPressed || e.isAltPressed || e.isMetaPressed) return false
        val at = e.key to e.isShiftPressed
        val act = onPage[at] ?: withControl[at] ?: return false
        act()
        return true
    }

    fun plain(e: KeyEvent): Boolean {
        if (typing || e.isCtrlPressed || e.isAltPressed || e.isMetaPressed || e.isShiftPressed) return false
        val act = alone[e.key] ?: return false
        act()
        return true
    }
}
