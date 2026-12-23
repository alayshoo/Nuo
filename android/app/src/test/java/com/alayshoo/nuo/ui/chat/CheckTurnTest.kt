package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Check
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import java.time.LocalDate
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckTurnTest {
    @Test
    fun aTurnACheckStartedShowsTheCheckInPlaceOfAMessage() {
        val check = Check(4, 7, "See if AAPL fell", "2026-12-24 09:00", null, 9, 1)
        val e = Exchange(1, "", emptyList(), emptyList(), "AAPL is at 175.", Stop.Done, emptyList(), 0.0, null, check = check, startedAt = 5)
        val shown = turns(listOf(e), null)
        assertEquals(Turn.Check("ut1", check, 5), shown[0])
        assertTrue(shown[1] is Turn.Nuo)
    }

    @Test
    fun anAnswerSaysWhichChecksItSetOrCancelled() {
        val set = ToolUse(
            "schedule_check",
            buildJsonObject { put("when", JsonPrimitive("2026-12-24 09:00")); put("what", JsonPrimitive("Look at AAPL")); put("repeat", JsonPrimitive("weekly")) },
            "{}", true, null, 1,
        )
        val failed = set.copy(ok = false, error = "too_soon")
        val cancelled = ToolUse("cancel_check", buildJsonObject { put("check_id", JsonPrimitive(2)) }, "{}", true, null, 1)
        assertEquals(
            listOf(CheckChange(false, "Look at AAPL", "2026-12-24 09:00", "weekly"), CheckChange(true, "", null, null)),
            checkChanges(listOf(set, failed, cancelled)),
        )
    }

    @Test
    fun checkTimesReadAsAPersonWouldSayThem() {
        val today = LocalDate.of(2026, 12, 23)
        assertEquals("Today, 09:00", checkTime(today.atTime(9, 0), today))
        assertEquals("Tomorrow, 08:30", checkTime(today.plusDays(1).atTime(8, 30), today))
        assertEquals("Mon 28 Dec, 08:30", checkTime(LocalDate.of(2026, 12, 28).atTime(8, 30), today))
        assertEquals("every week", repeatLabel("weekly"))
    }
}
