package com.alayshoo.nuo.ui.chat

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.alayshoo.nuo.server.ChatFile
import java.io.File
import kotlin.concurrent.thread

/**
 * The copies of Nuo's files handed to other apps: the one thing the phone
 * keeps that isn't sealed, as those apps have to read them (doc 02,
 * "Phone"). Each is deleted [KeepMs] after it was made, even if Nuo has been
 * closed since, and all of them when Nuo is locked by hand or forgets its server.
 */
object SharedFiles {
    /** Long enough for the other app to have read it. */
    const val KeepMs = 10 * 60_000L

    private fun dir(context: Context) = File(context.cacheDir, "shared")

    /** A copy of [bytes] under the file's own name, as an address other apps can be given. */
    fun put(context: Context, file: ChatFile, bytes: ByteArray): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.files", copy(context, file, bytes))

    internal fun copy(context: Context, file: ChatFile, bytes: ByteArray): File {
        sweep(context)
        val now = System.currentTimeMillis()
        // Its own folder per copy, so the name stays the file's and two of the same name don't meet.
        val safe = file.name.replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").take(120)
            .takeUnless { it.isBlank() || it.all { c -> c == '.' } } ?: "file"
        val out = File(File(dir(context), "${file.id}-$now").apply { mkdirs() }, safe)
        // Set first, so a copy is never left with nothing to delete it.
        context.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + KeepMs, cleaner(context))
        out.writeBytes(bytes)
        return out
    }

    /** Deletes the copies older than [KeepMs]; one from the future too, after the clock was set back. */
    fun sweep(context: Context) {
        val now = System.currentTimeMillis()
        dir(context).listFiles()?.filter { now - it.lastModified() !in 0 until KeepMs }?.forEach { it.deleteRecursively() }
    }

    fun clear(context: Context) {
        dir(context).deleteRecursively()
    }

    private fun cleaner(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, SharedFilesCleaner::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** Time's up for the copies: the alarm moves on with each new one, so by now the last is old too. */
class SharedFilesCleaner : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending: PendingResult? = goAsync()
        thread(name = "nuo-shared") { try { SharedFiles.clear(context) } finally { pending?.finish() } }
    }
}
