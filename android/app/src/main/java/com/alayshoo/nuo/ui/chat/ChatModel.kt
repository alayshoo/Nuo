package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.EmptyAnswer
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Live
import com.alayshoo.nuo.server.LiveTool
import com.alayshoo.nuo.server.Pending
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import com.alayshoo.nuo.server.argumentsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One thing Nuo did while answering. A web search has its own [heading]
 * ("Searched “ECB deposit rate”"), an answer whose Markdown is shown, and
 * the [sources] it came from.
 */
data class Step(
    val kind: Kind,
    val label: String,
    val detail: String,
    val heading: String? = null,
    val sources: List<Source> = emptyList(),
) {
    enum class Kind { Reasoning, Tool, Search, Read }
}

/** A page a web search's answer came from. */
data class Source(val title: String, val url: String) {
    /** "ecb.europa.eu", for "https://www.ecb.europa.eu/press/…". */
    val site: String get() = (runCatching { java.net.URI(url).host }.getOrNull() ?: url).removePrefix("www.")
}

/** What the chat shows, turn by turn. */
sealed interface Turn {
    val key: String

    /**
     * The person's message, and the files they sent with it. A [dictated]
     * one was spoken; while [transcribing] its words aren't back yet.
     */
    data class User(
        override val key: String,
        val text: String,
        val files: List<ChatFile> = emptyList(),
        val dictated: Boolean = false,
        val transcribing: Boolean = false,
    ) : Turn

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
        /** Behind the i under a finished answer: the model that gave it, what it cost, and the chat's cost so far. */
        val details: AnswerDetails? = null,
        /** What this answer did to Nuo's memories. */
        val memoryChanges: List<com.alayshoo.nuo.server.MemoryChange> = emptyList(),
        /** What this answer did to the user's skills. */
        val skillChanges: List<com.alayshoo.nuo.server.SkillChange> = emptyList(),
        /** Changes this answer proposed that are decided; those still waiting are at the end of the chat. */
        val decided: List<com.alayshoo.nuo.server.Proposal> = emptyList(),
        /** Checks this answer scheduled or cancelled. */
        val checkChanges: List<CheckChange> = emptyList(),
        /** What this answer did to Nuo's tasks and their threads. */
        val taskChanges: List<TaskChange> = emptyList(),
        /** Charts it drew, numbered as the answer places them. */
        val charts: List<NuoChart> = emptyList(),
        /** Questions it asked, each answered with a tap. */
        val questions: List<NuoQuestion> = emptyList(),
        /** What the person sent next, when they did: the answer to [questions]. */
        val reply: String? = null,
    ) : Turn

    /**
     * In place of the person's message: Nuo started this turn on its own, at
     * [at] (Unix ms). In the main chat, its threads reported back
     * ([report]); in a thread, the main chat asked it something.
     */
    data class Wake(override val key: String, val report: Boolean, val text: String, val at: Long) : Turn

    /** In place of the person's message: a check Nuo scheduled started this turn, at [at] (Unix ms). */
    data class Check(override val key: String, val check: com.alayshoo.nuo.server.Check, val at: Long) : Turn

    /**
     * Where the start of the conversation was last summarized: Nuo reads the
     * summary in place of the messages above, which stay here.
     */
    data class Summary(override val key: String, val compaction: com.alayshoo.nuo.server.Compaction) : Turn

    /** Where the person last started the chat over: Nuo sees nothing above, which stays here. */
    data class StartedOver(override val key: String) : Turn

    /** The start of the conversation is being summarized right now. */
    data class Summarizing(override val key: String) : Turn

    /** The start of the conversation couldn't be summarized: why, when tapped. */
    data class SummaryFailed(override val key: String, val error: com.alayshoo.nuo.server.CompactionError) : Turn

    /** Proposals waiting for the person, at the end of the conversation. */
    data class Proposals(override val key: String, val proposals: List<com.alayshoo.nuo.server.Proposal>) : Turn

    /** A message that didn't go through. */
    /** A message that didn't go through; [waiting] while it may still be answered, when it can only be checked on. */
    data class Failed(
        override val key: String,
        val message: String,
        val needsSetup: Boolean,
        val waiting: Boolean = false,
        /** A recording whose words never came back: nothing to edit, only to drop. */
        val unwritten: Boolean = false,
    ) : Turn
}

/**
 * The conversation's turns, then the message on its way (with Nuo at work,
 * as far as [live] shows) or the one that failed.
 */
