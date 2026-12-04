package com.alayshoo.nuo.ui.chat

/** A past conversation, as listed in the menu. */
data class ChatSummary(val id: Int, val title: String, val group: String)

/**
 * Mock history for the menu, newest first. Only "Spending and sleep" has a
 * conversation behind it ([DemoChat]); the rest are titles.
 */
object DemoHistory {
    const val CURRENT = 0

    val chats = listOf(
        ChatSummary(0, "Spending and sleep", "Today"),
        ChatSummary(1, "Weekly budget check-in", "Today"),
        ChatSummary(2, "Knee after the long run", "Yesterday"),
        ChatSummary(3, "Electricity bill jump", "Yesterday"),
        ChatSummary(4, "Magnesium before bed", "This week"),
        ChatSummary(5, "Holiday savings plan", "This week"),
        ChatSummary(6, "Subscriptions to cancel", "This week"),
        ChatSummary(7, "Blood test results", "November"),
        ChatSummary(8, "Splitting the rent", "November"),
        ChatSummary(9, "Resting heart rate trend", "November"),
        ChatSummary(10, "Emergency fund target", "November"),
        ChatSummary(11, "Coffee and afternoon slumps", "October"),
    )
}
