package com.alayshoo.nuo.server

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Chats for screenshots: a past conversation worked through with Python, a
 * list of others by title, and replies that take a moment, as the server's do.
 */
class DemoChats(
    private val replyDelayMs: Long = 2_500,
    /** The main chat: none (a server from before it), made but empty, or a few days in. */
    private val mainChat: MainChat = MainChat.Started,
    /** Nuo keeps a task list and hands tasks to threads (a server with them). */
    private val orchestrator: Boolean = false,
    /** A conversation where Nuo answers with charts and a table file. */
    private val withCharts: Boolean = false,
    /** A conversation where Nuo asks questions answered with a tap. */
    private val withChoices: Boolean = false,
) : ChatBackend {
    enum class MainChat { None, Empty, Started }

    /**
     * When set, a reply waits for this instead of the delay: screenshot tests
     * open it when they want the answer in, whatever the clocks are doing.
     */
    var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    /** When set, the answer is written from what is sent here, piece by piece, until it is closed. */
    var writing: kotlinx.coroutines.channels.Channel<String>? = null

    /** What was written from [writing], which the answer then lands as. */
    private var written = ""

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
                        ToolUse("write_skill", buildJsonObject { put("name", JsonPrimitive("revolut_import")) }, "updated", true, null, 30),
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
        // A web search: what was searched for, the short answer and its sources.
        val found = buildJsonObject {
            put(
                "answer",
                JsonPrimitive(
                    "The **12-month Euribor** averaged **2.31%** in November 2026, down from 2.38% in October " +
                        "(Euribor-rates.eu). The ECB held its deposit rate at 2.00% at its December meeting " +
                        "(ECB press release). Most forecasts expect rates to stay near this level through 2027.",
                ),
            )
            put(
                "sources",
                kotlinx.serialization.json.buildJsonArray {
                    add(buildJsonObject { put("title", JsonPrimitive("Euribor rates: 12 months")); put("url", JsonPrimitive("https://www.euribor-rates.eu/en/current-euribor-rates/4/euribor-rate-12-months/")) })
                    add(buildJsonObject { put("title", JsonPrimitive("Monetary policy decisions, December 2026")); put("url", JsonPrimitive("https://www.ecb.europa.eu/press/pr/date/2026/html/index.en.html")) })
                    add(buildJsonObject { put("title", JsonPrimitive("")); put("url", JsonPrimitive("https://www.bportugal.pt/en/page/interest-rates")) })
                },
            )
        }
        conversations[30] = Conversation(
            30, "Fixed or variable mortgage",
            listOf(
                Exchange(
                    30, "Should I move my mortgage to a fixed rate? What are rates doing now?",
                    thoughts = emptyList(),
                    tools = listOf(
                        ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select name, balance from v_products where kind = 'loan'")) }, "1 row", true, null, 60),
                        ToolUse(WEB_SEARCH, buildJsonObject { put("query", JsonPrimitive("12-month Euribor November 2026")) }, found.toString(), true, null, 4_200),
                    ),
                    reply = """
                        Rates have eased a little. The **12-month Euribor** averaged **2.31%** in November, down from 2.38% in October ([Euribor-rates.eu](https://www.euribor-rates.eu/en/current-euribor-rates/4/euribor-rate-12-months/)), and the ECB held its rate in December.

                        With **€142,300** left on your mortgage, each 0.25 point is about **€30 a month**. A fixed rate is worth it if the bank's offer is within about half a point of what you pay now.
                    """.trimIndent(),
                    stop = Stop.Done, files = emptyList(), costUsd = 0.011, model = "anthropic/claude-sonnet-5.5",
                ).let { e ->
                    e.copy(
                        steps = listOf(
                            ExchangeStep.Reasoning("Find the mortgage balance, then search for where rates are now."),
                            ExchangeStep.Tool(e.tools[0]),
                            ExchangeStep.Tool(e.tools[1]),
                        ),
                    )
                },
            ),
        )
        summaries += ConversationSummary(30, "Fixed or variable mortgage", daysAgo(2), daysAgo(2), 1, 0.011)
        // Files the person sent: a payslip read for its text, a receipt photo read by a model that sees.
        val payslip = buildJsonObject {
            put("name", JsonPrimitive(PAYSLIP))
            put("pages", JsonPrimitive(2))
            put(
                "text",
                JsonPrimitive(
                    "Payslip, November 2026\nGross pay 3,450.00\nIRS withholding (21.5%) -741.75\n" +
                        "Social security (11%) -379.50\nMeal allowance 211.20\nNet pay 2,539.95",
                ),
            )
        }
        val receipt = buildJsonObject {
            put("name", JsonPrimitive(RECEIPT))
            put(
                "text",
                JsonPrimitive(
                    "A pharmacy receipt, Farmácia Central, 4 Dec 2026.\nIbuprofen 400mg 4.95\nVitamin D 9.80\n" +
                        "Prescription (ref. 2231) 12.40\nTotal 27.15 EUR, NIF 245 118 903 printed at the bottom.",
                ),
            )
        }
        conversations[40] = Conversation(
            40, "Payslip and a pharmacy receipt",
            listOf(
                Exchange(
                    40, "Here's my November payslip and a pharmacy receipt. Is the tax taken right, and can I claim the receipt?",
                    thoughts = emptyList(),
                    tools = listOf(
                        ToolUse(READ_FILE, buildJsonObject { put("name", JsonPrimitive(PAYSLIP)) }, payslip.toString(), true, null, 380),
                        ToolUse(READ_FILE, buildJsonObject { put("name", JsonPrimitive(RECEIPT)) }, receipt.toString(), true, null, 3_100),
                    ),
                    reply = """
                        Your payslip looks right. **€741.75** was withheld for IRS on **€3,450** gross, which is 21.5%, the rate for your bracket in 2026.

                        The receipt counts as a health expense, as long as your NIF was on it, and it was:

                        - **€27.15** in all, with the prescription at €12.40
                        - 15% of it comes back in your tax return, about **€4.07**

                        Check that it shows up on e-Fatura as health by February.
                    """.trimIndent(),
                    stop = Stop.Done, files = emptyList(), costUsd = 0.007, model = "anthropic/claude-sonnet-5.5",
                    uploads = listOf(
                        ChatFile(41, PAYSLIP, "application/pdf", 184_320, uploaded = true),
                        ChatFile(RECEIPT_ID, RECEIPT, "image/jpeg", 412_000, uploaded = true),
                    ),
                ),
            ),
        )
        summaries += ConversationSummary(40, "Payslip and a pharmacy receipt", daysAgo(0, 3), daysAgo(0, 3), 1, 0.007)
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
        holidayPlan()
        if (mainChat == MainChat.Started) mainPlan()
        if (withCharts) chartsChat()
        if (withChoices) choicesChat()
    }

    /** An ask_user call as Nuo makes it. */
    private fun ask(spec: String) = ToolUse(
        "ask_user", kotlinx.serialization.json.Json.parseToJsonElement(spec), "{\"asked\":true}", true, null, 2,
    )

    /** Setting a budget: one question already answered with a tap, then two waiting. */
    private fun choicesChat() {
        val first = Exchange(
            CHOICES_TURN, "Help me set a budget for January",
            thoughts = emptyList(),
            tools = listOf(
                ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select account, count(*) from v_transactions group by 1")) }, "3 rows", true, null, 40),
                ask("""{"questions":[{"question":"Should the Revolut card count?","choices":["Yes, count it","No, leave it out"],"recommended":"Yes, count it"}]}"""),
            ),
            reply = "Happy to. Your Revolut card has 46 payments since October that aren't in the main account.",
            stop = Stop.Done, files = emptyList(), costUsd = 0.003, model = "anthropic/claude-sonnet-5.5",
        )
        val second = Exchange(
            CHOICES_TURN + 1, "Yes, count it",
            thoughts = emptyList(),
            tools = listOf(
                ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select month, sum(amount) from v_spending group by 1")) }, "3 rows", true, null, 50),
                ask("""{"questions":[
                    {"question":"What should the budget cover?","choices":["Everything","Day-to-day spending","Only eating out"],"recommended":"Day-to-day spending"},
                    {"question":"How tight?","choices":["Same as the last 3 months","10% less","20% less"],"recommended":"10% less"}]}"""),
            ),
            reply = "With it, you've spent **€2,203** a month over the last three months, €1,250 of it on rent and bills. Two things before I draft it:",
            stop = Stop.Done, files = emptyList(), costUsd = 0.004, model = "anthropic/claude-sonnet-5.5",
        )
        conversations[CHOICES_ID] = Conversation(CHOICES_ID, "January budget", listOf(first, second))
        summaries += ConversationSummary(CHOICES_ID, "January budget", now - 50_000, now - 20_000, 2, 0.007)
    }

    /** A show_chart call as Nuo makes it, numbered as the server answers. */
    private fun chart(n: Int, spec: String) = ToolUse(
        "show_chart", kotlinx.serialization.json.Json.parseToJsonElement(spec), "{\"chart\":$n}", true, null, 4,
    )

    /** Spending through the year, where November went, eating out by kind, and sleep: each answered with charts. */
    private fun chartsChat() {
        val query = ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select month, income, spending from v_monthly where year = 2026")) }, "11 rows", true, null, 60)
        val year = Exchange(
            CHARTS_TURN, "How has my spending moved this year?",
            thoughts = emptyList(),
            tools = listOf(
                query,
                chart(1, """{"kind":"line","title":"Income and spending, 2026","unit":"EUR",
                    "labels":["Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov"],
                    "series":[{"name":"Income","values":[3480,3480,3480,3520,3520,4890,3520,3520,3520,3560,3560]},
                              {"name":"Spending","values":[2410,2260,2380,2190,2240,2310,2580,3120,2290,2180,2140]}],
                    "note":"From your accounts and cards; transfers between your own accounts are left out."}"""),
            ),
            reply = """
                Steady, with one spike. You spent **€2,140** in November, your lowest month this year, and **€2,370** a month on average.

                [chart 1]

                August is the outlier at **€3,120**: the Algarve week and the car service landed in the same month. June's income jump is the summer bonus.
            """.trimIndent(),
            stop = Stop.Done, files = emptyList(), costUsd = 0.005, model = "anthropic/claude-sonnet-5.5",
        )
        val november = Exchange(
            CHARTS_TURN + 1, "Where did November's money go?",
            thoughts = emptyList(),
            tools = listOf(
                ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select category, sum(amount) from v_spending where month = '2026-11' group by 1")) }, "6 rows", true, null, 50),
                chart(1, """{"kind":"donut","title":"November by category","unit":"EUR",
                    "labels":["Housing","Groceries","Transport","Eating out","Bills","Other"],
                    "series":[{"name":"November","values":[950,413,182,146,128,321]}]}"""),
                chart(2, """{"kind":"ranked","title":"Where you spent most","unit":"EUR",
                    "labels":["Continente","Pingo Doce","Galp","Uber","Vodafone"],
                    "series":[{"name":"November","values":[286.4,126.2,96,54.3,38]}]}"""),
            ),
            reply = """
                Housing takes the biggest share, as usual. Groceries come next, at **€413**.

                [chart 1]

                Two supermarkets make up almost all of the groceries:

                [chart 2]
            """.trimIndent(),
            stop = Stop.Done, files = emptyList(), costUsd = 0.004, model = "anthropic/claude-sonnet-5.5",
        )
        val eating = Exchange(
            CHARTS_TURN + 2, "Show eating out by kind since June, and give me the numbers as a file",
            thoughts = emptyList(),
            tools = listOf(
                ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# eating out by kind and month, to /work/out/eating_out_2026.csv\n...")) }, "{\"files_written\":[\"eating_out_2026.csv\"]}", true, null, 820),
                chart(1, """{"kind":"stacked","title":"Eating out by month","unit":"EUR",
                    "labels":["Jun","Jul","Aug","Sep","Oct","Nov"],
                    "series":[{"name":"Restaurants","values":[96,104,162,88,79,91]},
                              {"name":"Takeaway","values":[41,38,55,47,52,29]},
                              {"name":"Coffee","values":[18,22,25,19,17,26]}]}"""),
            ),
            reply = """
                Restaurants drive it: August's trip pushed the month to **€242**. Takeaway has dropped since October.

                [chart 1]

                The table has every month with the number of visits.
            """.trimIndent(),
            stop = Stop.Done, files = listOf(ChatFile(CSV_ID, "eating_out_2026.csv", "text/csv", eatingCsv.size.toLong())), costUsd = 0.006, model = "anthropic/claude-sonnet-5.5",
        )
        val sleep = Exchange(
            CHARTS_TURN + 3, "How have I slept on weekdays compared with weekends lately?",
            thoughts = emptyList(),
            tools = listOf(
                ToolUse("health_query", buildJsonObject { put("sql", JsonPrimitive("select week, weekend, avg(hours) from v_sleep group by 1, 2")) }, "8 rows", true, null, 70),
                chart(1, """{"kind":"bars","title":"Sleep a night, by week","unit":"h",
                    "labels":["16 Nov","23 Nov","30 Nov","7 Dec","14 Dec"],
                    "series":[{"name":"Weekdays","values":[6.6,6.4,6.9,6.2,6.5]},{"name":"Weekends","values":[7.8,8.1,7.4,8.3,7.9]}]}"""),
                chart(2, """{"kind":"line","title":"Resting heart rate","unit":"bpm",
                    "labels":["1 Dec","2 Dec","3 Dec","4 Dec","5 Dec","6 Dec","7 Dec","8 Dec","9 Dec","10 Dec","11 Dec","12 Dec","13 Dec","14 Dec"],
                    "series":[{"name":"Resting","color":"magenta","values":[58,57,59,58,null,null,56,57,58,60,59,57,56,55]}],
                    "note":"No readings on the 5th and 6th: the watch was charging."}"""),
            ),
            reply = """
                About **an hour and a half less** on weekdays: 6.5 hours against 7.9 at weekends.

                [chart 1]

                It doesn't seem to wear on you much: your resting heart rate has held at 55 to 60.

                [chart 2]
            """.trimIndent(),
            stop = Stop.Done, files = emptyList(), costUsd = 0.005, model = "anthropic/claude-sonnet-5.5",
        )
        conversations[CHARTS_ID] = Conversation(CHARTS_ID, "Spending this year", listOf(year, november, eating, sleep))
        summaries += ConversationSummary(CHARTS_ID, "Spending this year", now - 60_000, now - 30_000, 4, 0.02)
    }

    /** The table Nuo wrote for eating out; a getter, as the conversation is made before the class's fields. */
    private val eatingCsv: ByteArray get() = run {
        """
        month,restaurants,takeaway,coffee,total,visits
        2026-06,96.00,41.00,18.00,155.00,11
        2026-07,104.00,38.00,22.00,164.00,12
        2026-08,162.00,55.00,25.00,242.00,17
        2026-09,88.00,47.00,19.00,154.00,10
        2026-10,79.00,52.00,17.00,148.00,10
        2026-11,91.00,29.00,26.00,146.00,11
        2026-12,34.00,12.00,9.00,55.00,4
        """.trimIndent().toByteArray()
    }

    /** The main chat a few days in: day-to-day things, its start already summarized. */
    private fun mainPlan() {
        val turns = listOf(
            "Morning! I slept badly again, maybe five hours." to """
                Sorry to hear it. Your watch has **5 h 10 min**, the third night under six hours this week.

                The three short nights all came after evenings with coffee past 17:00. Want to try none after lunch for a few days and see?
            """.trimIndent(),
            "Ok, let's try that." to "Good. I'll ask you on Friday how the nights went.",
            "What's on today?" to """
                - **7:30** Gym
                - **13:00** Lunch with Marta
                - **20:00** Dinner at Inês's parents'

                Rent, **€950**, also goes out today. Millennium has €2,140 before it.
            """.trimIndent(),
        )
        val talk = turns.mapIndexed { i, (q, a) ->
            Exchange(MAIN_TURN + i, q, emptyList(), emptyList(), a, Stop.Done, emptyList(), 0.004, "anthropic/claude-sonnet-5.5")
        }
        // Nuo sets itself a check, and the next morning it runs and writes.
        val today9 = java.time.LocalDate.now().atTime(9, 0)
        val schedule = Exchange(
            MAIN_TURN + 10, "Tell me at 9 if AAPL drops below 180", emptyList(),
            listOf(
                ToolUse("get_time", buildJsonObject {}, "{\"now\":\"...\"}", true, null, 3),
                ToolUse(
                    "schedule_check",
                    buildJsonObject {
                        put("when", JsonPrimitive(today9.toLocalDate().toString() + " 09:00"))
                        put("what", JsonPrimitive(AAPL_CHECK))
                    },
                    "{\"scheduled\":{\"id\":1}}", true, null, 12,
                ),
            ),
            "I'll look at 9:00 and tell you here.", Stop.Done, emptyList(), 0.003, "anthropic/claude-sonnet-5.5",
        )
        val ran = Exchange(
            MAIN_TURN + 11, "", emptyList(),
            listOf(ToolUse("finance_query", buildJsonObject { put("sql", JsonPrimitive("select ...")) }, "[]", true, null, 40)),
            "**AAPL is below 180.** It opened at **175.40**, down 3.1% since yesterday.\n\nYour 12 shares are worth **€1,940**, €65 less than on Monday.",
            Stop.Done, emptyList(), 0.005, "anthropic/claude-sonnet-5.5",
            check = Check(1, MAIN_ID, AAPL_CHECK, today9.toLocalDate().toString() + " 09:00", null, 0, daysAgo(1), runs = 1),
            startedAt = today9.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(),
        )
        val exchanges = talk + schedule + ran + if (orchestrator) handoff() else emptyList()
        conversations[MAIN_ID] = Conversation(MAIN_ID, "Nuo", exchanges, listOf(mainSummary(exchanges[0].turnId)), main = true)
        summaries += ConversationSummary(MAIN_ID, "Nuo", daysAgo(20), daysAgo(0, 1), 41, 0.31, main = true)
    }

    private fun at(daysBack: Int, h: Int, m: Int) =
        java.time.LocalDate.now().minusDays(daysBack.toLong()).atTime(h, m).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** The person hands Nuo a chore; Nuo lists it and gives it a thread, which later reports back. */
    private fun handoff(): List<Exchange> {
        val ask = Exchange(
            MAIN_TURN + 12, "Can you sort out the car insurance? It renews on the 15th and I think we're overpaying.", emptyList(),
            listOf(
                ToolUse(
                    "add_task",
                    buildJsonObject {
                        put("title", JsonPrimitive(INSURANCE))
                        put("next_step", JsonPrimitive("Collect quotes from three insurers"))
                    },
                    "{\"added\":{\"task_id\":1,\"title\":\"$INSURANCE\"}}", true, null, 6,
                ),
                ToolUse(
                    "delegate_task",
                    buildJsonObject {
                        put("task_id", JsonPrimitive(1))
                        put("instructions", JsonPrimitive(INSURANCE_ASK))
                    },
                    "{\"started\":1}", true, null, 5,
                ),
            ),
            "On it. I've put it on my list and a thread is collecting quotes now. I'll tell you here what it finds.",
            Stop.Done, emptyList(), 0.004, "anthropic/claude-sonnet-5.5", startedAt = at(0, 10, 12),
        )
        val report = Exchange(
            MAIN_TURN + 13, "", emptyList(),
            listOf(
                ToolUse(
                    "update_task",
                    buildJsonObject {
                        put("task_id", JsonPrimitive(1))
                        put("next_step", JsonPrimitive("Wait for the Fidelidade quote"))
                    },
                    "{\"updated\":{\"task_id\":1,\"title\":\"$INSURANCE\"}}", true, null, 4,
                ),
            ),
            "**Two quotes are in.** Ageas would be **€412** a year and Tranquilidade **€438**, against the **€519** you pay now. " +
                "Fidelidade answers by Thursday.\n\nNothing to do yet: I'll come back once the last one is in.",
            Stop.Done, emptyList(), 0.003, "anthropic/claude-sonnet-5.5",
            startedAt = at(0, 11, 40), wake = "report",
            wakeText = "Car insurance: Ageas €412 and Tranquilidade €438 a year, both with the same cover. Fidelidade replies by Thursday.",
        )
        return listOf(ask, report)
    }

    /** Nuo's own list, as the server has it. */
    private val taskList = mutableListOf(
        NuoTask(
            1, INSURANCE, "open", "Wait for the Fidelidade quote", THREAD_ID, "working", at(0, 10, 12), at(0, 11, 40), null,
            listOf(
                TaskNote(1, "Added: the policy renews on the 15th at €519 a year.", false, at(0, 10, 12)),
                TaskNote(2, "Handed to a thread to collect quotes.", false, at(0, 10, 12)),
                TaskNote(3, "Ageas €412, Tranquilidade €438. Fidelidade by Thursday.", false, at(0, 11, 40)),
            ),
        ),
        NuoTask(
            2, "Find a dentist near the new flat", "waiting", "Inês to say which mornings suit", null, null, at(2, 9, 0), at(1, 18, 5), null,
            listOf(TaskNote(4, "Three clinics within 10 minutes; asked which mornings suit.", false, at(1, 18, 5))),
        ),
        NuoTask(3, "Cancel the Disney+ subscription", "open", "Find which card it's billed to", null, "queued", at(0, 12, 0), at(0, 12, 0), null, emptyList()),
        NuoTask(
            4, "Move the emergency fund to the savings account", "done", null, null, null, at(6, 9, 0), at(4, 15, 30), at(4, 15, 30),
            listOf(TaskNote(5, "Moved €6,000 to the Millennium savings account.", false, at(4, 15, 30))),
        ),
        NuoTask(5, "Book the boiler service", "dropped", null, null, null, at(9, 9, 0), at(7, 10, 0), at(7, 10, 0), listOf(TaskNote(6, "The landlord books it.", true, at(7, 10, 0)))),
    )

    init {
        if (orchestrator && mainChat == MainChat.Started) {
            val handed = Exchange(
                THREAD_TURN, "", emptyList(),
                listOf(
                    ToolUse("web_search", buildJsonObject { put("query", JsonPrimitive("Ageas car insurance quote Portugal")) }, "[]", true, null, 30),
                    ToolUse("web_search", buildJsonObject { put("query", JsonPrimitive("Tranquilidade seguro auto simulação")) }, "[]", true, null, 28),
                ),
                "Ageas quotes **€412** a year and Tranquilidade **€438**, both third party with glass and assistance, like the current policy. " +
                    "Fidelidade only quotes by email; I asked and they reply by Thursday.",
                Stop.Done, emptyList(), 0.006, "anthropic/claude-sonnet-5.5",
                startedAt = at(0, 10, 13), wake = "thread", wakeText = INSURANCE_ASK,
            )
            conversations[THREAD_ID] = Conversation(THREAD_ID, INSURANCE, listOf(handed), taskId = 1)
            summaries += ConversationSummary(THREAD_ID, INSURANCE, at(0, 10, 13), at(0, 11, 38), 1, 0.006, taskId = 1)
            val old = Exchange(
                THREAD_TURN + 1, "", emptyList(), emptyList(),
                "Moved €6,000 from the current account to Millennium savings. The transfer shows as done.",
                Stop.Done, emptyList(), 0.002, "anthropic/claude-sonnet-5.5",
                startedAt = at(4, 15, 0), wake = "thread", wakeText = "Move €6,000 of the emergency fund to the savings account.",
            )
            conversations[THREAD_ID + 1] = Conversation(THREAD_ID + 1, "Move the emergency fund", listOf(old), taskId = 4)
            summaries += ConversationSummary(THREAD_ID + 1, "Move the emergency fund", at(4, 15, 0), at(4, 15, 28), 1, 0.002, taskId = 4)
        }
    }

    override suspend fun tasks(closed: Boolean): List<NuoTask> =
        if (!orchestrator) throw ServerError(404, "http_404", null) else taskList.filter { closed || it.active }

    override suspend fun updateTask(id: Long, status: String?, note: String?, nextStep: String?, title: String?): NuoTask {
        val i = taskList.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: throw ServerError(404, "task_not_found", null)
        val t = taskList[i]
        val now = System.currentTimeMillis()
        val closing = status == "done" || status == "dropped"
        val notes = t.notes + listOfNotNull(
            note?.let { TaskNote(100L + t.notes.size, it, true, now) },
            status?.takeIf { it != t.status }?.let { TaskNote(200L + t.notes.size, "Marked $it.", true, now) },
        )
        val changed = t.copy(
            status = status ?: t.status,
            nextStep = nextStep?.let { it.ifBlank { null } } ?: t.nextStep,
            title = title ?: t.title,
            closedAt = if (closing) now else if (status == "open") null else t.closedAt,
            updatedAt = now, notes = notes,
        )
        taskList[i] = changed
        return changed
    }

    /** The checks waiting, as the server lists them. */
    private val waiting = mutableListOf<Check>().apply {
        val today = java.time.LocalDate.now()
        fun at(d: java.time.LocalDate, h: Int, m: Int) = d.atTime(h, m).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val friday = today.with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.FRIDAY))
        val monday = today.with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.MONDAY))
        add(Check(2, MAIN_ID, "Ask how the nights went without coffee after lunch", "$friday 09:00", null, at(friday, 9, 0), now))
        add(Check(3, MAIN_ID, "Look at last week's spending and tell the user the three biggest changes", "$monday 08:30", "weekly", at(monday, 8, 30), now))
        val first = today.withDayOfMonth(1).plusMonths(1)
        add(Check(4, MAIN_ID, "Remind the user the gym membership renews, and check its price", "$first 10:00", "monthly", at(first, 10, 0), now))
        sortBy { it.dueAt }
    }

    override suspend fun checks(): List<Check> = if (mainChat == MainChat.None) throw ServerError(404, "http_404", null) else waiting.toList()

    override suspend fun cancelCheck(id: Long) {
        if (!waiting.removeAll { it.id == id }) throw ServerError(404, "check_not_found", null)
    }

    /** A check runs while the person is elsewhere: the main chat has something unread. */
    fun checkRan() {
        summaries.replaceAll { if (it.id == MAIN_ID) it.copy(unread = it.unread + 1) else it }
        conversations[MAIN_ID]?.let { conversations[MAIN_ID] = it.copy(unread = it.unread + 1) }
    }

    override suspend fun markRead(id: Long, through: Long?) {
        summaries.replaceAll { if (it.id == id) it.copy(unread = 0) else it }
        conversations[id]?.let { conversations[id] = it.copy(unread = 0) }
    }

    private fun mainSummary(afterTurnId: Long) = Compaction(
        1, throughMessageId = afterTurnId * 10, afterTurnId = afterTurnId,
        summary = """
            ## What the user wants
            - Keep up with their days: money, sleep and plans.

            ## Preferences & constraints
            - Short answers in the morning.

            ## Done so far
            - Set up a Holiday goal of €490 a month.

            ## Decisions made
            - None.

            ## Facts & figures
            - Rent: €950 on the 23rd.

            ## Unconfirmed
            - None.

            ## Open items
            - Ask on Friday how the nights went without coffee after lunch.

            ## Latest unanswered request
            - None.
        """.trimIndent(),
        model = "google/gemini-3-flash", costUsd = 0.0018, createdAt = daysAgo(1),
    )

    /** Summaries of the start of conversations, as the server stores them. */
    private val compactions = mutableMapOf<Long, List<Compaction>>()

    /** When set, the next reply says the conversation is being summarized. */
    var compactNext = false

    /** Conversations being summarized; the summary is stored once [summaryHold] completes (at once if unset). */
    private val summarizing = mutableSetOf<Long>()
    var summaryHold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    /** When set, a summary being written fails with this instead. */
    var summaryFails: CompactionError? = null

    /** A long conversation, its start summarized: four exchanges about saving for a trip to Japan. */
    private fun holidayPlan() {
        val id = HOLIDAY_ID
        val turns = listOf<Pair<String, String>>(
            "I want to go to Japan next October for two weeks with Inês. How much should I put aside?" to """
                For two people and two weeks, plan on about **€9,600**:

                | | Each | Both |
                |---|---|---|
                | Flights from Lisbon | €1,150 | €2,300 |
                | Places to stay (13 nights) | | €2,860 |
                | Rail pass, 14 days | €520 | €1,040 |
                | Food and the rest | €1,700 | €3,400 |

                From now to the end of September is ten months, so about **€960 a month** between you.
            """.trimIndent(),
            "Inês pays half. And we'd rather stay in ryokans for 4 of the nights, they're about €260 a night." to """
                With four ryokan nights at €260 and nine others at €220, stays come to **€3,020**, and the trip to about **€9,760**.

                Your half is **€4,880**: **€488 a month** for ten months.
            """.trimIndent(),
            "Ok, let's do €490 a month into the Holiday goal, from the 1st." to """
                Done: I proposed moving **€490 on the 1st of each month** from your Millennium account into **Holiday**, starting 1 January.

                At that pace you reach **€4,900** at the end of October, €20 over your half.
            """.trimIndent(),
            "Could I put in more in the summer, when I get the holiday bonus?" to """
                Yes. Your June payslip usually carries the holiday bonus, about **€1,400** after tax last year.

                If €900 of it goes to Holiday in June, you can drop to **€390 a month** the rest of the time and still reach your **€4,880** by October.
            """.trimIndent(),
        )
        val exchanges = turns.mapIndexed { i, (q, a) ->
            Exchange(HOLIDAY_TURN + i, q, emptyList(), emptyList(), a, Stop.Done, emptyList(), 0.006, "anthropic/claude-sonnet-5.5")
        }
        conversations[id] = Conversation(id, "Holiday savings plan", exchanges, listOf(holidaySummary(1, exchanges[1].turnId)))
        summaries.removeAll { it.title == "Holiday savings plan" }
        summaries += ConversationSummary(id, "Holiday savings plan", daysAgo(3), daysAgo(3), exchanges.size, 0.026)
    }

    private fun holidaySummary(id: Long, afterTurnId: Long) = Compaction(
        id, throughMessageId = afterTurnId * 10, afterTurnId = afterTurnId,
        summary = """
            ## What the user wants
            - Save for two weeks in Japan next October, with Inês.

            ## Preferences & constraints
            - Inês pays half of everything.
            - Four of the 13 nights in ryokans; the rest in hotels.

            ## Done so far
            - Estimated the trip for two from flights, stays, a rail pass and daily costs.
            - Updated the estimate with the ryokan nights.

            ## Decisions made
            - The user saves their half over the ten months to the end of September.

            ## Facts & figures
            - Flights Lisbon to Tokyo: €1,150 each, return.
            - Ryokan: €260 a night, 4 nights. Hotels: €220 a night, 9 nights. Stays: €3,020.
            - Rail pass, 14 days: €520 each.
            - Trip total: €9,760. The user's half: €4,880, or €488 a month.

            ## Unconfirmed
            - Hotel prices are an average from October last year, not quotes.

            ## Open items
            - None.

            ## Latest unanswered request
            - None.
        """.trimIndent(),
        model = "google/gemini-3-flash", costUsd = 0.0021, createdAt = daysAgo(3),
    )

    override suspend fun conversations() = summaries.sortedByDescending { it.updatedAt }

    override suspend fun main(): Conversation? = when (mainChat) {
        MainChat.None -> null
        else -> {
            if (MAIN_ID !in conversations) {
                conversations[MAIN_ID] = Conversation(MAIN_ID, "Nuo", emptyList(), main = true)
                summaries += ConversationSummary(MAIN_ID, "Nuo", now, now, 0, 0.0, main = true)
            }
            conversation(MAIN_ID)
        }
    }

    override suspend fun conversation(id: Long) = (conversations[id] ?: throw ServerError(404, "conversation_not_found", null)).also { c ->
        // A summary being written is stored once it is let through: up to the third answer from the end.
        if (id in summarizing && summaryHold?.isCompleted != false && c.exchanges.size >= 3) {
            summarizing -= id
            conversations[id] = summaryFails?.let { c.copy(compactionError = it) } ?: c.copy(compactionError = null, compactions = c.compactions + holidaySummary(c.compactions.size + 1L, c.exchanges[c.exchanges.size - 3].turnId))
        }
    }.let { conversations.getValue(id) }.let { c ->
        c.copy(compacting = id in summarizing, exchanges = c.exchanges.map { it.copy(messageIds = listOf(it.turnId), memoryChanges = agent.changes(it.turnId), skillChanges = agent.skillChanges(it.turnId), proposals = agent.proposals(it.turnId)) })
    }

    override suspend fun memories(deleted: Boolean) = agent.memories(deleted)
    override suspend fun memory(id: Long) = agent.history(id)
    override suspend fun createMemory(text: String, summary: String, pinned: Boolean, computers: Boolean?) = agent.create(text, summary, pinned, computers)
    override suspend fun editMemory(id: Long, text: String, summary: String, pinned: Boolean, computers: Boolean?) = agent.edit(id, text, summary, pinned, computers)
    override suspend fun deleteMemory(id: Long) = agent.delete(id)
    override suspend fun restoreMemory(id: Long, versionId: Long) = agent.restore(id, versionId)
    override suspend fun skills(deleted: Boolean) = agent.skills(deleted)
    override suspend fun skill(id: Long) = agent.skillHistory(id)
    override suspend fun createSkill(name: String, description: String, instructions: String, computers: Boolean?) = agent.createSkill(name, description, instructions, computers)
    override suspend fun editSkill(id: Long, name: String, description: String, instructions: String, computers: Boolean?) = agent.editSkill(id, name, description, instructions, computers)
    override suspend fun deleteSkill(id: Long) = agent.deleteSkill(id)
    override suspend fun restoreSkill(id: Long, versionId: Long) = agent.restoreSkill(id, versionId)
    override suspend fun proposal(id: Long) = agent.proposal(id)
    override suspend fun approve(id: Long) = agent.approve(id)
    override suspend fun reject(id: Long, note: String?) = agent.reject(id, note)
    override suspend fun revertRecord(id: Long) = agent.revert(id)

    /** Streams like the server: a tool, then the start of the answer, then the rest once the reply is due. */
    override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
        if (conversationId != null && conversationId in summarizing) {
            // As the server does: the message waits until the summary is stored.
            onEvent(TurnEvent.Compacting)
            summaryHold?.await()
            conversation(conversationId)
        }
        onEvent(TurnEvent.Round(1, turn = 1, stoppable = true))
        if (attachments.isNotEmpty()) {
            // Each file opened in turn, the last still being read while the reply is held: "Reading receipt.jpg".
            attachments.forEachIndexed { i, a ->
                onEvent(TurnEvent.ToolStart(1, "read$i", READ_FILE, buildJsonObject { put("name", JsonPrimitive(a.name)) }))
                if (i == attachments.lastIndex) hold?.await()
                onEvent(TurnEvent.ToolEnd("read$i", true, null, """{"name":"${a.name}","text":"…"}"""))
            }
            return chat(conversationId, message, attachments, dictated)
        }
        if ("Euribor" in message) {
            // A search still running while the reply is held: "Searching the web".
            onEvent(TurnEvent.ToolStart(1, "search", WEB_SEARCH, buildJsonObject { put("query", JsonPrimitive("12-month Euribor today")) }))
            hold?.await()
            onEvent(TurnEvent.ToolEnd("search", true, null, """{"answer":"About 2.3%.","sources":[]}"""))
            return chat(conversationId, message, attachments, dictated)
        }
        onEvent(TurnEvent.Reasoning(1, "The savings rate is what was kept of what came in. Sum both for this year."))
        onEvent(TurnEvent.ToolStart(1, "demo", "run_python", buildJsonObject { put("code", JsonPrimitive("# read the ledger\n...")) }))
        onEvent(TurnEvent.ToolEnd("demo", true, null, "done"))
        onEvent(TurnEvent.Round(2, turn = 1, stoppable = true))
        writing?.let { pieces -> for (piece in pieces) { written += piece; onEvent(TurnEvent.Text(2, piece)) } }
            ?: onEvent(TurnEvent.Text(2, "In the demo there is no model behind me, "))
        return chat(conversationId, message, attachments, dictated)
    }

    /** What every recording says in the demo. */
    var heard = "How much did I spend on groceries last month compared to eating out?"

    /** Holds a recording's words back until completed, as [hold] does replies. */
    var transcribing: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun transcribe(audio: ByteArray, mediaType: String): String {
        transcribing?.await() ?: delay(600)
        return heard
    }

    /** Another message waits: the answer being worked on ends early, once [hold] lets it. */
    private var cut = false
    override suspend fun makeWay(id: Long, turn: Long) { cut = true }
    override suspend fun keepGoing(id: Long, turn: Long) { cut = false }

    /** The person pressed stop: the answer ends where it was. */
    private var halted = false
    override suspend fun stop(id: Long, turn: Long) { halted = true; hold?.complete(Unit) }

    /** As the server's: the first message in each chat with the words, best matched first. */
    override suspend fun search(query: String): List<ChatFound> = conversations.values.mapNotNull { c ->
        c.exchanges.asReversed().firstNotNullOfOrNull { e ->
            listOf(true to e.message, false to e.reply.orEmpty()).firstOrNull { it.second.contains(query, ignoreCase = true) }?.let { (mine, text) ->
                val at = text.indexOf(query, ignoreCase = true)
                val from = text.lastIndexOf(' ', (at - 40).coerceAtLeast(0)) + 1
                val pieces = listOf(
                    ChatFound.Piece((if (from > 0) "…" else "") + text.substring(from, at), false),
                    ChatFound.Piece(text.substring(at, at + query.length), true),
                    ChatFound.Piece(text.substring(at + query.length).take(90), false),
                )
                ChatFound(c.id, e.turnId, mine, pieces.map { it.copy(text = it.text.replace(Regex("[*#\\s]+"), " ")) }.filter { it.text.isNotEmpty() })
            }
        }
    }

    override suspend fun compact(id: Long): Boolean {
        if (conversations.getValue(id).exchanges.size < 3) return false
        summarizing += id
        return true
    }

    override suspend fun reset(id: Long): Reset? {
        val c = conversations.getValue(id)
        val last = c.exchanges.lastOrNull()?.turnId ?: return null
        if (c.resets.lastOrNull()?.afterTurnId == last) return null
        // Numbered along with the summaries.
        val reset = Reset(1L + maxOf(c.compactions.maxOfOrNull { it.id } ?: 0L, c.resets.maxOfOrNull { it.id } ?: 0L), last, System.currentTimeMillis())
        conversations[id] = c.copy(resets = c.resets + reset)
        return reset
    }

    override suspend fun chat(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean): ChatReply {
        hold?.await() ?: delay(replyDelayMs)
        val stopped = cut.also { cut = false }
        val haltedNow = halted.also { halted = false }
        val id = conversationId ?: (summaries.filter { it.id != MAIN_ID }.maxOf { it.id } + 1)
        val exchange = Exchange(
            nextTurn++, message, emptyList(),
            listOf(ToolUse("run_python", buildJsonObject { put("code", JsonPrimitive("# read the ledger\n...")) }, "done", true, null, 700)),
            if (haltedNow) written.trim().ifEmpty { "In the demo there is no model behind me," }.also { written = "" } else written.trim().ifEmpty { "In the demo there is no model behind me, so this is a stand-in answer. On your server I'd read your ledger and work it out." }.also { written = "" }.takeUnless { stopped },
            if (haltedNow) Stop.Stopped else if (stopped) Stop.Interrupted else Stop.Done, emptyList(), 0.003, "anthropic/claude-sonnet-5.5",
            uploads = attachments.mapIndexed { i, a -> a.asFile(1_000L + nextTurn * 10 + i) },
            dictated = dictated,
        )
        val before = conversations[id]
        conversations[id] = Conversation(id, before?.title ?: message.take(40), before?.exchanges.orEmpty() + exchange, before?.compactions.orEmpty(), main = id == MAIN_ID, resets = before?.resets.orEmpty())
        summaries.removeAll { it.id == id }
        summaries += ConversationSummary(id, conversations.getValue(id).title, before?.let { now } ?: now, System.currentTimeMillis(), conversations.getValue(id).exchanges.size, 0.0, main = id == MAIN_ID)
        val compacting = compactNext.also { compactNext = false }
        if (compacting) summarizing += id
        return ChatReply(id, exchange, compacting)
    }

    override suspend fun rename(id: Long, title: String) {
        conversations[id]?.let { conversations[id] = it.copy(title = title) }
        summaries.replaceAll { if (it.id == id) it.copy(title = title) else it }
    }

    override suspend fun delete(id: Long) {
        if (id == MAIN_ID) throw ServerError(409, "main_conversation", null)
        conversations.remove(id)
        summaries.removeAll { it.id == id }
    }

    override suspend fun file(conversationId: Long, fileId: Long): ByteArray =
        when (fileId) {
            RECEIPT_ID -> receiptPhoto
            CSV_ID -> eatingCsv
            else -> throw ServerError(404, "file_not_found", null)
        }

    /** Files as the person would pick them, for screenshots that put them in the typing box. */
    fun picked(): List<Attachment> = listOf(
        Attachment(RECEIPT, "image/jpeg", receiptPhoto),
        Attachment("bank_statement_nov.pdf", "application/pdf", ByteArray(248_000)),
    )

    /** A photo of a receipt on a table, drawn: thin paper, lines of print, a total. */
    private val receiptPhoto: ByteArray by lazy {
        val bitmap = android.graphics.Bitmap.createBitmap(600, 800, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        canvas.drawColor(0xFF8A7560.toInt())
        val paper = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF6F2EA.toInt() }
        canvas.save()
        canvas.rotate(-4f, 300f, 400f)
        canvas.drawRect(140f, 60f, 470f, 760f, paper)
        val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF4A4642.toInt(); strokeWidth = 7f }
        listOf(110f to 0.8f, 140f to 0.5f, 220f to 0.9f, 260f to 0.7f, 300f to 0.85f, 340f to 0.6f, 420f to 0.9f, 480f to 0.4f, 640f to 0.7f)
            .forEach { (y, len) -> canvas.drawLine(170f, y, 170f + 270f * len, y, ink) }
        ink.strokeWidth = 12f
        canvas.drawLine(170f, 540f, 440f, 540f, ink)
        canvas.restore()
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
        out.toByteArray()
    }
}

private const val WEB_SEARCH = "web_search"
private const val READ_FILE = "read_file"
private const val PAYSLIP = "payslip_nov_2026.pdf"
private const val RECEIPT = "receipt.jpg"
private const val RECEIPT_ID = 42L
const val HOLIDAY_ID = 4L
const val CHARTS_ID = 70L
const val CHOICES_ID = 80L
private const val CHOICES_TURN = 800L
private const val CHARTS_TURN = 700L
private const val CSV_ID = 71L
const val MAIN_ID = 50L
private const val AAPL_CHECK = "See if AAPL fell below 180; the user wants to know"
private const val MAIN_TURN = 500L
private const val HOLIDAY_TURN = 400L
const val THREAD_ID = 60L
private const val THREAD_TURN = 600L
private const val INSURANCE = "Compare car insurance before the renewal"
private const val INSURANCE_ASK =
    "Get yearly quotes from Ageas, Tranquilidade and Fidelidade for the Golf, with the same cover as now (third party, glass, assistance). " +
        "The current policy is €519 and renews on the 15th."