fun turns(
    exchanges: List<Exchange>,
    pending: Pending?,
    live: Live? = null,
    /** Turn id to the pending message it answered: such a turn keeps that message's keys. */
    landed: Map<Long, Long> = emptyMap(),
    modelName: (String) -> String = ::shortModelName,
    /** The times the start was summarized, oldest first: only the latest is shown, but each counts in the cost. */
    compactions: List<com.alayshoo.nuo.server.Compaction> = emptyList(),
    /** The start is being summarized now. */
    summarizing: Boolean = false,
    /** What the turns before [exchanges] cost, when only the last ones are here. */
    earlierCostUsd: Double = 0.0,
    /** Why the last summary failed, if it did. */
    summaryError: com.alayshoo.nuo.server.CompactionError? = null,
    /** The times the chat was started over, oldest first: only the latest is shown. */
    resets: List<com.alayshoo.nuo.server.Reset> = emptyList(),
): List<Turn> = buildList {
    val failed = summaryError?.takeIf { !summarizing && exchanges.isNotEmpty() }
    val failedAfter = failed?.let { f -> exchanges.lastOrNull { it.turnId == f.afterTurnId } ?: exchanges.last() }
    var total = earlierCostUsd
    val reset = resets.lastOrNull()
    // A summary from before the chat was started over isn't read any more.
    val latest = compactions.lastOrNull()?.takeIf { reset == null || it.id > reset.id }
    // A summary made after the turns before it: its cost counts from the next answer on.
    var summaryCost = 0.0
    exchanges.forEachIndexed { i, e ->
        total += e.costUsd + summaryCost
        summaryCost = 0.0
        // A message sent here and answered keeps its rows' keys, so nothing on screen is swapped as it lands.
        val key = landed[e.turnId]?.let { "p$it" } ?: "t${e.turnId}"
        if (e.check != null) add(Turn.Check("u$key", e.check, e.startedAt))
        else if (e.wake == "report" || e.wake == "thread") add(Turn.Wake("u$key", e.wake == "report", e.wakeText.orEmpty(), e.startedAt))
        else add(Turn.User("u$key", e.message, e.uploads, dictated = e.dictated))
        add(
            Turn.Nuo(
                "n$key", steps(e), e.reply, files = e.files, note = note(e), details = details(e, total, modelName),
                memoryChanges = e.memoryChanges, skillChanges = e.skillChanges, decided = e.proposals.filterNot { it.open },
                checkChanges = checkChanges(e.tools), taskChanges = taskChanges(e.tools), charts = charts(e.tools),
                questions = questions(e.tools), reply = replyAfter(exchanges, i, pending),
            ),
        )
        compactions.filter { it.afterTurnId == e.turnId }.forEach { c ->
            summaryCost += c.costUsd
            if (c === latest) add(Turn.Summary("s${c.id}", c))
        }
        if (reset?.afterTurnId == e.turnId) add(Turn.StartedOver("r${reset.id}"))
        if (failed != null && e === failedAfter) add(Turn.SummaryFailed("summary-failed", failed))
    }
    if (summarizing && exchanges.isNotEmpty()) add(Turn.Summarizing("summarizing"))

    if (pending != null) {
        // Not yet stored, so not yet numbered: each shown from the bytes on the phone, with an id of its own below zero.
        add(
            Turn.User(
                "up${pending.id}", pending.message, pending.attachments.mapIndexed { i, a -> a.asFile(-1L - i) },
                dictated = pending.dictated, transcribing = pending.transcribing,
            ),
        )
        // While the recording is written out, Nuo hasn't been asked anything yet.
        if (pending.transcribing) Unit
        else if (pending.error == null) add(working(live, "np${pending.id}"))
        else add(Turn.Failed("fp${pending.id}", pending.error, pending.needsSetup, pending.lost, unwritten = pending.audio != null))
    }
    // Waiting proposals sit at the very end, under everything, until they are decided.
    val waiting = exchanges.flatMap { it.proposals }.filter { it.open }
    if (waiting.isNotEmpty()) add(Turn.Proposals("proposals", waiting))
}

/**
 * [settled], the turns as they are before anything is streamed, with Nuo's
 * work so far as [live] shows it. Every other turn stays the very same
 * object, so a word streaming in costs nothing for the messages above it.
 */
internal fun withLive(settled: List<Turn>, live: Live?): List<Turn> {
    if (live == null) return settled
    val at = settled.indexOfLast { it is Turn.Nuo && it.working }
    if (at < 0) return settled
    return settled.toMutableList().also { it[at] = working(live, settled[at].key) }
}

/**
 * What the person said after the [i]th exchange: the next message they
 * wrote, or the one on its way. Nothing when Nuo spoke next on its own.
 */
