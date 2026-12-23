package com.alayshoo.nuo.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.SharedCalendar
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread

/** What a tap on the widget asks the app for: a day, or a new event on it. */
data class CalendarRequest(val day: LocalDate?, val add: Boolean) {
    companion object {
        const val ActionDay = "com.alayshoo.nuo.CALENDAR_DAY"
        const val ActionAdd = "com.alayshoo.nuo.CALENDAR_ADD"
        const val ExtraDay = "day"

        fun of(intent: Intent?): CalendarRequest? = when (intent?.action) {
            ActionDay -> CalendarRequest(
                intent.getLongExtra(ExtraDay, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() },
                add = false,
            )
            ActionAdd -> CalendarRequest(null, add = true)
            else -> null
        }
    }
}

/**
 * The agenda on the Home Screen. It draws from the open bucket alone, which
 * the app fills when it syncs, and never touches the server or the app's own
 * keys. It redraws when the app writes, at midnight, and when its size or
 * the phone's clock changes.
 */
class CalendarWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ActionRedraw -> redraw(context, intent.getIntExtra(ExtraAttempt, 0))
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED -> redraw(context)
            else -> super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = redraw(context)

    /** The first one was placed: with the app open behind, it can be filled right away. */
    override fun onEnabled(context: Context) { placed?.invoke() }

    /** The last one was removed: nothing needs the bucket any more. */
    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(redrawIntent(context, 0))
        off { WidgetCalendar.orNull(context)?.clear() }
    }

    private fun redraw(context: Context, attempt: Int = 0) = off { draw(context, attempt) }

    /** Reading the bucket asks the Keystore, which can take a while: off the main thread. */
    private fun off(work: () -> Unit) {
        val pending: BroadcastReceiver.PendingResult? = goAsync()
        thread(name = "nuo-widget") {
            try { runCatching(work) } finally { pending?.finish() }
        }
    }

    companion object {
        private const val ActionRedraw = "com.alayshoo.nuo.WIDGET_REDRAW"
        private const val ExtraAttempt = "attempt"

        /** Called when the first widget is placed, while the app is running. */
        @Volatile
        var placed: (() -> Unit)? = null

        private fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, CalendarWidget::class.java)) ?: IntArray(0)

        fun isPlaced(context: Context) = ids(context).isNotEmpty()

        /**
         * Draws every widget from the bucket. While the phone is locked that
         * can't be read, as at midnight: what is drawn stays, and it is tried
         * again soon after, whenever the phone is awake.
         */
        fun draw(context: Context, attempt: Int = 0) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val days = try {
                WidgetCalendar.orNull(context)?.read()
            } catch (e: BucketLocked) {
                redrawAt(context, System.currentTimeMillis() + minOf(1L shl attempt.coerceIn(0, 5), 30L) * 60_000, attempt + 1)
                return
            }
            val home = ZoneId.systemDefault()
            val today = LocalDate.now(home)
            val manager = AppWidgetManager.getInstance(context)
            for (id in ids) {
                manager.updateAppWidget(id, WidgetViews.of(context, id, days, today, home, isWide(manager.getAppWidgetOptions(id))))
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 31) manager.notifyAppWidgetViewDataChanged(id, R.id.widget_list)
            }
            redrawAt(context, today.plusDays(1).atStartOfDay(home).toInstant().toEpochMilli() + 1_000, 0)
        }

        /** Room for a column of days beside the cards. */
        fun isWide(options: Bundle?) = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0) >= WideFrom

        private const val WideFrom = 250

        /** Not a wake-up: due while the phone sleeps, it comes when the phone next wakes. */
        private fun redrawAt(context: Context, at: Long, attempt: Int) =
            context.getSystemService(AlarmManager::class.java).set(AlarmManager.RTC, at, redrawIntent(context, attempt))

        private fun redrawIntent(context: Context, attempt: Int) = PendingIntent.getBroadcast(
            context, 0, Intent(context, CalendarWidget::class.java).setAction(ActionRedraw).putExtra(ExtraAttempt, attempt),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** The calendar's part of the open bucket: filled by the app, read by the widget. */
class WidgetCalendar(private val context: Context, private val bucket: OpenBucket) : SharedCalendar {
    private val prefs = context.getSharedPreferences("widget", Context.MODE_PRIVATE)

    override var hideTitles: Boolean
        get() = prefs.getBoolean("hide_titles", false)
        set(value) { prefs.edit().putBoolean("hide_titles", value).apply() }

    /** Kept only while there is a widget to show it. */
    override fun publish(snapshot: CalendarSnapshot) {
        if (!CalendarWidget.isPlaced(context)) return bucket.clear()
        val home = ZoneId.systemDefault()
        try {
            bucket.write(WidgetDays.of(snapshot, LocalDate.now(home), home, hideTitles).json())
        } catch (e: Exception) {
            // Better none than one from before a change, such as titles hidden since.
            bucket.clear()
        }
        CalendarWidget.draw(context)
    }

    override fun clear() {
        bucket.clear()
        CalendarWidget.draw(context)
    }

    /** @throws BucketLocked */
    fun read(): WidgetDays? = bucket.read()?.let(WidgetDays::parse)

    companion object {
        /** Null before Android 9, which has no widget. */
        fun orNull(context: Context): WidgetCalendar? =
            KeystoreOpenBucket.orNull(context, "calendar")?.let { WidgetCalendar(context.applicationContext, it) }
    }
}
