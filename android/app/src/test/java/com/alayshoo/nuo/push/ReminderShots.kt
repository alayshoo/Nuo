package com.alayshoo.nuo.push

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.View.MeasureSpec.EXACTLY
import android.view.View.MeasureSpec.UNSPECIFIED
import android.view.View.MeasureSpec.makeMeasureSpec
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.calendar.EventTint
import com.google.firebase.messaging.RemoteMessage
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Calendar reminders, in the views Android itself makes of them.
 * Run: ./gradlew :app:testDebugUnitTest --tests '*ReminderShots*'
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ReminderShots {
    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots", "push").apply { mkdirs() }
    private val app get() = ApplicationProvider.getApplicationContext<Context>()

    /** The system's templates as redesigned after Android 16's first release, which has them behind a flag. */
    private fun redesigned(run: () -> Unit) {
        val field = Class.forName("android.app.Flags").getDeclaredField("FEATURE_FLAGS").apply { isAccessible = true }
        val were = field.get(null)
        field.set(
            null,
            Proxy.newProxyInstance(field.type.classLoader, arrayOf(field.type)) { _, m, args ->
                if (m.name == "notificationsRedesignTemplates") true else m.invoke(were, *(args ?: emptyArray()))
            },
        )
        try { run() } finally { field.set(null, were) }
    }

    private fun reminder(id: Long, title: String, body: String, tint: EventTint?) =
        Push.build(app, Push.CALENDAR_CHANNEL, id, title, body, if (tint == null) emptyMap() else mapOf("tint" to tint.name.lowercase()))

    private fun shot(name: String, dark: Boolean, notifications: List<Notification>) {
        RuntimeEnvironment.setQualifiers(if (dark) "+night" else "+notnight")
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val px = activity.resources.displayMetrics.density
        val w = (379 * px).toInt()
        val column = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        activity.setContentView(FrameLayout(activity).apply { addView(column, FrameLayout.LayoutParams(w, -2)) })
        for (n in notifications) {
            val card = FrameLayout(activity)
            card.setBackgroundColor(if (dark) 0xFF2B2B2F.toInt() else 0xFFFBFAF4.toInt())
            val views = Notification.Builder.recoverBuilder(activity, n).createContentView()
            card.addView(views.apply(activity, card))
            column.addView(card, LinearLayout.LayoutParams(w, -2).apply { if (n !== notifications.last()) bottomMargin = (2 * px).toInt() })
        }
        repeat(3) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            column.measure(makeMeasureSpec(w, EXACTLY), makeMeasureSpec(0, UNSPECIFIED))
            column.layout(0, 0, w, column.measuredHeight)
        }
        val margin = (16 * px).toInt()
        val bitmap = Bitmap.createBitmap(w + 2 * margin, column.height + 2 * margin, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(if (dark) 0xFF121214.toInt() else 0xFFD9DF2A.toInt())
            translate(margin.toFloat(), margin.toFloat())
            val r = 24 * px
            clipPath(android.graphics.Path().apply { addRoundRect(0f, 0f, w.toFloat(), column.height.toFloat(), r, r, android.graphics.Path.Direction.CW) })
            (column as View).draw(this)
        }
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun inTheirEventsColour() {
        SystemClock.setCurrentTimeMillis(System.currentTimeMillis()) // Robolectric's views are in 1970.
        val one = listOf(
            reminder(1, "Concerto de Ano Novo", "In 10 hours · 21:00–23:00 · Teatro Municipal", EventTint.Lavender),
            reminder(2, "Water the plants", "In 30 minutes · Due 18:00", EventTint.Sage),
        )
        val each = EventTint.entries.mapIndexed { i, t -> reminder(10L + i, t.label, "In 30 minutes · 14:00–15:00", t) }
        redesigned {
            for (dark in listOf(false, true)) {
                val theme = if (dark) "dark" else "light"
                shot("${theme}_1_event_and_task", dark, one)
                shot("${theme}_2_each_colour", dark, each)
            }
        }
        assertEquals(EventTint.Lavender.color.toArgb(), one[0].color)
        assertTrue("keeps the calendar's icon, not the app's", one[0].extras.getBoolean(Notification.EXTRA_PREFER_SMALL_ICON))
        assertEquals(R.drawable.ic_tab_calendar, one[0].smallIcon.resId)
        // One without a colour, or Nuo's own: as before.
        assertEquals(0xFFD6407F.toInt(), reminder(2, "t", "b", null).color)
        val nuo = Push.build(app, Push.CHANNEL, 3, "Rent is due", null, emptyMap())
        assertFalse(nuo.extras.getBoolean(Notification.EXTRA_PREFER_SMALL_ICON))
    }

    @Test
    fun dataAloneIsShown() {
        shadowOf(app as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val service = Robolectric.buildService(NuoMessagingService::class.java).create().get()
        service.onMessageReceived(
            RemoteMessage.Builder("phone").setData(
                mapOf("kind" to "calendar", "reminder_id" to "7", "title" to "Dentist", "body" to "Now · 14:00", "tint" to "sky", "calendar_day" to "2026-03-10"),
            ).build(),
        )
        val shown = app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.single()
        assertEquals("calendar-7", shown.tag)
        assertEquals(Push.CALENDAR_CHANNEL, shown.notification.channelId)
        assertEquals("Dentist", shown.notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Now · 14:00", shown.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(EventTint.Sky.color.toArgb(), shown.notification.color)
        assertEquals("2026-03-10", shadowOf(shown.notification.contentIntent).savedIntent.getStringExtra("calendar_day"))
    }
}
