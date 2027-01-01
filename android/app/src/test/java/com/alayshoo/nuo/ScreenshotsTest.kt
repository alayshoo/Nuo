package com.alayshoo.nuo

import android.app.Application
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.settings.SettingsScreen
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Screenshots are blocked until Settings allows them, and the choice is kept. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ScreenshotsTest {
    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun secure(window: android.view.Window) = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun theWindowFollowsTheSetting() {
        val screenshots = Screenshots(app)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        screenshots.applyTo(activity)
        assertTrue("blocked at first", secure(activity.window))
        screenshots.allowed = true
        screenshots.applyTo(activity)
        assertFalse(secure(activity.window))
        screenshots.allowed = false
        screenshots.applyTo(activity)
        assertTrue(secure(activity.window))
    }

    /** Keeps what it was told about the recents list, which Robolectric doesn't. */
    class Recents : android.app.Activity() {
        var shown: Boolean? = null
        override fun setRecentsScreenshotEnabled(enabled: Boolean) { shown = enabled }
    }

    @Test
    fun theRecentsListStaysBlankEitherWay() {
        val screenshots = Screenshots(app)
        for (allowed in listOf(false, true)) {
            val activity = Robolectric.buildActivity(Recents::class.java).create().get()
            screenshots.allowed = allowed
            screenshots.applyTo(activity)
            assertEquals(false, activity.shown)
        }
    }

    /** The app itself: blocked from the start, and changed at once, without being opened again. */
    @Test
    fun theAppFollowsTheSettingWhileOpen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue("blocked at first", secure(activity.window))
        val model = androidx.lifecycle.ViewModelProvider(activity)[SessionModel::class.java]
        model.screenshots.allowed = true
        compose.waitUntil(5_000) { !secure(activity.window) }
        model.screenshots.allowed = false
        compose.waitUntil(5_000) { secure(activity.window) }
    }

    @Test
    fun settingsTurnsItOnAndKeepsIt() {
        val screenshots = Screenshots(app)
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        compose.setContent { NuoTheme(dark = false) { SettingsScreen(session, onBack = {}, screenshots = screenshots) } }
        compose.onNodeWithTag("page").performScrollToNode(hasText("Allow screenshots"))
        compose.onNodeWithText("Allow screenshots").performClick()
        compose.runOnIdle { assertEquals(true, screenshots.allowed) }
        val out = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
        File(out, "screenshots_setting.png").outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("kept for the next start", Screenshots(app).allowed)
    }
}
