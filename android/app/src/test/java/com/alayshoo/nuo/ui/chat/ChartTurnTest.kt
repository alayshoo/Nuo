package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChartTurnTest {
    private fun call(spec: String, n: Int?, ok: Boolean = true) =
        ToolUse("show_chart", Json.parseToJsonElement(spec), n?.let { "{\"chart\":$it}" }, ok, null, 3)

    private val line = """{"kind":"line","title":"Spending","unit":"EUR","labels":["Jan","Feb","Mar"],
        "series":[{"name":"Spending","values":[10,null,12]}]}"""

    @Test
    fun readsAChartFromItsCall() {
        val c = charts(listOf(call(line, 1))).single()
        assertEquals(NuoChart.Kind.Line, c.kind)
        assertEquals(1, c.number)
        assertEquals("EUR", c.unit)
        assertEquals(listOf(10.0, null, 12.0), c.series.single().values)
    }

    @Test
    fun aFailedOrUnreadableCallDrawsNothing() {
        assertEquals(emptyList<NuoChart>(), charts(listOf(call(line, null, ok = false))))
        assertNull(chartOf(Json.parseToJsonElement("""{"kind":"line","labels":["a","b"],"series":[{"values":[1]}]}""")))
        assertNull(chartOf(Json.parseToJsonElement("""{"kind":"donut","labels":["a"],"series":[{"values":[-1]}]}""")))
        assertNull(chartOf(Json.parseToJsonElement("""{"kind":"spiral","labels":["a"],"series":[{"values":[1]}]}""")))
    }

    @Test
    fun aChartGoesWhereTheAnswerPlacesItAndTheRestAfter() {
        val (one, two) = charts(listOf(call(line, 1), call(line, 2)))
        val parts = answerParts("Before.\n\n[chart 2]\n\nAfter.\n[chart 9]", listOf(one, two))
        assertEquals(
            listOf(AnswerPart.Text("Before."), AnswerPart.Chart(two), AnswerPart.Text("After."), AnswerPart.Chart(one)),
            parts,
        )
    }

    @Test
    fun aMarkInsideCodeStaysText() {
        val c = charts(listOf(call(line, 1))).single()
        val parts = answerParts("```\n[chart 1]\n```", listOf(c))
        assertEquals(listOf(AnswerPart.Text("```\n[chart 1]\n```"), AnswerPart.Chart(c)), parts)
    }

    @Test
    fun gapsInALineAreFilledStraightAcrossAndMarked() {
        val (values, dotted) = filled(listOf(null, 2.0, null, 6.0, null))
        assertEquals(listOf(2.0, 2.0, 4.0, 6.0, 6.0), values)
        assertEquals(listOf(true, false, true, false, true), dotted)
    }

    @Test
    fun valuesReadInTheirUnit() {
        assertEquals("€2,140", chartValue(2140.0, "EUR"))
        assertEquals("€54.30", chartValue(54.3, "EUR"))
        assertEquals("18.5%", chartValue(18.5, "%"))
        assertEquals("7.2 h", chartValue(7.2, "h"))
        assertEquals("−1,204", chartValue(-1204.0, null))
    }

    @Test
    fun readsACsvWithQuotedCells() {
        val rows = csvRows("name,amount\n\"Smith, J\",12.5\r\n\"say \"\"hi\"\"\",3\n".toByteArray())
        assertEquals(listOf(listOf("name", "amount"), listOf("Smith, J", "12.5"), listOf("say \"hi\"", "3")), rows)
    }
}
