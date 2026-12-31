package com.alayshoo.nuo

import android.view.View
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The dock keeps its place while the keyboard comes and goes over it, with a note open. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class KeyboardAndDockTest {
    @get:Rule
    val compose = createComposeRule()
    private lateinit var view: View

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    private fun keyboard(px: Int) {
        compose.runOnUiThread {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px))
                .setVisible(WindowInsetsCompat.Type.ime(), px > 0)
                .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        }
        advance(50)
    }

    private fun dock() = compose.onNode(hasContentDescription("Notes") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        .fetchSemanticsNode().let { it.positionInRoot to it.size }

    private fun noteBottom() = compose.onNodeWithTag("note-editor").fetchSemanticsNode().let { it.positionInRoot.y + it.size.height }

    @Test
    fun theDockStaysUnderTheKeyboard() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            view = LocalView.current
            NuoTheme(dark = false) { NuoShell(Session.demo(DemoLedger.ledger), initial = Destination.Notes) }
        }
        advance(1_500)
        compose.onNodeWithText("Wi-Fi at the flat").performClick(); advance(1_500)
        val height = compose.onRoot().fetchSemanticsNode().size.height
        val dock = dock()
        val atRest = noteBottom()
        // Up; then closing, as Android can report it: gone, back for the animation, and down to nothing.
        for (px in listOf(300, 900, 0, 900, 500, 200, 60, 0)) {
            keyboard(px)
            assertEquals("the dock with the keyboard at $px", dock, dock())
            // The note ends at the keyboard, or at the dock once that is higher.
            assertEquals("the note with the keyboard at $px", minOf(atRest, (height - px).toFloat()), noteBottom(), 1f)
        }
    }
}
