package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChoiceTurnTest {
    private val spec = """{"questions":[
        {"question":"What should it cover?","choices":["Everything","Day-to-day","Day-to-day"," "],"recommended":"Day-to-day"},
        {"question":"Which cards?","choices":["Revolut","Visa","Amex"],"multiple":true},
        {"question":"Too few","choices":["Only"]}]}"""

    private fun ask(ok: Boolean = true) = ToolUse("ask_user", Json.parseToJsonElement(spec), "{\"asked\":2}", ok, null, 2)

    @Test
    fun readsTheQuestionsRecommendedFirstLeavingOutWhatCantBeAnswered() {
        val qs = questions(listOf(ask()))
        assertEquals(2, qs.size)
        assertEquals(listOf("Day-to-day", "Everything"), qs[0].choices)
        assertEquals("Day-to-day", qs[0].recommended)
        assertEquals(true, qs[1].multiple)
        assertEquals(emptyList<NuoQuestion>(), questions(listOf(ask(ok = false))))
    }

    @Test
    fun aTapSendsThePickAndTheCardReadsItBack() {
        val qs = questions(listOf(ask()))
        val message = choiceMessage(qs, listOf(listOf("Everything"), listOf("Revolut", "Amex")))
        assertEquals("What should it cover? Everything\nWhich cards? Revolut, Amex", message)
        assertEquals(listOf("Everything", "Revolut, Amex"), answersIn(qs, message))
        assertEquals(listOf("Everything", null), answersIn(qs, "What should it cover? Everything"))
        // A question that starts another's doesn't take its line.
        val close = listOf(NuoQuestion("Category", listOf("A", "B"), null, false), NuoQuestion("Category limit", listOf("100", "200"), null, false))
        assertEquals(listOf("A", "200"), answersIn(close, "Category A\nCategory limit 200"))
        assertEquals(listOf(null, "200"), answersIn(close, "Category limit 200"))
        val one = qs.take(1)
        assertEquals("Day-to-day", choiceMessage(one, listOf(listOf("Day-to-day"))))
        // One question: whatever came back is its answer, a choice or their own words.
        assertEquals(listOf("Only the card, not cash"), answersIn(one, "Only the card, not cash"))
    }

    @Test
    fun theReplyIsWhatThePersonSaidNext() {
        fun ex(turn: Long, message: String, tools: List<ToolUse> = emptyList(), wake: String? = null) =
            Exchange(turn, message, emptyList(), tools, "Ok.", Stop.Done, emptyList(), 0.0, null, wake = wake)
        val shown = turns(listOf(ex(1, "Budget?", listOf(ask())), ex(2, "Everything"), ex(3, "", listOf(ask()), wake = "report")), null)
            .filterIsInstance<Turn.Nuo>()
        assertEquals("Everything", shown[0].reply)
        assertNull(shown[1].reply)
        assertNull(shown[2].reply)
    }
}
