package com.alayshoo.nuo

import com.alayshoo.nuo.ui.calendar.of
import com.alayshoo.nuo.ui.calendar.repeat
import android.app.Application
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.calendar.EventFill
import com.alayshoo.nuo.ui.calendar.Repeat
import com.alayshoo.nuo.ui.calendar.RepeatRule
import com.alayshoo.nuo.ui.calendar.RepeatUnit
import com.alayshoo.nuo.widget.CalendarRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone

/** Nuo as a calendar app: what Android offers it for, and what becomes of an event another app sends. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class CalendarIntentTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val lisbon = ZoneId.of("Europe/Lisbon")
    private val newYork = ZoneId.of("America/New_York")
    private val zoneBefore = TimeZone.getDefault()

    @Before fun inLisbon() = TimeZone.setDefault(TimeZone.getTimeZone("Europe/Lisbon"))
    @After fun back() = TimeZone.setDefault(zoneBefore)

    private fun insert() = Intent(Intent.ACTION_INSERT).setType("vnd.android.cursor.dir/event")
    private fun LocalDateTime.millis(z: ZoneId) = atZone(z).toInstant().toEpochMilli()
    private fun Intent.times(from: Long, to: Long? = null) = putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, from).apply { to?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) } }

    /** What the app is started with after [intent] arrives. */
    private fun passedOn(intent: Intent): Intent {
        val c = Robolectric.buildActivity(CalendarIntentActivity::class.java, intent).create()
        assertTrue(c.get().isFinishing)
        return shadowOf(app).nextStartedActivity
    }

    @Test
    fun androidOffersNuoForCalendars() {
        val epoch = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://com.android.calendar/time/1"), "time/epoch")
        val open = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
        val files = listOf("text/calendar", "text/x-vcalendar", "application/ics").flatMap {
            listOf(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://mail/1"), it), Intent(Intent.ACTION_SEND).setType(it))
        }
        for (i in files + listOf(insert(), Intent(Intent.ACTION_INSERT).setType("vnd.android.cursor.item/event"), epoch, open)) {
            val names = app.packageManager.queryIntentActivities(i, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.name }
            assertEquals("$i", listOf(CalendarIntentActivity::class.java.name), names)
        }
    }

    @Test
    fun anEventIsPassedOnAsTheIconStartsTheApp() {
        val day = LocalDate.of(2026, 12, 30)
        val sent = passedOn(
            insert().times(day.atTime(19, 30).millis(lisbon), day.atTime(21, 0).millis(lisbon))
                .putExtra(Events.TITLE, " Film\nnight ").putExtra(Events.EVENT_LOCATION, "Cinema Ideal").putExtra(Events.DESCRIPTION, "Row F")
                .putExtra(Intent.EXTRA_EMAIL, "someone@example.com").putExtra("conversation_id", "7"),
        )
        val icon = app.packageManager.getLaunchIntentForPackage(app.packageName)!!
        assertTrue(icon.filterEquals(sent.cloneFilter().setPackage(icon.`package`)))
        assertEquals(CalendarRequest(day, add = true, EventFill("Film night", day.atTime(19, 30), day.atTime(21, 0), place = "Cinema Ideal", notes = "Row F")), CalendarRequest.of(sent))
        // Nothing else the other app says gets through.
        assertFalse(sent.hasExtra(Intent.EXTRA_EMAIL))
        assertFalse(sent.hasExtra("conversation_id"))
    }

    @Test
    fun withNothingToFillInItIsAPlainNewEvent() = assertEquals(CalendarRequest(null, add = true), CalendarRequest.of(passedOn(insert())))

    @Test
    fun aDateOpensOnItsDay() {
        val at = LocalDate.of(2027, 1, 5).atTime(12, 0).millis(lisbon)
        val uri = ContentUris.withAppendedId(CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(), at)
        assertEquals(CalendarRequest(LocalDate.of(2027, 1, 5), add = false), CalendarRequest.of(passedOn(Intent(Intent.ACTION_VIEW, uri))))
        assertEquals(CalendarRequest(null, add = false), CalendarRequest.of(passedOn(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR))))
    }

    @Test
    fun aFileIsPassedOnWithLeaveToReadIt() {
        val uri = Uri.parse("content://mail/invite.ics")
        val icon = app.packageManager.getLaunchIntentForPackage(app.packageName)!!
        for (i in listOf(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/calendar"), Intent(Intent.ACTION_SEND).setType("text/calendar").putExtra(Intent.EXTRA_STREAM, uri))) {
            val sent = passedOn(i)
            assertTrue(icon.filterEquals(sent.cloneFilter().setPackage(icon.`package`)))
            assertTrue(sent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(CalendarRequest(null, add = false, file = uri), CalendarRequest.of(sent))
        }
        // Not a path, which could be one of Nuo's own files.
        for (i in listOf(Intent(Intent.ACTION_SEND).setType("text/calendar"), Intent(Intent.ACTION_SEND).setType("text/calendar").putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///data/x"))))
            assertEquals(CalendarRequest(null, add = false, file = Uri.EMPTY), CalendarRequest.of(passedOn(i)))
    }

    @Test
    fun wholeDaysInUtcOrOnThePhonesClock() {
        val a = LocalDate.of(2026, 7, 10).atStartOfDay()
        for (z in listOf(ZoneOffset.UTC, newYork, ZoneId.of("Asia/Tokyo"))) for (home in listOf(newYork, ZoneId.of("Asia/Tokyo"))) {
            if (z != ZoneOffset.UTC && z != home) continue
            fun of(days: Long?) = EventFill.of(insert().times(a.millis(z), days?.let { a.plusDays(it).millis(z) }).putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true), home)!!
            assertEquals(a to a, of(1).let { it.start to it.end })
            assertEquals(a to a.plusDays(2), of(3).let { it.start to it.end })
            assertEquals(a to a, of(null).let { it.start to it.end })
            assertEquals(a to a, of(0).let { it.start to it.end })
        }
    }

    @Test
    fun timesInAnotherZone() {
        val at = LocalDateTime.of(2026, 12, 30, 22, 0)
        val there = EventFill.of(insert().times(at.millis(newYork)).putExtra(Events.EVENT_TIMEZONE, "America/New_York"), lisbon)!!
        assertEquals(newYork, there.zone)
        assertEquals(at to at.plusHours(1), there.start to there.end)
        assertEquals(LocalDate.of(2026, 12, 31), there.day(lisbon))
        for (z in listOf("UTC", "Etc/GMT+5", "Not/AZone", "Europe/Lisbon"))
            assertEquals(z, at to null, EventFill.of(insert().times(at.millis(lisbon)).putExtra(Events.EVENT_TIMEZONE, z), lisbon)!!.let { it.start to it.zone })
    }

    @Test
    fun nonsenseIsLeftOut() {
        for (t in listOf(-1L, Long.MIN_VALUE, Long.MAX_VALUE)) assertNull(EventFill.of(insert().times(t).putExtra(Events.TITLE, "X"), lisbon)!!.start)
        // A birthday long ago isn't nonsense.
        val born = LocalDate.of(1965, 3, 4).atStartOfDay()
        assertEquals(born, EventFill.of(insert().times(born.millis(ZoneOffset.UTC)).putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true), lisbon)!!.start)
        val at = LocalDateTime.of(2026, 12, 30, 22, 0)
        assertEquals(at.plusHours(1), EventFill.of(insert().times(at.millis(lisbon), at.minusDays(1).millis(lisbon)), lisbon)!!.end)
        assertEquals(300, EventFill.of(insert().putExtra(Events.TITLE, "x".repeat(5_000)), lisbon)!!.title.length)
    }

    @Test
    fun repeats() {
        val start = LocalDate.of(2026, 12, 30) // A Wednesday.
        fun of(r: String) = EventFill.repeat(r, start.atTime(19, 0), lisbon, allDay = false)
        val never = Repeat.Never to null
        assertEquals(Repeat.Daily to null, of("FREQ=DAILY"))
        assertEquals(Repeat.Weekly to null, of("RRULE:FREQ=WEEKLY;WKST=SU;BYDAY=WE"))
        assertEquals(Repeat.Monthly to null, of("FREQ=MONTHLY;BYMONTHDAY=30"))
        assertEquals(Repeat.Yearly to null, of("FREQ=YEARLY;BYMONTH=12;BYMONTHDAY=30"))
        assertEquals(Repeat.Custom to RepeatRule(2, RepeatUnit.Week, setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), times = 10), of("FREQ=WEEKLY;INTERVAL=2;COUNT=10;BYDAY=MO,WE"))
        assertEquals(Repeat.Custom to RepeatRule(1, RepeatUnit.Day, until = LocalDate.of(2027, 1, 9)), of("FREQ=DAILY;UNTIL=20270109T235959Z"))
        assertEquals(LocalDate.of(2027, 1, 8), EventFill.repeat("FREQ=DAILY;UNTIL=20270109T030000Z", start.atTime(19, 0), newYork, allDay = false).second!!.until)
        // Ending before that day's would start, the day before is the last; whole days end on the date as written.
        assertEquals(LocalDate.of(2027, 1, 8), of("FREQ=DAILY;UNTIL=20270109T120000Z").second!!.until)
        assertEquals(LocalDate.of(2027, 1, 9), EventFill.repeat("FREQ=DAILY;UNTIL=20270109T000000Z", start.atStartOfDay(), newYork, allDay = true).second!!.until)
        // What the form can't show whole isn't half kept.
        for (r in listOf("", "FREQ=HOURLY", "FREQ=MONTHLY;BYDAY=2TU", "FREQ=MONTHLY;BYMONTHDAY=1", "FREQ=YEARLY;BYMONTH=3", "FREQ=DAILY;UNTIL=soon", "FREQ=DAILY;COUNT=0")) assertEquals(r, never, of(r))
    }
}
