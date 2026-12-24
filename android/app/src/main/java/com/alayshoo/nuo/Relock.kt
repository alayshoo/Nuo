package com.alayshoo.nuo

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Locks the app once it has been in the background for [AfterMs]: there, so
 * the master key doesn't stay in memory until Nuo is next opened, and at the
 * latest on coming back, as Android may hold a background app's timers up.
 */
class Relock(
    private val scope: CoroutineScope,
    /** Counts on while the phone sleeps, and isn't the clock the user can set. */
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val lock: () -> Unit,
) {
    private var since: Long? = null
    private var timer: Job? = null

    fun away() {
        since = now()
        timer?.cancel()
        timer = scope.launch { delay(AfterMs); lock() }
    }

    fun back() {
        timer?.cancel()
        timer = null
        val left = since ?: return
        since = null
        if (now() - left > AfterMs) lock()
    }

    companion object {
        /** How long the app can sit in the background before it asks for a fingerprint again. */
        const val AfterMs = 5 * 60_000L
    }
}
