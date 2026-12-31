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
import com.alayshoo.nuo.MainActivity
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.NotesJson
import com.alayshoo.nuo.server.SharedNotes
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteShelf
import com.alayshoo.nuo.ui.notes.NoteTint
import com.alayshoo.nuo.ui.parcels.Parcel
import com.alayshoo.nuo.ui.parcels.headline
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.concurrent.thread

/** What a tap on the notes widget asks for: a note by the server's id, a new one, or the Notes tab. */
object NoteRequest {
    private const val Extra = "com.alayshoo.nuo.NOTE"
    /** Asks for a new note. */
    const val New = Long.MIN_VALUE
    /** Asks for the Notes tab, as it was. */
    const val Tab = 0L

    fun of(intent: Intent?): Long? = intent?.takeIf { it.hasExtra(Extra) }?.getLongExtra(Extra, Tab)

    /** As [CalendarRequest.intent]: the launcher icon's intent, with a request. */
    fun intent(context: Context, note: Long?): Intent =
        Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .apply { if (note != null) putExtra(Extra, note) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** What a row fills in. */
    fun fill(note: Long): Intent = Intent().putExtra(Extra, note)
}

/**
 * What the notes widget shows: the notes on the wall, pinned first, then
 * the latest changed, each cut to what a card can show.
 */
data class WidgetNotes(val notes: List<Card>) {
    data class Card(
        val id: Long,
        val title: String,
        val body: String,
        /** The first lines still to do. */
        val open: List<String>,
        /** How many more there are to do than [open] shows. */
        val more: Int,
        val ticked: Int,
        val list: Boolean,
        val tint: NoteTint?,
        val pinned: Boolean,
        /** The parcel it tracks, without its link and what its carrier asked for, and with only the latest of its history. */
        val parcel: Parcel? = null,
    )

    fun json(): ByteArray = buildJsonObject {
        put("notes", JsonArray(notes.map { c ->
            buildJsonObject {
                put("id", c.id); put("title", c.title); put("body", c.body)
                put("open", JsonArray(c.open.map(::JsonPrimitive))); put("more", c.more); put("ticked", c.ticked)
                put("list", c.list); put("tint", c.tint?.let(NotesJson::tintName)); put("pinned", c.pinned)
                c.parcel?.let { put("parcel", NotesJson.parcel(it)) }
            }
        }))
    }.toString().toByteArray()

    companion object {
        /** As many as a tall widget shows; what it can't, it doesn't need. */
        const val MaxNotes = 16
        private const val MaxBody = 400
        private const val MaxLines = 8
        private const val MaxLine = 120

        fun of(all: List<Note>): WidgetNotes = WidgetNotes(
            all.filter { it.shelf == NoteShelf.Notes && !it.isBlank }
                .sortedWith(compareByDescending<Note> { it.pinned }.thenByDescending { it.edited })
                .take(MaxNotes)
                .map { n ->
                    val open = n.items.filter { !it.done && it.text.isNotBlank() }
                    Card(
                        // As the app knows it: a note made offline keeps its stand-in there (see OfflineNotes.shown).
                        id = n.id,
                        title = n.title.take(MaxLine),
                        body = n.body.take(MaxBody),
                        open = open.take(MaxLines).map { it.text.take(MaxLine) },
                        more = (open.size - MaxLines).coerceAtLeast(0),
                        ticked = n.items.count { it.done },
                        list = n.isList,
                        tint = n.tint,
                        pinned = n.pinned,
                        parcel = n.parcel?.let { p -> p.copy(url = null, details = emptyMap(), needs = null, wasPinned = null, events = p.events.take(1)) },
                    )
                },
        )

        fun parse(plain: ByteArray): WidgetNotes? = runCatching {
            val o = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            WidgetNotes(o.getValue("notes").jsonArray.map { it.jsonObject }.map { c ->
                fun s(k: String) = (c[k] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                Card(
                    c.getValue("id").jsonPrimitive.long, s("title"), s("body"),
                    c.getValue("open").jsonArray.map { it.jsonPrimitive.content }, c.getValue("more").jsonPrimitive.int,
                    c.getValue("ticked").jsonPrimitive.int, c.getValue("list").jsonPrimitive.content.toBoolean(),
                    NotesJson.tint(s("tint").ifEmpty { null }), c.getValue("pinned").jsonPrimitive.content.toBoolean(),
                    (c["parcel"] as? JsonObject)?.let(NotesJson::parcel),
                )
            })
        }.getOrNull()
    }
}

/**
 * [headline] as the widget says it. What it has can be days old, as only the
 * app fills it: out for delivery on an earlier day isn't "Arrives today".
 */
internal fun Parcel.widgetHeadline(now: LocalDateTime, zone: ZoneId): String {
    val said = checkedAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    return if (stage == "out_for_delivery" && said != null && said < now.toLocalDate()) "Out for delivery" else headline(now)
}

/**
 * The notes on the Home Screen. Like the agenda, it draws from the open
 * bucket alone, which the app fills as notes change and sync. With a parcel
 * on it, it redraws at midnight too, as "Arrives tomorrow" becomes today.
 */
class NotesWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ActionRedraw, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED -> off { draw(context) }
            else -> super.onReceive(context, intent)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = off { draw(context) }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = off { draw(context) }

