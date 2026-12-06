package com.alayshoo.nuo.ui.finance

import com.alayshoo.nuo.finance.Breakdown
import com.alayshoo.nuo.finance.Metric

/** The dashboard the screenshots show: every kind of widget, on the demo ledger's own accounts and goals. */
val DemoWidgets = listOf(
    Widget("alloc", WidgetKind.Ring(Breakdown.AssetClass), 2, 2),
    Widget("rate", WidgetKind.Stat(Metric.SavingsRate), 2, 1),
    Widget("spent", WidgetKind.Stat(Metric.Spending), 2, 1),
    Widget("flows", WidgetKind.Bars(listOf(Metric.Income, Metric.Spending)), 4, 2),
    Widget("cats", WidgetKind.Stacked(Breakdown.SpendingCategory), 4, 2),
    Widget("largest", WidgetKind.Rows(TxList.Largest), 2, 2),
    Widget("cash", WidgetKind.Stat(Metric.AssetClassValue(1)), 1, 1),
    Widget("crypto", WidgetKind.Stat(Metric.AssetClassValue(4)), 1, 1),
    Widget("etfs", WidgetKind.Stat(Metric.AssetClassValue(2)), 2, 1),
    Widget("classes", WidgetKind.Stacked(Breakdown.AssetClass), 4, 2),
    Widget("house", WidgetKind.Goal(1), 2, 2),
    Widget("trip", WidgetKind.Goal(3), 2, 1),
    Widget("jacket", WidgetKind.Goal(4), 1, 1),
    Widget("retire", WidgetKind.Goal(2), 1, 1),
)
