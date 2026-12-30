package androidx.activity.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember

/** What Escape closes: on the phone it's the Back gesture. The latest one that's on goes first. */
object BackStack {
    class Entry { var enabled = false; var onBack: () -> Unit = {} }

    private val entries = mutableStateListOf<Entry>()

    /** Whether something is open that Escape would close, such as a form being typed in. */
    val busy: Boolean get() = entries.any { it.enabled }

    /** True if something took it. */
    fun back(): Boolean {
        val top = entries.lastOrNull { it.enabled } ?: return false
        top.onBack()
        return true
    }

    internal fun add(e: Entry) { entries.add(e) }
    internal fun remove(e: Entry) { entries.remove(e) }
}

@Composable
fun BackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val entry = remember { BackStack.Entry() }
    SideEffect { entry.enabled = enabled; entry.onBack = onBack }
    DisposableEffect(entry) {
        BackStack.add(entry)
        onDispose { BackStack.remove(entry) }
    }
}
