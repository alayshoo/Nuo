package com.alayshoo.nuo.report

import android.app.Application
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.settings.SettingsScreen
import com.alayshoo.nuo.ui.theme.NuoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import java.io.File

/** Reporting an issue: a shake opens the window, and GitHub opens with what it says. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ReportTest {
    @get:Rule
    val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val sensors = shadowOf(app.getSystemService(SensorManager::class.java))
    private val accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    @Before
    fun aPhoneWithAnAccelerometer() = sensors.addSensor(accelerometer)

    private fun shot(name: String, node: androidx.compose.ui.test.SemanticsNodeInteraction) {
        val out = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { node.captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Readings every 20 ms for [ms], back and forth [hz] times a second, up to [peakG]. */
    private fun shake(hz: Double, peakG: Double, ms: Long, reading: (Float, Long) -> Unit) {
        for (t in 0..ms step 20) reading((peakG * 9.81 * Math.sin(2 * Math.PI * hz * t / 1000)).toFloat(), t)
    }

    private fun detects(hz: Double, peakG: Double, ms: Long): Boolean {
        val d = ShakeDetector()
        var found = false
        shake(hz, peakG, ms) { x, t -> if (d.add(x, 0f, 9.81f, t)) found = true }
        return found
    }

    @Test
    fun onlyAHardShakeCounts() {
        assertTrue(detects(hz = 4.0, peakG = 4.0, ms = 1_000))
        assertFalse("walking", detects(hz = 2.0, peakG = 0.8, ms = 10_000))
        assertFalse("a gentle shake", detects(hz = 4.0, peakG = 2.0, ms = 3_000))
        assertFalse("one knock", detects(hz = 4.0, peakG = 5.0, ms = 240))
        // Each swing peaks twice, so this is 3.3 landings a second.
        assertFalse("running", detects(hz = 1.65, peakG = 3.5, ms = 10_000))
        val d = ShakeDetector()
        assertFalse("one long push", (0L..2_000L step 20).any { d.add(40f, 0f, 0f, it) })
    }

    @Test
    fun theAddressCarriesTheReport() {
        val uri = Uri.parse(IssueReports.issueUrl(" Totals & cents + 1% ", "Line one\nLíne #2 ", "Nuo 0.1.7\nScreen: Finance"))
        assertEquals("github.com", uri.host)
        assertEquals("/alayshoo/nuo/issues/new", uri.path)
        assertEquals("Totals & cents + 1%", uri.getQueryParameter("title"))
        assertEquals("Line one\nLíne #2\n\n---\n- Nuo 0.1.7\n- Screen: Finance", uri.getQueryParameter("body"))
    }

    @Test
    fun aShakeOpensTheWindowAndGitHubOpensFilledIn() {
        val reports = IssueReports(app)
        compose.setContent { NuoTheme(dark = false) { Box { ReportHost(reports) { "Finance" } } } }
        fun shakeThePhone() = compose.runOnIdle {
            shake(hz = 4.0, peakG = 4.0, ms = 1_000) { x, t ->
                sensors.sendSensorEventToListeners(
                    SensorEventBuilder.newBuilder().setSensor(accelerometer).setValues(floatArrayOf(x, 0f, 9.81f)).setTimestamp(t * 1_000_000).build(),
                )
            }
        }
        shakeThePhone()
        compose.onNodeWithText("Report an issue").assertExists()
        compose.onNodeWithText("Continue on GitHub").assertIsNotEnabled()
        compose.onNodeWithTag("report-title").performTextInput("The total is wrong")
        compose.onNodeWithTag("report-text").performTextInput("It says 0")
        shot("report_window", compose.onNodeWithTag("report-window"))

        // Closed by mistake, the draft is still there.
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Report an issue").assertDoesNotExist()
        shakeThePhone()
        compose.onNodeWithText("The total is wrong").assertExists()

        compose.onNodeWithText("Continue on GitHub").performClick()
        compose.waitForIdle()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals("The total is wrong", started.data!!.getQueryParameter("title"))
        val body = started.data!!.getQueryParameter("body")!!
        assertTrue(body, body.startsWith("It says 0") && body.endsWith("- Screen: Finance"))
        assertTrue(body, Regex("""- Nuo \d+\.\d+\.\d+ \(build \d+\)\n""").containsMatchIn(body))
        assertFalse(reports.open)

        // It may not have been submitted there: still here, until a new one is started.
        shakeThePhone()
        compose.onNodeWithText("The total is wrong").assertExists()
        shot("report_again", compose.onNodeWithTag("report-window"))
        compose.onNodeWithText("Start a new one").performClick()
        compose.onNodeWithText("The total is wrong").assertDoesNotExist()
        compose.onNodeWithText("Start a new one").assertDoesNotExist()
        compose.onNodeWithText("Close").performClick()

        // Turned off, a shake does nothing.
        compose.runOnIdle { reports.shakeOpens = false }
        shakeThePhone()
        compose.runOnIdle { assertFalse(reports.open) }
        assertNull(shadowOf(app).nextStartedActivity)
        assertFalse(IssueReports(app).shakeOpens)
    }

    @Test
    fun lockingTheAppDropsTheDraft() {
        val reports = IssueReports(app)
        var unlocked by mutableStateOf(false)
        compose.setContent { LaunchedEffect(Unit) { reports.clearOnLock { unlocked } } }
        compose.waitForIdle()
        // Written on the unlock screen, it stays through unlocking.
        reports.title = "Can't unlock"
        reports.start("Connecting or unlocking")
        compose.runOnIdle { unlocked = true }
        compose.runOnIdle { assertEquals("Can't unlock", reports.title); assertTrue(reports.open) }
        compose.runOnIdle { unlocked = false }
        compose.runOnIdle { assertEquals("", reports.title); assertFalse(reports.open) }
    }

    @Test
    fun tooLongForGitHubSaysSo() {
        val reports = IssueReports(app)
        reports.title = "Long"
        reports.text = "é".repeat(800)
        reports.start(null)
        compose.setContent { NuoTheme(dark = false) { ReportWindow(reports) } }
        compose.onNodeWithText("Continue on GitHub").assertIsNotEnabled()
        compose.onNodeWithText("That's too long to hand to GitHub. Shorten it, and add the rest there.").assertExists()
    }

    @Test
    fun settingsOffersItAndTurnsShakingOff() {
        val reports = IssueReports(app)
        val session = Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger)
        compose.setContent { NuoTheme(dark = false) { SettingsScreen(session, onBack = {}, reports = reports) } }
        compose.onNodeWithTag("page").performScrollToNode(hasText("Shake to report"))
        shot("report_settings", compose.onRoot())
        compose.onNodeWithText("Shake to report").performClick()
        compose.runOnIdle { assertFalse(reports.shakeOpens) }
        compose.onNodeWithText("Report an issue").performClick()
        compose.runOnIdle {
            assertTrue(reports.open)
            assertFalse("Screen:" in reports.details)
        }
    }
}
