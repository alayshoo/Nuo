package com.alayshoo.nuo.ui.finance

import android.content.Context
import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.Metric

/** Smallest and largest a widget of this kind may be, in cells. */
data class SizeRange(val minW: Int, val minH: Int, val maxW: Int = 4, val maxH: Int = 4)

val WidgetKind.sizes: SizeRange
    get() = when (this) {
        is WidgetKind.Stat, is WidgetKind.Goal -> SizeRange(1, 1, maxH = 2)
        is WidgetKind.Line -> SizeRange(2, 1)
        is WidgetKind.Bars, is WidgetKind.Stacked, is WidgetKind.Ring, is WidgetKind.Rows -> SizeRange(2, 2)
        is WidgetKind.Committed -> if (ring) SizeRange(2, 2) else SizeRange(2, 1, maxH = 2)
    }

/** The size a new widget of this kind starts at. */
val WidgetKind.defaultSize: Pair<Int, Int>
    get() = when (this) {
        is WidgetKind.Stat -> 2 to 1
        is WidgetKind.Ring, is WidgetKind.Rows, is WidgetKind.Goal -> 2 to 2
        is WidgetKind.Line, is WidgetKind.Bars, is WidgetKind.Stacked -> 4 to 2
        is WidgetKind.Committed -> if (ring) 2 to 2 else 4 to 1
    }

/**
 * Keeps the user's arrangement between launches, as one line per widget:
 * `id|w|h|kind`. Unreadable lines are skipped rather than failing the page.
 */
class WidgetStore(context: Context, private val defaults: List<Widget> = DefaultWidgets) {
    private val prefs = context.getSharedPreferences("finance", Context.MODE_PRIVATE)

    fun load(): List<Widget> =
        prefs.getString(KEY, null)?.let { saved ->
            // Every widget taken off is an arrangement too; one with nothing readable in it isn't.
            if (saved.isEmpty()) emptyList() else saved.lines().mapNotNull(::decode).takeIf { it.isNotEmpty() }
        } ?: defaults

    fun save(widgets: List<Widget>) {
        prefs.edit().putString(KEY, widgets.joinToString("\n", transform = ::encode)).apply()
    }

    companion object {
        private const val KEY = "widgets.v1"
        private const val MonthSuffix = "@month"

        /** Last month rides on the kind as a suffix: `stat:income@month`. */
        fun encode(w: Widget): String = "${w.id}|${w.w}|${w.h}|${encode(w.kind)}${if (w.kind.lastMonth) MonthSuffix else ""}"

        private fun encode(k: WidgetKind): String = when (k) {
            is WidgetKind.Stat -> "stat:${k.metric.key}"
            is WidgetKind.Line -> "line:" + k.metrics.joinToString(",") { it.key }
            is WidgetKind.Bars -> "bars:" + k.metrics.joinToString(",") { it.key }
            is WidgetKind.Stacked -> "stacked:${k.breakdown.name}"
            is WidgetKind.Ring -> "ring:${k.breakdown.name}"
            is WidgetKind.Rows -> "rows:${k.list.name}"
            is WidgetKind.Goal -> "goal:${k.id}"
            is WidgetKind.Committed -> "committed:${if (k.ring) "ring" else "bar"}"
        }

        fun decode(line: String): Widget? = runCatching {
            val (id, w, h, full) = line.split("|", limit = 4)
            val kind = full.removeSuffix(MonthSuffix)
            val type = kind.substringBefore(":")
            val arg = kind.substringAfter(":", "")
            val k = when (type) {
                "stat" -> WidgetKind.Stat(metric(arg)!!)
                "line" -> WidgetKind.Line(arg.split(",").map { metric(it)!! })
                "bars" -> WidgetKind.Bars(arg.split(",").map { metric(it) as Metric.Flow })
                "stacked" -> WidgetKind.Stacked(Breakdown.valueOf(arg))
                "ring" -> WidgetKind.Ring(Breakdown.valueOf(arg))
                "rows" -> WidgetKind.Rows(TxList.valueOf(arg))
                "goal" -> WidgetKind.Goal(arg.toLong())
                "committed" -> WidgetKind.Committed(ring = when (arg) { "ring" -> true; "bar" -> false; else -> return null })
                // Earlier layouts, before savings rate became a metric and lists one kind.
                "largest" -> WidgetKind.Rows(TxList.Largest)
                "rate" -> WidgetKind.Stat(Metric.SavingsRate)
                else -> return null
            }
            Widget(id, k.withLastMonth(full.endsWith(MonthSuffix)), w.toInt(), h.toInt())
        }.getOrNull()

        fun metric(key: String): Metric? = when {
            key == Metric.NetWorth.key -> Metric.NetWorth
            key == Metric.Income.key -> Metric.Income
            key == Metric.Spending.key -> Metric.Spending
            key == Metric.Saved.key -> Metric.Saved
            key == Metric.SavingsRate.key -> Metric.SavingsRate
            key.startsWith("class-") -> Metric.AssetClassValue(key.removePrefix("class-").toLong())
            key.startsWith("prod-") -> Metric.ProductValue(key.removePrefix("prod-").toLong())
            key.startsWith("inst-") -> Metric.InstitutionValue(key.removePrefix("inst-").toLong())
            key.startsWith("cat-") -> Metric.CategorySpending(key.removePrefix("cat-").toLong())
            else -> null
        }
    }
}
