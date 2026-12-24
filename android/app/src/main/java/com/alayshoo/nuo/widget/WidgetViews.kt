package com.alayshoo.nuo.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.compose.ui.graphics.toArgb
import com.alayshoo.nuo.MainActivity
import com.alayshoo.nuo.R
import java.time.LocalDate
import java.time.ZoneId

/**
 * The widget as the launcher draws it. Its own colours are the system's
 * Material roles, set in the layouts so they follow the wallpaper and dark
 * theme with no redraw; the cards keep the app's.
 */
object WidgetViews {
    fun of(context: Context, id: Int, days: WidgetDays?, today: LocalDate, home: ZoneId, wide: Boolean): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_calendar).apply {
            setTextViewText(R.id.widget_title, widgetTitle(today, wide))
            if (Build.VERSION.SDK_INT >= 31) {
                // The rows travel with the widget, so nothing is read again to scroll it.
                val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(false).setViewTypeCount(RowLayouts)
                widgetRows(days, today, home, wide).forEachIndexed { i, r -> items.addItem(i.toLong(), row(context, r, wide)) }
                setRemoteAdapter(R.id.widget_list, items.build())
            } else {
                @Suppress("DEPRECATION")
                setRemoteAdapter(R.id.widget_list, Intent(context, WidgetRowsService::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).setData(Uri.parse("nuo:widget/$id")))
            }
            setEmptyView(R.id.widget_list, R.id.widget_empty)
            // Rows fill in the day they're on.
            setPendingIntentTemplate(R.id.widget_list, open(context, CalendarRequest.AskDay, 1, fillIn = true))
            setOnClickPendingIntent(R.id.widget_title, open(context, CalendarRequest.AskDay, 2))
            setOnClickPendingIntent(R.id.widget_empty, open(context, CalendarRequest.AskDay, 2))
            setOnClickPendingIntent(R.id.widget_add, open(context, CalendarRequest.AskAdd, 3))
        }

    /** The three layouts [row] picks from: a heading, a card, a note. */
    const val RowLayouts = 3

    fun row(context: Context, row: WidgetRow, wide: Boolean): RemoteViews = when (row) {
        is WidgetRow.Heading -> RemoteViews(context.packageName, R.layout.widget_heading).apply {
            setTextViewText(R.id.widget_heading, row.text)
            onDay(R.id.widget_heading, row.day)
        }
        is WidgetRow.Note -> RemoteViews(context.packageName, R.layout.widget_note).apply {
            setTextViewText(R.id.widget_note, row.text)
            onDay(R.id.widget_note, null)
        }
        is WidgetRow.Free -> card(context, row.day, row.lead, wide).apply {
            setViewVisibility(R.id.widget_free, View.VISIBLE)
            setViewVisibility(R.id.widget_card, View.GONE)
        }
        is WidgetRow.Card -> card(context, row.day, row.lead, wide).apply {
            setViewVisibility(R.id.widget_free, View.GONE)
            setViewVisibility(R.id.widget_card, View.VISIBLE)
            // Tasks are capsules with their tick; events, rounded boxes.
            val shape = if (row.task) R.id.widget_capsule else R.id.widget_box
            show(R.id.widget_capsule, row.task)
            show(R.id.widget_box, !row.task)
            show(R.id.widget_tick, row.task)
            setInt(shape, "setColorFilter", row.tint.color.toArgb())
            setInt(shape, "setImageAlpha", if (row.done) DoneAlpha else 255)
            setImageViewResource(R.id.widget_tick, if (row.done) R.drawable.widget_tick_done else R.drawable.widget_tick)
            setInt(R.id.widget_tick, "setImageAlpha", if (row.done) DoneAlpha else 255)
            setTextViewText(R.id.widget_card_title, row.title)
            setTextColor(R.id.widget_card_title, row.tint.ink.toArgb())
            setTextColor(R.id.widget_card_line, row.tint.ink.copy(alpha = 0.82f).toArgb())
            setInt(R.id.widget_card_title, "setPaintFlags", if (row.done) StrikeThrough else Plain)
            setTextViewText(R.id.widget_card_line, row.line.orEmpty())
            show(R.id.widget_card_line, row.line != null)
        }
    }

    private fun card(context: Context, day: LocalDate, lead: Lead?, wide: Boolean) = RemoteViews(context.packageName, R.layout.widget_card).apply {
        show(R.id.widget_lead, wide)
        show(R.id.widget_today, lead?.today == true)
        show(R.id.widget_day, lead?.today == false)
        if (lead != null) {
            setTextViewText(if (lead.today) R.id.widget_today_name else R.id.widget_day_name, lead.weekday)
            setTextViewText(if (lead.today) R.id.widget_today_number else R.id.widget_day_number, lead.number)
        }
        // A new day stands a little apart from the one before.
        val px = context.resources.displayMetrics.density
        setViewPadding(R.id.widget_row, 0, if (lead != null) (6 * px).toInt() else 0, 0, (4 * px).toInt())
        onDay(R.id.widget_row, day)
    }

    private fun RemoteViews.show(id: Int, shown: Boolean) = setViewVisibility(id, if (shown) View.VISIBLE else View.GONE)

    private fun RemoteViews.onDay(id: Int, day: LocalDate?) =
        setOnClickFillInIntent(id, Intent().apply { day?.let { putExtra(CalendarRequest.ExtraDay, it.toEpochDay()) } })

    private fun open(context: Context, ask: String, code: Int, fillIn: Boolean = false): PendingIntent = PendingIntent.getActivity(
        context, code,
        // The same intent as the launcher icon's but for its extra, and back to the app if it's open: an
        // action of its own would make the icon start a second Nuo on top of the first, with its own session.
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .putExtra(CalendarRequest.ExtraAsk, ask)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        // Only the list's has blanks to fill in, and its activity is named, so it can't be sent elsewhere.
        PendingIntent.FLAG_UPDATE_CURRENT or if (!fillIn) PendingIntent.FLAG_IMMUTABLE else if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
    )

    /** As the app fades a task that's done: 45%. */
    private const val DoneAlpha = 115
    private const val Plain = android.graphics.Paint.ANTI_ALIAS_FLAG
    private const val StrikeThrough = Plain or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
}

/** The rows before Android 12, where the launcher asks for them one at a time. */
class WidgetRowsService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory {
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0)
        return object : RemoteViewsFactory {
            private var rows = emptyList<WidgetRow>()
            private var wide = false

            override fun onDataSetChanged() {
                val home = ZoneId.systemDefault()
                // Locked: what was read last stays.
                val days = try { WidgetCalendar.orNull(applicationContext)?.read() } catch (e: BucketLocked) { return }
                wide = CalendarWidget.isWide(AppWidgetManager.getInstance(applicationContext).getAppWidgetOptions(id))
                rows = widgetRows(days, LocalDate.now(home), home, wide)
            }

            override fun onCreate() {}
            override fun onDestroy() {}
            override fun getCount() = rows.size
            override fun getViewAt(i: Int): RemoteViews? = rows.getOrNull(i)?.let { WidgetViews.row(applicationContext, it, wide) }
            override fun getLoadingView(): RemoteViews? = null
            override fun getViewTypeCount() = WidgetViews.RowLayouts
            override fun getItemId(i: Int) = i.toLong()
            override fun hasStableIds() = false
        }
    }
}
