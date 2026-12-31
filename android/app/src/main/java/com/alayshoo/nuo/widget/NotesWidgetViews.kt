package com.alayshoo.nuo.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.parcels.steps
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The notes widget as the launcher draws it. Its own colours are the
 * system's Material roles, as the agenda's; a note's card keeps the app's
 * colour for it, by day and by night.
 */
object NotesWidgetViews {
    fun of(context: Context, id: Int, notes: WidgetNotes?, now: LocalDateTime, zone: ZoneId): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_notes).apply {
            if (Build.VERSION.SDK_INT >= 31) {
                val items = RemoteViews.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(1)
                notes?.notes.orEmpty().forEach { items.addItem(it.id, card(context, it, now, zone)) }
                setRemoteAdapter(R.id.notes_list, items.build())
            } else {
                @Suppress("DEPRECATION")
                setRemoteAdapter(R.id.notes_list, Intent(context, NotesRowsService::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id).setData(Uri.parse("nuo:notes-widget/$id")))
            }
            setEmptyView(R.id.notes_list, R.id.notes_empty)
            setTextViewText(R.id.notes_empty, context.getString(if (notes == null) R.string.widget_open else R.string.widget_notes_none))
            setPendingIntentTemplate(R.id.notes_list, open(context, null, 11, fillIn = true))
            setOnClickPendingIntent(R.id.notes_empty, open(context, NoteRequest.Tab, 12))
            setOnClickPendingIntent(R.id.notes_add, open(context, NoteRequest.New, 13))
        }

    fun card(context: Context, c: WidgetNotes.Card, now: LocalDateTime, zone: ZoneId): RemoteViews = RemoteViews(context.packageName, R.layout.widget_note_card).apply {
        val ink = Ink(context, c)
        ink.fill(this, R.id.note_bg)
        setTextViewText(R.id.note_title, c.title)
        show(R.id.note_title, c.title.isNotBlank())
        show(R.id.note_pin, c.pinned)
        show(R.id.note_head, c.title.isNotBlank() || c.pinned)
        ink.text(this, R.id.note_title)
        ink.image(this, R.id.note_pin)
        // A plain note shows its text; a list, its first lines still to do and how many are done.
        setTextViewText(R.id.note_body, c.body)
        show(R.id.note_body, !c.list && c.body.isNotBlank())
        ink.text(this, R.id.note_body)
        removeAllViews(R.id.note_lines)
        if (c.list) {
            c.open.forEach { line ->
                addView(R.id.note_lines, RemoteViews(context.packageName, R.layout.widget_note_line).apply {
                    setTextViewText(R.id.note_line_text, line)
                    ink.text(this, R.id.note_line_text)
                    ink.image(this, R.id.note_line_box)
                })
            }
        }
        show(R.id.note_lines, c.list && c.open.isNotEmpty())
        val tail = listOfNotNull(
            c.more.takeIf { c.list && it > 0 }?.let { "+ $it more" },
            c.ticked.takeIf { c.list && it > 0 }?.let { if (it == 1) "+ 1 ticked item" else "+ $it ticked items" },
        ).joinToString("  ·  ")
        setTextViewText(R.id.note_ticked, tail)
        show(R.id.note_ticked, tail.isNotEmpty())
        ink.text(this, R.id.note_ticked, quiet = true)
        // Its parcel, in a box of its own set in the card; alone in it when the note has no words.
        val parcel = c.parcel
        val headline = parcel?.widgetHeadline(now, zone)
        val bare = parcel != null && c.title.isBlank() && c.body.isBlank() && c.open.isEmpty() && tail.isEmpty()
        show(R.id.note_words, !bare)
        show(R.id.note_parcel, parcel != null)
        if (parcel != null) {
            val side = (8 * context.resources.displayMetrics.density).toInt()
            setViewPadding(R.id.note_parcel, side, if (bare) side else 0, side, side)
            setTextViewText(R.id.note_parcel_text, headline)
            ink.box(this, R.id.note_parcel_bg)
            ink.text(this, R.id.note_parcel_text)
            ink.image(this, R.id.note_parcel_icon)
            Steps.forEachIndexed { i, step ->
                ink.image(this, step)
                setInt(step, "setImageAlpha", if (i < parcel.steps) 255 else RestAlpha)
            }
        }
        setOnClickFillInIntent(R.id.note_row, NoteRequest.fill(c.id))
        setContentDescription(R.id.note_row, listOf(c.title, c.body, c.open.joinToString(", "), parcel?.let { "Parcel: $headline, step ${it.steps} of 4" }.orEmpty()).filter { it.isNotBlank() }.joinToString(". "))
    }

    /**
     * A card's colours. From Android 12 both the day's and the night's go
     * with the widget, so it follows the phone's dark theme with no redraw;
     * before, the ones for now.
     */
    private class Ink(private val context: Context, c: WidgetNotes.Card) {
        private val tint = c.tint
        private val modern = Build.VERSION.SDK_INT >= 31
        private val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        private fun bg(dark: Boolean) = tint?.card(Color.Unspecified, dark)?.toArgb()
        private fun ink(dark: Boolean, quiet: Boolean) = (if (dark) LightInk else DarkInk).let { if (quiet) it and 0x00FFFFFF or (0xB8 shl 24) else it }

        fun fill(v: RemoteViews, id: Int) = paint(v, id, "setColorFilter", bg(false), bg(true), R.color.widget_note_plain)

        /** The box set in the card, as on the wall (ParcelBox): paler than the card by day, deeper by night. */
        fun box(v: RemoteViews, id: Int) = paint(v, id, "setColorFilter", inset(false), inset(true), R.color.widget_surface)

        // Mixed here, as the launcher's colour filter would lay a see-through colour over the shape's white.
        private fun inset(dark: Boolean) = tint?.card(Color.Unspecified, dark)
            ?.let { (if (dark) Color(0xFF0C0C0B).copy(alpha = 0.42f) else Color.White.copy(alpha = 0.62f)).compositeOver(it).toArgb() }

        fun text(v: RemoteViews, id: Int, quiet: Boolean = false) =
            paint(v, id, "setTextColor", ink(false, quiet).takeIf { tint != null }, ink(true, quiet).takeIf { tint != null }, if (quiet) R.color.widget_quiet else R.color.widget_title)

        fun image(v: RemoteViews, id: Int) =
            paint(v, id, "setColorFilter", ink(false, false).takeIf { tint != null }, ink(true, false).takeIf { tint != null }, R.color.widget_title)

        /** [day] and [dark] for a coloured note; [plain], the phone's own, for one with none. */
        private fun paint(v: RemoteViews, id: Int, method: String, day: Int?, dark: Int?, plain: Int) {
            if (modern) {
                if (day != null && dark != null) v.setColorInt(id, method, day, dark) else v.setColor(id, method, plain)
            } else {
                v.setInt(id, method, (if (night) dark else day) ?: context.getColor(plain))
            }
        }
    }

    private fun RemoteViews.show(id: Int, shown: Boolean) = setViewVisibility(id, if (shown) View.VISIBLE else View.GONE)

    private fun open(context: Context, note: Long?, code: Int, fillIn: Boolean = false): PendingIntent = PendingIntent.getActivity(
        context, code,
        NoteRequest.intent(context, note),
        PendingIntent.FLAG_UPDATE_CURRENT or if (!fillIn) PendingIntent.FLAG_IMMUTABLE else if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
    )

    private val Steps = intArrayOf(R.id.note_parcel_step_1, R.id.note_parcel_step_2, R.id.note_parcel_step_3, R.id.note_parcel_step_4)
    /** A step still to come. */
    private const val RestAlpha = 54

    /** On a coloured card, as the app writes: near-black by day, near-white on the deep shades of night. */
    private const val DarkInk = 0xFF141414.toInt()
    private const val LightInk = 0xFFF1F1EE.toInt()
}

/** The cards before Android 12, where the launcher asks for them one at a time. */
class NotesRowsService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = object : RemoteViewsFactory {
        private var cards = emptyList<WidgetNotes.Card>()

        override fun onDataSetChanged() {
            cards = try { WidgetNotesShared.orNull(applicationContext)?.read()?.notes.orEmpty() } catch (e: BucketLocked) { return }
        }

        override fun onCreate() {}
        override fun onDestroy() {}
        override fun getCount() = cards.size
        override fun getViewAt(i: Int): RemoteViews? = cards.getOrNull(i)?.let { NotesWidgetViews.card(applicationContext, it, LocalDateTime.now(), ZoneId.systemDefault()) }
        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount() = 1
        override fun getItemId(i: Int) = cards.getOrNull(i)?.id ?: i.toLong()
        override fun hasStableIds() = true
    }
}
