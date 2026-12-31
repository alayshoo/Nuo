package com.alayshoo.nuo.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import com.alayshoo.nuo.R
import com.alayshoo.nuo.push.Push
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Newer versions of Nuo, from its releases on GitHub (android/README.md). It
 * looks as the app starts, and when it's opened again after an hour, and offers what it finds
 * in a banner over the pages (ui/shell/UpdateBanner.kt). Nothing is downloaded
 * or installed until the user taps it. From Android 12, once the user lets Nuo
 * install apps, that tap is all it takes; before, Android asks as well.
 */
class Updates internal constructor(
    context: Context,
    private val releases: Releases = Releases(),
    private val scope: CoroutineScope = MainScope(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Where an update is. */
    sealed interface Stage {
        data object Idle : Stage
        data object Checking : Stage
        data object UpToDate : Stage
        /** There is one, not downloaded yet. */
        data class Found(val release: Release) : Stage
        data class Downloading(val release: Release) : Stage
        /**
         * Downloaded, but not installed: Android's question wasn't answered, or the answer was no, or
         * it would lose what's being written, which [held] says.
         */
        data class Ready(val release: Release, val held: String? = null) : Stage
        data class Installing(val release: Release) : Stage
        /** With the [release] that couldn't be had, if it got as far as one: it can be tried again. */
        data class Failed(val why: String, val release: Release? = null) : Stage
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("update", Context.MODE_PRIVATE)
    private val installed = app.packageManager.getPackageInfo(app.packageName, 0)
    private val build = PackageInfoCompat.getLongVersionCode(installed)
    private val version = Version.parse(installed.versionName.orEmpty())

    /** The installed version, in words. */
    val current: String = "${installed.versionName} (build $build)"

    /** One built by hand has no number of its own, and another key: releases don't install over it. */
    val possible: Boolean = build > 1 && version != null

    var stage: Stage by mutableStateOf(Stage.Idle)
        private set

    /** The build put off with Later, and not offered again for a day. */
    private var putOff by mutableStateOf(prefs.getInt("later", 0))

    /** What the banner offers: a higher version, on its way or still to be had, unless it was put off. */
    val offer: Release? get() = stage.release?.takeIf { newer(it, byHand = false) && it.build != putOff }

    private val Stage.release: Release? get() = when (this) {
        Stage.Idle, Stage.Checking, Stage.UpToDate -> null
        is Stage.Found -> release
        is Stage.Downloading -> release
        is Stage.Ready -> release
        is Stage.Installing -> release
        is Stage.Failed -> release
    }

    /** An activity is in front, for Android's question to go over. */
    @Volatile var inFront = false

    /** Run just before Android is told to install, which closes Nuo: keeps what's being written, and says what would be lost. */
    var beforeClosing: (suspend () -> String?)? = null

    /** An update was asked for, and isn't over. */
    private var asked by mutableStateOf(false)
    val busy: Boolean get() = asked || stage is Stage.Downloading || stage is Stage.Installing

    private val one = Mutex()

    /** When GitHub last answered. Not kept: what it said isn't either, so a new start looks again. */
    private var checked: Long? = null

    /** Android's number for the install under way. */
    @Volatile private var session: Int? = null

    /** Whether Android lets Nuo install apps: the user allows that once, in Android's settings. */
    fun allowed(): Boolean = app.packageManager.canRequestPackageInstalls()

    fun allowIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))

    /** The app came to the front. */
    fun opened() {
        if (!possible) return
        if (putOff != 0 && now() - prefs.getLong("laterAt", 0) !in 0 until PutOffFor) putOff = 0
        if (checked?.let { now() - it in 0 until CheckEvery } == true) return
        scope.launch { look(byHand = false) }
    }

    /** Not now: it's offered again in a day, or once there's a newer one. Settings has it meanwhile. */
    fun later() {
        val build = offer?.build ?: return
        putOff = build
        prefs.edit().putInt("later", build).putLong("laterAt", now()).apply()
    }

    /** What a tap in Settings does next: look, or download and install what was found. */
    fun next(): Job = if (stage.release != null) update() else scope.launch { if (stage != Stage.Checking) look(byHand = true) }

    /** Downloads what was found, unless it is already, and installs it. Held back for something unsaved, asked again it goes without that. */
    fun update(): Job = scope.launch {
        if (busy) return@launch
        asked = true
        try {
            val without = (stage as? Stage.Ready)?.held
            // Looking may be under way: what it finds is what's taken. One that's downloaded already
            // is checked against its digest again, not downloaded again.
            one.withLock { stage.release?.let { if (fetch(it)) install(it, without) } }
        } finally {
            asked = false
        }
    }

    private suspend fun look(byHand: Boolean) = one.withLock {
        val before = stage
        if (before is Stage.Installing) return@withLock
        if (byHand) stage = Stage.Checking
        try {
            val release = releases.newest()
            checked = now()
            stage = when {
                !newer(release, byHand) -> if (byHand) Stage.UpToDate else before
                (before is Stage.Ready || before is Stage.Failed) && before.release == release -> before
                else -> Stage.Found(release)
            }
        } catch (e: IOException) {
            // Looking by itself, it says nothing: it looks again later.
            stage = if (byHand) Stage.Failed("Couldn't check: ${why(e)}") else before
        }
    }

    private suspend fun fetch(release: Release): Boolean {
        val file = release.files["apk"] ?: return false
        stage = Stage.Downloading(release)
        return try {
            val to = apk(release)
            withContext(Dispatchers.IO) { to.parentFile?.listFiles()?.filter { it != to }?.forEach { it.delete() } }
            releases.download(release, file, to)
            true
        } catch (e: IOException) {
            stage = Stage.Failed("Couldn't download it: ${why(e)}", release)
            false
        } catch (e: CancellationException) {
            stage = Stage.Found(release)
            throw e
        }
    }

    /** By itself only a higher version counts; asked, a later build of the same one too. Android takes no lower build. */
    private fun newer(r: Release, byHand: Boolean) = r.files["apk"] != null && r.build > build && (byHand || r.version > version!!)

    private fun apk(r: Release) = File(File(app.filesDir, "updates"), "${r.build}.apk")

    /** Hands the APK to Android, which checks its key, closes Nuo and installs it. [without] is what the user agreed to lose. */
    private suspend fun install(release: Release, without: String?) {
        stage = Stage.Installing(release)
        var id: Int? = null
        try {
            id = withContext(Dispatchers.IO) { write(apk(release)) }
            // As late as can be: there was time to write while it downloaded.
            val held = beforeClosing?.invoke()
            if (held != null && held != without) {
                app.packageManager.packageInstaller.abandonSession(id)
                stage = Stage.Ready(release, held)
                return
            }
            withContext(Dispatchers.IO) { commit(id) }
        } catch (e: Exception) {
            id?.let { runCatching { app.packageManager.packageInstaller.abandonSession(it) } }
            if (e is CancellationException) throw e
            stage = Stage.Failed("Couldn't install it: ${why(e)}", release)
        }
    }

    private fun write(apk: File): Int {
        val installer = app.packageManager.packageInstaller
        // One the user never answered.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        session = id
        try {
            installer.openSession(id).use { s ->
                s.openWrite("nuo.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    s.fsync(out)
                }
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
        return id
    }

    private fun commit(id: Int) {
        val installer = app.packageManager.packageInstaller
        try {
            installer.openSession(id).use { s ->
                // Mutable: Android adds how it went.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                s.commit(PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java), flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    /** What Android says of the install. Once it works, this app is gone and the new one hears it. */
    internal fun answered(status: Int, message: String?, confirm: Intent?, of: Int? = null) {
        // About an earlier one, given up for this.
        if (of != null && session != null && of != session) return
        val release = (stage as? Stage.Installing)?.release
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirm != null) {
                    if (inFront) app.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else ask(release)
                }
                // Not answered, it can be asked again.
                if (release != null) stage = Stage.Ready(release)
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            // The user said no.
            PackageInstaller.STATUS_FAILURE_ABORTED -> if (release != null) stage = Stage.Ready(release)
            // After Android's question too, when it's no longer Installing.
            else -> stage = Stage.Failed("Android didn't install it" + message?.let { ": $it" }.orEmpty(), stage.release)
        }
    }

    /**
     * The app was left while it downloaded: a notification leads back to it, and to the banner's Install. Not to
     * Android's question itself, which may be answered after more has been written that nothing has kept.
     */
    private fun ask(release: Release?) {
        if (!Push.allowed(app)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(Channel, app.getString(R.string.update_channel), NotificationManager.IMPORTANCE_LOW))
        val open = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return
        val tap = PendingIntent.getActivity(app, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(app, Channel)
            .setSmallIcon(R.drawable.ic_tab_nuo)
            .setContentTitle(if (release != null) "Nuo ${release.version} is ready" else "An update of Nuo is ready")
            .setContentText("Open Nuo to install it.")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(app).notify(Channel, 0, n) } catch (_: SecurityException) { /* Taken away since. */ }
    }

    /** Just updated: what was downloaded isn't needed any more. */
    internal fun updated() {
        File(app.filesDir, "updates").deleteRecursively()
        NotificationManagerCompat.from(app).cancel(Channel, 0)
        // Versions up to 0.14.0 looked and installed by themselves, from these.
        app.getSystemService(JobScheduler::class.java)?.run { cancel(7_301); cancel(7_302) }
        prefs.edit().remove("auto").remove("checked").remove("asked").remove("askedSilent").apply()
    }

    private fun why(e: Exception) = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "GitHub can't be reached."
        else -> e.message ?: "something went wrong."
    }

    companion object {
        /** Opening the app looks again only after this long. */
        const val CheckEvery = 60 * 60_000L
        private const val PutOffFor = 24 * 60 * 60_000L
        private const val Channel = "update"

        @android.annotation.SuppressLint("StaticFieldLeak") // Only the application's context is kept.
        private var shared: Updates? = null

        /** The one there is: the app and Android's answers mean the same update. */
        @Synchronized fun of(context: Context): Updates = shared ?: Updates(context).also { shared = it }
    }
}

/** Android's answers about an install, and its word that this is a new version. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updates = Updates.of(context)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) return updates.updated()
        updates.answered(
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java),
            if (intent.hasExtra(PackageInstaller.EXTRA_SESSION_ID)) intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0) else null,
        )
    }
}
