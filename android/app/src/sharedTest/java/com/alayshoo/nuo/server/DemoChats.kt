package com.alayshoo.nuo.server

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Chats for screenshots: a past conversation worked through with Python, a
 * list of others by title, and replies that take a moment, as the server's do.
 */
class DemoChats(private val replyDelayMs: Long = 2_500) : ChatBackend {
    /**
     * When set, a reply waits for this instead of the delay: screenshot tests
     * open it when they want the answer in, whatever the clocks are doing.
     */
    var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private val now = System.currentTimeMillis()
    private fun daysAgo(d: Int, hours: Int = 0) = now - d * 86_400_000L - hours * 3_600_000L

    private val conversations = mutableMapOf<Long, Conversation>()
    private val summaries = mutableListOf<ConversationSummary>()
    private var nextTurn = 100L

    /** Memories and proposals, as the server keeps them. */
    val agent = DemoAgent(now)

    init {
        val code = """
            import pandas as pd
            tx = pd.read_csv('/work/data/transactions.csv', parse_dates=['date'])
            food = tx[tx.category == 'Groceries']
            print(food.groupby(food.date.dt.to_period('M')).amount.sum().tail(2))
        """.trimIndent()
        conversations[1] = Conversation(
            1, "Groceries and eating out",
            listOf(
                Exchange(
                    1, "How much did I spend on groceries last month?",
                    thoughts = listOf("Sum November's groceries from the ledger and compare with October."),
                    tools = listOf(
                        ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive(code)) }, "date\n2026-10   -374.20\n2026-11   -412.60", true, null, 840),
                    ),
                    reply = """
                        You spent **€412.60** on groceries in November, about €38 more than in October.

                        Most of the difference came from two bigger shops in the second week:

                        - **€86.40** at Continente on the 9th
                        - **€71.15** at Pingo Doce on the 12th

                        The rest of the month looks like your usual rhythm.
                    """.trimIndent(),
                    stop = Stop.Done, files = emptyList(), costUsd = 0.004, model = "anthropic/claude-sonnet-5.5",
                ),
                Exchange(
                    2, "And eating out, month by month since the summer?",
                    thoughts = emptyList(),
                    tools = listOf(
                        ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# eating out and takeaway by month\n...")) }, "6 months", true, null, 910),
                        ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# the same months a year earlier\n...")) }, "6 months", true, null, 620),
                    ),
                    reply = """
                        ## Eating out since June

                        Fairly steady, with **€168** a month on average and August the outlier.

                        | Month | Restaurants | Takeaway | Coffee | Total | Visits | vs. last year |
                        |-------|------------:|---------:|-------:|------:|-------:|:-------------:|
                        | Jun | €96 | €41 | €18 | €155 | 11 | +€12 |
                        | Jul | €104 | €38 | €22 | €164 | 12 | +€9 |
                        | Aug | €162 | €55 | €25 | €242 | 17 | +€61 |
                        | Sep | €88 | €47 | €19 | €154 | 10 | −€4 |
                        | Oct | €79 | €52 | €17 | €148 | 10 | −€11 |
                        | Nov | €91 | €29 | €26 | €146 | 11 | −€20 |

                        Takeaway has been *drifting down* since October.
                    """.trimIndent(),
                    stop = Stop.Done, files = listOf(ChatFile(7, "eating_out.csv", "text/csv", 1_240)), costUsd = 0.006, model = "anthropic/claude-sonnet-5.5",
                ).let { e ->
                    // As a reasoning model leaves it: why it looks where it looks, before each call.
                    e.copy(
                        steps = listOf(
                            ExchangeStep.Reasoning("Eating out spans three categories here: restaurants, takeaway and coffee. Group them by month from June."),
                            ExchangeStep.Tool(e.tools[0]),
                            ExchangeStep.Reasoning("To say whether this is high, compare each month with the same month last year."),
                            ExchangeStep.Tool(e.tools[1]),
                        ),
                    )
                },
            ),
        )
        summaries += ConversationSummary(1, "Groceries and eating out", daysAgo(0, 30), daysAgo(0, 1), 2, 0.01)
        conversations[20] = Conversation(
            20, "Revolut spending",
            listOf(
                Exchange(
                    20, "Add my October spending from the Revolut app, it's in this export.",
                    thoughts = emptyList(),
                    tools = listOf(
                        ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# read the export and match categories\n...")) }, "3 rows", true, null, 760),
                        ToolUse("propose_changes", buildJsonObject { put("summary", JsonPrimitive("October on the Revolut card")) }, "proposed", true, null, 120),
                    ),
                    reply = "I found **3 card payments** in October and matched each to a category. They're ready for you to review.",
                    stop = Stop.Done, files = emptyList(), costUsd = 0.005, model = "anthropic/claude-sonnet-5.5",
                ),
                Exchange(
                    21, "Now November. Also the Continente shop on the 9th was groceries, and I think Netflix went up.",
                    thoughts = listOf("Read the November rows, check them against what's already in the ledger, then fix the two the person mentioned."),
                    tools = listOf(
                        ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# November rows from the export\n...")) }, "5 rows", true, null, 810),
                        ToolUse("write_memory", buildJsonObject { put("summary", JsonPrimitive("Revolut is the everyday card")) }, "saved", true, null, 40),
                        ToolUse("propose_changes", buildJsonObject { put("summary", JsonPrimitive("November from your Revolut export")) }, "proposed", true, null, 140),
                    ),
                    reply = """
                        November's export has **5 payments, €130.59** in all. I've put them on a new *Revolut card* account, since these are card payments rather than savings.

                        While checking, I also found:

                        - the **Continente** shop on the 9th, moved from eating out to groceries
                        - **Netflix** went up to €17.99 in November
                        - a **Pingo Doce** payment on the 3rd that was in twice, once from the export

                        Have a look and approve it if it's right.
                    """.trimIndent(),
                    stop = Stop.Done, files = emptyList(), costUsd = 0.008, model = "anthropic/claude-sonnet-5.5",
                ),
            ),
        )
        summaries += ConversationSummary(20, "Revolut spending", daysAgo(1, 3), daysAgo(0, 2), 2, 0.013)
        listOf(
            "Weekly budget check-in" to daysAgo(0, 5), "Electricity bill jump" to daysAgo(1), "Holiday savings plan" to daysAgo(3),
            "Subscriptions to cancel" to daysAgo(4), "Splitting the rent" to daysAgo(12), "Emergency fund target" to daysAgo(16),
            "Where my bonus went" to daysAgo(40),
        ).forEachIndexed { i, (title, at) ->
            val id = 2L + i
            summaries += ConversationSummary(id, title, at, at, 1, 0.002)
            conversations[id] = Conversation(
                id, title,
                listOf(Exchange(nextTurn++, title, emptyList(), emptyList(), "This one is only a title in the demo.", Stop.Done, emptyList(), 0.0, null)),
            )
        }
    }

    override suspend fun conversations() = summaries.sortedByDescending { it.updatedAt }

    override suspend fun conversation(id: Long) = (conversations[id] ?: throw ServerError(404, "conversation_not_found", null)).let { c ->
        c.copy(exchanges = c.exchanges.map { it.copy(memoryChanges = agent.changes(it.turnId), proposals = agent.proposals(it.turnId)) })
    }

    override suspend fun memories(deleted: Boolean) = agent.memories(deleted)
    override suspend fun memory(id: Long) = agent.history(id)
    override suspend fun createMemory(text: String, summary: String, pinned: Boolean) = agent.create(text, summary, pinned)
    override suspend fun editMemory(id: Long, text: String, summary: String, pinned: Boolean) = agent.edit(id, text, summary, pinned)
    override suspend fun deleteMemory(id: Long) = agent.delete(id)
    override suspend fun restoreMemory(id: Long, versionId: Long) = agent.restore(id, versionId)
    override suspend fun proposal(id: Long) = agent.proposal(id)
    override suspend fun approve(id: Long) = agent.approve(id)
    override suspend fun reject(id: Long, note: String?) = agent.reject(id, note)
    override suspend fun revertRecord(id: Long) = agent.revert(id)

    /** Streams like the server: a tool, then the start of the answer, then the rest once the reply is due. */
    override suspend fun chatStream(conversationId: Long?, message: String, onEvent: (TurnEvent) -> Unit): ChatReply {
        onEvent(TurnEvent.Round(1))
        onEvent(TurnEvent.Reasoning(1, "The savings rate is what was kept of what came in. Sum both for this year."))
        onEvent(TurnEvent.ToolStart(1, "demo", "run_python", buildJsonObject { put("code", JsonPrimitive("# read the ledger\n...")) }))
        onEvent(TurnEvent.ToolEnd("demo", true, null, "done"))
        onEvent(TurnEvent.Round(2))
        onEvent(TurnEvent.Text(2, "In the demo there is no model behind me, "))
        return chat(conversationId, message)
    }

    override suspend fun chat(conversationId: Long?, message: String): ChatReply {
        hold?.await() ?: delay(replyDelayMs)
        val id = conversationId ?: (summaries.maxOf { it.id } + 1)
        val exchange = Exchange(
            nextTurn++, message, emptyList(),
            listOf(ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# read the ledger\n...")) }, "done", true, null, 700)),
            "In the demo there is no model behind me, so this is a stand-in answer. On your server I'd read your ledger and work it out.",
            Stop.Done, emptyList(), 0.003, "anthropic/claude-sonnet-5.5",
        )
        val before = conversations[id]
        conversations[id] = Conversation(id, before?.title ?: message.take(40), before?.exchanges.orEmpty() + exchange)
        summaries.removeAll { it.id == id }
        summaries += ConversationSummary(id, conversations.getValue(id).title, before?.let { now } ?: now, System.currentTimeMillis(), conversations.getValue(id).exchanges.size, 0.0)
        return ChatReply(id, exchange)
    }

    override suspend fun rename(id: Long, title: String) {
        conversations[id]?.let { conversations[id] = it.copy(title = title) }
        summaries.replaceAll { if (it.id == id) it.copy(title = title) else it }
    }

    override suspend fun delete(id: Long) {
        conversations.remove(id)
        summaries.removeAll { it.id == id }
    }

    override suspend fun file(conversationId: Long, fileId: Long): ByteArray = throw ServerError(404, "file_not_found", null)
}