private fun replyAfter(exchanges: List<Exchange>, i: Int, pending: Pending?): String? {
    val next = exchanges.getOrNull(i + 1) ?: return pending?.takeIf { i == exchanges.lastIndex }?.message
    return next.message.takeIf { next.check == null && next.wake == null }
}

/** What an answer took: "Claude Haiku 5.5", "$0.0021", and "$0.0153" for the chat up to and including it. */
data class AnswerDetails(
    val model: String?,
    val cost: String,
    val chatCost: String,
    /** For an answer that came back empty: why, in the provider's own words. */
    val finishReason: String? = null,
)

private fun details(e: Exchange, total: Double, modelName: (String) -> String): AnswerDetails? {
    if (e.model == null && e.costUsd <= 0.0 && e.empty == null) return null
    return AnswerDetails(e.model?.let(modelName), usd(e.costUsd), usd(total), e.empty?.let { it.finishReason ?: "not given" })
}

/** Dollars as OpenRouter bills them: fractions of a cent need more places than a coffee does. */
fun usd(v: Double): String = when {
    v <= 0.0 -> "$0"
    // Two significant figures below a dollar: $0.0021, $0.015, $0.32.
    v < 1 -> "$" + java.math.BigDecimal(v).round(java.math.MathContext(2)).stripTrailingZeros().toPlainString()
    else -> "$" + "%.2f".format(java.util.Locale.US, v)
}

/** A model's id without its maker, when there is no better name: "anthropic/claude-haiku-5.5" is "claude-haiku-5.5". */
fun shortModelName(id: String): String = id.substringAfter('/')

/**
 * Nuo at work. A round that called tools was thinking aloud, so its text is
 * a step; the latest round's text, before it calls anything, is the answer
 * as it is being written.
 */
private fun working(live: Live?, key: String): Turn.Nuo {
    val rounds = live?.rounds.orEmpty()
    val writing = rounds.lastOrNull()?.takeIf { it.tools.isEmpty() && it.text.isNotBlank() }
    val steps = rounds.flatMap { r ->
        val reasoning = r.reasoning.trim().takeIf { it.isNotEmpty() }?.let { Step(Step.Kind.Reasoning, "Reasoning", it) }
        val thought = r.text.trim().takeIf { it.isNotEmpty() && r !== writing }?.let { Step(Step.Kind.Reasoning, "Thought", it) }
        listOfNotNull(reasoning, thought) + r.tools.map(::step)
    }
    val running = rounds.flatMap { it.tools }.lastOrNull { !it.done }
    val activity = when {
        live?.compacting == true -> "Waiting for the summary of earlier messages"
        live?.checkRunning == true -> "Finishing a check first"
        running?.tool == WEB_SEARCH -> "Searching the web"
        running?.tool == READ_FILE -> fileArg(running.arguments)?.let { "Reading $it" } ?: "Reading a file"
        running?.tool == "schedule_check" -> "Scheduling a check"
        running?.tool == "list_checks" -> "Looking at its checks"
        running?.tool == "cancel_check" -> "Cancelling a check"
        running?.tool == "get_time" -> "Looking at the time"
        running?.tool == "add_task" -> "Adding a task"
        running?.tool == "update_task" -> "Updating a task"
        running?.tool == "list_tasks" -> "Looking at its tasks"
        running?.tool == "delegate_task" -> "Handing a task to a thread"
        running?.tool == "message_thread" -> "Writing to a thread"
        running?.tool == "get_thread_files" -> "Looking at a thread's files"
        running?.tool == "end_thread" -> "Ending a thread"
        running?.tool == SHOW_CHART -> "Drawing a chart"
        running?.tool == ASK_USER -> "Writing its questions"
        running != null -> "Running ${toolName(running.tool)}"
        writing != null -> "Answering"
        // Reasoning so far, nothing said or run yet in this round.
        rounds.lastOrNull()?.let { it.reasoning.isNotBlank() && it.text.isBlank() && it.tools.isEmpty() } == true -> "Thinking"
        else -> null
    }
    return Turn.Nuo(key, steps, writing?.text, working = true, activity = activity, charts = liveCharts(rounds.flatMap { it.tools }), questions = liveQuestions(rounds.flatMap { it.tools }))
}

