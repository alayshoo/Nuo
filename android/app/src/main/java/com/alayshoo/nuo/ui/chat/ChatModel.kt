package com.alayshoo.nuo.ui.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.delay

/** One thing Nuo did while answering. */
data class Step(val kind: Kind, val label: String, val detail: String) {
    enum class Kind { Reasoning, Tool }
}

sealed interface Turn {
    val id: Int

    data class User(override val id: Int, val text: String) : Turn

    data class Nuo(
        override val id: Int,
        val steps: List<Step>,
        /** Null while Nuo is still working. */
        val answer: String?,
    ) : Turn {
        val working: Boolean get() = answer == null
    }
}

/**
 * A scripted conversation for the UI mock-up. There is no agent behind it:
 * the last exchange plays out live (steps arriving, then the answer) so the
 * working and idle states can both be seen. [replay] runs it again.
 */
@Stable
class DemoChat {
    val turns = mutableStateListOf<Turn>()

    /** In the real app Nuo generates this from the conversation. */
    val title = "Spending and sleep"
    private var nextId = 0

    init {
        turns += Turn.User(nextId++, "How much did I spend on groceries last month?")
        turns += Turn.Nuo(
            nextId++,
            steps = listOf(
                Step(
                    Step.Kind.Reasoning, "Reasoned",
                    "Groceries for November. Pull that category from the ledger and compare it with October.",
                ),
                Step(Step.Kind.Tool, "ledger.search", "category: groceries · Nov 2026 → 23 transactions"),
                Step(Step.Kind.Tool, "ledger.search", "category: groceries · Oct 2026 → 19 transactions"),
            ),
            answer = """
                You spent **€412.60** on groceries in November, about €38 more than in October.

                Most of the difference came from two bigger shops in the second week:

                - **€86.40** at the market on the 9th
                - **€71.15** at the supermarket on the 12th

                The rest of the month looks like your usual rhythm.
            """.trimIndent(),
        )
    }

    /** Plays the live exchange. Suspends until Nuo has answered. */
    suspend fun playLive() {
        turns += Turn.User(nextId++, "And how have I been sleeping this week?")
        val id = nextId++
        fun update(steps: List<Step>, answer: String? = null) {
            val i = turns.indexOfFirst { it.id == id }
            val turn = Turn.Nuo(id, steps, answer)
            if (i < 0) turns += turn else turns[i] = turn
        }

        delay(500)
        val reasoning = Step(
            Step.Kind.Reasoning, "Reasoned",
            "Sleep sessions from Health Connect for the last seven nights, then the average and anything unusual.",
        )
        update(listOf(reasoning.copy(label = "Reasoning")))
        delay(1_800)
        val sleep = Step(Step.Kind.Tool, "health.sleep", "last 7 nights → 7 sessions")
        update(listOf(reasoning, sleep))
        delay(1_400)
        val compare = Step(Step.Kind.Tool, "health.sleep", "previous 7 nights → 7 sessions")
        update(listOf(reasoning, sleep, compare))
        delay(1_600)
        update(
            listOf(reasoning, sleep, compare),
            answer = """
                ## Your sleep this week

                Fairly well. You've averaged **7 h 05 min** a night, with Tuesday the outlier at just under six hours.

                ### Night by night

                | Night | Asleep | Woke | Duration | Deep | REM | vs. last week |
                |-------|-------:|-----:|---------:|-----:|----:|:-------------:|
                | Mon | 23:10 | 06:40 | 7 h 30 | 1 h 32 | 1 h 48 | +12 min |
                | Tue | 00:45 | 06:40 | 5 h 55 | 0 h 58 | 1 h 10 | −1 h 21 |
                | Wed | 23:25 | 06:50 | 7 h 25 | 1 h 25 | 1 h 41 | +4 min |
                | Thu | 23:40 | 07:00 | 7 h 20 | 1 h 19 | 1 h 39 | −8 min |
                | Fri | 23:55 | 07:30 | 7 h 35 | 1 h 30 | 1 h 52 | +15 min |

                You've also been falling asleep about *twenty minutes later* than the week before.
            """.trimIndent(),
        )
    }

    /**
     * Sends a message. There is no agent yet, so Nuo thinks for a moment and
     * says so, in Markdown like a real answer would be.
     */
    suspend fun send(text: String) {
        turns += Turn.User(nextId++, text.trim())
        val id = nextId++
        val thinking = Step(Step.Kind.Reasoning, "Reasoning", "No agent is connected yet; this is the UI mock-up.")
        turns += Turn.Nuo(id, listOf(thinking), answer = null)
        delay(2_200)
        val i = turns.indexOfFirst { it.id == id }
        turns[i] = Turn.Nuo(
            id,
            listOf(thinking.copy(label = "Reasoned")),
            answer = "I can't answer that yet: I'm still a **mock-up**, with nothing behind me. " +
                "Soon I'll be able to look into your health and finances to help.",
        )
    }

    /** Removes the live exchange so it can play again. */
    fun resetLive() {
        while (turns.size > 2) turns.removeAt(turns.lastIndex)
    }
}
