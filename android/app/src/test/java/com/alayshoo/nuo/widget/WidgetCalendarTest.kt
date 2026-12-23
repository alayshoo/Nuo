package com.alayshoo.nuo.widget

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.CalendarSnapshot
import com.alayshoo.nuo.server.Occurrence
import com.alayshoo.nuo.ui.calendar.Cal
import com.alayshoo.nuo.ui.calendar.CalEvent
import com.alayshoo.nuo.ui.calendar.EventTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate

/** What becomes of the widget's copy when a sync ends with the phone locked. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class WidgetCalendarTest {
    private class Bucket : OpenBucket {
        var held: ByteArray? = null
        var locked = false
        override fun read() = held?.also { if (locked) throw BucketLocked() }
        override fun write(plain: ByteArray) { if (locked) throw BucketLocked(); held = plain }
        override fun clear() { held = null }
    }

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val bucket = Bucket()
    private val widget = WidgetCalendar(app, bucket)
    private val today = LocalDate.now()

    private fun snapshot(title: String, hidden: Boolean = false) = CalendarSnapshot(
        listOf(Cal(1, "Personal", EventTint.Pink), Cal(2, "Work", EventTint.Sky, hidden = hidden)),
        listOf(Occurrence(CalEvent(0, title, today.atTime(9, 0), today.atTime(10, 0), calendar = 1), 7, null)), 0,
    )

    private fun place() { shadowOf(android.appwidget.AppWidgetManager.getInstance(app)).createWidget(CalendarWidget::class.java, R.layout.widget_calendar) }

    @Test
    fun aSyncThatEndsLockedLeavesTheLastCopyAndIsOwed() {
        place()
        widget.publish(snapshot("Dentist"))
        assertTrue("Dentist" in bucket.held!!.decodeToString())
        assertFalse(widget.owed)
        bucket.locked = true
        widget.publish(snapshot("Lunch"))
        assertTrue("Dentist" in bucket.held!!.decodeToString())
        assertTrue(widget.owed)
        bucket.locked = false
        widget.publish(snapshot("Lunch"))
        assertTrue("Lunch" in bucket.held!!.decodeToString())
        assertFalse(widget.owed)
    }

    @Test
    fun whatWasHiddenSinceIsNotLeftBehind() {
        place()
        widget.publish(snapshot("Dentist"))
        bucket.locked = true
        widget.publish(snapshot("Dentist", hidden = true))
        assertNull(bucket.held)

        bucket.locked = false
        widget.publish(snapshot("Dentist"))
        bucket.locked = true
        widget.hideTitles = true
        widget.publish(snapshot("Dentist"))
        assertNull(bucket.held)
        assertTrue(widget.owed)

        // Already without titles, it can stay.
        bucket.locked = false
        widget.publish(snapshot("Dentist"))
        assertFalse("Dentist" in bucket.held!!.decodeToString())
        bucket.locked = true
        widget.publish(snapshot("Dentist"))
        assertNotNull(bucket.held)
    }

    @Test
    fun nothingIsKeptWithNoWidget() {
        widget.publish(snapshot("Dentist"))
        assertNull(bucket.held)
    }

    /** The icon's intent must match the task's, or it starts a second Nuo (see WidgetViews.open). */
    @Test
    fun aTapStartsTheAppAsItsIconDoes() {
        place()
        val views = WidgetViews.of(app, 1, null, today, java.time.ZoneId.systemDefault(), true)
        val root = views.apply(app, android.widget.FrameLayout(app))
        root.findViewById<android.view.View>(R.id.widget_add).performClick()
        val started = shadowOf(app).nextStartedActivity
        val icon = app.packageManager.getLaunchIntentForPackage(app.packageName)!!
        assertEquals(icon.action, started.action)
        assertEquals(icon.categories, started.categories)
        assertEquals(icon.component, started.component)
        assertEquals(CalendarRequest(null, add = true), CalendarRequest.of(started))
        assertNull(CalendarRequest.of(Intent(Intent.ACTION_MAIN)))
    }
}
