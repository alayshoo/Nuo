package com.alayshoo.nuo.widget

import com.alayshoo.nuo.ui.calendar.of
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.alayshoo.nuo.MainActivity
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.SharedCalendar
import com.alayshoo.nuo.ui.calendar.EventFill
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread

/** What a tap on the widget, or another app, asks for: a day; a new event, filled in with [event] when there's one to add; or an .ics [file] to import. */
data class CalendarRequest(val day: LocalDate?, val add: Boolean, val event: EventFill? = null, val file: Uri? = null) {
    companion object {
        const val ExtraAsk = "com.alayshoo.nuo.CALENDAR"
        const val AskDay = "day"
        const val AskAdd = "add"
        private const val AskFile = "file"
        const val ExtraDay = "day"

        fun of(intent: Intent?): CalendarRequest? = when (intent?.getStringExtra(ExtraAsk)) {
            AskDay -> CalendarRequest(
                intent.getLongExtra(ExtraDay, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }?.let { runCatching { LocalDate.ofEpochDay(it) }.getOrNull() },
                add = false,
            )
            AskAdd -> {
                val home = ZoneId.systemDefault()
                val event = EventFill.of(intent, home)
                CalendarRequest(event?.day(home), add = true, event)
            }
            // Only what another app hands over, never a path. Empty when there's none to read, which the import page says.
            AskFile -> CalendarRequest(null, add = false, file = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.takeIf { it.scheme == "content" } ?: Uri.EMPTY)
            else -> null
        }

        /**
         * Opens the app to import an .ics [file]. It goes as clip data, which hands on the leave to read it
         * while keeping the intent the icon's, as below.
         */
        fun intent(context: Context, file: Uri?): Intent = intent(context, AskFile).apply {
            if (file?.scheme != "content") return@apply
            clipData = ClipData.newRawUri(null, file)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        /**
         * Opens the app with a request. The same intent as the launcher icon's but for its extras, and back to
         * the app if it's open: an action of its own would make the icon start a second Nuo on top of the
         * first, with its own session.
         */
        fun intent(context: Context, ask: String): Intent =
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .putExtra(ExtraAsk, ask)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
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
            ActionRedraw -> redraw(context)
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
        context.getSystemService(AlarmManager::class.java).cancel(redrawIntent(context))
        off { WidgetCalendar.orNull(context)?.clear() }
    }

    private fun redraw(context: Context) = off { draw(context) }

    /** Reading the bucket asks the Keystore, which can take a while: off the main thread. */
    private fun off(work: () -> Unit) {
        val pending: BroadcastReceiver.PendingResult? = goAsync()
        thread(name = "nuo-widget") {
            try { runCatching(work) } finally { pending?.finish() }
        }
    }

    companion object {
        private const val ActionRedraw = "com.alayshoo.nuo.WIDGET_REDRAW"
        private const val RetryAfterMs = 60_000L

        /** Held from reading or changing the bucket until it's drawn, so an older draw can't land on a newer one. */
        internal val drawing = Any()

        /** Called when the first widget is placed, while the app is running. */
        @Volatile
        var placed: (() -> Unit)? = null

        private fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, CalendarWidget::class.java)) ?: IntArray(0)

        fun isPlaced(context: Context) = ids(context).isNotEmpty()

        /**
         * Draws every widget from the bucket. While the phone is locked that
         * can't be read, as at midnight: what is drawn stays, and it is tried
         * again each minute the phone is awake, so it's soon right once unlocked.
         */
        fun draw(context: Context) = synchronized(drawing) { drawNow(context) }

        private fun drawNow(context: Context) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val days = try {
                WidgetCalendar.orNull(context)?.read()
            } catch (e: BucketLocked) {
                context.getSystemService(AlarmManager::class.java)
                    .set(AlarmManager.RTC, System.currentTimeMillis() + RetryAfterMs, redrawIntent(context))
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
            // Not a wake-up: due while the phone sleeps, it comes when the phone next wakes. A window, as a plain
            // alarm set this far ahead may come an hour or more late; ten minutes is the least Android gives.
            context.getSystemService(AlarmManager::class.java).setWindow(
                AlarmManager.RTC, today.plusDays(1).atStartOfDay(home).toInstant().toEpochMilli() + 1_000, 10 * 60_000L, redrawIntent(context),
            )
        }

        /** Room for a column of days beside the cards. */
        fun isWide(options: Bundle?) = (options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH) ?: 0) >= WideFrom

        private const val WideFrom = 250

        private fun redrawIntent(context: Context) = PendingIntent.getBroadcast(
            context, 0, Intent(context, CalendarWidget::class.java).setAction(ActionRedraw),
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

    @Volatile
    override var owed = false
        private set

    /** Kept only while there is a widget to show it. */
    override fun publish(snapshot: CalendarSnapshot): Unit = synchronized(CalendarWidget.drawing) {
        if (!CalendarWidget.isPlaced(context)) return empty()
        val home = ZoneId.systemDefault()
        val hide = hideTitles
        val shown = snapshot.calendars.filter { !it.hidden }.map { it.id.toString() }.toSet()
        try {
            val days = WidgetDays.of(snapshot, LocalDate.now(home), home, hide).json()
            // Noted first: what the bucket may hold is never understated.
            note(titles = !hide || hasTitles, shown + calendarsIn)
            bucket.write(days)
            note(titles = !hide, shown)
            owed = false
        } catch (e: Exception) {
            // Most likely the phone was locked before the sync came back. The last copy stays, to be replaced
            // when Nuo is next in front, unless it has something that has been hidden or removed since.
            if ((hide && hasTitles) || !shown.containsAll(calendarsIn)) empty()
            owed = true
        }
        CalendarWidget.draw(context)
    }

    override fun clear(): Unit = synchronized(CalendarWidget.drawing) {
        empty()
        CalendarWidget.draw(context)
    }

    /** Whether the bucket has titles in it, and which calendars' events: known without opening it. */
    private val hasTitles get() = prefs.getBoolean("has_titles", false)
    private val calendarsIn: Set<String> get() = prefs.getStringSet("calendars_in", null)?.toSet().orEmpty()

    private fun note(titles: Boolean, calendars: Set<String>) =
        prefs.edit().putBoolean("has_titles", titles).putStringSet("calendars_in", calendars).apply()

    private fun empty() {
        bucket.clear()
        note(titles = false, emptySet())
        owed = false
    }

    /** @throws BucketLocked */
    fun read(): WidgetDays? = bucket.read()?.let(WidgetDays::parse)

    companion object {
        /** Null before Android 9, which has no widget. */
        fun orNull(context: Context): WidgetCalendar? =
            KeystoreOpenBucket.orNull(context, "calendar")?.let { WidgetCalendar(context.applicationContext, it) }
    }
}