    override fun onEnabled(context: Context) { placed?.invoke() }

    override fun onDisabled(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(redrawIntent(context))
        off { WidgetNotesShared.orNull(context)?.clear() }
    }

    private fun off(work: () -> Unit) {
        val pending: BroadcastReceiver.PendingResult? = goAsync()
        thread(name = "nuo-notes-widget") {
            try { runCatching(work) } finally { pending?.finish() }
        }
    }

    companion object {
        private const val ActionRedraw = "com.alayshoo.nuo.NOTES_WIDGET_REDRAW"
        private const val RetryAfterMs = 60_000L

        internal val drawing = Any()

        /** Called when the first one is placed, while the app is running. */
        @Volatile
        var placed: (() -> Unit)? = null

        private fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, NotesWidget::class.java)) ?: IntArray(0)

        fun isPlaced(context: Context) = ids(context).isNotEmpty()

        /** Draws every one from the bucket; while the phone is locked, tried again each minute it's awake. */
        fun draw(context: Context): Unit = synchronized(drawing) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val notes = try {
                WidgetNotesShared.orNull(context)?.read()
            } catch (e: BucketLocked) {
                context.getSystemService(AlarmManager::class.java)
                    .set(AlarmManager.RTC, System.currentTimeMillis() + RetryAfterMs, redrawIntent(context))
                return
            }
            val zone = ZoneId.systemDefault()
            val now = LocalDateTime.now(zone)
            val manager = AppWidgetManager.getInstance(context)
            for (id in ids) {
                manager.updateAppWidget(id, NotesWidgetViews.of(context, id, notes, now, zone))
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 31) manager.notifyAppWidgetViewDataChanged(id, R.id.notes_list)
            }
            // As the agenda's: not a wake-up, and in the shortest window Android gives.
            if (notes?.notes.orEmpty().any { it.parcel != null }) context.getSystemService(AlarmManager::class.java).setWindow(
                AlarmManager.RTC, now.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() + 1_000, 10 * 60_000L, redrawIntent(context),
            )
        }

        private fun redrawIntent(context: Context) = PendingIntent.getBroadcast(
            context, 0, Intent(context, NotesWidget::class.java).setAction(ActionRedraw),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** The notes' part of the open bucket: filled by the app, read by the widget. */
class WidgetNotesShared(private val context: Context, private val bucket: OpenBucket) : SharedNotes {
    @Volatile
    override var owed = false
        private set

    /** Kept only while there is a widget to show it. */
    override fun publish(notes: List<Note>): Unit = synchronized(NotesWidget.drawing) {
        if (!NotesWidget.isPlaced(context)) { bucket.clear(); owed = false; return }
        try {
            bucket.write(WidgetNotes.of(notes).json())
            owed = false
        } catch (e: Exception) {
            // Most likely the phone locked first: the last copy stays until Nuo is next in front.
            owed = true
        }
        NotesWidget.draw(context)
    }

    override fun clear(): Unit = synchronized(NotesWidget.drawing) {
        bucket.clear()
        owed = false
        NotesWidget.draw(context)
    }

    /** @throws BucketLocked */
    fun read(): WidgetNotes? = bucket.read()?.let(WidgetNotes::parse)

    companion object {
        /** Null before Android 9, which has no widget. */
        fun orNull(context: Context): WidgetNotesShared? =
            KeystoreOpenBucket.orNull(context, "notes")?.let { WidgetNotesShared(context.applicationContext, it) }
    }
}

