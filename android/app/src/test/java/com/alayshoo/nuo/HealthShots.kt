package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.health.DemoHealth
import com.alayshoo.nuo.health.DemoHealthSource
import com.alayshoo.nuo.health.HealthAvailability
import com.alayshoo.nuo.ui.health.DefaultHealthWidgets
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Health tab on the demo year. Run: ./gradlew :app:testDebugUnitTest --tests '*HealthShots*' */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class HealthShots {
    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "health").apply { mkdirs() }

    private fun save(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
    }

    /** Waits out work off the main thread (a read of Health Connect, say) until [text] shows. */
    private fun waitFor(text: String) {
        repeat(500) {
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            Thread.sleep(20)
            advance(16)
        }
        error("\"$text\" never showed")
    }

    /** Waits out the read of Health Connect, off the main thread, until the page with [tag] is up. */
    private fun waitForTag(tag: String) {
        repeat(500) {
            if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
            Thread.sleep(20)
            advance(16)
        }
        error("\"$tag\" never showed")
    }

    /** Waits out the sync's work off the main thread (rows and their fingerprints) until it says where it stands. */
    private fun settle() {
        repeat(500) {
            val busy = compose.onAllNodesWithText("Comparing with the server…").fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText("Backing up…").fetchSemanticsNodes().isNotEmpty()
            if (!busy) return
            Thread.sleep(20)
            advance(16)
        }
        error("The sync never settled")
    }

    private fun session() = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)

    private fun scroll(up: Boolean) = compose.onNodeWithTag("health").performTouchInput {
        if (up) swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 600) else swipeDown(startY = top + 80f, endY = bottom, durationMillis = 300)
    }

    @Test
    fun health() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(remember { session() }, initial = Destination.Health, healthSource = remember { DemoHealthSource(DemoHealth.data(cycle = true)) })
            }
        }
        waitForTag("health")
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(3_000)
            save("${theme}_1_top")
            scroll(true); advance(2_000)
            save("${theme}_2_mid")
            scroll(true); advance(2_000)
            save("${theme}_3_end")
            scroll(false); scroll(false); scroll(false); advance(3_000)
        }
        dark = false
        advance(2_000)
        compose.onNodeWithText("1Y").performClick()
        advance(1_500)
        save("light_4_year")
        compose.onNodeWithText("1W").performClick()
        advance(1_500)
        save("light_5_week")
        compose.onNodeWithText("1M").performClick()
        advance(1_000)
        compose.onNodeWithTag("widget-h-night").performClick()
        advance(2_000)
        save("light_6_sleep_detail")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        compose.onNodeWithTag("widget-h-heart").performClick()
        advance(2_000)
        save("light_7_heart_detail")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        compose.onNodeWithTag("widget-h-steps").performClick()
        advance(2_000)
        save("light_8_steps_detail")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("light_9_menu")
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("Health").performTouchInput { longClick() }
        advance(2_000)
        save("light_10_arrange")
        // Zoomed out, the margins scroll the page; the widgets wiggle forever, so the clock stays manual.
        repeat(4) { compose.onNodeWithTag("health").performTouchInput { swipe(Offset(left + 12f, bottom * 0.9f), Offset(left + 12f, top + 80f), 400) } }
        advance(3_000)
        save("light_10b_arrange_end")
        compose.onNodeWithText("Add widget").performClick()
        advance(1_500)
        save("light_11_picker")
    }

    @Test
    fun statuses() {
        var source by mutableStateOf(DemoHealthSource(allowed = false))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = false) {
                androidx.compose.runtime.key(source) { NuoShell(remember { session() }, initial = Destination.Health, healthSource = source) }
            }
        }
        advance(3_000)
        save("status_allow")
        source = DemoHealthSource(state = HealthAvailability.Missing)
        advance(3_000)
        save("status_missing")
        source = DemoHealthSource(stuck = true)
        advance(3_000)
        save("status_reading")
    }

    /** The sync page, with a server that has most of the year but not the last weeks, nor the nights. */
    @Test
    fun sync() {
        val data = DemoHealth.data(cycle = true)
        val server = com.alayshoo.nuo.health.MemoryHealthBackup()
        val cut = data.today.minusDays(20)
        kotlinx.coroutines.runBlocking {
            server.upload(
                com.alayshoo.nuo.health.HealthBackup.rows(data).filter { r ->
                    r.kind != com.alayshoo.nuo.health.HealthBackup.Nights && (r.kind.length % 2 == 0 || r.date.isBefore(cut))
                },
            )
        }
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(
                    remember { session() }, initial = Destination.Health,
                    healthSource = remember { DemoHealthSource(data) },
                    healthBackup = server, autoBackup = false,
                )
            }
        }
        advance(3_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        // The menu's sync line comes once the read is in, which happens off the main thread.
        waitFor("Sync")
        advance(1_500)
        save("sync_0_menu")
        compose.onNodeWithText("Sync").performClick()
        advance(3_000)
        settle()
        advance(1_500)
        save("sync_1_light")
        dark = true
        advance(1_500)
        save("sync_1_dark")
        dark = false
        compose.onNodeWithTag("health-sync").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 600) }
        advance(2_000)
        save("sync_2_list")
        compose.onNodeWithTag("health-sync").performTouchInput { swipeDown(startY = top + 80f, endY = bottom, durationMillis = 300) }
        advance(1_500)
        compose.onNodeWithTag("health-sync-send").performClick()
        advance(500)
        settle()
        advance(3_000)
        save("sync_3_done")
    }
}
