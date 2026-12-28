package com.alayshoo.nuo.ui.chat

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** An answer parsed as it is written reads, at every step, as if it were parsed whole. */
class GrowingMarkdownTest {
    private val pieces = listOf(
        "# Title", "###### Small", "#notatitle", "Some words", "more **bold** words", "- a", "* b", "+ c", "1. one", "2) two", "  carried on",
        "  - inside", "> said", ">also said", "```", "```kotlin", "  ```", "---", "* * *", "| a | b |", "|---|:-:|", "| 1 | 2 |", "a | b",
        "--- | ---:", "", " ", "\t", "[chart 1]", "|", "-", "1.",
    )
    private val ends = listOf("\n", "\n", "\n", "\n\n", "\r\n", "\r", "")

    @Test
    fun everyStepIsAsParsedWhole() {
        repeat(400) { seed ->
            val random = Random(seed)
            val text = (0..random.nextInt(4, 40)).joinToString("") { pieces.random(random) + ends.random(random) }
            val growing = GrowingMarkdown()
            var at = 0
            while (at < text.length) {
                at = minOf(text.length, at + random.nextInt(1, 9))
                val now = text.substring(0, at)
                assertEquals("seed $seed, at $at", parseMarkdown(now), growing.parse(now))
            }
        }
    }

    @Test
    fun anotherTextStartsAfresh() {
        val growing = GrowingMarkdown()
        growing.parse("# One\n\nWords\n\nMore words\n\nThe end")
        for (text in listOf("# Two\n\nOther words\n\nAnd more", "# Two\n\nOther", "", "x")) assertEquals(parseMarkdown(text), growing.parse(text))
    }

    @Test
    fun whatIsWrittenIsNotReadAgain() {
        val growing = GrowingMarkdown()
        val before = growing.parse("# One\n\nWords\n\n- a\n- b\n\nThe end")
        val after = growing.parse("# One\n\nWords\n\n- a\n- b\n\nThe end of it")
        repeat(2) { assertSame(before[it], after[it]) }
    }
}
