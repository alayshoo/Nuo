package com.alayshoo.nuo.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterTest {
    @Test
    fun parsesTheList() {
        val models = DemoModels.models
        assertTrue(models.size > 40)
        assertTrue(models.zipWithNext().all { (a, b) -> a.created >= b.created })
        val fable = models.first { it.id == "anthropic/claude-fable-5.2" }
        assertEquals("Anthropic", fable.provider.name)
        assertTrue(fable.provider.logo != null)
        assertTrue(!fable.name.startsWith("Anthropic:"))
    }

    @Test
    fun reasoningLevels() {
        val models = DemoModels.models.associateBy { it.id }
        // Listed levels, in order, with the default and "none" allowed.
        assertEquals(
            ReasoningLevels(listOf("xhigh", "high", "medium", "low", "none"), "medium"),
            models.getValue("anthropic/claude-fable-5.2").reasoning,
        )
        // Mandatory, no list: every level but off.
        assertEquals(
            ReasoningLevels(listOf("xhigh", "high", "medium", "low", "minimal"), "high"),
            models.getValue("google/gemini-4-neon").reasoning,
        )
        // Only "reasoning" among its parameters: every level, off included.
        assertEquals(
            ReasoningLevels(listOf("xhigh", "high", "medium", "low", "minimal", "none"), null),
            models.getValue("openai/gpt-6.2-astra").reasoning,
        )
        assertNull(models.getValue("qwen/qwen4-35b-a3b").reasoning)
        assertEquals("Extra high", effortLabel("xhigh"))
        assertEquals("Off", effortLabel("none"))
    }

    @Test
    fun providers() {
        assertEquals("Meta", Provider.of("meta-llama/llama-5").name)
        assertEquals("Meta", Provider.of("meta/llama-5").name)
        assertEquals("Google", Provider.of("~google/gemini-latest").name)
        assertEquals("Acme Labs", Provider.of("acme-labs/x").name)
        assertEquals("Recursive", Provider.of("recursive/flint", "Recursive: Flint").name)
        assertNull(Provider.of("acme/x").logo)
    }

    @Test
    fun labels() {
        val m = AiModel("a/b", "B", Provider.of("a/b"), 3.0, 15.0, 200_000, true, 0)
        assertEquals("$3 in · $15 out", m.priceLabel())
        assertEquals("200K context", m.contextLabel())
        assertEquals("1M context", m.copy(context = 1_048_576).contextLabel())
        assertEquals("Free", m.copy(inputPrice = 0.0, outputPrice = 0.0).priceLabel())
        assertEquals("$0.06 in · $0.36 out", m.copy(inputPrice = 0.06, outputPrice = 0.36).priceLabel())
        assertNull(m.copy(inputPrice = null).priceLabel())
    }
}
