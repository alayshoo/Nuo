package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.LiveTool
import com.alayshoo.nuo.server.ToolUse
import com.alayshoo.nuo.ui.theme.Series
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * A chart Nuo drew with `show_chart`: the numbers, not a picture, so the app
 * draws it in its own hand, in the theme's colours, and a finger can read it.
 */
data class NuoChart(
    /** Its number in the answer: "[chart 2]" on a line of its own puts it there. */
    val number: Int,
    val kind: Kind,
    val title: String,
    /** A currency code ("EUR"), "%", or any other unit ("kg", "h"); null for plain numbers. */
    val unit: String?,
    /** One per point along the bottom (line, bars), or one per part (donut, ranked). */
    val labels: List<String>,
    val series: List<ChartSeries>,
    /** A short line under the chart: where the numbers came from, what is left out. */
    val note: String? = null,
) {
    enum class Kind { Line, Bars, Stacked, Donut, Ranked }

    /** Parts of a donut or ranked chart: each label with its value, as given. */
    val parts: List<Pair<String, Double>>
        get() = labels.zip(series.first().values).mapNotNull { (l, v) -> v?.let { l to it } }
}

data class ChartSeries(val name: String, val values: List<Double?>, val color: Series? = null)

/** The most a chart may hold, as the server allows. */
internal const val MaxChartSeries = 6
internal const val MaxChartPoints = 120
internal const val MaxChartParts = 12

/**
 * The charts an answer drew, numbered in order, from what each `show_chart`
 * call was given; calls that failed, or that can't be read, drew nothing.
 */
internal fun charts(tools: List<ToolUse>): List<NuoChart> =
    tools.filter { it.ok && it.tool == SHOW_CHART }.mapNotNull { t -> chartOf(t.arguments, t.result) }.numbered()

/** The same while Nuo is still at work: a chart shows once its call is through. */
internal fun liveCharts(tools: List<LiveTool>): List<NuoChart> =
    tools.filter { it.done && it.ok && it.tool == SHOW_CHART }.mapNotNull { t -> chartOf(t.arguments, t.result) }.numbered()

/** Numbers as the server gave them; one it didn't name takes the next free. */
private fun List<NuoChart>.numbered(): List<NuoChart> {
    val taken = mutableSetOf<Int>()
    return map { c ->
        val n = c.number.takeIf { it > 0 && it !in taken } ?: generateSequence(1) { it + 1 }.first { it !in taken }
        taken += n
        c.copy(number = n)
    }
}

internal const val SHOW_CHART = "show_chart"

/**
 * A chart from a `show_chart` call's arguments:
 * `{"kind", "title", "unit", "labels": [...], "series": [{"name", "values": [...], "color"}], "note"}`.
 * Nothing when it can't be drawn: no values, lengths that don't match, too much.
 */
internal fun chartOf(arguments: JsonElement?, result: String? = null): NuoChart? {
    val a = arguments as? JsonObject ?: return null
    fun str(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf(String::isNotEmpty)
    val kind = when (str(a, "kind")?.lowercase()) {
        "line" -> NuoChart.Kind.Line
        "bar", "bars" -> NuoChart.Kind.Bars
        "stacked", "stacked_bars" -> NuoChart.Kind.Stacked
        "donut", "pie" -> NuoChart.Kind.Donut
        "ranked", "ranking" -> NuoChart.Kind.Ranked
        else -> return null
    }
    val labels = (a["labels"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull?.trim().orEmpty() } ?: return null
    val series = (a["series"] as? JsonArray)?.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val values = (o["values"] as? JsonArray)?.map { v -> if (v is JsonNull) null else (v as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() } }
            ?: return@mapNotNull null
        ChartSeries(str(o, "name").orEmpty(), values, str(o, "color")?.let(::seriesNamed))
    } ?: return null
    if (labels.isEmpty() || series.isEmpty() || series.size > MaxChartSeries) return null
    if (series.any { it.values.size != labels.size }) return null
    val single = kind == NuoChart.Kind.Donut || kind == NuoChart.Kind.Ranked
    if (single && (series.size != 1 || labels.size > MaxChartParts)) return null
    if (!single && labels.size > MaxChartPoints) return null
    // Parts of a whole and stacks can't hold less than nothing.
    if ((single || kind == NuoChart.Kind.Stacked) && series.any { s -> s.values.any { (it ?: 0.0) < 0 } }) return null
    if (series.all { s -> s.values.all { it == null } }) return null
    val number = result?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        ?.let { (it["chart"] as? JsonPrimitive)?.intOrNull } ?: 0
    return NuoChart(number, kind, str(a, "title").orEmpty(), str(a, "unit"), labels, series, str(a, "note"))
}

private fun seriesNamed(name: String): Series? =
    Series.entries.firstOrNull { it.name.equals(name, true) || it.label.equals(name, true) }

/** A piece of an answer: its text, or a chart in the place the text asked for it. */
sealed interface AnswerPart {
    data class Text(val text: String) : AnswerPart
    data class Chart(val chart: NuoChart) : AnswerPart
}

/** "[chart 2]", on a line of its own. */
private val ChartMark = Regex("""^\s*\[\s*chart\s+(\d+)\s*]\s*$""", RegexOption.IGNORE_CASE)

/**
 * The answer cut where it places its charts. A chart it doesn't place comes
 * after the text; a mark for a chart that isn't there is left out.
 */
internal fun answerParts(answer: String, charts: List<NuoChart>): List<AnswerPart> {
    if (charts.isEmpty() && !answer.contains('[')) return listOf(AnswerPart.Text(answer))
    val byNumber = charts.associateBy { it.number }
    val placed = mutableSetOf<Int>()
    val parts = mutableListOf<AnswerPart>()
    val text = StringBuilder()
    fun flush() {
        val t = text.toString().trim('\n')
        if (t.isNotBlank()) parts += AnswerPart.Text(t)
        text.clear()
    }
    var fence = false
    answer.lines().forEach { line ->
        if (line.trimStart().startsWith("```")) fence = !fence
        val mark = if (fence || '[' !in line) null else ChartMark.matchEntire(line)
        if (mark == null) {
            text.append(line).append('\n')
            return@forEach
        }
        val n = mark.groupValues[1].toIntOrNull()
        val chart = byNumber[n]
        if (chart != null && placed.add(chart.number)) {
            flush()
            parts += AnswerPart.Chart(chart)
        }
    }
    flush()
    charts.filter { it.number !in placed }.forEach { parts += AnswerPart.Chart(it) }
    return parts
}
