package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Live
import com.alayshoo.nuo.server.LiveTool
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
        /** While working: what Nuo is doing right now, when the server says. */
        val activity: String? = null,
    ) : Turn

    /** A message that didn't go through. */
    /** A message that didn't go through; [waiting] while it may still be answered, when it can only be checked on. */
    data class Failed(override val key: String, val message: String, val needsSetup: Boolean, val waiting: Boolean = false) : Turn
}

/**
 * The conversation's turns, then the message on its way (with Nuo at work,
 * as far as [live] shows) or the one that failed.
 */
fun turns(exchanges: List<Exchange>, pending: Pending?, live: Live? = null): List<Turn> = buildList {
    exchanges.forEach { e ->
        add(Turn.User("u${e.turnId}", e.message))
        add(Turn.Nuo("n${e.turnId}", steps(e), e.reply, files = e.files, note = note(e)))
    }
    if (pending != null) {
        add(Turn.User("pending-user", pending.message))
        if (pending.error == null) add(working(live))
        else add(Turn.Failed("pending-failed", pending.error, pending.needsSetup, pending.lost))
    }
}

/**
 * Nuo at work. A round that called tools was thinking aloud, so its text is
 * a step; the latest round's text, before it calls anything, is the answer
 * as it is being written.
 */
private fun working(live: Live?): Turn.Nuo {
    val rounds = live?.rounds.orEmpty()
    val writing = rounds.lastOrNull()?.takeIf { it.tools.isEmpty() && it.text.isNotBlank() }
    val steps = rounds.flatMap { r ->
        val thought = r.text.trim().takeIf { it.isNotEmpty() && r !== writing }?.let { Step(Step.Kind.Reasoning, "Thought", it) }
        listOfNotNull(thought) + r.tools.map(::step)
    }
    val running = rounds.flatMap { it.tools }.lastOrNull { !it.done }
    val activity = when {
        running != null -> "Running ${toolName(running.tool)}"
        writing != null -> "Answering"
        else -> null
    }
    return Turn.Nuo("pending-nuo", steps, writing?.text, working = true, activity = activity)
}

private fun step(t: LiveTool): Step {
    val args = t.arguments?.let { a ->
        ((a as? kotlinx.serialization.json.JsonObject)?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: a.toString()
    }?.trim()?.let(::clip)
    val out = when {
        !t.done -> null
        !t.ok -> "Failed: ${t.error ?: t.result ?: "no reason given"}"
        else -> t.result?.trim()?.let(::clip)
    }
    return Step(Step.Kind.Tool, toolName(t.tool), listOfNotNull(args, out?.let { "→ $it" }).joinToString("\n\n"))
}

private fun clip(s: String) = if (s.length > 1_500) s.take(1_500) + "…" else s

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
