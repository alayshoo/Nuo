package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Live
import com.alayshoo.nuo.server.LiveRound
import com.alayshoo.nuo.server.LiveTool
import com.alayshoo.nuo.server.Pending
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchStepTest {
    private val query = buildJsonObject { put("query", JsonPrimitive("ECB deposit rate")) }

    private fun answered(tool: ToolUse) =
        turns(listOf(Exchange(1, "q", emptyList(), listOf(tool), "a", Stop.Done, emptyList(), 0.0, null)), null)[1] as Turn.Nuo

    @Test
    fun aSearchShowsWhatWasSearchedItsAnswerAndSources() {
        val result = """{"answer":"It's **2%**.","sources":[{"title":"ECB","url":"https://www.ecb.europa.eu/press/x?y=1"},{"title":"","url":"javascript:alert(1)"}]}"""
        val step = answered(ToolUse("web_search", query, result, true, null, 10)).steps.single()
        assertEquals(Step.Kind.Search, step.kind)
        assertEquals("Searched “ECB deposit rate”", step.heading)
        assertEquals("It's **2%**.", step.detail)
        // Only web pages are offered to open.
        assertEquals(listOf(Source("ECB", "https://www.ecb.europa.eu/press/x?y=1")), step.sources)
        assertEquals("ecb.europa.eu", step.sources[0].site)
        assertEquals("a.com", Source("", "https://user@www.a.com:8443/x#frag").site)
    }

    @Test
    fun aQueryReadsAsTheServerReadsIt() {
        val q = buildJsonObject { put("q", JsonPrimitive("  ECB\n deposit   rate ")) }
        assertEquals("Searched “ECB deposit rate”", answered(ToolUse("web_search", q, null, true, null, 10)).steps.single().heading)
    }

    @Test
    fun aFailedSearchSaysWhy() {
        val step = answered(ToolUse("web_search", query, null, false, "the search failed: timeout", 10)).steps.single()
        assertEquals("Failed: the search failed: timeout", step.detail)
        assertTrue(step.sources.isEmpty())
    }

    @Test
    fun aRunningSearchIsWhatNuoIsDoing() {
        val live = Live(1, rounds = listOf(LiveRound(1, tools = listOf(LiveTool("c1", "web_search", query)))))
        val working = turns(emptyList(), Pending(1, null, "q"), live).last() as Turn.Nuo
        assertEquals("Searching the web", working.activity)
        assertEquals("Searching “ECB deposit rate”", working.steps.single().heading)
    }
}
