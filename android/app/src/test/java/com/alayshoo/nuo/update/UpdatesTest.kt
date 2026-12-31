package com.alayshoo.nuo.update

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.server.LocalSession
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.components.LocalUnfinished
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.components.Unfinished
import com.alayshoo.nuo.ui.finance.HoldingForm
import com.alayshoo.nuo.ui.settings.UpdateCard
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.update.Updates.Stage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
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

/** When Nuo looks for an update, offers it, and installs it. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class UpdatesTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val github = FakeGitHub()
    private val apk = ByteArray(5_400_000) { it.toByte() }
    private val job = Job()
    private var clock = 1_000_000_000_000L
    private val installer get() = app.packageManager.packageInstaller

    @Before fun aPhoneWithNuo040() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).apply { versionName = "0.4.0"; longVersionCode = 843 }
    }

    @After fun end() { runBlocking { job.cancelAndJoin() }; github.close() }

    private fun updates() = Updates(app, github.releases, CoroutineScope(job + Dispatchers.Unconfined)) { clock }

    /** Lets what was started finish. */
    private fun settle() = runBlocking { job.children.forEach { it.join() } }

    @Test fun openedItOffersAHigherVersionAndTakesItOnlyWhenTapped() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
        assertEquals(850, u.offer?.build)
        assertEquals("nothing is downloaded", null, File(app.filesDir, "updates").listFiles()?.firstOrNull())
        assertEquals("or installed", 0, installer.mySessions.size)
        u.update(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        assertEquals(850, u.offer?.build)
        assertEquals(1, installer.mySessions.size)
        // Tapped again meanwhile, it isn't started again.
        val session = installer.mySessions.single().sessionId
        u.update(); settle()
        assertEquals(session, installer.mySessions.single().sessionId)
    }

    @Test fun theSameVersionBuiltAgainIsOnlyOfferedByHand() {
        github.publish("0.4.0", 844, apk)
        val u = updates()
        u.opened(); settle()
        assertEquals(Stage.Idle, u.stage)
        u.next(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
        assertNull("in Settings, not in the banner", u.offer)
        clock += 2 * Updates.CheckEvery
        u.opened(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
        assertNull(u.offer)
        // A higher version of an older build is never one: Android wouldn't take it.
        github.publish("0.9.0", 800, apk)
        val v = updates()
        v.next(); settle()
        assertEquals(Stage.UpToDate, v.stage)
    }

    @Test fun openedAgainWithinTheHourItDoesntLookUnlessStartedAnew() {
        github.publish("0.4.0", 843, apk)
        val u = updates()
        u.opened(); settle()
        github.publish("0.5.0", 850, apk)
        clock += 59 * 60_000
        u.opened(); settle()
        assertNull(u.offer)
        updates().run { opened(); settle(); assertEquals(850, offer?.build) }
        clock += 2 * 60_000
        u.opened(); settle()
        assertEquals(850, u.offer?.build)
    }

    @Test fun putOffItComesBackInADayOrWithANewerOne() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle(); u.later()
        assertNull(u.offer)
        assertTrue("Settings still has it: ${u.stage}", u.stage is Stage.Found)
        // Kept when Nuo is started anew.
        clock += 23 * 60 * 60_000L
        val v = updates()
        v.opened(); settle()
        assertNull(v.offer)
        clock += 2 * 60 * 60_000L
        v.opened(); settle()
        assertEquals(850, v.offer?.build)
        v.later()
        github.publish("0.6.0", 860, apk)
        clock += 2 * Updates.CheckEvery
        v.opened(); settle()
        assertEquals(860, v.offer?.build)
    }

    @Test fun aDownloadThatFailsCanBeTriedAgain() {
        github.publish("0.5.0", 850, apk, served = ByteArray(10))
        val u = updates()
        u.opened(); settle(); u.update(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Failed)
        assertEquals("still offered", 850, u.offer?.build)
        assertEquals(0, installer.mySessions.size)
        github.publish("0.5.0", 850, apk)
        u.update(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Installing)
    }

    @Test fun oneBuiltByHandDoesntUpdate() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).longVersionCode = 1
        github.publish("0.5.0", 850, apk)
        updates().run { opened(); settle(); assertEquals(Stage.Idle, stage) }
    }

    @Test fun updatedFromAVersionThatDidItByItselfItStopsThat() {
        val jobs = app.getSystemService(JobScheduler::class.java)
        for (id in listOf(7_301, 7_302)) jobs.schedule(JobInfo.Builder(id, ComponentName(app, "com.alayshoo.nuo.update.UpdateJob")).setMinimumLatency(1).build())
        updates().updated()
        assertEquals(0, jobs.allPendingJobs.size)
    }

    @Test fun androidsQuestionComesUpInFrontAndElseInANotification() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle(); u.update(); settle()
        // An answer about an earlier one changes nothing.
        u.answered(PackageInstaller.STATUS_FAILURE_ABORTED, null, null, of = -1)
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        // Left while it downloaded.
        u.answered(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent("confirm"))
        assertTrue("${u.stage}", u.stage is Stage.Ready)
        assertEquals(1, shadowOf(app.getSystemService(NotificationManager::class.java)).size())
        assertEquals("still offered", 850, u.offer?.build)
        u.inFront = true
        u.update(); settle()
        u.answered(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent("confirm"))
        assertEquals("confirm", shadowOf(app).nextStartedActivity.action)
        // Said yes to, and then it doesn't work.
        u.answered(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "another key", null)
        assertTrue("${u.stage}", u.stage is Stage.Failed)
        assertEquals("still offered", 850, u.offer?.build)
    }

    private fun shot(name: String) {
        val out = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun whatSettingsShows() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        compose.setContent { NuoTheme { Box(Modifier.padding(16.dp)) { UpdateCard(u) } } }
        compose.onNodeWithText("Nuo 0.4.0 (build 843)").assertExists()
        shot("update-idle")
        compose.runOnIdle { u.next() }; settle()
        compose.onNodeWithText("Tap to download and install it (5 MB)").assertExists()
        shot("update-found")
    }

    @Test fun theBannerOverThePages() {
        github.publish("0.5.0", 850, apk, served = ByteArray(10))
        val u = updates()
        compose.setContent { NuoTheme(dark = false) { NuoShell(Session.demo(DemoLedger.ledger), initial = Destination.Notes, updates = u) } }
        compose.onNodeWithTag("update-banner").assertDoesNotExist()
        compose.runOnIdle { u.opened() }; settle()
        compose.onNodeWithText("Nuo 0.5.0 is out").assertExists()
        shot("update-banner")
        compose.onNodeWithText("Update").performClick(); settle()
        compose.onNodeWithText("Try again").assertExists()
        shot("update-banner-failed")
        github.publish("0.5.0", 850, apk)
        compose.onNodeWithText("Try again").performClick(); settle()
        compose.onNodeWithText("Installing. Nuo closes while it does.").assertExists()
        shot("update-banner-installing")
        compose.runOnIdle { u.answered(PackageInstaller.STATUS_FAILURE_ABORTED, null, null) }
        compose.onNodeWithText("Install").assertExists()
        compose.onNodeWithContentDescription("Later").performClick()
        compose.onNodeWithTag("update-banner").assertDoesNotExist()
    }

    @Test fun aNoteBeingWrittenIsKeptBeforeNuoCloses() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        val session = Session.demo(DemoLedger.ledger)
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Notes, updates = u) } }
        compose.runOnIdle { u.opened() }; settle()
        compose.onNodeWithContentDescription("New note").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("note-title")), useUnmergedTree = true).performTextInput("Written just now")
        compose.onNodeWithText("Update").performClick()
        // Kept with the page still open: nothing else has saved it.
        compose.waitUntil(10_000) { session.notes.notes.any { it.title == "Written just now" } }
        compose.waitUntil(10_000) { u.stage is Stage.Installing }
        shot("update-banner-note")
    }

    @Test fun anEventBeingFilledInHoldsItBackOnce() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        compose.setContent { NuoTheme(dark = false) { NuoShell(Session.demo(DemoLedger.ledger), initial = Destination.Calendar, updates = u) } }
        compose.runOnIdle { u.opened() }; settle()
        compose.onNodeWithContentDescription("New event").performClick()
        // It's still open on coming back from another tab.
        compose.onNodeWithContentDescription("Notes").performClick()
        compose.onNodeWithText("Update").performClick()
        compose.waitUntil(10_000) { (u.stage as? Stage.Ready)?.held != null }
        assertEquals("nothing is left half installed", 0, installer.mySessions.size)
        compose.onNodeWithText("The event isn't saved. Install anyway?").assertExists()
        shot("update-banner-held")
        compose.onNodeWithText("Install").performClick()
        compose.waitUntil(10_000) { u.stage is Stage.Installing }
    }

    @Test fun aMessageNotSentHoldsItBack() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        val session = Session.demo(DemoLedger.ledger)
        // Nuo's face never rests: the clock is moved by hand.
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(session, initial = Destination.Nuo, updates = u) } }
        compose.mainClock.advanceTimeBy(500)
        u.opened(); settle()
        session.chats.draft = "Half a thought"
        u.update(); settle()
        assertEquals("A message in the chat isn't sent.", (u.stage as? Stage.Ready)?.held)
        session.chats.draft = ""
        assertFalse(session.chats.unsent)
        // On its way, and not yet with the server.
        session.chats.send("Half a thought")
        assertTrue(session.chats.unsent)
    }

    @Test fun sayingYesToLosingOneThingIsntYesToAnother() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        var lost: String? = "A message."
        u.beforeClosing = { lost }
        u.opened(); settle(); u.update(); settle()
        assertEquals("A message.", (u.stage as? Stage.Ready)?.held)
        lost = "An event."
        u.update(); settle()
        assertEquals("An event.", (u.stage as? Stage.Ready)?.held)
        u.update(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        assertEquals(1, installer.mySessions.size)
    }

    @Test fun somethingTypedInAFormHoldsItBackAndAnEmptyFieldDoesnt() {
        github.publish("0.5.0", 850, apk)
        val unfinished = Unfinished()
        var text by mutableStateOf("As it was")
        var up by mutableStateOf(true)
        compose.setContent {
            NuoTheme { CompositionLocalProvider(LocalUnfinished provides unfinished) { if (up) NuoField(text, { text = it }, "Name") } }
        }
        compose.runOnIdle { assertNull("nothing typed yet", unfinished.why) }
        compose.onNode(hasSetTextAction()).performTextInput("More")
        compose.runOnIdle { assertEquals("What you're writing isn't saved.", unfinished.why); text = "" }
        compose.runOnIdle { assertNull(unfinished.why); text = "Again" }
        compose.runOnIdle { up = false }
        compose.runOnIdle { assertNull("gone with its page", unfinished.why) }
    }

    @Test fun aFinanceFormLeftOpenOnAnotherTabHoldsItBack() {
        val unfinished = Unfinished()
        val session = Session.demo(DemoLedger.ledger)
        var up by mutableStateOf(true)
        var form by mutableStateOf<String?>("fg0")
        compose.setContent {
            NuoTheme { CompositionLocalProvider(LocalUnfinished provides unfinished, LocalSession provides session) { if (up) HoldingForm(form, DemoLedger.ledger) { form = it } } }
        }
        compose.runOnIdle { assertEquals("The form in Finance isn't saved.", unfinished.why); up = false }
        compose.runOnIdle { assertEquals("The form in Finance isn't saved.", unfinished.why); form = null; up = true }
        compose.runOnIdle { assertNull(unfinished.why) }
    }

    @Test fun aFieldComeBackToStillHoldsItBack() {
        val unfinished = Unfinished()
        var up by mutableStateOf(true)
        compose.setContent {
            val kept = rememberSaveableStateHolder()
            NuoTheme {
                CompositionLocalProvider(LocalUnfinished provides unfinished) {
                    if (up) kept.SaveableStateProvider("page") {
                        var text by rememberSaveable { mutableStateOf("") }
                        NuoField(text, { text = it }, "Name")
                    }
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("A name")
        compose.runOnIdle { up = false }
        compose.runOnIdle { up = true }
        compose.runOnIdle { assertEquals("What you're writing isn't saved.", unfinished.why) }
    }

    @Config(sdk = [36], qualifiers = "w360dp-h640dp-420dpi", fontScale = 2f)
    @Test fun aLongFailureInLargeTextLeavesRoomForThePage() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        compose.setContent { NuoTheme(dark = false) { NuoShell(Session.demo(DemoLedger.ledger), initial = Destination.Notes, updates = u) } }
        compose.runOnIdle { u.opened() }; settle()
        compose.runOnIdle { u.answered(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.alayshoo.nuo signatures do not match newer version; ignoring!", null) }
        compose.onNodeWithText("Try again").assertExists()
        shot("update-banner-large")
        val height = compose.onNodeWithTag("update-banner").fetchSemanticsNode().size.height / compose.density.density
        assertTrue("$height dp", height < 250)
    }

    @Test fun besideTheMenuATapOnTheBannerOnlyBringsThePageBack() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle()
        compose.setContent { NuoTheme(dark = true) { NuoShell(Session.demo(DemoLedger.ledger), initial = Destination.Notes, initialMenuOpen = true, updates = u) } }
        compose.waitForIdle()
        shot("update-banner-menu")
        compose.onNodeWithTag("update-banner").performTouchInput { click(centerLeft + Offset(20f, 0f)) }
        settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
        compose.waitForIdle()
        shot("update-banner-dark")
        compose.onNodeWithText("Update").performClick(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Installing)
    }
}
