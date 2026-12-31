package com.alayshoo.nuo.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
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
 * Keeps Nuo up to date from its releases on GitHub (android/README.md). It
 * looks when the app is opened, at most once an hour, and about twice a day
 * in the background; downloads on Wi-Fi; and installs once Nuo has been left
 * long enough to lock, as installing closes the app. From Android 12 that can
 * happen without asking; before, and until the user lets Nuo install apps,
 * Android asks each time, from a notification.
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
        /** Downloaded, to be installed. */
        data class Ready(val release: Release) : Stage
        data class Installing(val release: Release) : Stage
        data class Failed(val why: String) : Stage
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

    private var autoState by mutableStateOf(prefs.getBoolean("auto", true))
    /** Whether Nuo looks for updates, and installs them, by itself. */
    var auto: Boolean
        get() = autoState
        set(on) {
            autoState = on
            prefs.edit().putBoolean("auto", on).apply()
            if (on) opened() else UpdateJob.cancel(app)
        }

    /** The app is open, or was so lately that it isn't locked yet: installing now would close it under the user. */
    @Volatile private var inUse = false
    /** An activity is in front, for Android's question to go over. */
    @Volatile var inFront = false

    private val one = Mutex()

    /** Android's number for the install under way. */
    @Volatile private var session: Int? = null

    /** Whether Android lets Nuo install apps: the user allows that once, in Android's settings. */
    fun allowed(): Boolean = app.packageManager.canRequestPackageInstalls()

    /** Whether Android installs an update without asking. */
    private fun silent() = Build.VERSION.SDK_INT >= 31 && allowed()

    fun allowIntent() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))

    /** The app came to the front. */
    fun opened() {
        inUse = true
        if (!possible || !auto) return
        UpdateJob.schedule(app)
        val since = now() - prefs.getLong("checked", 0)
        if (since in 0 until CheckEvery) return
        scope.launch { look(byHand = false) }
    }

    /** The app has been left, and has locked. */
    fun left() {
        inUse = false
        if (possible && auto && stage is Stage.Ready) UpdateJob.soon(app, 1_000)
    }

    /** What a tap in Settings does next: look, or download and install what was found. */
    fun next(): Job = scope.launch {
        when (val s = stage) {
            is Stage.Found -> if (download(s.release)) install()
            is Stage.Ready -> install()
            is Stage.Checking, is Stage.Downloading, is Stage.Installing -> {}
            else -> look(byHand = true)
        }
    }

    /** The job's turn: look, download, and install unless the app is in use. */
    internal suspend fun inBackground() {
        if (!possible || !auto) return
        if (stage !is Stage.Ready) look(byHand = false)
        val ready = stage as? Stage.Ready ?: return
        when {
            inUse -> UpdateJob.soon(app, WaitInUse)
            // Asked once already, and nothing allowed since that would do without: it waits in Settings.
            prefs.getInt("asked", 0) == ready.release.build && (!silent() || prefs.getBoolean("askedSilent", false)) -> {}
            else -> install()
        }
    }

    private suspend fun look(byHand: Boolean) = one.withLock {
        val before = stage
        if (before is Stage.Installing) return@withLock
        if (byHand) stage = Stage.Checking
        try {
            val release = releases.newest()
            prefs.edit().putLong("checked", now()).apply()
            stage = when {
                !newer(release, byHand) -> if (byHand) Stage.UpToDate else before
                before is Stage.Ready && before.release == release -> before
                else -> Stage.Found(release)
            }
        } catch (e: IOException) {
            // Looking by itself, it says nothing: it looks again later.
            stage = if (byHand) Stage.Failed("Couldn't check: ${why(e)}") else before
        }
        val found = stage as? Stage.Found
        // One of the same version, found by hand, stays the user's to take.
        if (!byHand && found != null && newer(found.release, byHand = false) && !metered()) fetch(found.release, quiet = true)
    }

    private suspend fun download(release: Release): Boolean = one.withLock { fetch(release, quiet = false) }

    private suspend fun fetch(release: Release, quiet: Boolean): Boolean {
        val file = release.files["apk"] ?: return false
        stage = Stage.Downloading(release)
        return try {
            val to = apk(release)
            withContext(Dispatchers.IO) { to.parentFile?.listFiles()?.filter { it != to }?.forEach { it.delete() } }
            releases.download(release, file, to)
            stage = Stage.Ready(release)
            true
        } catch (e: IOException) {
            stage = if (quiet) Stage.Found(release) else Stage.Failed("Couldn't download it: ${why(e)}")
            false
        } catch (e: CancellationException) {
            stage = Stage.Found(release)
            throw e
        }
    }

    /** By itself only a higher version counts; asked, a later build of the same one too. Android takes no lower build. */
    private fun newer(r: Release, byHand: Boolean) = r.files["apk"] != null && r.build > build && (byHand || r.version > version!!)

    private fun apk(r: Release) = File(File(app.filesDir, "updates"), "${r.build}.apk")

    /** Hands the APK to Android, which checks it's signed with the same key, closes Nuo and installs it. */
    private suspend fun install() = one.withLock {
        val release = (stage as? Stage.Ready)?.release ?: return@withLock
        stage = Stage.Installing(release)
        try {
            withContext(Dispatchers.IO) { commit(apk(release)) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            stage = Stage.Failed("Couldn't install it: ${why(e)}")
        }
    }

    private fun commit(apk: File) {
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
                if (release != null) prefs.edit().putInt("asked", release.build).putBoolean("askedSilent", silent()).apply()
                if (confirm != null) {
                    if (inFront) app.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else ask(release, confirm)
                }
                // Not answered, it can be asked again from Settings.
                if (release != null) stage = Stage.Ready(release)
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            // The user said no.
            PackageInstaller.STATUS_FAILURE_ABORTED -> if (release != null) stage = Stage.Ready(release)
            else -> stage = Stage.Failed("Android didn't install it" + message?.let { ": $it" }.orEmpty())
        }
    }

    private fun ask(release: Release?, confirm: Intent) {
        if (!Push.allowed(app)) return
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(Channel, app.getString(R.string.update_channel), NotificationManager.IMPORTANCE_LOW))
        val tap = PendingIntent.getActivity(app, 0, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(app, Channel)
            .setSmallIcon(R.drawable.ic_tab_nuo)
            .setContentTitle(if (release != null) "Nuo ${release.version} is ready" else "An update of Nuo is ready")
            .setContentText("Tap to install it.")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        try { NotificationManagerCompat.from(app).notify(Channel, 0, n) } catch (_: SecurityException) { /* Taken away since. */ }
    }

    /** Just updated: what was downloaded isn't needed any more. */
    internal fun updated() {
        File(app.filesDir, "updates").deleteRecursively()
        NotificationManagerCompat.from(app).cancel(Channel, 0)
        if (possible && auto) UpdateJob.schedule(app)
    }

    private fun metered() = app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false

    private fun why(e: Exception) = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "GitHub can't be reached."
        else -> e.message ?: "something went wrong."
    }

    companion object {
        /** Opening the app looks again only after this long. */
        const val CheckEvery = 60 * 60_000L
        private const val WaitInUse = 15 * 60_000L
        private const val Channel = "update"

        @android.annotation.SuppressLint("StaticFieldLeak") // Only the application's context is kept.
        private var shared: Updates? = null

        /** The one there is: the app, the job and Android's answers all mean the same update. */
        @Synchronized fun of(context: Context): Updates = shared ?: Updates(context).also { shared = it }
    }
}

/** Looks for an update about twice a day, on Wi-Fi, and again soon when one has to wait. */
class UpdateJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = MainScope().launch {
            try { Updates.of(this@UpdateJob).inBackground() } finally { jobFinished(params, false) }
        }
        return true
    }

    /** The Wi-Fi went, say: Android starts it again when it's back. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    companion object {
        private const val Regular = 7_301
        private const val Soon = 7_302

        private fun jobs(context: Context) = context.getSystemService(JobScheduler::class.java)
        private fun job(context: Context, id: Int) = JobInfo.Builder(id, ComponentName(context, UpdateJob::class.java))

        fun schedule(context: Context) {
            // Set again, its twelve hours would start over.
            if (jobs(context).getPendingJob(Regular) != null) return
            jobs(context).schedule(
                job(context, Regular).setPeriodic(12 * 60 * 60_000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build(),
            )
        }

        /** With no network needed: it's downloaded by then. */
        fun soon(context: Context, after: Long) {
            jobs(context).schedule(job(context, Soon).setMinimumLatency(after).setOverrideDeadline(after + 60 * 60_000L).build())
        }

        fun cancel(context: Context) {
            jobs(context).cancel(Regular)
            jobs(context).cancel(Soon)
        }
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
