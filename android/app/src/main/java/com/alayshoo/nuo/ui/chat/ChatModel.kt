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
            answer = "You spent €412.60 on groceries in November, about €38 more than in October. " +
                "Most of the difference came from two bigger shops in the second week; " +
                "the rest of the month looks like your usual rhythm.",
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
            answer = "Fairly well. You've averaged 7 h 05 min a night, with Tuesday the outlier at " +
                "just under six hours. You've also been falling asleep about twenty minutes later " +
                "than the week before.",
        )
    }

    /** Removes the live exchange so it can play again. */
    fun resetLive() {
        while (turns.size > 2) turns.removeAt(turns.lastIndex)
    }
}
