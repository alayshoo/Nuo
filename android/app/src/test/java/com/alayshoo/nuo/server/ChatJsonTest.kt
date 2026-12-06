package com.alayshoo.nuo.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The server's chat JSON, as its handlers write it, read into exchanges. */
class ChatJsonTest {
    private val conversation = """
        {"id": 3, "title": "Groceries", "created_at": 1, "updated_at": 2,
         "messages": [
           {"id": 1, "turn_id": 10, "role": "user", "content": "How much on food?", "created_at": 1},
           {"id": 2, "turn_id": 10, "role": "assistant", "content": "Summing it.", "tool_calls": [
              {"id": "c1", "type": "function", "function": {"name": "run_python", "arguments": "{\"code\":\"print(2)\"}"}}], "created_at": 1},
           {"id": 3, "turn_id": 10, "role": "tool", "tool_call_id": "c1", "content": "2", "created_at": 1},
           {"id": 4, "turn_id": 10, "role": "assistant", "content": "**€2** on food.", "created_at": 1},
           {"id": 5, "turn_id": 11, "role": "user", "content": "And a chart?", "created_at": 2},
           {"id": 6, "turn_id": 11, "role": "assistant", "content": "Here.", "created_at": 2}
         ],
         "turns": [
           {"id": 10, "model": "m", "stop": "done", "started_at": 1, "finished_at": 1, "model_calls": 2, "prompt_tokens": 1, "completion_tokens": 1, "cost_usd": 0.002,
            "trace": [{"round": 1, "call_id": "c1", "tool": "run_python", "arguments": {"code": "print(2)"}, "ok": true, "duration_ms": 120}]},
           {"id": 11, "model": "m", "stop": "max_rounds", "started_at": 2, "finished_at": 2, "model_calls": 1, "prompt_tokens": 1, "completion_tokens": 1, "cost_usd": 0.001, "trace": []}
         ],
         "files": [{"id": 5, "turn_id": 11, "name": "chart.png", "media_type": "image/png", "size": 900}]}
    """.trimIndent()

    @Test fun readsAConversationIntoExchanges() {
        val c = ChatJson.conversation(ChatJson.parse(conversation))
        assertEquals("Groceries", c.title)
        assertEquals(2, c.exchanges.size)
        val first = c.exchanges[0]
        assertEquals("How much on food?", first.message)
        assertEquals(listOf("Summing it."), first.thoughts)
        assertEquals("**€2** on food.", first.reply)
        assertEquals("print(2)", first.tools.single().argumentsText())
        assertEquals("2", first.tools.single().result)
        assertEquals(Stop.Done, first.stop)
        val second = c.exchanges[1]
        assertEquals(Stop.MaxRounds, second.stop)
        assertEquals("chart.png", second.files.single().name)
        assertNull(second.files.single().data)
    }

    @Test fun readsAChatReplyWithItsFile() {
        val reply = ChatJson.reply(ChatJson.parse("""
            {"conversation_id": 4, "turn_id": 12, "reply": "Done.", "stop": "done",
             "messages": [{"role": "assistant", "content": "Done."}], "trace": [],
             "usage": {"model_calls": 1, "prompt_tokens": 1, "completion_tokens": 1, "cost_usd": 0.01},
             "files": [{"id": 9, "name": "a.csv", "media_type": "text/csv", "size": 3, "data": "YSxi"}]}
        """.trimIndent()), "Hi")
        assertEquals(4L, reply.conversationId)
        assertEquals("Hi", reply.exchange.message)
        assertEquals("Done.", reply.exchange.reply)
        assertEquals(0.01, reply.exchange.costUsd, 1e-9)
        assertArrayEquals("a,b".toByteArray(), reply.exchange.files.single().data)
    }

    @Test fun readsTheList() {
        val list = ChatJson.summaries(ChatJson.parse("""[{"id": 1, "title": "A", "created_at": 5, "updated_at": 9, "turns": 2, "cost_usd": 0.5}]"""))
        assertEquals(ConversationSummary(1, "A", 5, 9, 2, 0.5), list.single())
    }
}
