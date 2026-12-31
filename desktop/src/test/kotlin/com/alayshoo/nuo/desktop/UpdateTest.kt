package com.alayshoo.nuo.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import com.alayshoo.nuo.ui.theme.NuoTheme
import com.alayshoo.nuo.update.Releases
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** The update card: looked for as the app starts, and nothing done until it's pressed. */
@OptIn(ExperimentalTestApi::class)
class UpdateTest {
    private val msi = ByteArray(300_000) { it.toByte() }
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val asked = CopyOnWriteArrayList<String>()
    @Volatile private var served = msi
    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { x ->
            asked += x.requestURI.path
            val body = if (x.requestURI.path.endsWith(".msi")) served else release().toByteArray()
            x.sendResponseHeaders(200, body.size.toLong())
            x.responseBody.use { it.write(body) }
        }
        start()
    }
    private val dir = Files.createTempDirectory("nuo").toFile()
    private val installed = CopyOnWriteArrayList<File>()

    @After fun end() = http.stop(0)

    private fun release(): String {
        val sha = MessageDigest.getInstance("SHA-256").digest(msi).joinToString("") { "%02x".format(it) }
        val m = """{"product":"nuo-app","version":"0.5.0","build":850,"files":{"msi":{"name":"nuo-850.msi","size":${msi.size},"sha256":"$sha"}}}""".toByteArray()
        val sig = Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(m); sign() }
        return Base64.getEncoder().run { """{"manifest":"${encodeToString(m)}","signature":"${encodeToString(sig)}"}""" }
    }

    private fun updates(build: Int?) =
        DeskUpdates(build, File(dir, "update"), CoroutineScope(Dispatchers.Unconfined), Releases("http://127.0.0.1:${http.address.port}", keys.public)) { installed += it }

    private fun app(updates: DeskUpdates, test: androidx.compose.ui.test.DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(1800, 1200) {
        val session = DeskSession(Files.createTempDirectory("nuo").toFile(), CoroutineScope(Dispatchers.Unconfined), listOf(NoGuard))
        setContent { CompositionLocalProvider(LocalDensity provides Density(2f)) { NuoTheme(false) { DeskApp(session, Shortcuts(), updates = updates) } } }
        updates.look()
        test()
    }

    @Test fun nothingIsDownloadedUntilItsPressed() = app(updates(843)) {
        waitUntil(timeoutMillis = 5_000) { asked.isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("update").assertIsDisplayed() }.isSuccess }
        assertEquals(1, asked.size)
        mainClock.advanceTimeBy(2_000); waitForIdle()
        ImageIO.write(captureToImage().toAwtImage(), "png", File(System.getProperty("nuo.shots")).apply { mkdirs() }.resolve("update.png"))
        onNodeWithText("Update").performClick()
        waitUntil(timeoutMillis = 5_000) { installed.isNotEmpty() }
        assertArrayEquals(msi, installed.single().readBytes())
    }

    @Test fun laterPutsItAway() = app(updates(843)) {
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("Later").assertIsDisplayed() }.isSuccess }
        onNodeWithText("Later").performClick()
        waitForIdle()
        onNodeWithTag("update").assertDoesNotExist()
        assertEquals(0, installed.size)
    }

    @Test fun aFileSwappedOnTheWayIsntInstalled() = app(updates(843)) {
        served = msi.copyOf().also { it[9] = 0 }
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("Update").assertIsDisplayed() }.isSuccess }
        onNodeWithText("Update").performClick()
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("The download isn't the file that was signed.").assertIsDisplayed() }.isSuccess }
        assertEquals(0, installed.size)
        assertEquals(0, File(dir, "update").list()!!.size)
    }

    @Test fun theNewestAndOneNotInstalledSayNothing() {
        for (build in listOf(850, 851)) app(updates(build)) {
            waitUntil(timeoutMillis = 5_000) { asked.isNotEmpty() }
            Thread.sleep(300); waitForIdle()
            onNodeWithTag("update").assertDoesNotExist()
        }
        asked.clear()
        app(updates(null)) { Thread.sleep(300); assertEquals(0, asked.size) }
    }

    /** On Windows, with the app installed and running: tools/update.ps1 sets it up, and checks what came of it. */
    @Test fun overTheInstalledOne() {
        val new = System.getenv("NUO_TEST_MSI")
        val exe = System.getenv("NUO_TEST_EXE")
        assumeNotNull(new, exe)
        WindowsInstaller.start(File(new), exe)
    }
}
