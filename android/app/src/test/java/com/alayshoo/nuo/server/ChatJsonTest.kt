package com.alayshoo.nuo.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test fun readsWhereTheConversationWasSummarized() {
        val json = conversation.removeSuffix("}") +
            """, "compactions": [{"id": 7, "through_message_id": 4, "summary": "## What the user wants\n- Food totals", "model": "google/gemini-3-flash", "cost_usd": 0.0021, "created_at": 5}]}"""
        val c = ChatJson.conversation(ChatJson.parse(json))
        val summary = c.compactions.single()
        assertEquals(4L, summary.throughMessageId)
        // The last message it covers is the first turn's answer: the line goes under that turn.
        assertEquals(10L, summary.afterTurnId)
        assertEquals("google/gemini-3-flash", summary.model)
        assertEquals(0.0021, summary.costUsd, 1e-9)
        assertTrue(summary.summary.startsWith("## What the user wants"))

        assertTrue(!c.compacting)
        assertEquals(null, c.compactionError)
        assertEquals(
            CompactionError("a/b", "Too long.", 5, c.exchanges.lastOrNull { it.startedAt <= 5 }?.turnId),
            ChatJson.conversation(ChatJson.parse(json.removeSuffix("}") + """, "compaction_error": {"model": "a/b", "reason": "Too long.", "at": 5}}""")).compactionError,
        )
        assertTrue(ChatJson.conversation(ChatJson.parse(json.removeSuffix("}") + """, "compacting": true}""")).compacting)

        val turns = com.alayshoo.nuo.ui.chat.turns(c.exchanges, null, compactions = c.compactions, summarizing = true)
        assertEquals(listOf("ut10", "nt10", "s7", "ut11", "nt11", "summarizing"), turns.map { it.key })
    }

    @Test fun readsWhereTheChatWasStartedOver() {
        fun read(id: Int) = ChatJson.conversation(ChatJson.parse(conversation.removeSuffix("}") +
            """, "compactions": [{"id": $id, "through_message_id": 4, "summary": "S", "model": "m", "cost_usd": 0.5, "created_at": 5}],
                "resets": [{"id": 8, "after_turn_id": 10, "created_at": 6}]}"""))
        fun keys(c: Conversation) = com.alayshoo.nuo.ui.chat.turns(c.exchanges, null, compactions = c.compactions, resets = c.resets).map { it.key }
        assertEquals(listOf(Reset(8, 10, 6)), read(7).resets)
        // Nuo doesn't read a summary from before it any more, only one made since.
        assertEquals(listOf("ut10", "nt10", "r8", "ut11", "nt11"), keys(read(7)))
        assertTrue("s9" in keys(read(9)))

        assertEquals(Reset(8, 10, 6), ChatJson.reset(ChatJson.parse("""{"reset": {"id": 8, "after_turn_id": 10, "created_at": 6}}""")))
        assertEquals(null, ChatJson.reset(ChatJson.parse("""{"reset": null}""")))
    }

    @Test fun anEmptyAnswerSaysWhyAndKeepsItsReasoning() {
        fun nuo(empty: String) = com.alayshoo.nuo.ui.chat.turns(listOf(ChatJson.reply(ChatJson.parse("""
            {"conversation_id": 4, "turn_id": 12, "reply": null, "stop": "empty", "messages": [], "trace": [], "usage": {"cost_usd": 0}$empty}
        """.trimIndent()), "Hello?").exchange), null).last() as com.alayshoo.nuo.ui.chat.Turn.Nuo

        val blocked = nuo(""", "empty": {"why": "blocked", "finish_reason": "content_filter", "native_finish_reason": "refusal", "reasoning": "Should I?"}""")
        assertTrue(blocked.note!!.startsWith("The model or its provider refused"))
        assertEquals(listOf("Should I?"), blocked.steps.map { it.detail })
        assertEquals("content_filter (refusal)", blocked.details!!.finishReason)

        val length = nuo(""", "empty": {"why": "length", "finish_reason": "length", "native_finish_reason": "length", "reasoning": null}""")
        assertTrue(length.note!!.startsWith("Nuo ran out of room"))
        assertEquals("length", length.details!!.finishReason)
        assertTrue(length.steps.isEmpty())

        val unclear = nuo(""", "empty": {"why": "unclear", "finish_reason": null, "native_finish_reason": null, "reasoning": null}""")
        assertEquals("not given", unclear.details!!.finishReason)

        // A server from before it was kept doesn't say; and a stored turn says it the same way.
        assertEquals("Nuo didn't answer this time. Try asking again.", nuo("").note)
        val stored = conversation.replace(""""stop": "max_rounds",""", """"stop": "empty", "empty": {"why": "length", "finish_reason": "length"},""")
        assertEquals(EmptyAnswer.Why.Length, ChatJson.conversation(ChatJson.parse(stored)).exchanges[1].empty?.why)
    }

    @Test fun aReplySaysWhenItsConversationIsBeingSummarized() {
        fun reply(extra: String) = ChatJson.reply(ChatJson.parse("""
            {"conversation_id": 4, "turn_id": 12, "reply": "Done.", "stop": "done", "messages": [], "trace": [],
             "usage": {"cost_usd": 0.01}$extra}
        """.trimIndent()), "Hi")
        assertTrue(reply(""", "compacting": true""").compacting)
        assertTrue(!reply(""", "compacting": false""").compacting)
        // A server from before compaction doesn't say.
        assertTrue(!reply("").compacting)
        assertEquals(ChatJson.Line.Event(TurnEvent.Compacting), ChatJson.line("""{"type":"compacting"}"""))
        assertEquals(ChatJson.Line.Event(TurnEvent.CheckRunning), ChatJson.line("""{"type":"check_running"}"""))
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

    @Test fun keepsTheFilesSentApartFromTheFilesMade() {
        val c = ChatJson.conversation(ChatJson.parse("""
            {"id": 1, "title": "T",
             "messages": [{"turn_id": 5, "role": "user", "content": ""}, {"turn_id": 5, "role": "assistant", "content": "Read it."}],
             "turns": [{"id": 5, "stop": "done", "trace": []}],
             "files": [{"id": 1, "turn_id": 5, "name": "receipt.jpg", "media_type": "image/jpeg", "size": 4, "uploaded": true},
                       {"id": 2, "turn_id": 5, "name": "chart.png", "media_type": "image/png", "size": 9, "uploaded": false}]}
        """.trimIndent()))
        val e = c.exchanges.single()
        assertEquals(listOf("receipt.jpg"), e.uploads.map { it.name })
        assertEquals(listOf("chart.png"), e.files.map { it.name })
        val reply = ChatJson.reply(ChatJson.parse("""
            {"conversation_id": 4, "turn_id": 12, "reply": "Done.", "stop": "done", "messages": [], "trace": [], "usage": {},
             "files": [], "uploads": [{"id": 7, "turn_id": 12, "name": "a.pdf", "media_type": "application/pdf", "size": 3, "uploaded": true}]}
        """.trimIndent()), "")
        assertEquals(listOf(7L), reply.exchange.uploads.map { it.id })
        assertTrue(reply.exchange.uploads.single().uploaded)
        assertTrue(reply.exchange.files.isEmpty())
    }

    @Test fun readsNuosTasksAndWhatStartedAThreadsTurn() {
        val tasks = ChatJson.tasks(
            ChatJson.parse(
                """[{"id": 3, "title": "Car insurance", "status": "waiting", "next_step": "Fidelidade's quote", "thread_id": 60,
                    "thread_state": "working", "created_at": 1, "updated_at": 2, "closed_at": null,
                    "notes": [{"id": 9, "text": "Asked for quotes", "author": "nuo", "created_at": 2},
                              {"id": 10, "text": "Not Allianz", "author": "user", "created_at": 3}]}]""",
            ),
        )
        val t = tasks.single()
        assertEquals("waiting", t.status)
        assertEquals(60L, t.threadId)
        assertEquals("working", t.threadState)
        assertEquals(listOf(false, true), t.notes.map { it.byUser })
        assertEquals(true, t.active)
        val thread = ChatJson.conversation(
            ChatJson.parse(
                """{"id": 60, "title": "Car insurance", "task_id": 3,
                 "messages": [{"id": 1, "turn_id": 20, "role": "assistant", "content": "Two quotes in.", "created_at": 5}],
                 "turns": [{"id": 20, "model": "m", "stop": "done", "started_at": 5000, "cost_usd": 0.001, "trace": [],
                            "wake": "thread", "wake_text": "Get three quotes"}]}""",
            ),
        )
        assertEquals(3L, thread.taskId)
        assertEquals("thread", thread.exchanges.single().wake)
        assertEquals("Get three quotes", thread.exchanges.single().wakeText)
        val list = ChatJson.summaries(ChatJson.parse("""[{"id": 60, "title": "x", "created_at": 1, "updated_at": 2, "task_id": 3}]"""))
        assertEquals(3L, list.single().taskId)
    }

    @Test fun readsTheList() {
        val list = ChatJson.summaries(ChatJson.parse("""[{"id": 1, "title": "A", "created_at": 5, "updated_at": 9, "turns": 2, "cost_usd": 0.5}]"""))
        assertEquals(ConversationSummary(1, "A", 5, 9, 2, 0.5), list.single())
        val main = ChatJson.summaries(ChatJson.parse("""[{"id": 2, "title": "Nuo", "created_at": 5, "updated_at": 9, "turns": 0, "cost_usd": 0, "main": true}]"""))
        assertTrue(main.single().main)
        assertTrue(ChatJson.conversation(ChatJson.parse("""{"id": 2, "title": "Nuo", "messages": [], "turns": [], "main": true}""")).main)
    }

    @Test fun readsTheLinesOfAStreamedTurn() {
        assertEquals(ChatJson.Line.Event(TurnEvent.Round(1)), ChatJson.line("""{"type":"round","round":1}"""))
        assertEquals(ChatJson.Line.Event(TurnEvent.Round(2, turn = 7, stoppable = true)), ChatJson.line("""{"type":"round","round":2,"turn":7,"stoppable":true}"""))
        assertEquals(ChatJson.Line.Event(TurnEvent.Text(2, "Hi ")), ChatJson.line("""{"type":"text","round":2,"text":"Hi "}"""))
        val start = ChatJson.line("""{"type":"tool_start","round":1,"call_id":"c1","tool":"run_python","arguments":{"code":"print(1)"}}""")
        assertEquals("c1", ((start as ChatJson.Line.Event).event as TurnEvent.ToolStart).callId)
        assertEquals(
            ChatJson.Line.Event(TurnEvent.ToolEnd("c1", false, "boom", "{\"error\":\"boom\"}")),
            ChatJson.line("""{"type":"tool_end","round":1,"call_id":"c1","tool":"run_python","arguments":{},"ok":false,"error":"boom","duration_ms":3,"result":"{\"error\":\"boom\"}"}"""),
        )
        val failed = ChatJson.line("""{"type":"error","error":"llm_error","detail":"502: gone"}""") as ChatJson.Line.Failed
        assertEquals("llm_error", failed.error.code)
        assertEquals("502: gone", failed.error.detail)
        assertEquals(ChatJson.Line.Nothing, ChatJson.line("""{"type":"ping"}"""))
        assertEquals(ChatJson.Line.Nothing, ChatJson.line("not json"))
        val done = ChatJson.line("""{"type":"done","turn":{"conversation_id":4,"turn_id":9,"reply":"Hi","stop":"done","messages":[],"trace":[],"usage":{},"files":[]}}""")
        val reply = ChatJson.reply((done as ChatJson.Line.Done).turn, "hello")
        assertEquals(4L, reply.conversationId)
        assertEquals("Hi", reply.exchange.reply)
    }

    @Test fun keepsReasoningThoughtsAndToolsInTheOrderTheyHappened() {
        val c = ChatJson.conversation(ChatJson.parse("""
            {"id": 1, "title": "T",
             "messages": [
               {"turn_id": 5, "role": "user", "content": "2+2?"},
               {"turn_id": 5, "role": "assistant", "reasoning": "Add them.", "content": "Checking.",
                "tool_calls": [{"id": "c1", "type": "function", "function": {"name": "run_python", "arguments": "{}"}}]},
               {"turn_id": 5, "role": "tool", "tool_call_id": "c1", "content": "4"},
               {"turn_id": 5, "role": "assistant", "reasoning": "It printed 4.", "content": "Four."}
             ],
             "turns": [{"id": 5, "stop": "done", "trace": [{"call_id": "c1", "tool": "run_python", "arguments": {}, "ok": true, "duration_ms": 3}]}],
             "files": []}
        """.trimIndent()))
        val steps = c.exchanges.single().steps
        assertEquals(
            listOf(ExchangeStep.Reasoning("Add them."), ExchangeStep.Thought("Checking."), ExchangeStep.Tool(c.exchanges.single().tools.single()), ExchangeStep.Reasoning("It printed 4.")),
            steps,
        )
        assertEquals("Four.", c.exchanges.single().reply)
        assertEquals(ChatJson.Line.Event(TurnEvent.Reasoning(1, "Hm")), ChatJson.line("""{"type":"reasoning","round":1,"text":"Hm"}"""))
    }

    @Test fun readsACheckTurnAndUnread() {
        val json = """
            {"id": 7, "title": "Nuo", "main": true, "unread": 1,
             "messages": [
               {"id": 1, "turn_id": 20, "role": "user", "content": "", "created_at": 5},
               {"id": 2, "turn_id": 20, "role": "assistant", "content": "AAPL is at 175.", "created_at": 5}
             ],
             "turns": [{"id": 20, "model": "m", "stop": "done", "started_at": 5000, "finished_at": 6000, "model_calls": 1,
                        "prompt_tokens": 1, "completion_tokens": 1, "cost_usd": 0.001, "trace": [], "check_id": 4}],
             "checks": [{"id": 4, "conversation_id": 7, "what": "See if AAPL fell", "local_time": "2026-12-24 09:00",
                         "repeat": "weekly", "due_at": 9, "created_at": 1, "runs": 1, "last_run_at": 5000}]}
        """.trimIndent()
        val c = ChatJson.conversation(ChatJson.parse(json))
        assertEquals(1, c.unread)
        val e = c.exchanges.single()
        assertEquals("See if AAPL fell", e.check?.what)
        assertEquals("weekly", e.check?.repeat)
        assertEquals(5000L, e.startedAt)
        // A check that's gone since still marks the turn as one.
        val gone = ChatJson.conversation(ChatJson.parse(json.replace(Regex(""""checks": \[.*\]}""", RegexOption.DOT_MATCHES_ALL), """"checks": []}""")))
        assertEquals(4L, gone.exchanges.single().check?.id)
        assertEquals(2, ChatJson.summaries(ChatJson.parse("""[{"id": 7, "title": "Nuo", "created_at": 1, "updated_at": 2, "messages": 3, "cost_usd": 0, "unread": 2}]""")).single().unread)
    }

    /** A search's snippet, cut where it matched and without its Markdown. */
    @Test
    fun whatASearchFound() {
        val found = ChatJson.found(ChatJson.parse("""[
            {"conversation_id": 3, "title": "Trip", "hits": [
                {"message_id": 31, "role": "assistant", "created_at": 1, "snippet": "…the **\uE000ryokan\uE001** is\n\u20ac260 a \uE000night\uE001"},
                {"message_id": 30, "role": "user", "created_at": 1, "snippet": "x"}]},
            {"conversation_id": 4, "title": "By date", "hits": []}]"""))
        val f = found.single()
        assertEquals(listOf(3L, 31L), listOf(f.conversationId, f.messageId))
        assertEquals(false, f.mine)
        assertEquals("…the ryokan is €260 a night", f.snippet.joinToString("") { it.text })
        assertEquals(listOf("ryokan", "night"), f.snippet.filter { it.match }.map { it.text })
    }
}
