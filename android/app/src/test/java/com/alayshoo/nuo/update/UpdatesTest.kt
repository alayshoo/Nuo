package com.alayshoo.nuo.update

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.settings.UpdateCard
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** When Nuo looks for an update, and when it installs one. */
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
    private val jobs get() = app.getSystemService(JobScheduler::class.java).allPendingJobs.size

    @Before fun aPhoneWithNuo040() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).apply { versionName = "0.4.0"; longVersionCode = 843 }
        wifi(true)
    }

    @After fun end() { runBlocking { job.cancelAndJoin() }; github.close() }

    private fun wifi(on: Boolean) = shadowOf(app.getSystemService(ConnectivityManager::class.java)).run {
        setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, if (on) ConnectivityManager.TYPE_WIFI else ConnectivityManager.TYPE_MOBILE, 0, true, android.net.NetworkInfo.State.CONNECTED,
        ))
        setDefaultNetworkActive(true)
    }

    private fun updates() = Updates(app, github.releases, CoroutineScope(job + Dispatchers.Unconfined)) { clock }

    /** Lets what was started finish. */
    private fun settle() = runBlocking { job.children.forEach { it.join() } }

    @Test fun openedItDownloadsAHigherVersionAndInstallsItOnlyOnceLeft() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Ready)
        runBlocking { u.inBackground() }
        assertEquals("in use: nothing is installed", 0, installer.mySessions.size)
        assertEquals("but it's tried again soon", 2, jobs)
        u.left()
        runBlocking { u.inBackground() }
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        assertEquals(1, installer.mySessions.size)
    }

    @Test fun theSameVersionBuiltAgainIsOnlyOfferedByHand() {
        github.publish("0.4.0", 844, apk)
        val u = updates()
        u.opened(); settle()
        assertEquals(Stage.Idle, u.stage)
        u.next(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
        // Left there, looking by itself later doesn't take it.
        clock += 2 * Updates.CheckEvery
        u.opened(); settle(); u.left()
        runBlocking { u.inBackground() }
        assertTrue("${u.stage}", u.stage is Stage.Found)
        // A higher version of an older build is never one: Android wouldn't take it.
        github.publish("0.9.0", 800, apk)
        val v = updates()
        v.next(); settle()
        assertEquals(Stage.UpToDate, v.stage)
    }

    @Test fun openedAgainWithinTheHourItDoesntLook() {
        github.publish("0.4.0", 843, apk)
        updates().opened(); settle()
        github.publish("0.5.0", 850, apk)
        clock += 59 * 60_000
        updates().run { opened(); settle(); assertEquals(Stage.Idle, stage) }
        clock += 2 * 60_000
        updates().run { opened(); settle(); assertTrue("$stage", stage is Stage.Ready) }
    }

    @Test fun onMobileDataItWaitsToBeAsked() {
        wifi(false)
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle()
        assertTrue("${u.stage}", u.stage is Stage.Found)
    }

    @Test fun turnedOffItDoesNothingByItself() {
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle()
        u.auto = false
        assertEquals(0, jobs)
        updates().run { clock += 10 * Updates.CheckEvery; opened(); settle(); assertEquals(Stage.Idle, stage) }
    }

    @Test fun oneBuiltByHandDoesntUpdate() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).longVersionCode = 1
        github.publish("0.5.0", 850, apk)
        updates().run { opened(); settle(); assertEquals(Stage.Idle, stage) }
        assertEquals(0, jobs)
    }

    @Test fun androidAskingInTheBackgroundIsOneNotification() {
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        github.publish("0.5.0", 850, apk)
        val u = updates()
        u.opened(); settle(); u.left()
        runBlocking { u.inBackground() }
        u.answered(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent("confirm"))
        assertTrue(u.stage is Stage.Ready)
        assertEquals(1, shadowOf(app.getSystemService(NotificationManager::class.java)).size())
        // Asked once: not every twelve hours.
        runBlocking { u.inBackground() }
        assertTrue(u.stage is Stage.Ready)
        // Allowed to install since, it does without asking; an answer about the one before changes nothing.
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        runBlocking { u.inBackground() }
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        u.answered(PackageInstaller.STATUS_FAILURE_ABORTED, null, null, of = -1)
        assertTrue("${u.stage}", u.stage is Stage.Installing)
        // Asked all the same, it isn't tried again and again.
        u.answered(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent("confirm"))
        runBlocking { u.inBackground() }
        assertTrue("${u.stage}", u.stage is Stage.Ready)
        // In front, the question comes up at once.
        u.inFront = true
        u.next(); settle()
        u.answered(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent("confirm"))
        assertEquals("confirm", shadowOf(app).nextStartedActivity.action)
        u.next(); settle()
        u.answered(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, "another key", null)
        assertTrue(u.stage is Stage.Failed)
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
}
