package com.alayshoo.nuo.ui.chat

import android.app.AlarmManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Credentials
import com.alayshoo.nuo.server.JvmArgon2
import com.alayshoo.nuo.server.MemoryCredentialStore
import com.alayshoo.nuo.server.Session
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Files handed to other apps are the one thing kept unsealed: they mustn't stay. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class SharedFilesTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(app.cacheDir, "shared")
    // Not walk(), which fails if a folder goes while it looks, as they do here.
    private fun kept() = dir.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }.map { it.name }
    private fun put(name: String) = SharedFiles.copy(app, ChatFile(1, name, "text/csv", 3), "abc".toByteArray())

    private fun waitFor(done: () -> Boolean) {
        repeat(500) { if (done()) return; Thread.sleep(10) }
        throw AssertionError("still there: ${kept()}")
    }

    @Test
    fun aCopyIsDeletedOnceItsTimeIsUp() {
        assertEquals("abc", put("spending.csv").readText())
        val alarm = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        assertTrue(alarm.triggerAtMs - SystemClock.elapsedRealtime() in 1..SharedFiles.KeepMs)
        val intent = shadowOf(alarm.operation).savedIntent
        assertEquals(SharedFilesCleaner::class.java.name, intent.component!!.className)
        SharedFilesCleaner().onReceive(app, intent)
        waitFor { kept().isEmpty() }
    }

    @Test
    fun aNewCopyTakesOldOnesWithIt() {
        put("old.csv")
        dir.listFiles()!!.single().setLastModified(System.currentTimeMillis() - SharedFiles.KeepMs - 1_000)
        put("new.csv")
        assertEquals(listOf("new.csv"), kept())
    }

    @Test
    fun aNameCantLeaveItsFolder() {
        for (name in listOf("../../x", "..", "a/b", "")) assertEquals(dir, put(name).canonicalFile.parentFile!!.parentFile)
    }

    @Test
    fun forgettingTheServerDeletesThem() {
        put("spending.csv")
        val session = Session(MemoryCredentialStore("http://127.0.0.1:9", Credentials("token", ByteArray(32))), JvmArgon2, clearHandedOver = { SharedFiles.clear(app) })
        session.forget()
        waitFor { kept().isEmpty() }
    }
}
