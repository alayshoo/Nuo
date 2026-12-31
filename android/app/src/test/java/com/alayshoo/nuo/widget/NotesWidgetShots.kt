package com.alayshoo.nuo.widget

import android.appwidget.AppWidgetHostView
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.View.MeasureSpec.EXACTLY
import android.view.View.MeasureSpec.makeMeasureSpec
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.notes.DemoNotes
import com.alayshoo.nuo.ui.notes.Note
import com.alayshoo.nuo.ui.notes.NoteItem
import com.alayshoo.nuo.ui.notes.NoteTint
import com.alayshoo.nuo.ui.parcels.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The notes widget, from the views the launcher would get, in the system's
 * default palette. Run: ./gradlew :app:testDebugUnitTest --tests '*NotesWidgetShots*'
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class NotesWidgetShots {
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "notes-widget").apply { mkdirs() }
    private val now = LocalDateTime.of(2026, 12, 23, 10, 0)

    private val zone = ZoneOffset.UTC
    private val checked = now.minusHours(1).toInstant(zone).toEpochMilli()

    /** The demo wall, with a long shopping list and its parcels just asked about. */
    private val wall: List<Note> = DemoNotes.notes(now).map { n -> n.copy(parcel = n.parcel?.copy(checkedAt = checked)) }.map { n ->
        if (n.id != 1L) n else n.copy(items = listOf("Pão", "Oat milk", "Eggs", "Spinach").map { NoteItem(it) } + (1..18).map { NoteItem("Done $it", done = true) })
    }

    private fun shot(name: String, wDp: Int, hDp: Int, dark: Boolean = false, views: (Context, Boolean) -> RemoteViews): View {
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        val app = ApplicationProvider.getApplicationContext<Context>()
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val px = activity.resources.displayMetrics.density
        val w = (wDp * px).toInt()
        val h = (hDp * px).toInt()
        val host = object : AppWidgetHostView(activity) { override fun getDefaultView() = View(context) }
        host.setPadding(0, 0, 0, 0)
        activity.setContentView(FrameLayout(activity).apply { addView(host, FrameLayout.LayoutParams(w, h)) })
        // Applied as the host does on a phone: Robolectric's stand-in for updateAppWidget leaves out lists.
        host.addView(views(app, wDp >= 250).apply(activity, host))
        repeat(3) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            host.measure(makeMeasureSpec(w, EXACTLY), makeMeasureSpec(h, EXACTLY))
            host.layout(0, 0, w, h)
        }
        val margin = (16 * px).toInt()
        val bitmap = Bitmap.createBitmap(w + 2 * margin, h + 2 * margin, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(if (dark) 0xFF20262B.toInt() else 0xFF7E8F86.toInt())
            translate(margin.toFloat(), margin.toFloat())
            // Drawn in software, clipToOutline does nothing: clip as the phone does.
            val r = activity.resources.getDimension(android.R.dimen.system_app_widget_background_radius)
            clipPath(android.graphics.Path().apply { addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, android.graphics.Path.Direction.CW) })
            host.draw(this)
        }
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return host
    }

    private fun widget(notes: WidgetNotes?) = { c: Context, _: Boolean -> NotesWidgetViews.of(c, 1, notes, now, zone) }

    @Test
    fun wall() {
        val notes = WidgetNotes.parse(WidgetNotes.of(wall).json())!!
        // Pinned first, then the latest; nothing from the archive or the bin.
        assertEquals(setOf(1L, 2L, 12L, 13L, 14L), notes.notes.take(5).map { it.id }.toSet())
        assertEquals(12, notes.notes.size)
        assertEquals(18, notes.notes.first { it.id == 1L }.ticked)
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            val host = shot("${theme}_1_tall", 200, 440, dark, views = widget(notes))
            assertEquals(12, host.findViewById<android.widget.ListView>(R.id.notes_list).adapter.count)
            shot("${theme}_2_wide", 340, 320, dark, views = widget(notes))
        }
    }

    /** The open part has the parcel, but not its link or the postcode given for it. */
    @Test
    fun parcelIsKeptWithoutItsLink() {
        val whole = com.alayshoo.nuo.ui.notes.DemoParcels.phoneCase(now)
        val kept = WidgetNotes.of(listOf(Note(1, "Shoes", edited = now, parcel = whole.copy(url = "https://LINK", details = mapOf("postcode" to "POSTCODE"))))).json()
        for (s in listOf("LINK", "POSTCODE")) assertFalse(s, s in kept.decodeToString())
        assertEquals(whole.copy(wasPinned = null), WidgetNotes.parse(kept)!!.notes.single().parcel)
        // One kept before the widget had parcels still opens.
        val card = WidgetNotes.of(listOf(Note(1, "Shoes", edited = now)))
        assertFalse("parcel" in card.json().decodeToString())
        assertEquals(card, WidgetNotes.parse(card.json()))
    }

    @Test
    fun parcelWordsMoveWithTheDay() {
        fun said(p: Parcel, at: LocalDateTime) =
            WidgetNotes.parse(WidgetNotes.of(listOf(Note(1, "", edited = now, parcel = p))).json())!!.notes.single().parcel!!.widgetHeadline(at, zone)
        val coming = Parcel("X", stage = "in_transit", expected = LocalDate.of(2026, 12, 24), checkedAt = checked)
        assertEquals("Arrives tomorrow", said(coming, now))
        assertEquals("Arrives today", said(coming, now.plusDays(1)))
        assertEquals("On the way", said(coming, now.plusDays(2)))
        val out = coming.copy(stage = "out_for_delivery")
        assertEquals("Arrives today", said(out, now))
        assertEquals("Out for delivery", said(out, now.plusDays(1)))
        assertEquals("Looking it up", said(Parcel("X"), now))
        assertEquals("No news yet", said(Parcel("X", problem = "Not found"), now))
    }

    @Test
    fun parcels() {
        val p = Parcel("X", stage = "in_transit", expected = LocalDate.of(2026, 12, 24), checkedAt = checked)
        val notes = WidgetNotes.parse(WidgetNotes.of(listOf(
            // Nothing but its parcel, with and without a colour.
            Note(1, "", pinned = true, edited = now, parcel = p.copy(stage = "delivered")),
            Note(2, "", pinned = true, edited = now.minusHours(1), tint = NoteTint.entries.first(), parcel = p),
            Note(3, "Shoes", pinned = true, edited = now.minusHours(2), parcel = p.copy(stage = "out_for_delivery")),
            Note(4, "Lamp", pinned = true, edited = now.minusHours(3), parcel = Parcel("X")),
        )).json())!!
        assertEquals(4, notes.notes.size)
        for (dark in listOf(false, true)) shot("${if (dark) "dark" else "light"}_6_parcels", 200, 440, dark, views = widget(notes))
    }

    /** The launcher gives a row's view to another note as the list scrolls: nothing of the last one may stay. */
    private fun cards() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        fun card(n: Note) = NotesWidgetViews.card(app, WidgetNotes.of(listOf(n)).notes.single(), now, zone)
        val coming = Parcel("X", stage = "in_transit", expected = LocalDate.of(2026, 12, 24), checkedAt = checked)
        for (tint in listOf(null, NoteTint.entries.first())) {
            val row = card(Note(1, "", edited = now, tint = tint, parcel = coming)).apply(app, FrameLayout(app))
            fun shown(id: Int) = row.findViewById<View>(id).visibility == View.VISIBLE
            assertEquals("Arrives tomorrow", row.findViewById<android.widget.TextView>(R.id.note_parcel_text).text.toString())
            assertEquals("Parcel: Arrives tomorrow, step 2 of 4", row.contentDescription)
            val steps = listOf(R.id.note_parcel_step_1, R.id.note_parcel_step_2, R.id.note_parcel_step_3, R.id.note_parcel_step_4)
            assertEquals(listOf(true, true, false, false), steps.map { row.findViewById<android.widget.ImageView>(it).imageAlpha == 255 })
            assertEquals(listOf(true, false), listOf(shown(R.id.note_parcel), shown(R.id.note_words)))
            card(Note(2, "Milk", edited = now, tint = tint)).reapply(app, row)
            assertEquals(listOf(false, true), listOf(shown(R.id.note_parcel), shown(R.id.note_words)))
        }
    }

    @Test
    fun parcelCard() = cards()

    /** Before Android 12, where the colours are picked as it's drawn. */
    @Test
    @Config(sdk = [28])
    fun parcelCardOnAndroid9() = cards()

    @Test
    fun emptyAndPreview() {
        shot("light_3_nothing_kept", 200, 300, views = widget(null))
        shot("light_4_no_notes", 200, 300, views = widget(WidgetNotes(emptyList())))
        shot("light_5_picker_preview", 200, 340) { c, _ -> RemoteViews(c.packageName, R.layout.widget_notes_preview) }
        shot("dark_5_picker_preview", 200, 340, dark = true) { c, _ -> RemoteViews(c.packageName, R.layout.widget_notes_preview) }
    }
}
