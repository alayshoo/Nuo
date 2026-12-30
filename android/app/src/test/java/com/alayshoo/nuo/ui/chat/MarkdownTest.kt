package com.alayshoo.nuo.ui.chat

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    private fun inline(text: String) = inlineMarkdown(text, SpanStyle(), SpanStyle())
    private fun italics(text: String) = inline(text).let { s -> s.spanStyles.filter { it.item.fontStyle == FontStyle.Italic }.map { s.text.substring(it.start, it.end) } }

    /** Names of files and tools have underscores inside them: those are part of the name. */
    @Test
    fun underscoresInsideAWordStay() {
        for (name in listOf("november_statement_2026.csv", "__init__x", "snake_case_name", "https://nuo.test/a_b_c"))
            assertEquals(name, inline(name).text)
        assertEquals(listOf("really"), italics("It is _really_, truly so."))
        assertEquals(listOf("a_b"), italics("(_a_b_)"))
    }

    /** With spaces around it, an asterisk is a sum's, not emphasis. */
    @Test
    fun asterisksInASumStay() {
        for (sum in listOf("3 * 4 * 5 = 60", "2 ** 3 ** 2")) assertEquals(sum, inline(sum).text)
        assertEquals("That is so: 3 * 4.", inline("That is *so*: 3 * 4.").text)
        assertEquals(listOf("so"), italics("That is *so*: 3 * 4."))
        assertEquals("Very much", inline("**Very** *much*").text)
    }

    @Test
    fun boldWithASpaceBeforeItsEndIsStillBold() {
        assertEquals("Rent: 900 this month", inline("**Rent: **900 this month").text)
        assertEquals("Total:  see below now", inline("**Total: ** see **below** now").text)
        assertEquals(emptyList<String>(), italics("**Rent: **900 this month"))
    }
}
