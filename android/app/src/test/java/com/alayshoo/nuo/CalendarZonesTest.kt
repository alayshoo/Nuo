package com.alayshoo.nuo

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.ui.calendar.Zones
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The zone list names each place once, by its current name. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class CalendarZonesTest {
    @Test
    fun currentNamesWin() {
        val ids = Zones.map { it.id }.toSet()
        for (now in listOf("Asia/Kolkata", "Asia/Ho_Chi_Minh", "Europe/Kyiv", "Asia/Kathmandu", "Europe/Lisbon", "Asia/Tokyo", "America/New_York"))
            assertTrue("$now missing", now in ids)
        for (old in listOf("Asia/Calcutta", "Asia/Saigon", "Europe/Kiev", "Asia/Katmandu"))
            assertFalse("$old listed", old in ids)
    }
}
