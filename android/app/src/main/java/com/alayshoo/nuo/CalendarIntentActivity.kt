package com.alayshoo.nuo

import com.alayshoo.nuo.ui.calendar.extras
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import androidx.core.content.IntentCompat
import com.alayshoo.nuo.ui.calendar.EventFill
import com.alayshoo.nuo.widget.CalendarRequest
import java.time.Instant
import java.time.ZoneId

/**
 * What makes Nuo a calendar app to Android: other apps' "Add to calendar",
 * .ics files, a tap on a date or clock, and "open the calendar" arrive here. It shows
 * nothing and passes them on to [MainActivity], as the widget does, rather
 * than let that one be started inside another app's task: a second Nuo,
 * with its own session.
 */
class CalendarIntentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val on = passedOn(intent)
        // A file the sender didn't let Nuo read can't be passed on: without it, the app says it couldn't be read.
        try { startActivity(on) } catch (e: SecurityException) {
            startActivity(on.apply { clipData = null; removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
        }
        finish()
    }

    private fun passedOn(intent: Intent): Intent = when (intent.action) {
        // Only the extras Nuo knows go further.
        Intent.ACTION_INSERT -> CalendarRequest.intent(this, CalendarRequest.AskAdd).putExtras(EventFill.extras(intent))
        Intent.ACTION_SEND -> CalendarRequest.intent(this, runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull())
        Intent.ACTION_VIEW -> if (intent.data?.host != CalendarContract.AUTHORITY) CalendarRequest.intent(this, intent.data)
        // content://com.android.calendar/time/<milliseconds>
        else CalendarRequest.intent(this, CalendarRequest.AskDay).apply {
            intent.data?.lastPathSegment?.toLongOrNull()
                ?.let { runCatching { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }.getOrNull() }
                ?.takeIf { it.year in 1900..2200 }
                ?.let { putExtra(CalendarRequest.ExtraDay, it.toEpochDay()) }
        }
        else -> CalendarRequest.intent(this, CalendarRequest.AskDay)
    }
}
