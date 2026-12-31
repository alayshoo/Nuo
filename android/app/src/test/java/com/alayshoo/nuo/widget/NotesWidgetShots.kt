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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDateTime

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

    /** The demo wall, with a long shopping list. */
    private val wall: List<Note> = DemoNotes.notes(now).map { n ->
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

    private fun widget(notes: WidgetNotes?) = { c: Context, _: Boolean -> NotesWidgetViews.of(c, 1, notes) }

    @Test
    fun wall() {
        val notes = WidgetNotes.parse(WidgetNotes.of(wall).json())!!
        // Pinned first, then the latest; nothing from the archive or the bin.
        assertEquals(setOf(1L, 2L, 12L, 13L, 14L), notes.notes.take(5).map { it.id }.toSet())
        assertEquals(12, notes.notes.size)
        assertEquals(18, notes.notes.first { it.id == 1L }.ticked)
        // Parcels aren't in what the widget is given, nor a note that is only that.
        val kept = WidgetNotes.of(wall).json().decodeToString()
        for (p in wall.mapNotNull { it.parcel }) assertFalse(p.number in kept)
        assertTrue(WidgetNotes.of(wall.filter { it.parcel != null }.map { it.copy(title = "", body = "") }).notes.isEmpty())
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            val host = shot("${theme}_1_tall", 200, 440, dark, views = widget(notes))
            assertEquals(12, host.findViewById<android.widget.ListView>(R.id.notes_list).adapter.count)
            shot("${theme}_2_wide", 340, 320, dark, views = widget(notes))
        }
    }

    @Test
    fun emptyAndPreview() {
        shot("light_3_nothing_kept", 200, 300, views = widget(null))
        shot("light_4_no_notes", 200, 300, views = widget(WidgetNotes(emptyList())))
        shot("light_5_picker_preview", 200, 340) { c, _ -> RemoteViews(c.packageName, R.layout.widget_notes_preview) }
        shot("dark_5_picker_preview", 200, 340, dark = true) { c, _ -> RemoteViews(c.packageName, R.layout.widget_notes_preview) }
    }
}
