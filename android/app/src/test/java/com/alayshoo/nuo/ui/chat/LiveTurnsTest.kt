package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Live
import com.alayshoo.nuo.server.Pending
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.TurnEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** While an answer streams in, only its own turn is made again: what the screen shows is as if all were. */
class LiveTurnsTest {
    private val exchanges = List(5) { i ->
        Exchange(i.toLong(), "Question $i", emptyList(), emptyList(), "Answer $i", Stop.Done, emptyList(), 0.001, null)
    }
    private val events = listOf(
        TurnEvent.Compacting, TurnEvent.Round(1), TurnEvent.Reasoning(1, "Let me see"),
        TurnEvent.ToolStart(1, "c1", "get_time", null), TurnEvent.ToolEnd("c1", true, null, "{}"),
        TurnEvent.Round(2), TurnEvent.Text(2, "It is "), TurnEvent.Text(2, "late."),
    )

    @Test
    fun theSameTurnsAsWorkedOutFromScratch() {
        val p = Pending(7, 1, "And now?", after = 4)
        val settled = turns(exchanges, p)
        var live = Live(p.id)
        for (e in events) {
            live = live.with(e)
            val shown = withLive(settled, live)
            assertEquals(turns(exchanges, p, live), shown)
            shown.dropLast(1).zip(settled).forEach { (a, b) -> assertSame(b, a) }
        }
    }

    @Test
    fun nothingToFillInLeavesTheTurnsAlone() {
        val live = Live(7)
        val waiting = turns(exchanges, Pending(7, 1, "And now?"))
        assertSame(waiting, withLive(waiting, null))
        for (p in listOf(null, Pending(7, 1, "", audio = ByteArray(1)), Pending(7, 1, "And now?", error = "No"))) {
            val settled = turns(exchanges, p)
            assertSame(settled, withLive(settled, live))
        }
    }
}
