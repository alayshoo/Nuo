package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Changing the calendar's view without its menu: from the title, and by holding the tab. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ViewPickerTest {
    @get:Rule
    val compose = createComposeRule()
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "around").apply { mkdirs() }

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    /** The whole screen, a menu's own window included. */
    private fun save(name: String) {
        val roots = compose.onAllNodes(isRoot())
        val whole = roots[0].captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, true)
        File(outDir, "$name.png").outputStream().use { whole.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun start(at: Destination, dark: Boolean = false) {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(Session.demo(DemoLedger.ledger), initial = at) } }
        advance(2_000)
    }

    private fun tab(name: String) = compose.onNode(hasContentDescription(name) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
    private fun strip(name: String) = compose.onNodeWithTag("strip-$name")

    /** Only the month view has a row of weekdays alone. */
    private fun assertMonth() = compose.onNodeWithText("Mon").assertIsDisplayed()

    @Test
    fun theTitleOpensTheViews() {
        start(Destination.Calendar)
        save("view_title")
        compose.onNode(hasClickLabel("Change view") and !hasContentDescription("Calendar")).performClick(); advance(800)
        compose.onNodeWithTag("view-Agenda").assertIsSelected()
        compose.onNodeWithTag("view-Month").performClick(); advance(1_500)
        compose.onNodeWithTag("view-Month").assertDoesNotExist()
        assertMonth()
    }

    @Test
    fun holdingTheTabAndSlidingPicksAView() {
        start(Destination.Calendar)
        tab("Calendar").performTouchInput { down(center) }
        advance(1_000)
        strip("Agenda").assertIsSelected()
        save("view_hold")
        slideTo("Week"); advance(500)
        save("view_slide")
        slideTo("Month"); advance(300)
        tab("Calendar").performTouchInput { up() }; advance(1_500)
        strip("Month").assertDoesNotExist()
        assertMonth()
    }

    /** Lifted where it was held, the strip waits for a tap; from another tab, a view opens the calendar on it. */
    @Test
    fun holdingTheTabFromAnotherPage() {
        start(Destination.Notes, dark = true)
        tab("Calendar").performTouchInput { longClick() }; advance(800)
        strip("Month").assertIsDisplayed()
        tab("Notes").assertIsSelected()
        save("view_hold_dark")
        // Anywhere else on the page closes it.
        compose.onRoot().performTouchInput { click(Offset(width / 2f, height / 2f)) }; advance(800)
        strip("Month").assertDoesNotExist()
        tab("Notes").assertIsSelected()
        tab("Calendar").performTouchInput { longClick() }; advance(800)
        strip("Month").performClick(); advance(1_500)
        tab("Calendar").assertIsSelected()
        assertMonth()
    }

    private fun slideTo(name: String) {
        val to = strip(name).fetchSemanticsNode().boundsInRoot.center
        val from = tab("Calendar").fetchSemanticsNode().boundsInRoot.topLeft
        tab("Calendar").performTouchInput { moveTo(to - from) }
    }

    private fun hasClickLabel(label: String) = SemanticsMatcher("a tap that says \"$label\"") {
        it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == label
    }
}
