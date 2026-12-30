package com.alayshoo.nuo.report

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import java.net.URLEncoder

/**
 * Reporting a problem with the app: the draft, whether its window is open,
 * and whether shaking the phone opens it. A report becomes a GitHub issue
 * through GitHub's own page, filled in, where the user submits it: the app
 * holds no GitHub key. The repository is public, so nothing of the user's data
 * is ever added, only what they type and [details].
 */
class IssueReports(context: Context) {
    private val prefs = context.getSharedPreferences("report", Context.MODE_PRIVATE)
    /** The version and the build: branches build the same version many times over. */
    private val version = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (build ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})"
    }.getOrDefault("unknown version")

    /** Whether the phone can feel a shake at all. */
    val canShake = accelerometer(context) != null

    private var shakeState by mutableStateOf(prefs.getBoolean("shake", true))
    var shakeOpens: Boolean
        get() = shakeState
        set(on) {
            shakeState = on
            prefs.edit().putBoolean("shake", on).apply()
        }

    var open by mutableStateOf(false)
        private set
    var title by mutableStateOf("")
    var text by mutableStateOf("")

    /** The app's version, the phone, and the screen the report was started from. */
    var details by mutableStateOf("")
        private set

    /** The screen now showing, by its general name only: the shell keeps it up to date. */
    var screen = ""

    /** Opens the window, with the draft as it was left. [screen] is null when it says nothing about the problem. */
    fun start(screen: String?) {
        if (open) return
        details = details(version, screen)
        open = true
    }

    /** Closes the window; the draft stays for next time. */
    fun close() { open = false }

    /** The draft was opened on GitHub. Whether it was submitted there isn't known, so it stays until cleared. */
    var handedOver by mutableStateOf(false)
        private set

    fun handOver() {
        handedOver = true
        open = false
    }

    fun clear() {
        title = ""
        text = ""
        handedOver = false
    }

    /** Drops the draft and closes the window each time the app locks: it can be opened without a fingerprint. */
    suspend fun clearOnLock(unlocked: () -> Boolean) = snapshotFlow(unlocked).collect {
        if (!it) {
            clear()
            open = false
        }
    }

    val url: String get() = issueUrl(title, text, details)
    val tooLong: Boolean get() = encode(url).length > MaxUrl

    companion object {
        private const val NewIssue = "https://github.com/alayshoo/nuo/issues/new"

        /**
         * Signed out, GitHub passes the address through its sign-in page, encoded once
         * more, and forgets it past about 8 KB: so the length is counted that way.
         */
        const val MaxUrl = 7_500

        internal fun details(version: String, screen: String?): String = listOfNotNull(
            "Nuo $version",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "${Build.MANUFACTURER} ${Build.MODEL}",
            screen?.let { "Screen: $it" },
        ).joinToString("\n")

        internal fun issueUrl(title: String, text: String, details: String): String {
            val body = listOf(text.trim(), details.lines().joinToString("\n") { "- $it" }).filter { it.isNotEmpty() }.joinToString("\n\n---\n")
            return "$NewIssue?title=${encode(title.trim())}&body=${encode(body)}"
        }

        // %20 rather than +, which a sign-in on the way could turn into a plus sign.
        private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