private fun step(t: LiveTool): Step {
    if (t.tool == WEB_SEARCH) return search(t.arguments, t.done, t.ok, t.error, t.result)
    if (t.tool == READ_FILE) return read(t.arguments, t.done, t.ok, t.error, t.result)
    val args = t.arguments?.let { a ->
        ((a as? JsonObject)?.get("code") as? JsonPrimitive)?.content ?: a.toString()
    }?.trim()?.let(::clip)
    val out = when {
        !t.done -> null
        !t.ok -> "Failed: ${t.error ?: t.result ?: "no reason given"}"
        else -> t.result?.trim()?.let(::clip)
    }
    return Step(Step.Kind.Tool, toolName(t.tool), listOfNotNull(args, out?.let { "→ $it" }).joinToString("\n\n"))
}

private fun clip(s: String, max: Int = 1_500) = if (s.length > max) s.take(max) + "…" else s

private fun steps(e: Exchange): List<Step> = e.steps.map { s ->
    when (s) {
        is com.alayshoo.nuo.server.ExchangeStep.Reasoning -> Step(Step.Kind.Reasoning, "Reasoning", s.text)
        is com.alayshoo.nuo.server.ExchangeStep.Thought -> Step(Step.Kind.Reasoning, "Thought", s.text)
        is com.alayshoo.nuo.server.ExchangeStep.Tool -> step(s.use)
    }
}

private fun step(t: ToolUse): Step {
    if (t.tool == WEB_SEARCH) return search(t.arguments, done = true, t.ok, t.error, t.result)
    if (t.tool == READ_FILE) return read(t.arguments, done = true, t.ok, t.error, t.result)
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
    "schedule_check" -> "scheduler"
    "list_checks" -> "checks list"
    "cancel_check" -> "check cancelling"
    "get_time" -> "clock"
    "add_task", "update_task", "list_tasks" -> "task list"
    "delegate_task" -> "thread handover"
    "message_thread" -> "thread message"
    "get_thread_files" -> "thread files"
    "end_thread" -> "thread ending"
    SHOW_CHART -> "chart"
    ASK_USER -> "questions"
    WEB_SEARCH -> "web search"
    READ_FILE -> "file reader"
    else -> tool.replace('_', ' ')
}

private const val WEB_SEARCH = "web_search"
private const val READ_FILE = "read_file"

/** The file a `read_file` call names. */
/** The file a read_file call names, under any of the keys the server takes, without a path. */
private fun fileArg(arguments: kotlinx.serialization.json.JsonElement?): String? {
    val args = arguments as? JsonObject ?: return null
    return listOf("name", "file", "filename", "file_name").firstNotNullOfOrNull { key ->
        (args[key] as? JsonPrimitive)?.contentOrNull?.trim()?.substringAfterLast('/')?.takeIf(String::isNotEmpty)
    }
}

/**
 * Nuo opening a file the person sent: which file, then what it found in it
 * (`{"name", "text", ...}`), or why it couldn't.
 */
private fun read(arguments: kotlinx.serialization.json.JsonElement?, done: Boolean, ok: Boolean, error: String?, result: String?): Step {
    val name = fileArg(arguments)
    val found = if (done && ok) result?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } else null
    val text = (found?.get("text") as? JsonPrimitive)?.contentOrNull?.trim()
    val detail = when {
        !done -> ""
        !ok -> "Failed: ${error ?: result ?: "no reason given"}"
        text != null -> clip(text)
        else -> result?.trim()?.let(::clip).orEmpty()
    }
    val heading = when {
        name == null -> if (done) "Read a file" else "Reading a file"
        done -> "Read ${clip(name, 120)}"
        else -> "Reading ${clip(name, 120)}"
    }
    return Step(Step.Kind.Read, "file reader", detail, heading)
}

/**
 * A web search: what was searched for, then the short answer the search
 * came back with and its sources (`{"answer", "sources": [{"title", "url"}]}`).
 */
