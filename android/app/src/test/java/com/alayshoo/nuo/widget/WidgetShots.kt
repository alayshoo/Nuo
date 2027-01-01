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
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.Occurrence
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.DemoCalendar
import com.alayshoo.nuo.ui.calendar.EventTint
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * The Home Screen widget, from the views the launcher would get, in the
 * system's default palette. Run: ./gradlew :app:testDebugUnitTest --tests '*WidgetShots*'
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class WidgetShots {
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "widget").apply { mkdirs() }
    private val home = ZoneId.of("Europe/Lisbon")
    private val today = LocalDate.of(2026, 12, 23)

    private fun days(events: List<CalEvent>, hide: Boolean = false, at: LocalDate = today) =
        WidgetDays.parse(WidgetDays.of(CalendarSnapshot(DemoCalendar.calendars(0), events.map { Occurrence(it, it.id, null) }, 0), at, home, hide).json())

    /** The days around Christmas, with nothing on today. */
    private val christmas = listOf(
        "Christmas Eve" to 1L, "Véspera de Natal" to 1L, "Christmas Day" to 2L, "Natal" to 2L, "New Year's Eve" to 8L, "New Year's Day" to 9L,
    ).mapIndexed { i, (t, d) -> CalEvent(i.toLong(), t, today.plusDays(d).atStartOfDay(), today.plusDays(d).atStartOfDay(), allDay = true, tint = if (d == 2L || d == 9L) EventTint.Holiday else EventTint.Teal) } +
        CalEvent(20, "Dinner at Mum's", today.plusDays(1).atTime(20, 0), today.plusDays(1).atTime(23, 0), tint = EventTint.Pink)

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

    private fun widget(days: WidgetDays?, at: LocalDate = today) = { c: Context, wide: Boolean -> WidgetViews.of(c, 1, days, at, home, wide) }

    @Test
    fun christmas() {
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            val host = shot("${theme}_1_wide", 340, 320, dark, views = widget(days(christmas)))
            assertEquals("December", host.findViewById<android.widget.TextView>(R.id.widget_title).text)
            assertEquals(9, host.findViewById<android.widget.ListView>(R.id.widget_list).adapter.count)
            shot("${theme}_2_narrow", 170, 320, dark, views = widget(days(christmas)))
        }
    }

    @Test
    fun busyDays() {
        val demo = days(DemoCalendar.events(today))
        shot("light_3_events_and_tasks", 340, 420, views = widget(demo))
        shot("light_4_events_and_tasks_narrow", 180, 420, views = widget(demo))
        shot("dark_3_events_and_tasks", 340, 420, dark = true, views = widget(demo))
        shot("light_5_titles_hidden", 340, 320, views = widget(days(DemoCalendar.events(today), hide = true)))
    }

    /** Tasks late, due at a time, all day and done, first in their day and alone in it. */
    @Test
    fun tasks() {
        fun task(id: Long, title: String, day: Long, tint: EventTint, hour: Int? = null, done: Boolean = false) =
            today.plusDays(day).atTime(hour ?: 0, 0).let { CalEvent(id, title, it, it, allDay = hour == null, tint = tint, task = true, done = done) }
        val tasks = days(
            listOf(
                task(1, "Renew passport", -1, EventTint.Coral), task(2, "Water the plants", 0, EventTint.Sage), task(3, "Call the bank", 0, EventTint.Sky, 15),
                task(4, "Wrap the presents", 0, EventTint.Pink, done = true), task(5, "Order the cake", 1, EventTint.Lavender, 10), task(6, "Thank-you cards", 3, EventTint.Amber),
            ) + christmas.last(),
        )
        for (dark in listOf(false, true)) {
            val theme = if (dark) "dark" else "light"
            shot("${theme}_10_tasks", 340, 420, dark, views = widget(tasks))
            shot("${theme}_11_tasks_narrow", 180, 420, dark, views = widget(tasks))
        }
    }

    @Test
    fun runningOut() {
        shot("light_7_not_updated_since", 340, 320, views = widget(days(christmas), today.plusDays(8)))
        shot("light_8_nothing_kept", 340, 200, views = widget(null))
        shot("light_9_picker_preview", 340, 280) { c, _ -> RemoteViews(c.packageName, R.layout.widget_calendar_preview) }
    }
}
