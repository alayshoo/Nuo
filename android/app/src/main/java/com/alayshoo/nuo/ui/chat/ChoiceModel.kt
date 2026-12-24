package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.LiveTool
import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * A question Nuo asked with `ask_user`, answered with a tap: its choices,
 * the one it recommends (shown first), and whether more than one can go.
 */
data class NuoQuestion(
    val question: String,
    val choices: List<String>,
    val recommended: String? = null,
    val multiple: Boolean = false,
)

internal const val ASK_USER = "ask_user"
internal const val MaxQuestions = 5
internal const val MaxChoices = 4

/** The questions an answer asked; a call that failed asked nothing. Only the first call counts, as the server allows. */
internal fun questions(tools: List<ToolUse>): List<NuoQuestion> =
    tools.firstOrNull { it.ok && it.tool == ASK_USER }?.let { questionsOf(it.arguments) }.orEmpty()

internal fun liveQuestions(tools: List<LiveTool>): List<NuoQuestion> =
    tools.firstOrNull { it.done && it.ok && it.tool == ASK_USER }?.let { questionsOf(it.arguments) }.orEmpty()

/**
 * `{"questions": [{"question", "choices": [...], "recommended", "multiple"}]}`.
 * A question with fewer than two choices is left out; the recommended one,
 * when it is one of them, goes first.
 */
internal fun questionsOf(arguments: JsonElement?): List<NuoQuestion> {
    val list = ((arguments as? JsonObject)?.get("questions") as? JsonArray) ?: return emptyList()
    return list.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val text = (o["question"] as? JsonPrimitive)?.contentOrNull?.replace(Regex("\\s+"), " ")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val choices = (o["choices"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .distinct().take(MaxChoices)
        if (choices.size < 2) return@mapNotNull null
        val recommended = (o["recommended"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it in choices }
        val ordered = if (recommended == null) choices else listOf(recommended) + (choices - recommended)
        NuoQuestion(text, ordered, recommended, (o["multiple"] as? JsonPrimitive)?.booleanOrNull == true)
    }.take(MaxQuestions)
}

/**
 * The message a tap sends: one question's choice on its own ("November"),
 * several picked together ("Groceries, Eating out"), or each question with
 * its answer when there were more.
 */
internal fun choiceMessage(questions: List<NuoQuestion>, picked: List<List<String>>): String =
    if (questions.size == 1) picked.first().joinToString(", ")
    else questions.zip(picked).joinToString("\n") { (q, p) -> "${q.question} ${p.joinToString(", ")}" }

/**
 * Each question's answer in the person's reply, as the card sent it: the
 * whole reply for a single question (a choice, several, or their own words),
 * or the line that starts with the question and a space: the longest
 * question that fits, so "Category" doesn't take "Category limit"'s line.
 * Null where it isn't there.
 */
internal fun answersIn(questions: List<NuoQuestion>, reply: String?): List<String?> {
    if (reply == null) return questions.map { null }
    if (questions.size == 1) return listOf(reply.trim().takeIf(String::isNotEmpty))
    val answers = MutableList<String?>(questions.size) { null }
    for (line in reply.lines().map { it.trim() }) {
        val i = questions.indices
            .filter { answers[it] == null && line.startsWith(questions[it].question + " ") }
            .maxByOrNull { questions[it].question.length } ?: continue
        answers[i] = line.removePrefix(questions[i].question).trim()
    }
    return answers.map { it?.takeIf(String::isNotEmpty) }
}
