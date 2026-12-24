package com.alayshoo.nuo

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.alayshoo.nuo.ui.calendar.EventFill
import com.alayshoo.nuo.widget.CalendarRequest
import java.time.Instant
import java.time.ZoneId

/**
 * What makes Nuo a calendar app to Android: other apps' "Add to calendar",
 * a tap on a date or clock, and "open the calendar" arrive here. It shows
 * nothing and passes them on to [MainActivity], as the widget does, rather
 * than let that one be started inside another app's task: a second Nuo,
 * with its own session.
 */
class CalendarIntentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(passedOn(intent))
        finish()
    }

    private fun passedOn(intent: Intent): Intent = when (intent.action) {
        // Only the extras Nuo knows go further.
        Intent.ACTION_INSERT -> CalendarRequest.intent(this, CalendarRequest.AskAdd).putExtras(EventFill.extras(intent))
        // content://com.android.calendar/time/<milliseconds>
        Intent.ACTION_VIEW -> CalendarRequest.intent(this, CalendarRequest.AskDay).apply {
            intent.data?.lastPathSegment?.toLongOrNull()
                ?.let { runCatching { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }.getOrNull() }
                ?.takeIf { it.year in 1900..2200 }
                ?.let { putExtra(CalendarRequest.ExtraDay, it.toEpochDay()) }
        }
        else -> CalendarRequest.intent(this, CalendarRequest.AskDay)
    }
}
