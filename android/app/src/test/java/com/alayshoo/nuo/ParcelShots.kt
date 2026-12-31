package com.alayshoo.nuo

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Parcels: on the wall, in their note, and on the link page. Run: ./gradlew :app:testDebugUnitTest --tests '*ParcelShots*' */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ParcelShots {
    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "parcels").apply { mkdirs() }
    private var dark by mutableStateOf(false)
    private val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)

    private fun save(name: String) {
        listOf(false, true).forEach { d ->
            dark = d; advance(1_200)
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            File(outDir, "${if (d) "dark" else "light"}_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        dark = false; advance(1_200)
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun open() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(remember { session }, initial = Destination.Notes) } }
        advance(2_000)
    }

    private fun note(id: Long) = session.notes.notes.first { it.id == id }

    @Test
    fun wallAndNote() {
        open()
        save("1_wall")
        compose.onNodeWithTag("note-12").performClick(); advance(1_500)
        save("2_note")
        compose.onNodeWithTag("linked-parcel").performClick(); advance(1_500)
        save("3_history")
        // Not pinned before it was tracked, it isn't after.
        compose.onNodeWithText("Stop tracking").performClick(); advance(1_500)
        assertNull(note(12).parcel)
        assertFalse(note(12).pinned)
        compose.onNodeWithContentDescription("Pin").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)
        assertFalse(note(12).pinned)
        // Pinned before, it stays.
        compose.onNodeWithTag("note-13").performClick(); advance(1_500)
        compose.onNodeWithTag("linked-parcel").performClick(); advance(1_500)
        compose.onNodeWithText("Stop tracking").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)
        assertTrue(note(13).pinned)
        compose.onNodeWithTag("note-14").performClick(); advance(1_500)
        save("4_note_by_nuo")
    }

    @Test
    fun linkPage() {
        open()
        assertFalse(note(8).pinned)
        compose.onNodeWithTag("note-8").performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Link").performClick(); advance(2_000)
        save("5_link_calendar")
        // The search takes the months' place, ready to type in.
        compose.onNodeWithTag("month-wheel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search calendar").performClick(); advance(1_500)
        compose.onNodeWithTag("month-wheel").assertDoesNotExist()
        compose.onNodeWithTag("link-search").assertIsFocused()
        val ime = org.robolectric.Shadows.shadowOf(
            ApplicationProvider.getApplicationContext<android.content.Context>().getSystemService(android.view.inputmethod.InputMethodManager::class.java),
        )
        assertTrue("the keyboard is up", ime.isSoftInputVisible)
        save("6_link_search")
        compose.onNodeWithTag("link-search").performTextInput("porto"); advance(1_000)
        save("7_link_searched")
        compose.onNodeWithContentDescription("Close search").performClick(); advance(1_500)
        compose.onNodeWithTag("month-wheel").assertIsDisplayed()

        compose.onNodeWithText("Parcel").performClick(); advance(1_500)
        compose.onNodeWithText("Track parcel").assertIsNotEnabled()
        save("8_parcel_empty")
        ApplicationProvider.getApplicationContext<android.content.Context>().getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("", "RR 123 456 785 PT"))
        compose.onNodeWithText("Paste").performClick(); advance(300)
        // Not looked up yet, it can be tracked already.
        compose.onNodeWithText("Track parcel").assertIsDisplayed()
        advance(2_000)
        compose.onNodeWithTag("parcel-preview").assertIsDisplayed()
        save("9_parcel_found")
        compose.onNodeWithText("Track parcel").performClick(); advance(2_000)
        assertEquals("RR123456785PT", note(8).parcel?.number)
        assertTrue(note(8).pinned)
        compose.onNodeWithTag("linked-parcel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Unpin").assertIsDisplayed()
        save("10_tracked")
        compose.onNodeWithContentDescription("Link").performClick(); advance(2_000)
        compose.onNodeWithText("Parcel").performClick(); advance(1_500)
        save("11_parcel_linked")
        compose.onAllNodesWithTag("parcel-preview")[0].assertIsDisplayed()
        // Unpinned by hand while it's tracked, then stopped: it stays unpinned.
        compose.onAllNodesWithContentDescription("Back").onLast().performClick(); advance(1_500)
        compose.onNodeWithContentDescription("Unpin").performClick(); advance(1_000)
        compose.onNodeWithContentDescription("Back").performClick(); advance(1_500)
        assertFalse(note(8).pinned)
        assertEquals(null, note(8).parcel?.wasPinned)
    }
}