private fun search(arguments: kotlinx.serialization.json.JsonElement?, done: Boolean, ok: Boolean, error: String?, result: String?): Step {
    // As the server reads it: `query`, or its aliases, on one line.
    val query = listOf("query", "q", "search").firstNotNullOfOrNull { ((arguments as? JsonObject)?.get(it) as? JsonPrimitive)?.contentOrNull }
        ?.split(Regex("\\s+"))?.filter(String::isNotEmpty)?.joinToString(" ")?.takeIf(String::isNotEmpty)
    val found = if (done && ok) result?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } else null
    val answer = (found?.get("answer") as? JsonPrimitive)?.contentOrNull?.trim()
    val sources = (found?.get("sources") as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val url = (o["url"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return@mapNotNull null
        Source((o["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(), url)
    }
    val detail = when {
        !done -> ""
        !ok -> "Failed: ${error ?: result ?: "no reason given"}"
        answer != null -> clip(answer)
        else -> result?.trim()?.let(::clip).orEmpty()
    }
    val heading = when {
        query == null -> if (done) "Searched the web" else "Searching the web"
        done -> "Searched “${clip(query, 120)}”"
        else -> "Searching “${clip(query, 120)}”"
    }
    return Step(Step.Kind.Search, "web search", detail, heading, sources)
}

private fun note(e: Exchange): String? = when (e.stop) {
    Stop.Done -> if (e.reply == null) "Nuo didn't answer this time. Try asking again." else null
    Stop.Empty -> when (e.empty?.why) {
        EmptyAnswer.Why.Blocked -> "The model or its provider refused to answer. Something in this chat may have set it off: try another model, or a side chat."
        EmptyAnswer.Why.Length -> "Nuo ran out of room before it could answer, most likely while thinking. Try a lower reasoning level, or another model."
        EmptyAnswer.Why.Unclear -> "The model sent back an empty answer. Try asking again, or another model."
        null -> "Nuo didn't answer this time. Try asking again."
    }
    Stop.MaxRounds -> "Nuo stopped after the most steps it may take for one answer."
    Stop.Budget -> "Nuo stopped at the most it may spend on one answer."
    Stop.Timeout -> "Nuo ran out of time for this answer."
    Stop.Interrupted -> "Nuo paused here to read your next message."
    Stop.Stopped -> "You stopped Nuo here."
}

/** A check an answer scheduled or cancelled, as a line under it says. */
data class CheckChange(val cancelled: Boolean, val `when`: String?, val repeat: String?)

/** The checks [tools] scheduled or cancelled, from what each call was given; failed calls did nothing. */
internal fun checkChanges(tools: List<ToolUse>): List<CheckChange> = tools.filter { it.ok }.mapNotNull { t ->
    val args = t.arguments as? JsonObject
    fun arg(name: String) = (args?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
    when (t.tool) {
        "schedule_check" -> CheckChange(false, arg("when"), arg("repeat"))
        "cancel_check" -> CheckChange(true, null, null)
        else -> null
    }
}

/** What an answer did to one of Nuo's tasks or its thread, as a line under it says. */
data class TaskChange(val kind: Kind, val taskId: Long?) {
    enum class Kind { Added, Updated, Waiting, Done, Dropped, Reopened, Handed, Messaged, Ended }
}

/** The task changes [tools] made, from what each was given and answered; failed calls did nothing. */
internal fun taskChanges(tools: List<ToolUse>): List<TaskChange> = tools.filter { it.ok }.mapNotNull { t ->
    val args = t.arguments as? JsonObject
    fun arg(name: String) = (args?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val id = (args?.get("task_id") as? JsonPrimitive)?.content?.toLongOrNull()
    // A task just added has its id only in the answer.
    val shown = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(t.result.orEmpty()) as? JsonObject }.getOrNull()
        ?.let { (it["added"] ?: it["updated"]) as? JsonObject }
    val taskId = id ?: (shown?.get("task_id") as? JsonPrimitive)?.content?.toLongOrNull()
    val kind = when (t.tool) {
        "add_task" -> TaskChange.Kind.Added
        "update_task" -> when (arg("status")) {
            "done" -> TaskChange.Kind.Done
            "dropped" -> TaskChange.Kind.Dropped
            "waiting" -> TaskChange.Kind.Waiting
            "open" -> TaskChange.Kind.Reopened
            else -> TaskChange.Kind.Updated
        }
        "delegate_task" -> TaskChange.Kind.Handed
        "message_thread" -> TaskChange.Kind.Messaged
        "end_thread" -> TaskChange.Kind.Ended
        else -> return@mapNotNull null
    }
    TaskChange(kind, taskId)
}

/** When a check runs, as a person reads it: "Today, 9:00", "Tomorrow, 9:00", "Thu 31 Dec, 9:00". */
fun checkTime(local: java.time.LocalDateTime, today: java.time.LocalDate = java.time.LocalDate.now()): String {
    val time = "%d:%02d".format(local.hour, local.minute)
    val day = local.toLocalDate()
    return when (day) {
        today -> "Today, $time"
        today.plusDays(1) -> "Tomorrow, $time"
        today.minusDays(1) -> "Yesterday, $time"
        else -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.UK)) + ", $time"
    }
}

/** "every day", "every week", "every month"; null for once. */
fun repeatLabel(repeat: String?): String? = when (repeat) {
    "daily" -> "every day"
    "weekly" -> "every week"
    "monthly" -> "every month"
    else -> null
}
