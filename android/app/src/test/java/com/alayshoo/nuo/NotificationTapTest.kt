package com.alayshoo.nuo

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A tapped notification shows the conversation it came from, whatever was open. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class NotificationTapTest {
    @get:Rule
    val compose = createComposeRule()

    private var tapped by mutableStateOf<Long?>(null)

    private fun advance(ms: Long) = repeat((ms / 50).toInt()) {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(50)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
    }

    @Test
    fun nuosSideMakesWayForTheConversation() {
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, chats = DemoChats())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme { NuoShell(session, initial = Destination.Nuo, openConversation = tapped, onConversationShown = { tapped = null }) }
        }
        advance(2_000)
        compose.onNodeWithContentDescription("Nuo's side").performClick()
        advance(2_000)
        compose.onNodeWithTag("nuo-panel").assertExists()
        tapped = 1
        advance(2_000)
        assertNull(tapped)
        assertEquals(1L, session.chats.openId)
        compose.onNodeWithTag("nuo-panel").assertDoesNotExist()
    }
}
