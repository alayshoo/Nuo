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
                items(widgetRows(days, today, home, wide)).forEachIndexed { i, it -> items.addItem(i.toLong(), item(context, it, wide)) }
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

    /**
     * One item of the list: a row, and with it the [second] card of a day whose
     * first is a task. A task is shorter than the day beside it, so an item of
     * its own would leave a gap before the next.
     */
    data class Item(val row: WidgetRow, val second: WidgetRow.Card? = null)

    fun items(rows: List<WidgetRow>): List<Item> = buildList {
        var i = 0
        while (i < rows.size) {
            val row = rows[i++]
            val second = (rows.getOrNull(i) as? WidgetRow.Card)?.takeIf { row is WidgetRow.Card && row.task && row.lead != null && it.lead == null }
            if (second != null) i++
            add(Item(row, second))
        }
    }

    fun item(context: Context, item: Item, wide: Boolean): RemoteViews = row(context, item.row, wide).apply {
        item.second?.let { addView(R.id.widget_second, row(context, it, wide = false).apply { setViewPadding(R.id.widget_row, 0, (4 * context.resources.displayMetrics.density).toInt(), 0, 0) }) }
    }

    /** The three layouts [row] picks from: a heading, a card, a note. */
    const val RowLayouts = 3

    private fun row(context: Context, row: WidgetRow, wide: Boolean): RemoteViews = when (row) {
        is WidgetRow.Heading -> RemoteViews(context.packageName, R.layout.widget_heading).apply {
            setTextViewText(R.id.widget_heading, row.text)
            onDay(R.id.widget_heading, row.day)
        }
        is WidgetRow.Note -> RemoteViews(context.packageName, R.layout.widget_note).apply {
            setTextViewText(R.id.widget_note, row.text)
            onDay(R.id.widget_note, null)
        }
        is WidgetRow.Free -> card(context, row.day, row.lead, wide, R.id.widget_free)
        // Tasks are outlined capsules with their tick; events, filled boxes.
        is WidgetRow.Card -> if (row.task) task(context, row, wide) else card(context, row.day, row.lead, wide, R.id.widget_card).apply {
            setInt(R.id.widget_box, "setColorFilter", row.tint.color.toArgb())
            setTextViewText(R.id.widget_card_title, row.title)
            setTextColor(R.id.widget_card_title, row.tint.ink.toArgb())
            setTextColor(R.id.widget_card_line, row.tint.ink.copy(alpha = 0.82f).toArgb())
            setTextViewText(R.id.widget_card_line, row.line.orEmpty())
            show(R.id.widget_card_line, row.line != null)
        }
    }

    private fun task(context: Context, row: WidgetRow.Card, wide: Boolean) = card(context, row.day, row.lead, wide, R.id.widget_task).apply {
        val alpha = if (row.done) DoneAlpha else 255
        setInt(R.id.widget_capsule, "setColorFilter", row.tint.color.toArgb())
        setInt(R.id.widget_capsule, "setImageAlpha", alpha)
        setImageViewResource(R.id.widget_tick, if (row.done) R.drawable.widget_tick_done else R.drawable.widget_tick)
        setInt(R.id.widget_tick, "setColorFilter", row.tint.color.toArgb())
        setInt(R.id.widget_tick, "setImageAlpha", alpha)
        show(R.id.widget_check, row.done)
        setInt(R.id.widget_check, "setColorFilter", row.tint.ink.toArgb())
        setInt(R.id.widget_check, "setImageAlpha", alpha)
        setTextViewText(R.id.widget_task_title, row.title)
        setInt(R.id.widget_task_title, "setPaintFlags", if (row.done) StrikeThrough else Plain)
        // By name from Android 12, so it follows the phone's dark theme with no redraw.
        val ink = if (row.done) R.color.widget_task_done else R.color.widget_title
        if (Build.VERSION.SDK_INT >= 31) setColor(R.id.widget_task_title, "setTextColor", ink)
        else setTextColor(R.id.widget_task_title, context.getColor(ink))
        setTextViewText(R.id.widget_task_due, row.line.orEmpty())
        show(R.id.widget_task_due, row.line != null)
    }

    /** A row with its day, showing [part] of the three it can: a free day, an event or a task. */
    private fun card(context: Context, day: LocalDate, lead: Lead?, wide: Boolean, part: Int) = RemoteViews(context.packageName, R.layout.widget_card).apply {
        for (id in intArrayOf(R.id.widget_free, R.id.widget_card, R.id.widget_task)) show(id, id == part)
        // The launcher reuses rows: what was in this one goes first.
        removeAllViews(R.id.widget_second)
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
        CalendarRequest.intent(context, ask),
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
            private var rows = emptyList<WidgetViews.Item>()
            private var wide = false

            override fun onDataSetChanged() {
                val home = ZoneId.systemDefault()
                // Locked: what was read last stays.
                val days = try { WidgetCalendar.orNull(applicationContext)?.read() } catch (e: BucketLocked) { return }
                wide = CalendarWidget.isWide(AppWidgetManager.getInstance(applicationContext).getAppWidgetOptions(id))
                rows = WidgetViews.items(widgetRows(days, LocalDate.now(home), home, wide))
            }

            override fun onCreate() {}
            override fun onDestroy() {}
            override fun getCount() = rows.size
            override fun getViewAt(i: Int): RemoteViews? = rows.getOrNull(i)?.let { WidgetViews.item(applicationContext, it, wide) }
            override fun getLoadingView(): RemoteViews? = null
            override fun getViewTypeCount() = WidgetViews.RowLayouts
            override fun getItemId(i: Int) = i.toLong()
            override fun hasStableIds() = false
        }
    }
}
