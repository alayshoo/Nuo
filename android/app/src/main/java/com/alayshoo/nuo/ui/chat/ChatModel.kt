package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Pending
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import com.alayshoo.nuo.server.argumentsText

/** One thing Nuo did while answering. */
data class Step(val kind: Kind, val label: String, val detail: String) {
    enum class Kind { Reasoning, Tool }
}

/** What the chat shows, turn by turn. */
sealed interface Turn {
    val key: String

    data class User(override val key: String, val text: String) : Turn

    data class Nuo(
        override val key: String,
        val steps: List<Step>,
        /** Null while Nuo is still working, or when it stopped without one. */
        val answer: String?,
        val working: Boolean = false,
        val files: List<ChatFile> = emptyList(),
        /** Why Nuo stopped short, when it did. */
        val note: String? = null,
    ) : Turn

    /** A message that didn't go through. */
    /** A message that didn't go through; [waiting] while it may still be answered, when it can only be checked on. */
    data class Failed(override val key: String, val message: String, val needsSetup: Boolean, val waiting: Boolean = false) : Turn
}

/** The conversation's turns, then the message on its way (with Nuo at work) or the one that failed. */
fun turns(exchanges: List<Exchange>, pending: Pending?): List<Turn> = buildList {
    exchanges.forEach { e ->
        add(Turn.User("u${e.turnId}", e.message))
        add(Turn.Nuo("n${e.turnId}", steps(e), e.reply, files = e.files, note = note(e)))
    }
    if (pending != null) {
        add(Turn.User("pending-user", pending.message))
        if (pending.error == null) add(Turn.Nuo("pending-nuo", emptyList(), null, working = true))
        else add(Turn.Failed("pending-failed", pending.error, pending.needsSetup, pending.lost))
    }
}

private fun steps(e: Exchange): List<Step> =
    e.thoughts.map { Step(Step.Kind.Reasoning, "Thought", it) } + e.tools.map(::step)

private fun step(t: ToolUse): Step {
    val args = t.argumentsText()?.trim()?.let { if (it.length > 1_500) it.take(1_500) + "…" else it }
    val out = when {
        !t.ok -> "Failed: ${t.error ?: t.result ?: "no reason given"}"
        else -> t.result?.trim()?.let { if (it.length > 1_500) it.take(1_500) + "…" else it }
    }
    return Step(Step.Kind.Tool, toolName(t.tool), listOfNotNull(args, out?.let { "→ $it" }).joinToString("\n\n"))
}

/** A tool's name as a person reads it. */
fun toolName(tool: String): String = when (tool) {
    "run_python" -> "Python"
    else -> tool.replace('_', ' ')
}

private fun note(e: Exchange): String? = when (e.stop) {
    Stop.Done -> if (e.reply == null) "Nuo didn't answer this time. Try asking again." else null
    Stop.Empty -> "Nuo didn't answer this time. Try asking again."
    Stop.MaxRounds -> "Nuo stopped after the most steps it may take for one answer."
    Stop.Budget -> "Nuo stopped at the most it may spend on one answer."
    Stop.Timeout -> "Nuo ran out of time for this answer."
}
