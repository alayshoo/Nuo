package com.alayshoo.nuo

import android.graphics.Bitmap
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.click
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.FinanceState
import com.alayshoo.nuo.ui.connect.AddressScreen
import com.alayshoo.nuo.ui.connect.LockedScreen
import com.alayshoo.nuo.ui.connect.PairScreen
import com.alayshoo.nuo.ui.connect.SetupScreen
import com.alayshoo.nuo.ui.finance.FinanceStatus
import com.alayshoo.nuo.ui.settings.SettingsRoute
import com.alayshoo.nuo.ui.settings.SettingsScreen
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import com.alayshoo.nuo.ui.shell.Destination
import com.alayshoo.nuo.ui.shell.NuoShell
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Design-review screenshots rendered on the JVM (no emulator), in seconds.
 * Run: ./gradlew :app:testDebugUnitTest --tests '*Shots*'
 * Output: app/build/shots/. Not assertions.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class Shots {

    @get:Rule
    val compose = createComposeRule()

    private val outDir = File(System.getProperty("nuo.shots") ?: "build/shots").apply { mkdirs() }

    /** A session already open on the demo ledger, with no server behind it. */
    /** The demo's chats: replies wait on [com.alayshoo.nuo.server.DemoChats.hold] while one is set. */
    private var demoChats = com.alayshoo.nuo.server.DemoChats()

    private fun demo(chats: com.alayshoo.nuo.server.DemoChats = demoChats) = com.alayshoo.nuo.server.Session.demo(
        com.alayshoo.nuo.finance.DemoLedger.ledger,
        models = listOf(
            com.alayshoo.nuo.server.AiModel(
                "anthropic/claude-sonnet-5.5", "Claude Sonnet 5.5",
                com.alayshoo.nuo.server.Provider.of("anthropic/claude-sonnet-5.5"), 3.0, 15.0, 200_000, true, 0,
            ),
        ),
        chats = chats,
    )

    /** Opens the demo's worked conversation from the menu. */
    private fun openConversation() {
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Groceries and eating out")[0].performClick()
        advance(3_000)
    }

    /**
     * Every step runs and checks the app, but only these screens are kept as
     * pictures: one of each main screen, to look over in review. Pass
     * -Pnuo.allShots to the build to keep every picture while working on a screen.
     */
    private val kept = setOf(
        "copy_light_answer", "copy_light_details", "copy_light_menu", "copy_light_copied", "copy_dark_menu", "copy_dark_copied",
        "light_chat", "chat_light_steps", "files_light_waiting_text", "files_light_reading", "files_light_steps", "files_dark_stored", "chat_light_working", "stream_landed", "chat_light_answered", "chat_dark_answered",
        "menu_light_open", "finance_light_top", "finance_light_mid", "finance_dark_top", "finance_sync_syncing", "finance_sync_synced", "finance_sync_failed", "finance_sync_problem",
        "connect_light_address", "connect_light_pair", "settings_light", "settings_light_computers_code", "models_light",
        "passphrase_light_open", "passphrase_light_wrong", "passphrase_light_right",
        "pages_light_menu", "pages_light_transactions",
        "detail_light_flows", "networth_light_hold", "goals_new_added", "arrange_light_editing",
        "touch_stacked_picked", "rate_capped_detail",
        "holdings_overview", "holdings_institution", "holdings_product", "holdings_snapshots",
        "holdings_edit_snapshot", "holdings_new_snapshot", "holdings_edit_product", "holdings_edit_institution", "holdings_new_product",
        "memories_list", "memories_page", "memories_history", "memories_new",
        "chat_memory_updated", "memory_change_updated", "memory_change_created", "memory_change_edit",
        "skills_menu", "skills_list", "skills_list_dark", "skill_page", "skill_history", "skill_deleted", "skill_new",
        "chat_skill_created", "skill_change_created", "skill_change_edit", "chat_skill_updated", "skill_change_updated", "skill_change_dark",
        "proposal_card", "proposal_chips", "proposal_review", "proposal_review_changes", "proposal_review_end",
        "proposal_review_dark", "proposal_reject", "proposal_approved", "proposal_chat_after",
        "txn_sheet", "txn_sheet_end", "txn_saved", "txn_transfer", "txn_new", "txn_added", "txn_widget_list", "txn_widget_sheet", "txn_widget_saved",
        "search_steps", "search_open", "search_dark_open", "search_working", "search_settings", "search_model", "search_reasoning",
        "goals_filled", "goals_new_empty", "goal_source_new", "goal_source_free", "goal_pick_few", "goal_pick_closed", "goal_pick_open", "goal_pick_some", "goal_pick_search", "goal_pick_amounts", "goal_pick_needs", "goal_pick_added", "committed_dashboard", "committed_ring_detail", "committed_bar_detail", "committed_goal_opened", "committed_picker", "committed_picker_options", "goal_pick_units", "goal_unit_pick", "goal_unit_single", "goal_unit_added", "goal_source_drag", "goal_source_added", "goal_detail", "goal_source_edit", "goal_edit",
        "currency_setup", "currency_picker", "currency_dashboard_chf", "holdings_product_goals",
        "compaction_settings", "compaction_threshold", "compaction_saved", "compaction_model", "compaction_settings_dark",
        "chat_summary", "summary_sheet", "summary_sheet_end", "summary_sheet_dark", "chat_summarizing", "chat_waiting_summary", "chat_summary_moved",
        "commands_light", "commands_dark", "commands_picked", "commands_summarizing", "commands_done", "summary_failed", "summary_failed_sheet", "commands_nothing", "reset_menu", "reset_done", "reset_done_dark",
        "main_light", "main_dark", "main_menu_light", "main_menu_dark", "main_side_new", "main_side_menu", "main_empty", "main_empty_menu", "main_summary", "main_none_menu",
        "checks_chat", "checks_chat_dark", "checks_chip", "checks_panel", "checks_panel_dark", "checks_cancelled", "checks_menu_unread", "checks_badge",
        "tasks_chat", "tasks_chat_dark", "tasks_panel", "tasks_panel_dark", "tasks_closed", "task_detail", "task_detail_dark",
        "thread", "thread_dark", "tasks_menu",
        "choices_open", "choices_answered", "choices_picked", "choices_sent", "choices_open_dark", "choices_other", "choices_sent_dark",
        "charts_line", "charts_line_picked", "charts_donut", "charts_stacked", "charts_file", "charts_sleep", "charts_line_dark", "charts_donut_dark", "charts_file_dark",
        "setup_categories", "setup_edit_category", "setup_edit_subcategory", "setup_new_subcategory", "setup_subcategory_added",
    )
    private val allShots = System.getProperty("nuo.allShots") == "true"

    private fun save(name: String) {
        if (!allShots && name !in kept) return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(outDir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A slash in the typing box lists the commands; one picked is written out, and sent, it runs. */
    @Test
    fun commands() {
        looperTime = true
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(false)
        val session = demo()
        compose.setContent {
            NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) }
        }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Holiday savings plan")[0].performClick()
        advance(3_000)
        val box = compose.onNodeWithTag("composer")
        compose.onAllNodesWithTag("commands").assertCountEquals(0)
        box.performTextInput("/")
        advance(1_000)
        compose.onNodeWithTag("command-/compact").assertExists()
        // The main chat's alone.
        compose.onAllNodesWithTag("command-/reset").assertCountEquals(0)
        save("commands_light")
        dark = true
        advance(1_000)
        save("commands_dark")
        dark = false
        // Only while it may still become a command.
        box.performTextReplacement("/x")
        advance(1_000)
        compose.onAllNodesWithTag("commands").assertCountEquals(0)
        box.performTextReplacement("/CO")
        advance(1_000)
        compose.onNodeWithTag("command-/compact").performClick()
        advance(1_000)
        compose.onAllNodesWithTag("commands").assertCountEquals(0)
        // Written out, with the cursor after it.
        box.assert(androidx.compose.ui.test.hasText("/compact"))
        org.junit.Assert.assertEquals(
            androidx.compose.ui.text.TextRange(8),
            box.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.TextSelectionRange],
        )
        save("commands_picked")
        demoChats.summaryHold = kotlinx.coroutines.CompletableDeferred()
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_500)
        compose.onNodeWithTag("summarizing").assertExists()
        box.assert(androidx.compose.ui.test.hasText("/compact").not())
        save("commands_summarizing")
        demoChats.summaryHold?.complete(Unit)
        advance(5_000)
        advance(1_000)
        compose.onAllNodesWithTag("summarizing").assertCountEquals(0)
        save("commands_done")
        // One that fails says so in the same place, and why when tapped.
        demoChats.summaryFails = com.alayshoo.nuo.server.CompactionError(
            "google/gemini-3-flash", "OpenRouter returned 400: Provider returned error (Google: The input is longer than this model takes).", System.currentTimeMillis(),
        )
        box.performTextInput("/compact")
        advance(300)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_500)
        advance(5_000)
        advance(1_000)
        save("summary_failed")
        compose.onNodeWithTag("summary-failed").performClick()
        advance(1_500)
        compose.onNodeWithTag("summary-error", useUnmergedTree = true).assertExists()
        save("summary_failed_sheet")
        compose.onRoot().performTouchInput { click(Offset(centerX, 60f)) }
        advance(1_500)
        demoChats.summaryFails = null
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Groceries and eating out")[0].performClick()
        advance(3_000)
        box.performTextInput("/compact")
        advance(300)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_500)
        compose.onNodeWithTag("compact-problem").assertExists()
        save("commands_nothing")
    }

    /** The main chat started over: everything stays on screen, over a line saying so. */
    @Test
    fun startingOver() {
        looperTime = true
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(false)
        val chats = com.alayshoo.nuo.server.DemoChats()
        val session = demo(chats)
        compose.setContent {
            NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) }
        }
        advance(4_000)
        val box = compose.onNodeWithTag("composer")
        box.performTextInput("/")
        advance(1_000)
        save("reset_menu")
        compose.onNodeWithTag("command-/reset").performClick()
        advance(1_000)
        box.assert(androidx.compose.ui.test.hasText("/reset"))
        compose.onNodeWithContentDescription("Send").performClick()
        advance(2_000)
        box.assert(androidx.compose.ui.test.hasText("/reset").not())
        compose.onNodeWithTag("started-over").assertExists()
        save("reset_done")
        dark = true
        advance(1_000)
        save("reset_done_dark")
    }

    /**
     * Moves the test clock on, then runs what is waiting on the main looper:
     * state written by a touch reaches composition through a looper post, which
     * the clock alone does not run while nothing on screen is animating.
     */
    /** Scrolled into view: scrolling runs on frames, so the clock runs while it does. */
    private fun androidx.compose.ui.test.SemanticsNodeInteraction.scrolled(): androidx.compose.ui.test.SemanticsNodeInteraction {
        val was = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = true
        try { performScrollTo() } finally { compose.mainClock.autoAdvance = was }
        return this
    }

    /** The scrolling list brought to the line saying [text]; the clock runs while it scrolls, as in [scrolled]. */
    private fun scrollListTo(text: String) {
        val was = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = true
        try {
            compose.onNode(androidx.compose.ui.test.hasScrollAction())
                .performScrollToNode(androidx.compose.ui.test.hasText(text))
        } finally {
            compose.mainClock.autoAdvance = was
        }
    }

    private fun advance(ms: Long) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // What a test changes reaches the screen: Compose's own notice can be lost as Robolectric resets the main thread between tests.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(ms)
        // Work waiting on a delay (a chat reply on its way) runs on the looper's clock, which moves separately.
        if (looperTime) org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
    }

    /** Whether [advance] moves the looper's clock too; on for the chat tests, whose replies take a while. */
    private var looperTime = false

    /** The menu opening over the chat, fully open, and searching, in both themes. */
    @Test
    fun menu() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(9_000)
            save("${theme}_chat")
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_000)
            save("menu_${theme}_open")
            compose.onNodeWithText("Search chats").performClick()
            advance(1_000)
            save("menu_${theme}_search")
            compose.onAllNodesWithText("Holiday savings plan")[0].performClick()
            advance(2_000)
            save("menu_${theme}_opened")
            // The light pass renames it; the dark pass renames it back.
            val held = if (theme == "light") "Electricity bill jump" else "Power bill jump"
            val renamed = if (theme == "light") "Power bill jump" else "Electricity bill jump"
            // Held, a chat offers to rename or delete it.
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onAllNodesWithText(held)[0].performTouchInput { longClick() }
            advance(800)
            save("menu_${theme}_held")
            compose.onNodeWithText("Delete").performClick()
            advance(500)
            save("menu_${theme}_delete")
            compose.onNodeWithText("Keep it").performClick()
            advance(500)
            compose.onAllNodesWithText(held)[0].performTouchInput { longClick() }
            advance(800)
            compose.onNodeWithText("Rename").performClick()
            advance(800)
            save("menu_${theme}_rename")
            compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasText(held)).performTextReplacement(renamed)
            advance(300)
            compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasText(renamed)).let {
                it.performImeAction()
            }
            advance(1_500)
            save("menu_${theme}_renamed")
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
        }
    }

    /**
     * The main chat: where the app opens, pinned at the top of the menu above
     * the side chats; a side chat from the plus; the main chat before its first
     * message; and a server from before it, with no main chat at all.
     */
    @Test
    fun mainChat() {
        looperTime = true
        var dark by mutableStateOf(false)
        var chats by mutableStateOf(com.alayshoo.nuo.server.DemoChats())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NuoTheme(dark = dark) {
                androidx.compose.runtime.key(chats) {
                    NuoShell(androidx.compose.runtime.remember { demo(chats) }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets)
                }
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(4_000)
            save("main_$theme")
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            save("main_menu_$theme")
            compose.onNodeWithContentDescription("Menu").let { }
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
            if (theme == "light") {
                save("main_side_new")
                compose.onNodeWithTag("composer").performTextInput("Is the fixed-rate offer from my bank any good?")
                advance(500)
                compose.onNodeWithContentDescription("Send").performClick()
                advance(4_000)
                compose.onNodeWithContentDescription("Menu").performClick()
                advance(1_500)
                save("main_side_menu")
            } else {
                compose.onNodeWithContentDescription("Menu").performClick()
                advance(1_500)
            }
            compose.onNodeWithText("Main chat").performClick()
            advance(3_000)
        }
        // Scrolled up to where the start was summarized.
        dark = false
        repeat(4) {
            compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 900f, durationMillis = 300) }
            advance(1_000)
        }
        save("main_summary")

        chats = com.alayshoo.nuo.server.DemoChats(mainChat = com.alayshoo.nuo.server.DemoChats.MainChat.Empty)
        advance(4_000)
        save("main_empty")
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("main_empty_menu")

        chats = com.alayshoo.nuo.server.DemoChats(mainChat = com.alayshoo.nuo.server.DemoChats.MainChat.None)
        advance(4_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("main_none_menu")
    }

    /**
     * Checks Nuo sets itself: the line in the chat where one ran, the chip
     * under the answer that set it, the checks page and cancelling one, and
     * the dot when one wrote in the main chat while another chat was open.
     */
    @Test
    fun checks() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(4_000)
            save(if (theme == "light") "checks_chat" else "checks_chat_dark")
        }
        dark = false
        advance(1_000)
        // Up a little: the answer that set the check, with its chip.
        compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 300f, endY = top + 900f, durationMillis = 300) }
        advance(1_500)
        save("checks_chip")
        // The chip opens Nuo's side, on the right.
        compose.onAllNodesWithTag("check-change", useUnmergedTree = true)[0].performClick()
        advance(2_000)
        save("checks_panel")
        compose.onAllNodes(androidx.compose.ui.test.isRoot())[0].performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, centerY)) }
        advance(1_500)
        // So does the button at the top.
        dark = true
        compose.onNodeWithContentDescription("Nuo's side").performClick()
        advance(2_000)
        save("checks_panel_dark")
        dark = false
        advance(1_000)
        compose.onNodeWithText("Ask how the nights went without coffee after lunch").performClick()
        advance(800)
        compose.onNodeWithText("Cancel check").performClick()
        advance(1_500)
        save("checks_cancelled")
        compose.onAllNodes(androidx.compose.ui.test.isRoot())[0].performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, centerY)) }
        advance(1_500)
        // Another chat open, and a check writes in the main chat meanwhile.
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Groceries and eating out")[0].performClick()
        advance(3_000)
        demoChats.checkRan()
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("checks_menu_unread")
        compose.onAllNodesWithText("Groceries and eating out")[0].performClick()
        advance(2_000)
        save("checks_badge")
    }

    /** Nuo's tasks and threads: the hand-off and report in the main chat, the sidebar, a task, a thread. */
    @Test
    fun tasks() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val chats = com.alayshoo.nuo.server.DemoChats(orchestrator = true)
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo(chats) }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(4_000)
            save(if (theme == "light") "tasks_chat" else "tasks_chat_dark")
        }
        dark = false
        advance(1_000)
        compose.onNodeWithContentDescription("Nuo's side").performClick()
        advance(2_000)
        save("tasks_panel")
        dark = true
        advance(1_000)
        save("tasks_panel_dark")
        dark = false
        compose.onNodeWithTag("tasks-closed").performClick()
        advance(1_000)
        save("tasks_closed")
        compose.onNodeWithTag("task-1").performClick()
        advance(1_500)
        save("task_detail")
        dark = true
        advance(1_000)
        save("task_detail_dark")
        dark = false
        // Its thread opens in the chat, saying whose it is.
        compose.onNodeWithTag("task-thread").performScrollTo().performClick()
        advance(3_000)
        save("thread")
        dark = true
        advance(1_000)
        save("thread_dark")
        dark = false
        // The person's menu keeps to their own chats.
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("tasks_menu")
    }

    /** Nuo's questions answered with a tap: one already answered, two waiting, picked, sent; and Other. */
    @Test
    fun choices() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val chats = com.alayshoo.nuo.server.DemoChats(withChoices = true)
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo(chats) }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("January budget")[0].performClick()
        advance(3_000)
        save("choices_open")
        dark = true
        advance(1_000)
        save("choices_open_dark")
        dark = false
        advance(1_000)
        // A pick folds its card down to the question and the answer.
        compose.onNodeWithTag("choice-Day-to-day spending", useUnmergedTree = true).performClick()
        advance(1_200)
        save("choices_picked")
        // Other opens a line to type an answer of one's own; sending it sends both answers.
        compose.onNodeWithTag("choice-Other", useUnmergedTree = true).performClick()
        advance(800)
        compose.onNodeWithTag("choice-own", useUnmergedTree = true).performTextInput("15% less, but keep the gym")
        advance(800)
        save("choices_other")
        compose.onNodeWithTag("choice-own-send", useUnmergedTree = true).performClick()
        advance(6_000)
        save("choices_sent")
        dark = true
        advance(1_000)
        save("choices_sent_dark")
        dark = false
        advance(1_000)
        // Further up, the first question as it was answered: the pick filled, the rest faded.
        compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 1_400f, durationMillis = 1_500) }
        advance(2_000)
        save("choices_answered")
    }

    /** Nuo's charts drawn in the app's own hand, read with a finger, and a table file with its first rows. */
    @Test
    fun charts() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val chats = com.alayshoo.nuo.server.DemoChats(withCharts = true)
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo(chats) }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Spending this year")[0].performClick()
        advance(3_000)
        // Swipes, not performScrollToNode: with the clock held, that waits on a scroll that never lands.
        fun show(tag: String, earlier: Boolean = false) {
            repeat(14) {
                if (compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) return@repeat
                compose.onNodeWithTag("conversation").performTouchInput {
                    if (earlier) swipeDown(startY = top + 200f, endY = top + 900f, durationMillis = 300)
                    else swipeUp(startY = bottom - 200f, endY = bottom - 900f, durationMillis = 300)
                }
                advance(1_200)
            }
            // Then slow drags, which don't fling, bring its top near the top of the conversation.
            // Measured unclipped: one just off screen is clipped to nothing, and one only prefetched has no size yet.
            repeat(12) {
                val node = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
                val list = compose.onNodeWithTag("conversation").fetchSemanticsNode().boundsInRoot
                val dy = when {
                    node == null || node.size.height == 0 -> if (earlier) -list.height * 0.5f else list.height * 0.5f
                    else -> node.positionInRoot.y - (list.top + list.height * 0.16f)
                }
                if (kotlin.math.abs(dy) < 24f) return@repeat
                val d = dy.coerceIn(-list.height * 0.5f, list.height * 0.5f)
                compose.onNodeWithTag("conversation").performTouchInput {
                    val y0 = centerY + d / 2
                    swipe(androidx.compose.ui.geometry.Offset(centerX, y0), androidx.compose.ui.geometry.Offset(centerX, y0 - d), durationMillis = 1_500)
                }
                advance(1_500)
            }
            advance(1_000)
        }
        fun both(name: String, darkToo: Boolean) {
            save(name)
            if (darkToo) {
                dark = true
                advance(1_000)
                save("${name}_dark")
                dark = false
                advance(1_000)
            }
        }
        // The answers are in order: the year's line, November's donut and ranking, eating out with its file, sleep.
        show("chart-line-1", earlier = true)
        both("charts_line", darkToo = true)
        // A finger on August reads both lines there.
        val plot = compose.onAllNodesWithTag("chart-plot", useUnmergedTree = true)[0]
        plot.performTouchInput { down(center.copy(x = left + width * 0.72f)) }
        advance(600)
        save("charts_line_picked")
        plot.performTouchInput { up() }
        advance(600)
        show("chart-donut-1")
        both("charts_donut", darkToo = true)
        show("chart-stacked-1")
        save("charts_stacked")
        show("nuo-file")
        both("charts_file", darkToo = true)
        show("chart-line-2")
        save("charts_sleep")
    }

    /** The typing box at rest, with one line, and past its six-line cap; a wide table, at rest and panned. */
    @Test
    fun chat() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_000)
            save("chat_${theme}_new")
            openConversation()
            save("chat_${theme}_table")
            compose.onNodeWithTag("table").performTouchInput { swipeLeft(startX = right * 0.9f, endX = left, durationMillis = 400) }
            advance(1_500)
            save("chat_${theme}_table_panned")
            // The steps behind the table, in light: reasoning before each Python call.
            if (theme == "light") {
                // Swipes, not performScrollToNode: with the clock held, that waits on a scroll that never lands.
                repeat(6) {
                    if (compose.onAllNodesWithText("Thought it through, used 2 tools").fetchSemanticsNodes().isNotEmpty()) return@repeat
                    compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 200f, endY = top + 700f, durationMillis = 300) }
                    advance(1_500)
                }
                compose.onAllNodesWithText("Thought it through, used 2 tools")[0].performClick()
                advance(800)
                compose.onAllNodesWithText("Reasoning")[0].performClick()
                advance(800)
                save("chat_${theme}_steps")
                compose.onAllNodesWithText("Thought it through, used 2 tools")[0].performClick()
                advance(800)
            }
            compose.onNodeWithTag("composer").performTextInput("How did I sleep last night?")
            advance(800)
            save("chat_${theme}_typing")
            compose.onNodeWithTag("composer").performTextReplacement(
                "Can you compare my sleep this month with last month, and tell me whether the late nights " +
                    "line up with the days I spent more on takeaways? I have a feeling they do, especially " +
                    "on weekends, but I would like to see it in numbers. Also check whether my resting heart " +
                    "rate goes up after those nights, and if it does, by how much on average. And then suggest " +
                    "one small change I could try next week.",
            )
            advance(800)
            save("chat_${theme}_typing_long")
            demoChats.hold = kotlinx.coroutines.CompletableDeferred()
            compose.onNodeWithTag("composer").performTextReplacement("What's my savings rate this year?")
            advance(500)
            compose.onNodeWithContentDescription("Send").performClick()
            advance(1_200)
            save("chat_${theme}_working")
            demoChats.hold?.complete(Unit)
            advance(3_000)
            save("chat_${theme}_answered")
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
        }
    }

    /** Holding a message of one's own to copy it, and the copy button under Nuo's answers. */
    @Test
    fun copying() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        val clipboard = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.content.ClipboardManager::class.java)
        fun clip() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        val question = "What's my savings rate this year?"
        fun hold() {
            // The chat takes its title from the message, so the text alone is on screen twice.
            compose.onNode(
                androidx.compose.ui.test.hasText(question) and
                    androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.OnLongClick),
            ).performTouchInput { longClick() }
            advance(800)
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_000)
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
            compose.onNodeWithTag("composer").performTextInput(question)
            advance(500)
            compose.onNodeWithContentDescription("Send").performClick()
            // In two steps: the end of the answer is only drawn on the frames after it lands.
            advance(4_000)
            advance(3_000)
            compose.onNodeWithContentDescription("Copy answer").assertExists()
            save("copy_${theme}_answer")
            // What the answer cost stays behind the i until it is asked for.
            compose.onNodeWithText("This answer").assertDoesNotExist()
            compose.onNodeWithTag("answer-details").performClick()
            // In two steps: the tap opens it on the first, and it fades in on the next.
            advance(100)
            advance(800)
            compose.onNodeWithText("This answer").assertExists()
            compose.onNodeWithText("This chat so far").assertExists()
            save("copy_${theme}_details")
            // Beside the card, in the room its shadow fades out in.
            compose.onNodeWithText("This answer").performTouchInput { click(Offset(-22.dp.toPx(), centerY)) }
            advance(100)
            advance(800)
            compose.onNodeWithText("This answer").assertDoesNotExist()
            hold()
            save("copy_${theme}_menu")
            // A tap just beside the card, in the room its shadow fades out in, closes it.
            compose.onNodeWithTag("copy-message").performTouchInput { click(Offset(-6.dp.toPx(), centerY)) }
            advance(800)
            compose.onNodeWithTag("copy-message").assertDoesNotExist()
            hold()
            compose.onNodeWithTag("copy-message").performClick()
            advance(500)
            compose.onNodeWithTag("copy-message").assertDoesNotExist()
            org.junit.Assert.assertEquals(question, clip())
            // Not marked sensitive: the system would hide it in its preview, like a password.
            org.junit.Assert.assertNotEquals(true, clipboard.primaryClipDescription!!.extras?.getBoolean("android.content.extra.IS_SENSITIVE"))
            compose.onNodeWithContentDescription("Copy answer").performClick()
            advance(300)
            save("copy_${theme}_copied")
            compose.onNodeWithContentDescription("Copied").assertExists()
            org.junit.Assert.assertNotEquals(question, clip())
            org.junit.Assert.assertFalse(clip().isNullOrBlank())
            advance(2_000)
            compose.onNodeWithContentDescription("Copy answer").assertExists()
        }
    }

    /**
     * Files in chat: the attach menu, a photo and a PDF waiting in the typing box, the message on its way
     * while Nuo reads them, and a stored conversation with its files above the message and the read steps open.
     */
    @Test
    fun chatFiles() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        lateinit var session: com.alayshoo.nuo.server.Session
        compose.setContent {
            NuoTheme(dark = dark) {
                NuoShell(androidx.compose.runtime.remember { demo().also { session = it } }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets)
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_000)
            compose.onNodeWithTag("attach").performClick()
            advance(800)
            save("files_${theme}_menu")
            compose.onNodeWithTag("attach-photos").performClick()
            advance(500)
            session.chats.attach(demoChats.picked())
            advance(1_200)
            save("files_${theme}_waiting")
            compose.onNodeWithTag("composer").performTextInput("What did I spend at the pharmacy?")
            advance(800)
            save("files_${theme}_waiting_text")
            demoChats.hold = kotlinx.coroutines.CompletableDeferred()
            compose.onNodeWithContentDescription("Send").performClick()
            advance(1_500)
            save("files_${theme}_reading")
            demoChats.hold?.complete(Unit)
            advance(3_000)
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onAllNodesWithText("Payslip and a pharmacy receipt")[0].performClick()
            advance(3_000)
            save("files_${theme}_stored")
            compose.onAllNodesWithText("Read 2 files")[0].performClick()
            advance(800)
            compose.onAllNodesWithText("Read receipt.jpg")[0].performClick()
            advance(800)
            save("files_${theme}_steps")
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("New chat").performClick()
            advance(1_500)
        }
    }

    /** A transaction put in another category from the Transactions page; a transfer, which takes none. */
    @Test
    fun recategorize() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Transactions")[0].performClick()
        advance(1_500)
        val search = androidx.compose.ui.test.hasSetTextAction()
        fun row(text: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(text) and androidx.compose.ui.test.hasClickAction() and !search)[0]
        val inForm = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("holding-form"))
        fun field(i: Int) = compose.onAllNodes(search and inForm)[i]
        fun inSheet(text: String) = compose.onNode(androidx.compose.ui.test.hasText(text) and inForm, useUnmergedTree = true)
        compose.onNode(search).performTextInput("Netflix")
        advance(1_500)
        row("Netflix").performClick()
        advance(1_500)
        compose.onNodeWithText("Leisure, in general").assertExists()
        save("txn_sheet")
        // Every field: a new description and category, then Save, further down.
        field(0).performTextReplacement("Netflix Premium")
        inSheet("Going out").scrolled().performClick()
        inSheet("Who with").scrolled()
        advance(500)
        save("txn_sheet_end")
        inSheet("Save").performClick()
        advance(2_000)
        compose.onAllNodes(inForm).assertCountEquals(0)
        compose.onNode(search).performTextReplacement("Netflix")
        advance(1_500)
        compose.onAllNodes(androidx.compose.ui.test.hasText("Netflix Premium") and androidx.compose.ui.test.hasClickAction()).assertCountEquals(1)
        compose.onAllNodes(androidx.compose.ui.test.hasText("Leisure › Going out", substring = true)).assertCountEquals(1)
        save("txn_saved")

        // A transfer opens too, with no category to choose.
        compose.onNode(search).performTextReplacement("To savings")
        advance(1_500)
        row("To savings").performClick()
        advance(1_500)
        compose.onAllNodes(androidx.compose.ui.test.hasText("Leisure, in general") and inForm).assertCountEquals(0)
        inSheet("Category").assertDoesNotExist()
        inSheet("Who with").scrolled()
        advance(500)
        save("txn_transfer")
        // Tapped above the sheet, it closes.
        compose.onRoot().performTouchInput { click(Offset(centerX, 200f)) }
        advance(1_000)
        compose.onAllNodes(inForm).assertCountEquals(0)

        // A new one, from the bar: spending by default, in the account used most.
        compose.onNode(search).performTextReplacement("")
        compose.onNodeWithContentDescription("New transaction").performClick()
        advance(1_500)
        field(0).performTextInput("Bakery")
        field(1).performTextInput("3,20")
        inSheet("Going out").scrolled().performClick()
        advance(500)
        save("txn_new")
        inSheet("Add").performClick()
        advance(2_000)
        compose.onAllNodes(inForm).assertCountEquals(0)
        compose.onNode(search).performTextInput("Bakery")
        advance(1_500)
        compose.onAllNodes(androidx.compose.ui.test.hasText("−€3.20", substring = true)).fetchSemanticsNodes().let { check(it.isNotEmpty()) { "Bakery wasn't added as −€3.20" } }
        save("txn_added")
        // And deleted, asked once more.
        row("Bakery").performClick()
        advance(1_500)
        inSheet("Delete transaction").scrolled().performClick()
        advance(500)
        compose.onNode(androidx.compose.ui.test.hasText("Tap again to delete", substring = true)).performClick()
        advance(2_000)
        compose.onAllNodes(androidx.compose.ui.test.hasText("Bakery") and androidx.compose.ui.test.hasClickAction() and !search).assertCountEquals(0)
    }

    /** The same from a list widget's page: its first expense, put under Utilities. */
    @Test
    fun recategorizeFromWidget() {
        compose.mainClock.autoAdvance = false
        val session = demo()
        // The list widget's page on its own, over the session's ledger as it changes.
        compose.setContent {
            NuoTheme(dark = false) {
                androidx.compose.runtime.CompositionLocalProvider(com.alayshoo.nuo.server.LocalSession provides session) {
                    val ledger = (session.finance as com.alayshoo.nuo.server.FinanceState.Loaded).ledger
                    com.alayshoo.nuo.ui.finance.WidgetDetail(
                        com.alayshoo.nuo.ui.finance.DemoWidgets.first { it.id == "largest" }, ledger,
                        initialPeriod = com.alayshoo.nuo.finance.Period.Year, onBack = {},
                        modifier = androidx.compose.ui.Modifier.background(androidx.compose.material3.MaterialTheme.colorScheme.surface),
                    )
                }
            }
        }
        advance(2_000)
        save("txn_widget_list")
        // The list leaves rent and bills out: the first expense it has, by its name.
        val first = compose.onAllNodes(androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.hasText("›", substring = true))[0]
        val name = first.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
        first.performClick()
        advance(1_500)
        save("txn_widget_sheet")
        compose.onNodeWithText("Utilities").scrolled().performClick()
        compose.onNode(androidx.compose.ui.test.hasText("Save") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("holding-form"))).performClick()
        advance(2_000)
        // That row, by its name, now reads Utilities.
        compose.onAllNodes(androidx.compose.ui.test.hasText(name) and androidx.compose.ui.test.hasText("Home › Utilities", substring = true))
            .fetchSemanticsNodes().let { check(it.isNotEmpty()) { "$name wasn't moved to Utilities" } }
        save("txn_widget_saved")
    }

    /** A web search in a past answer, folded and opened with its sources; one running; and its model in Settings. */
    @Test
    fun webSearch() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val session = demo()
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Fixed or variable mortgage")[0].performClick()
        advance(3_000)
        compose.onAllNodesWithText("Thought it through, searched the web, used 1 tool")[0].performClick()
        advance(800)
        save("search_steps")
        compose.onAllNodesWithText("Searched “12-month Euribor November 2026”")[0].performClick()
        advance(800)
        compose.onAllNodesWithText("Euribor rates: 12 months").assertCountEquals(1)
        compose.onAllNodesWithText("bportugal.pt").assertCountEquals(1)
        save("search_open")
        dark = true
        advance(1_000)
        save("search_dark_open")
        dark = false
        advance(1_000)

        // A search under way: the turn says so while it runs.
        demoChats.hold = kotlinx.coroutines.CompletableDeferred()
        compose.onNodeWithTag("composer").performTextInput("Where is the Euribor today?")
        advance(500)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_200)
        compose.onAllNodesWithText("Searching the web").assertCountEquals(1)
        save("search_working")
        demoChats.hold?.complete(Unit)
        advance(3_000)
    }

    /** The search model and its reasoning, in Settings. */
    @Test
    fun searchSettings() {
        compose.mainClock.autoAdvance = false
        val session = demo()
        session.saveSettings(mapOf("chat_model" to "anthropic/claude-sonnet-5.5"))
        var route by mutableStateOf(com.alayshoo.nuo.ui.settings.SettingsRoute.Root)
        compose.setContent {
            NuoTheme(dark = false) {
                androidx.compose.runtime.key(route) { com.alayshoo.nuo.ui.settings.SettingsScreen(session, onBack = {}, initial = route) }
            }
        }
        advance(2_000)
        compose.onAllNodesWithText("Search model").assertCountEquals(1)
        // The title model's, the search model's, and the summary model's.
        compose.onAllNodesWithText("Same as the chat model").assertCountEquals(3)
        save("search_settings")
        route = com.alayshoo.nuo.ui.settings.SettingsRoute.SearchModel
        advance(2_000)
        save("search_model")
        compose.onAllNodesWithText("Claude Sonnet 5.5")[0].performClick()
        advance(2_000)
        route = com.alayshoo.nuo.ui.settings.SettingsRoute.Root
        advance(2_000)
        compose.onAllNodesWithText("Claude Sonnet 5.5").assertCountEquals(2)
        route = com.alayshoo.nuo.ui.settings.SettingsRoute.SearchReasoning
        advance(2_000)
        save("search_reasoning")
    }

    /** The Firebase key in Settings, for notifications with the app closed: not set yet, then set. */
    @Test
    fun pushSettings() {
        compose.mainClock.autoAdvance = false
        val session = demo()
        session.saveSettings(mapOf("chat_model" to "anthropic/claude-sonnet-5.5"))
        compose.setContent {
            NuoTheme(dark = false) { com.alayshoo.nuo.ui.settings.SettingsScreen(session, onBack = {}) }
        }
        advance(2_000)
        scrollListTo("Choose the key file")
        advance(1_000)
        compose.onAllNodesWithText("Notifications").assertCountEquals(1)
        save("push_settings_unset")
        session.saveSettings(mapOf("firebase_service_account" to "{\"type\": \"service_account\"}"))
        advance(1_000)
        scrollListTo("Remove the key")
        advance(1_000)
        compose.onAllNodesWithText("Replace the key file").assertCountEquals(1)
        save("push_settings_set")
    }

    /** An answer streaming in: the newest lines fade in from the top down while the list stays put. */
    @Test
    fun chatStreaming() {
        looperTime = true
        // Into the main chat, still empty: the one answer on screen is the one streaming.
        demoChats = com.alayshoo.nuo.server.DemoChats(mainChat = com.alayshoo.nuo.server.DemoChats.MainChat.Empty)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        val pieces = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        demoChats.writing = pieces
        // Held until the stream ends, so the answer lands on the test's clock.
        demoChats.hold = kotlinx.coroutines.CompletableDeferred()
        compose.onNodeWithTag("composer").performTextInput("What's my savings rate this year?")
        advance(500)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_200)
        val answer = "So far this year you kept 18% of what came in: 41,200 in, 33,800 out, 7,400 kept. " +
            "That is up from 12% over the same months last year, mostly because rent stopped rising in March " +
            "and eating out fell by about a third.\n\n" +
            "The best month was June, at 31%, when the bonus came in and nothing large went out. The weakest " +
            "was August, at 2%, with the holiday and the car's service in the same few weeks.\n\n" +
            "If you keep to the pace of the last three months, you'd end the year near 20%, which would cover " +
            "the emergency fund goal by November."
        fun question() = compose.onAllNodesWithText("What's my savings rate this year?").fetchSemanticsNodes().maxOf { it.boundsInRoot.top } // the message, below the title
        val before = question()
        val words = answer.split(" ")
        var frame = 0
        words.chunked(3).forEachIndexed { i, chunk ->
            pieces.trySend(chunk.joinToString(" ") + " ")
            advance(80)
            if (i % 2 == 1) save("stream_${"%03d".format(frame++)}")
        }
        pieces.close()
        repeat(12) { advance(100); save("stream_${"%03d".format(frame++)}") }
        demoChats.writing = null
        demoChats.hold?.complete(Unit)
        advance(3_000)
        compose.onNodeWithTag("answer-details").assertExists()
        // The answer landed as it was written, and the list never moved under the reader.
        compose.onAllNodesWithText("the emergency fund goal by November.", substring = true)[0].assertExists()
        org.junit.Assert.assertEquals(before, question(), 1f)
        save("stream_landed")
    }

    /** Chat without a model set up: the message stays, with the way to Settings; and a suggestion sent from a new chat. */
    @Test
    fun chatStates() {
        looperTime = true
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger) }, initial = Destination.Nuo) } }
        advance(2_000)
        compose.onNodeWithText("Where did my money go last month?").performClick()
        advance(1_500)
        save("chat_light_not_set_up")
        compose.onNodeWithText("Edit message").performClick()
        advance(1_000)
        save("chat_light_edit_failed")
    }

    /** The Finance tab: top, scrolled through the grid, another range, and its menu. */
    @Test
    fun finance() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(3_000)
            save("finance_${theme}_top")
            // A little way down, so the net worth card slides under the bar's fade.
            compose.onNodeWithTag("finance").performTouchInput { swipeUp(startY = bottom * 0.5f, endY = bottom * 0.5f - 260f, durationMillis = 800) }
            advance(2_000)
            save("finance_${theme}_under")
            compose.onNodeWithTag("finance").performTouchInput { swipeDown(startY = top + 80f, endY = bottom, durationMillis = 300) }
            advance(2_000)
            compose.onNodeWithTag("finance").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 600) }
            advance(2_000)
            save("finance_${theme}_mid")
            compose.onNodeWithTag("finance").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 600) }
            advance(2_000)
            save("finance_${theme}_end")
            compose.onNodeWithTag("finance").performTouchInput { swipeDown(startY = top + 80f, endY = bottom, durationMillis = 300) }
            compose.onNodeWithTag("finance").performTouchInput { swipeDown(startY = top + 80f, endY = bottom, durationMillis = 300) }
            advance(4_000)
            compose.onNodeWithText("3M").performClick()
            advance(1_500)
            save("finance_${theme}_3m")
            compose.onNodeWithText("All").performClick()
            advance(1_500)
            save("finance_${theme}_all")
            compose.onNodeWithText("1Y").performClick()
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            save("finance_${theme}_menu")
            compose.onAllNodesWithText("Holdings")[0].performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Back").performClick()
            advance(3_000)
        }
    }

    /** The sync mark opposite the title: syncing, synced, and out of reach. */
    @Test
    fun financeSync() {
        val session = demo()
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { session }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        session.sync = com.alayshoo.nuo.server.LedgerSync.Syncing
        advance(3_000)
        compose.onNodeWithContentDescription("Syncing with your server").assertExists()
        save("finance_sync_syncing")
        session.sync = com.alayshoo.nuo.server.LedgerSync.Synced
        // The pill closing into a disc, then the tick drawing itself.
        repeat(14) { advance(50); save("sync_frame_${"%02d".format(it)}") }
        advance(1_000)
        compose.onNodeWithContentDescription("Up to date. Sync again").assertExists()
        save("finance_sync_synced")
        session.sync = com.alayshoo.nuo.server.LedgerSync.Failed
        session.syncProblem = "Couldn't reach the server. Check the address, and that Tailscale is on."
        session.ledgerAsOf = java.time.LocalDate.now().atTime(8, 42).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        advance(1_000)
        save("finance_sync_failed")
        compose.onNodeWithTag("sync").performClick()
        advance(1_000)
        compose.onNodeWithText("Couldn't sync").assertExists()
        save("finance_sync_problem")
        compose.onNodeWithText("Close").performClick()
        advance(1_000)
        compose.onNodeWithText("Couldn't sync").assertDoesNotExist()
    }

    /** Arranging widgets: held from the dock, a widget mid-drag, a resize, and the picker. */
    @Test
    fun arrange() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Finance").performTouchInput { longClick() }
        advance(2_000)
        save("arrange_light_editing")
        // Drag the savings-rate tile down over the income chart.
        compose.onNodeWithTag("widget-rate").performTouchInput {
            down(center)
            moveBy(Offset(0f, 40f))
            moveBy(Offset(-60f, 260f))
        }
        advance(600)
        save("arrange_light_dragging")
        compose.onNodeWithTag("widget-rate").performTouchInput { up() }
        advance(1_200)
        save("arrange_light_dropped")
        // Grow the asset-class ring to the full width.
        compose.onNodeWithTag("widget-alloc").performTouchInput {
            down(Offset(right - 30f, bottom - 30f))
            moveBy(Offset(40f, 0f))
            moveBy(Offset(width * 1.1f, 0f))
            up()
        }
        advance(1_200)
        save("arrange_light_resized")
        // Zoomed out, the margins scroll the page; a drag on a widget would move it.
        compose.onNodeWithTag("finance").performTouchInput { swipe(Offset(left + 12f, bottom * 0.9f), Offset(left + 12f, top + 80f), 400) }
        compose.onNodeWithTag("finance").performTouchInput { swipe(Offset(left + 12f, bottom * 0.9f), Offset(left + 12f, top + 80f), 400) }
        advance(3_000)
        save("arrange_light_end")
        compose.onNodeWithText("Add widget").performClick()
        advance(1_500)
        save("arrange_light_picker")
        compose.onNodeWithText("Line").performClick()
        advance(800)
        compose.onAllNodesWithText("Net worth").onLast().performClick()
        compose.onAllNodesWithText("ETFs").onLast().performClick()
        advance(400)
        save("arrange_light_picker_line")
        compose.onNodeWithText("Add").performClick()
        advance(3_000)
        save("arrange_light_added")
        compose.onNodeWithText("Done").performClick()
        advance(1_500)
        save("arrange_light_done")
    }

    /** How much of the net worth goals hold: the ring and bar widgets, and their pages. */
    @Test
    fun committed() {
        compose.mainClock.autoAdvance = false
        val widgets = listOf(
            com.alayshoo.nuo.ui.finance.Widget("commit-bar", com.alayshoo.nuo.ui.finance.WidgetKind.Committed(ring = false), 4, 1),
            com.alayshoo.nuo.ui.finance.Widget("commit-ring", com.alayshoo.nuo.ui.finance.WidgetKind.Committed(ring = true), 2, 2),
            com.alayshoo.nuo.ui.finance.Widget("alloc", com.alayshoo.nuo.ui.finance.WidgetKind.Ring(com.alayshoo.nuo.finance.Breakdown.AssetClass), 2, 2),
            com.alayshoo.nuo.ui.finance.Widget("commit-bar-tall", com.alayshoo.nuo.ui.finance.WidgetKind.Committed(ring = false), 4, 2),
            com.alayshoo.nuo.ui.finance.Widget("commit-ring-wide", com.alayshoo.nuo.ui.finance.WidgetKind.Committed(ring = true), 4, 2),
        )
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = widgets) } }
        advance(2_500)
        save("committed_dashboard")
        compose.onNodeWithTag("widget-commit-ring").performClick()
        advance(2_000)
        save("committed_ring_detail")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        compose.onNodeWithTag("widget-commit-bar").performClick()
        advance(2_000)
        save("committed_bar_detail")
        // A goal in the list opens its own page.
        compose.onAllNodesWithText("Japan trip").onLast().performClick()
        advance(2_000)
        save("committed_goal_opened")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        // Added from the picker: its own kind, as a ring or a bar.
        compose.onNodeWithContentDescription("Finance").performTouchInput { longClick() }
        advance(2_000)
        repeat(3) { compose.onNodeWithTag("finance").performTouchInput { swipe(Offset(left + 12f, bottom * 0.9f), Offset(left + 12f, top + 80f), 400) } }
        advance(3_000)
        compose.onNodeWithText("Add widget").performClick()
        advance(1_500)
        compose.onRoot().performTouchInput { swipeUp(startY = bottom * 0.85f, endY = bottom * 0.4f, durationMillis = 600) }
        advance(1_500)
        save("committed_picker")
        compose.onNodeWithText("Goal").performClick()
        advance(800)
        save("committed_picker_options")
    }

    /** Every screen before the app (address, setup, pairing, unlocking), the Finance tab's states, and the server's settings. */
    @Test
    fun goalPicker() {
        // A portfolio with many positions: institutions start closed, and kinds can be taken whole.
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.broad) }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Goals")[0].performClick()
        advance(2_500)
        compose.onNodeWithText("New York trip").performClick()
        advance(2_000)
        compose.onNodeWithText("Account").performClick()
        advance(1_500)
        save("goal_pick_closed")
        compose.onNodeWithText("DEGIRO").performClick()
        advance(1_500)
        // The sheet scrolls to the institution just opened.
        compose.onNodeWithTag("holding-form").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.4f, durationMillis = 900) }
        advance(1_500)
        save("goal_pick_open")
        // Search narrows to what matches, opening the institutions it's in.
        val search = compose.onNode(androidx.compose.ui.test.hasSetTextAction())
        search.performTextReplacement("bond")
        advance(1_200)
        compose.onNodeWithText("Bonds · 2").performClick()
        advance(800)
        save("goal_pick_search")
        search.performTextReplacement("NVDA")
        advance(800)
        compose.onAllNodesWithText("NVDA").onLast().performClick()
        search.performTextReplacement("MSFT")
        advance(800)
        compose.onAllNodesWithText("MSFT").onLast().performClick()
        search.performTextReplacement("")
        advance(1_200)
        compose.onNodeWithTag("holding-form").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.4f, durationMillis = 900) }
        advance(1_500)
        save("goal_pick_some")
        compose.onNodeWithText("Next · 4").performClick()
        advance(1_500)
        save("goal_pick_amounts")
        // Each account has its own bar; a stock can count in units instead.
        compose.onNodeWithTag("holding-form").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.3f, durationMillis = 900) }
        advance(1_500)
        compose.onAllNodesWithText("Count in units")[0].performClick()
        advance(800)
        save("goal_pick_units")
        compose.onNodeWithText("Just what it needs").performClick()
        advance(800)
        save("goal_pick_needs")
        compose.onNodeWithText("Add").performClick()
        advance(2_500)
        save("goal_pick_added")
        // One stock, in units: the bar moves a share at a time.
        compose.onNodeWithText("Account").performClick()
        advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextReplacement("ASML")
        advance(800)
        compose.onAllNodesWithText("ASML").onLast().performClick()
        advance(800)
        save("goal_unit_pick")
        compose.onNodeWithText("Next · 1").performClick()
        advance(1_500)
        compose.onNodeWithText("A number of units").performClick()
        advance(800)
        compose.onNodeWithTag("commit-bar", useUnmergedTree = true).performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.52f, height / 2f)) }
        advance(800)
        save("goal_unit_single")
        compose.onNodeWithText("Add").performClick()
        advance(2_500)
        save("goal_unit_added")
    }

    @Test
    fun connect() {
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(false)
        var screen by mutableStateOf<@androidx.compose.runtime.Composable () -> Unit>({})
        compose.setContent {
            NuoTheme(dark = dark) {
                androidx.compose.foundation.layout.Box(
                    androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.surface),
                ) { screen() }
            }
        }
        fun show(name: String, content: @androidx.compose.runtime.Composable () -> Unit) {
            screen = content
            advance(1_500)
            save(name)
        }
        val address = "http://nuo-home:8740"
        val fields = { compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()) }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            show("connect_${theme}_address") { AddressScreen("", busy = false, error = null, onContinue = {}) }
            show("connect_${theme}_address_error") {
                AddressScreen(address, busy = false, error = "Couldn't reach the server. Check the address, and that Tailscale is on.", onContinue = {})
            }
            show("connect_${theme}_address_public") { AddressScreen("nuo.example.com:8740", busy = false, error = null, onContinue = {}) }
            show("connect_${theme}_setup") { SetupScreen(address, busy = false, error = null, onSetup = {}, onBack = {}) }
            fields()[0].performTextInput("maple orbit tundra cobalt")
            fields()[1].performTextInput("maple orbit tundra cobalt")
            advance(600)
            save("connect_${theme}_setup_filled")
            show("connect_${theme}_setup_busy") { SetupScreen(address, busy = true, error = null, onSetup = {}, onBack = {}) }
            show("connect_${theme}_pair") { PairScreen(address, note = null, busy = false, error = null, retryAt = null, onPair = {}, onBack = {}) }
            show("connect_${theme}_pair_wrong") {
                PairScreen(address, note = null, busy = false, error = "That passphrase doesn't match this server.", retryAt = System.currentTimeMillis() + 4_000, onPair = {}, onBack = {})
            }
            show("connect_${theme}_pair_note") {
                PairScreen(
                    address, note = "Your fingerprints, face or screen lock changed, so Nuo needs the passphrase again.",
                    busy = false, error = null, retryAt = null, onPair = {}, onBack = {},
                )
            }
            show("connect_${theme}_locked") { LockedScreen(busy = false, error = null, onUnlock = {}) }
            show("finance_${theme}_loading") { FinanceStatus(FinanceState.Loading, onOpenMenu = {}, onRetry = {}) }
            show("finance_${theme}_failed") {
                FinanceStatus(FinanceState.Failed("Couldn't reach the server. Check the address, and that Tailscale is on."), onOpenMenu = {}, onRetry = {})
            }
            val empty = com.alayshoo.nuo.finance.DemoLedger.ledger.let { it.copy(institutions = emptyList(), products = emptyList(), snapshots = emptyList(), transactions = emptyList(), records = emptyList(), goals = emptyList()) }
            show("finance_${theme}_empty") { FinanceStatus(FinanceState.Loaded(empty), onOpenMenu = {}, onRetry = {}) }
            val session = com.alayshoo.nuo.server.Session.demo(com.alayshoo.nuo.finance.DemoLedger.ledger, com.alayshoo.nuo.server.DemoModels.models)
            session.loadSettings()
            advance(100)
            session.saveSettings(mapOf("chat_model" to "anthropic/claude-fable-5.2"))
            advance(100)
            show("settings_${theme}") { SettingsScreen(session, onBack = {}) }
            fields()[0].performTextInput("sk-or-v1-0000")
            advance(600)
            save("settings_${theme}_editing")
            compose.onNodeWithText("Save key").performClick()
            advance(1_500)
            save("settings_${theme}_saved")
            show("settings_${theme}_server") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.Server) }
            show("settings_${theme}_computers") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.Computers) }
            compose.onNodeWithText("Add a computer").performClick()
            advance(800)
            save("settings_${theme}_computers_code")
            session.endComputerCode()
            show("settings_${theme}_reasoning") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.ChatReasoning) }
            show("models_${theme}") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.ChatModel) }
            compose.onAllNodesWithText("Google")[0].performClick()
            advance(800)
            save("models_${theme}_provider")
            compose.onAllNodesWithText("Google")[0].performClick()
            fields()[0].performTextInput("mistral")
            advance(800)
            save("models_${theme}_search")
            show("models_${theme}_titles") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.TitleModel) }
            session.models = com.alayshoo.nuo.server.ModelsState.Loading
            show("models_${theme}_loading") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.ChatModel) }
            session.models = com.alayshoo.nuo.server.ModelsState.Failed("Couldn't reach OpenRouter for its list of models.")
            show("models_${theme}_failed") { SettingsScreen(session, onBack = {}, initial = SettingsRoute.ChatModel) }
        }
    }

    /** Testing the passphrase, beside locking the server: a wrong one, then the right one, with nothing else changed. */
    @Test
    fun passphraseTest() {
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(false)
        val session = demo()
        compose.setContent {
            NuoTheme(dark = dark) { SettingsScreen(session, onBack = {}, initial = SettingsRoute.Server) }
        }
        val field = { compose.onNode(androidx.compose.ui.test.hasSetTextAction()) }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(1_500)
            save("passphrase_${theme}_closed")
            compose.onNodeWithText("Test your passphrase").performClick()
            advance(1_500)
            save("passphrase_${theme}_open")
            field().performTextInput("four random words")
            advance(300)
            compose.onNodeWithText("Check").performClick()
            advance(300)
            save("passphrase_${theme}_checking")
            advance(1_500)
            compose.onNodeWithText("That's not it").assertExists()
            // The taps' ripples fade in real time, on neither test clock.
            Thread.sleep(1_000)
            advance(100)
            save("passphrase_${theme}_wrong")
            field().performTextReplacement(com.alayshoo.nuo.server.Session.DemoPassphrase)
            advance(300)
            compose.onNodeWithText("That's not it").assertDoesNotExist()
            compose.onNodeWithText("Check").performClick()
            advance(2_500)
            compose.onNodeWithText("That's your passphrase").assertExists()
            save("passphrase_${theme}_right")
            compose.onNodeWithText("Done").performClick()
            // Folding away, the field doesn't come back and take the focus.
            advance(64)
            compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).assertCountEquals(0)
            compose.onNodeWithText("That's your passphrase").assertExists()
            advance(1_500)
            compose.onNodeWithText("That's your passphrase").assertDoesNotExist()
            compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).assertCountEquals(0)
            org.junit.Assert.assertEquals(com.alayshoo.nuo.server.Phase.Ready, session.phase)
        }
    }

    /** Goals: the vials filling, then making a new goal. */
    @Test
    fun goals() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Goals")[0].performClick()
        advance(600)
        save("goals_filling")
        advance(2_000)
        save("goals_filled")
        compose.onNodeWithContentDescription("New goal").performClick()
        advance(1_500)
        save("goals_new_empty")
        val fields = compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction())
        fields[0].performTextInput("New bike")
        fields[1].performTextInput("1200")
        advance(800)
        save("goals_new_filled")
        compose.onNodeWithText("Add").performClick()
        advance(2_500)
        // A new goal opens on its own page, with nothing feeding it yet.
        save("goals_new_added")
        compose.onNodeWithText("Account").performClick()
        advance(1_500)
        save("goal_pick_few")
        compose.onNodeWithText("Current account").performClick()
        advance(600)
        compose.onNodeWithText("Next · 1").performClick()
        advance(1_500)
        save("goal_source_new")
        compose.onNodeWithText("Use the ", substring = true).performClick()
        advance(600)
        save("goal_source_free")
        // Dragged along the bar to about half of what it holds.
        compose.onNodeWithTag("commit-bar", useUnmergedTree = true).performTouchInput { swipe(centerLeft, androidx.compose.ui.geometry.Offset(right * 0.5f, centerY), durationMillis = 600) }
        advance(800)
        save("goal_source_drag")
        compose.onNodeWithText("Use the ", substring = true).performClick()
        advance(600)
        compose.onNodeWithText("Add").performClick()
        advance(2_500)
        save("goal_source_added")
        // Back to every goal, then one fed by two accounts, one of them short.
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithText("House deposit").performClick()
        advance(2_500)
        save("goal_detail")
        compose.onNodeWithText("Savings vault").performClick()
        advance(1_500)
        save("goal_source_edit")
        // Closed by tapping above the sheet, as a finger would.
        compose.onRoot().performTouchInput { click(Offset(centerX, 120f)) }
        advance(1_500)
        compose.onNodeWithContentDescription("Edit goal").performClick()
        advance(1_500)
        save("goal_edit")
    }

    /** The main currency on Setup, and picking another. */
    @Test
    fun mainCurrency() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Setup")[0].performClick()
        advance(1_500)
        save("currency_setup")
        compose.onNodeWithText("Main currency").performClick()
        advance(1_500)
        save("currency_picker")
        compose.onNodeWithText("Swiss Franc", useUnmergedTree = true).scrolled().performClick()
        advance(600)
        compose.onNodeWithText("Save").performClick()
        advance(2_500)
        compose.onNodeWithContentDescription("Back").performClick()
        advance(2_000)
        save("currency_dashboard_chf")
    }

    /**
     * Holdings: the overview, an institution and a product opened up with their
     * value over time, the product's snapshots, and editing one.
     */
    @Test
    fun holdings() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Holdings")[0].performClick()
        advance(1_500)
        save("holdings_overview")
        compose.onNodeWithText("Trading 212").performClick()
        advance(1_500)
        save("holdings_institution")
        compose.onNodeWithText("Vanguard FTSE All-World").performClick()
        advance(1_500)
        save("holdings_product")
        // The latest snapshot, edited.
        val latest = com.alayshoo.nuo.finance.DemoLedger.ledger.snapshots.filter { it.productId == 3L }.maxBy { it.date }
        val day = java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK).format(latest.date)
        compose.onNodeWithText(day).performClick()
        advance(1_500)
        save("holdings_edit_snapshot")
        compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasText(latest.value.stripTrailingZeros().toPlainString()))
            .performTextReplacement("15000")
        compose.onNodeWithText("Save").performClick()
        advance(1_500)
        compose.onNodeWithText("€15,000.00").assertExists()
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.55f, durationMillis = 900) }
        advance(2_500)
        save("holdings_snapshots")
        // Below its snapshots, the goals it feeds: with the lower snapshot, it now holds less than they ask.
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.35f, durationMillis = 900) }
        advance(2_500)
        save("holdings_product_goals")
        repeat(2) {
            compose.onNodeWithTag("page").performTouchInput { swipeDown(startY = top + 80f, endY = bottom * 0.9f, durationMillis = 400) }
            advance(2_500)
        }

        // A new snapshot starts on today, empty.
        compose.onNodeWithText("Snapshot").performClick()
        advance(1_500)
        save("holdings_new_snapshot")
        compose.onRoot().performTouchInput { click(Offset(centerX, 60f)) }
        advance(1_000)

        // The product itself.
        compose.onNodeWithContentDescription("Edit product").performClick()
        advance(1_500)
        save("holdings_edit_product")
        // The form scrolls: its delete button sits below the fold.
        // performScrollTo needs the clock running, so a swipe instead.
        compose.onNodeWithTag("holding-form").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 40f, durationMillis = 300) }
        advance(1_500)
        compose.onNodeWithText("Delete product").performClick()
        advance(500)
        compose.onNodeWithTag("holding-form").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 40f, durationMillis = 300) }
        advance(1_500)
        compose.onNodeWithText("Delete Vanguard FTSE All-World and its history? Tap again to delete").performClick()
        advance(2_000)
        // Gone, and its page with it: back on the institution.
        compose.onNodeWithTag("institution-3").assertExists()
        compose.onAllNodesWithText("Vanguard FTSE All-World").assertCountEquals(0)

        // An institution that still holds something can't be deleted.
        compose.onNodeWithContentDescription("Edit institution").performClick()
        advance(1_500)
        save("holdings_edit_institution")
        compose.onRoot().performTouchInput { click(Offset(centerX, 60f)) }
        advance(1_000)

        // A new product in a class made on the way: the product form waits underneath, as it was left.
        compose.onNodeWithText("Product").performClick()
        advance(1_500)
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction())[0].performTextInput("Euro bonds")
        compose.onNodeWithText("New class").performClick()
        advance(1_500)
        // The class form is drawn over the product form, so its name field comes last.
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction()).onLast().performTextInput("Bonds")
        advance(500)
        compose.onAllNodesWithText("Add").onLast().performClick()
        advance(1_500)
        compose.onNode(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasText("Euro bonds")).assertExists()
        save("holdings_new_product")
        compose.onAllNodesWithText("Add").onLast().performClick()
        advance(1_500)
        compose.onNodeWithText("Euro bonds").assertExists()
    }

    /** Whether a node tagged [tag] is in view, clear of the top bar and the typing box, and none of it cut off by the list's edge. */
    private fun inView(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any {
        it.boundsInRoot.top > 250f && it.boundsInRoot.bottom < 1950f && it.boundsInRoot.height >= it.size.height - 1f
    }

    /** Swipes the conversation down (towards its start) until [tag] is on screen. */
    private fun findUp(tag: String) {
        repeat(10) {
            if (inView(tag)) return
            compose.onNodeWithTag("conversation").performTouchInput { swipeDown(startY = top + 250f, endY = top + 750f, durationMillis = 300) }
            advance(1_200)
        }
    }

    /**
     * Nuo's memories and proposals: the memories page and one memory with its
     * history; the lines an answer leaves when it changes a memory, and their
     * details; a proposal at the end of the chat, reviewed beside it, rejected
     * with a note and then approved.
     */
    @Test
    fun agent() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val session = demo()
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)

        // The memories page, from the top of the chat menu.
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onNodeWithText("Memories").performClick()
        advance(2_000)
        save("memories_list")
        compose.onNodeWithText("Groceries budget").performClick()
        advance(2_000)
        save("memories_page")
        compose.onNodeWithTag("memory").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(1_500)
        save("memories_history")
        // Let the computers have it: saved with the rest, and said in the list.
        compose.onNodeWithText("On your computers").performScrollTo().performClick()
        advance(500)
        save("memories_computers")
        compose.onNodeWithText("Save").performScrollTo().performClick()
        advance(1_500)
        org.junit.Assert.assertEquals(2, (session.chats.memories as com.alayshoo.nuo.server.MemoriesState.Loaded).live.count { it.computers })
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        save("memories_list_computers")
        compose.onNodeWithContentDescription("New memory").performClick()
        advance(1_500)
        // Set, not typed: with the clock held, typing goes to whichever field had focus first.
        compose.onNodeWithTag("memory-summary").performTextReplacement("Saving for a flat")
        advance(300)
        compose.onNodeWithTag("memory-text").performTextReplacement("Saving €400 a month towards a deposit on a flat in Lisbon, aiming for 2028.")
        advance(800)
        save("memories_new")
        compose.onNodeWithText("Add memory").performClick()
        advance(2_000)
        compose.onNodeWithText("Saving for a flat").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)

        // A memory Nuo changed, in the answer that changed it, and the change in detail.
        openConversation()
        findUp("memory-change")
        save("chat_memory_updated")
        // Switched on for the computers above, so its card says so.
        compose.onAllNodesWithTag("on-computers", useUnmergedTree = true).onFirst().assertExists()
        compose.onAllNodesWithTag("memory-change").fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top > 250f }.let { compose.onAllNodesWithTag("memory-change")[it].performClick() }
        advance(2_000)
        save("memory_change_updated")
        compose.onNodeWithText("Close").performClick()
        advance(1_500)

        // A conversation that proposed changes: the one waiting is at the end.
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Revolut spending")[0].performClick()
        advance(3_000)
        save("proposal_card")
        findUp("proposal-chip")
        save("proposal_chips")
        compose.onAllNodesWithTag("memory-change").fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top > 250f }.let { compose.onAllNodesWithTag("memory-change")[it].performClick() }
        advance(2_000)
        save("memory_change_created")
        compose.onNodeWithText("Edit memory").performClick()
        advance(1_500)
        save("memory_change_edit")
        compose.onNodeWithText("Cancel").performClick()
        advance(800)
        compose.onNodeWithText("Close").performClick()
        advance(1_500)

        // Reviewing it: the chat slides left and the review comes in beside it.
        // From further up, the arrow goes back down to it.
        compose.onNodeWithTag("jump-to-latest").performClick()
        advance(1_500)
        compose.onAllNodesWithTag("jump-to-latest").assertCountEquals(0)
        compose.onNodeWithTag("proposal-card").performClick()
        advance(2_000)
        save("proposal_review")
        dark = true
        advance(1_500)
        save("proposal_review_dark")
        dark = false
        advance(1_500)
        compose.onNodeWithTag("proposal-review").performTouchInput { swipeUp(startY = bottom * 0.75f, endY = top + 150f, durationMillis = 400) }
        advance(1_500)
        save("proposal_review_changes")
        compose.onNodeWithTag("proposal-review").performTouchInput { swipeUp(startY = bottom * 0.75f, endY = top + 150f, durationMillis = 400) }
        advance(1_500)
        save("proposal_review_end")
        compose.onNodeWithText("Reject").performClick()
        advance(1_000)
        compose.onNodeWithTag("reject-note").performTextReplacement("The Uber was a work trip, leave it out.")
        advance(800)
        save("proposal_reject")
        compose.onNodeWithText("Cancel").performClick()
        advance(800)
        compose.onNodeWithText("Approve").performClick()
        advance(2_000)
        save("proposal_approved")
        compose.onNodeWithText("Applied").assertExists()
        compose.onNodeWithContentDescription("Back to the chat").performClick()
        advance(2_000)
        save("proposal_chat_after")
        compose.onAllNodesWithTag("proposal-card").assertCountEquals(0)
    }

    /**
     * The user's skills: the menu's two pills, the skills page and one skill
     * with its history, a deleted one, a new one; the lines an answer leaves
     * when it writes or changes a skill, and their details.
     */
    @Test
    fun skills() {
        looperTime = true
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        val session = demo()
        compose.setContent { NuoTheme(dark = dark) { NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)

        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        save("skills_menu")
        compose.onNodeWithText("Skills").performClick()
        advance(2_000)
        save("skills_list")
        dark = true
        advance(1_500)
        save("skills_list_dark")
        dark = false
        advance(1_500)
        compose.onNodeWithText("Revolut import").performClick()
        advance(2_000)
        save("skill_page")
        compose.onNodeWithTag("skill").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(1_500)
        save("skill_history")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithText("Weekly digest").performClick()
        advance(2_000)
        save("skill_deleted")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("New skill").performClick()
        advance(1_500)
        compose.onNodeWithTag("skill-name").performTextReplacement("Fuel log")
        advance(300)
        compose.onNodeWithTag("skill-description").performTextReplacement("Logging a fuel receipt for the car")
        advance(300)
        compose.onNodeWithTag("skill-instructions").performTextReplacement("Read the litres, price per litre and total from the receipt. Add it as a transport expense on the Millennium card, with the litres in the note.")
        advance(800)
        save("skill_new")
        compose.onNodeWithText("Add skill").performClick()
        advance(2_000)
        compose.onNodeWithText("Fuel log").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)

        // A skill Nuo wrote, in the answer that wrote it, and its details.
        openConversation()
        findUp("skill-change")
        save("chat_skill_created")
        compose.onAllNodesWithTag("skill-change").fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top > 250f }.let { compose.onAllNodesWithTag("skill-change")[it].performClick() }
        advance(2_000)
        save("skill_change_created")
        compose.onNodeWithText("Edit skill").performClick()
        advance(1_500)
        save("skill_change_edit")
        compose.onNodeWithTag("sheet").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(1_500)
        compose.onNodeWithText("Cancel").performClick()
        advance(800)
        compose.onNodeWithText("Close").performClick()
        advance(1_500)

        // One it changed after a correction.
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Revolut spending")[0].performClick()
        advance(3_000)
        findUp("skill-change")
        save("chat_skill_updated")
        compose.onAllNodesWithTag("skill-change").fetchSemanticsNodes().indexOfFirst { it.boundsInRoot.top > 250f }.let { compose.onAllNodesWithTag("skill-change")[it].performClick() }
        advance(2_000)
        save("skill_change_updated")
        dark = true
        advance(1_500)
        save("skill_change_dark")
    }

    /**
     * Long conversations: when they are summarized, and with which model, in
     * Settings; the line where the summary takes over, and the summary; a
     * reply that starts one, a message that waits for it, and the line moved.
     */
    @Test
    fun summaries() {
        looperTime = true
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(false)
        val session = demo()
        session.saveSettings(mapOf("chat_model" to "anthropic/claude-sonnet-5.5"))
        var route by mutableStateOf<SettingsRoute?>(SettingsRoute.Root)
        compose.setContent {
            NuoTheme(dark = dark) {
                val r = route
                if (r != null) androidx.compose.runtime.key(r) { SettingsScreen(session, onBack = {}, initial = r) }
                else NuoShell(session, initial = Destination.Nuo, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets)
            }
        }
        advance(2_000)
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(2_000)
        compose.onNodeWithText("60K tokens, the default").assertExists()
        save("compaction_settings")
        dark = true
        advance(1_500)
        save("compaction_settings_dark")
        dark = false
        route = SettingsRoute.Compaction
        advance(2_000)
        save("compaction_threshold")
        compose.onNodeWithText("100K tokens").performClick()
        advance(2_000)
        route = SettingsRoute.Root
        advance(2_000)
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(2_000)
        compose.onNodeWithText("100K tokens").assertExists()
        save("compaction_saved")
        route = SettingsRoute.CompactionModel
        advance(2_000)
        save("compaction_model")

        // A conversation whose start was summarized: the line, and the summary behind it.
        route = null
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Holiday savings plan")[0].performClick()
        advance(3_000)
        findUp("summary")
        save("chat_summary")
        compose.onNodeWithTag("summary").performClick()
        advance(2_000)
        save("summary_sheet")
        compose.onNodeWithTag("sheet").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(1_500)
        save("summary_sheet_end")
        dark = true
        advance(1_500)
        save("summary_sheet_dark")
        dark = false
        compose.onRoot().performTouchInput { click(Offset(centerX, 60f)) }
        advance(1_500)

        // An answer that takes the conversation over the line: its start is summarized after it.
        demoChats.compactNext = true
        demoChats.summaryHold = kotlinx.coroutines.CompletableDeferred()
        compose.onNodeWithTag("composer").performTextReplacement("And if the bonus is smaller this year, say €1,000?")
        advance(300)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(4_000)
        // The answer lands where the reader left it: down to the end, under it.
        compose.onNodeWithTag("conversation").performTouchInput { swipeUp(startY = bottom * 0.8f, endY = top + 300f, durationMillis = 300) }
        advance(1_500)
        compose.onNodeWithTag("summarizing").assertExists()
        save("chat_summarizing")
        // A message sent meanwhile waits for the summary.
        compose.onNodeWithTag("composer").performTextReplacement("Then let's keep €490 a month all year.")
        advance(300)
        compose.onNodeWithContentDescription("Send").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Waiting for the summary of earlier messages").assertCountEquals(1)
        save("chat_waiting_summary")
        demoChats.summaryHold?.complete(Unit)
        advance(4_000)
        advance(5_000)
        compose.onAllNodesWithTag("summarizing").assertCountEquals(0)
        findUp("summary")
        save("chat_summary_moved")
    }

    /** Categories on the Setup page: each one opens its form, and a sub-category is added, then deleted. */
    @Test
    fun categories() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        compose.onNodeWithContentDescription("Menu").performClick()
        advance(1_500)
        compose.onAllNodesWithText("Setup")[0].performClick()
        advance(1_500)
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(2_500)
        save("setup_categories")
        val outside = { compose.onRoot().performTouchInput { click(Offset(centerX, 60f)) }; advance(1_000) }

        compose.onNodeWithText("Food").performClick()
        advance(1_500)
        save("setup_edit_category")
        outside()
        compose.onNodeWithText("Groceries").performClick()
        advance(1_500)
        save("setup_edit_subcategory")
        outside()

        // A new one under Food, the second category.
        compose.onAllNodesWithText("Sub-category")[1].performClick()
        advance(1_500)
        compose.onAllNodes(androidx.compose.ui.test.hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("holding-form")))[0]
            .performTextReplacement("Bakery")
        advance(500)
        save("setup_new_subcategory")
        compose.onAllNodesWithText("Add").onLast().performClick()
        advance(1_500)
        // Saved, the list is in alphabetical order, as the server keeps it: Food comes first, above the fold.
        compose.onNodeWithTag("page").performTouchInput { swipeDown(startY = top + 80f, endY = bottom * 0.9f, durationMillis = 400) }
        advance(2_500)
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = bottom * 0.45f, durationMillis = 400) }
        advance(2_500)
        save("setup_subcategory_added")
        compose.onNodeWithText("Bakery").performClick()
        advance(1_500)
        compose.onNodeWithText("Delete sub-category").performClick()
        advance(500)
        compose.onNodeWithText("Delete Bakery? Tap again to delete").performClick()
        advance(2_000)
        compose.onAllNodesWithText("Bakery").assertCountEquals(0)
    }

    /** The Finance menu and each page behind it, in both themes. */
    @Test
    fun pages() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_000)
            compose.onNodeWithContentDescription("Menu").performClick()
            advance(1_500)
            save("pages_${theme}_menu")
            for (page in listOf("Holdings", "Transactions", "Goals", "Records", "Setup")) {
                compose.onAllNodesWithText(page)[0].performClick()
                advance(1_500)
                if (page == "Records") {
                    compose.onNodeWithText("Added 38 transactions from Millennium's November statement").performClick()
                    advance(1_000)
                }
                save("pages_${theme}_${page.lowercase()}")
                compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
                advance(2_500)
                save("pages_${theme}_${page.lowercase()}_2")
                compose.onNodeWithContentDescription("Back").performClick()
                advance(1_000)
                compose.onNodeWithContentDescription("Menu").performClick()
                advance(1_500)
            }
            compose.onAllNodesWithText("Holdings")[0].performClick()
            advance(1_500)
            compose.onNodeWithContentDescription("Back").performClick()
            advance(1_500)
        }
    }

    /** Every default widget opened up, and its page scrolled, in light; a few in dark. */
    @Test
    fun details() {
        var dark by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = dark) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)
        val ids = listOf("alloc", "rate", "spent", "flows", "cats", "largest", "cash", "etfs", "classes", "house")
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            for (id in if (dark) listOf("house", "cash", "flows", "alloc") else ids) {
                // Swipe until the widget sits well inside the page: the test clock only moves when told.
                repeat(8) {
                    val page = compose.onNodeWithTag("finance").fetchSemanticsNode().boundsInRoot
                    val card = compose.onNodeWithTag("widget-$id").fetchSemanticsNode().boundsInRoot
                    val by = (card.center.y - page.center.y).coerceIn(-page.height * 0.6f, page.height * 0.6f)
                    if (kotlin.math.abs(by) < page.height * 0.2f) return@repeat
                    compose.onNodeWithTag("finance").performTouchInput {
                        val x = width * 0.02f
                        swipe(Offset(x, centerY + by / 2), Offset(x, centerY - by / 2), durationMillis = 600)
                    }
                    advance(1_500)
                }
                compose.onNodeWithTag("widget-$id").performClick()
                advance(1_500)
                save("detail_${theme}_$id")
                compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
                advance(2_500)
                save("detail_${theme}_${id}_2")
                compose.onNodeWithContentDescription("Back").performClick()
                // Let the card finish shrinking back before scrolling to the next one.
                advance(3_000)
            }
        }
    }

    /**
     * The net worth card at its new resolution, opened like a widget and read
     * by finger; one-cell goals that are all vial; and a savings rate capped
     * at −100% because a month brought in almost nothing.
     */
    @Test
    fun netWorthGoalsRate() {
        var dark by mutableStateOf(false)
        var ledger by mutableStateOf(com.alayshoo.nuo.finance.DemoLedger.ledger)
        compose.mainClock.autoAdvance = false
        val widgets = listOf(
            com.alayshoo.nuo.ui.finance.Widget("rate", com.alayshoo.nuo.ui.finance.WidgetKind.Stat(com.alayshoo.nuo.finance.Metric.SavingsRate), 2, 2),
            com.alayshoo.nuo.ui.finance.Widget("jacket", com.alayshoo.nuo.ui.finance.WidgetKind.Goal(4), 1, 1),
            com.alayshoo.nuo.ui.finance.Widget("retire", com.alayshoo.nuo.ui.finance.WidgetKind.Goal(2), 1, 1),
            com.alayshoo.nuo.ui.finance.Widget("trip", com.alayshoo.nuo.ui.finance.WidgetKind.Goal(3), 1, 1),
            com.alayshoo.nuo.ui.finance.Widget("house", com.alayshoo.nuo.ui.finance.WidgetKind.Goal(1), 1, 1),
            com.alayshoo.nuo.ui.finance.Widget("rate-line", com.alayshoo.nuo.ui.finance.WidgetKind.Line(listOf(com.alayshoo.nuo.finance.Metric.SavingsRate)), 4, 2),
            com.alayshoo.nuo.ui.finance.Widget("rate-month", com.alayshoo.nuo.ui.finance.WidgetKind.Stat(com.alayshoo.nuo.finance.Metric.SavingsRate, lastMonth = true), 2, 1),
        )
        compose.setContent {
            NuoTheme(dark = dark) {
                androidx.compose.runtime.key(ledger) { NuoShell(androidx.compose.runtime.remember { com.alayshoo.nuo.server.Session.demo(ledger) }, initial = Destination.Finance, defaultWidgets = widgets) }
            }
        }
        for (theme in listOf("light", "dark")) {
            dark = theme == "dark"
            advance(2_500)
            save("networth_${theme}_home")
            compose.onNodeWithTag("net-worth").performClick()
            advance(1_740)
            save("networth_${theme}_detail")
            compose.onNodeWithTag("chart").performTouchInput { down(Offset(width * 0.55f, centerY)) }
            advance(1_000)
            save("networth_${theme}_hold")
            compose.onNodeWithTag("chart").performTouchInput { moveTo(Offset(width * 0.15f, centerY)) }
            advance(500)
            save("networth_${theme}_slid")
            compose.onNodeWithTag("chart").performTouchInput { up() }
            advance(500)
            // Changing the range must leave the chart readable, and so must coming back.
            for (range in listOf("3M", "1Y")) {
                compose.onAllNodesWithText(range).onLast().performClick()
                advance(1_500)
                compose.onNodeWithTag("chart").performTouchInput { down(Offset(width * 0.4f, centerY)) }
                advance(1_000)
                save("networth_${theme}_${range.lowercase()}_hold")
                compose.onNodeWithTag("chart").performTouchInput { up() }
                advance(500)
            }
            compose.onNodeWithContentDescription("Back").performClick()
            advance(3_000)
        }
        dark = false
        // November brings in €40 and October €60, against the usual spending.
        val base = com.alayshoo.nuo.finance.DemoLedger.ledger
        ledger = base.copy(transactions = base.transactions.map { t ->
            val m = t.date.withDayOfMonth(1)
            if (t.kind != com.alayshoo.nuo.finance.TxKind.Income) t
            else when (m) {
                java.time.LocalDate.of(2026, 11, 1) -> t.copy(amount = java.math.BigDecimal("20"))
                java.time.LocalDate.of(2026, 10, 1) -> t.copy(amount = java.math.BigDecimal("30"))
                else -> t
            }
        })
        advance(2_500)
        compose.onNodeWithTag("finance").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 600) }
        advance(2_500)
        save("rate_capped_home")
        compose.onNodeWithTag("widget-rate-month").performClick()
        advance(1_500)
        save("rate_capped_detail")
        compose.onNodeWithTag("page").performTouchInput { swipeUp(startY = bottom * 0.9f, endY = top + 80f, durationMillis = 400) }
        advance(2_500)
        save("rate_capped_detail_2")
    }

    /** Reading values off the charts, hiding a layer, and setting a figure to last month. */
    @Test
    fun detailTouch() {
        compose.mainClock.autoAdvance = false
        compose.setContent { NuoTheme(dark = false) { NuoShell(androidx.compose.runtime.remember { demo() }, initial = Destination.Finance, defaultWidgets = com.alayshoo.nuo.ui.finance.DemoWidgets) } }
        advance(2_000)

        // Income and spending: a finger on a bar, then slid along.
        compose.onNodeWithTag("widget-flows").performClick()
        advance(1_500)
        compose.onNodeWithTag("chart").performTouchInput { down(Offset(width * 0.62f, centerY)) }
        advance(3_000)
        save("touch_bars_hold")
        compose.onNodeWithTag("chart").performTouchInput { moveTo(Offset(width * 0.2f, centerY)) }
        advance(500)
        save("touch_bars_slid")
        compose.onNodeWithTag("chart").performTouchInput { up() }
        advance(1_000)
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)

        // Spending by category: hide Home, which dwarfs the rest, then read a month.
        compose.onNodeWithTag("finance").performTouchInput { swipe(Offset(4f, centerY + 300f), Offset(4f, centerY - 300f), 600) }
        advance(1_500)
        compose.onNodeWithTag("widget-cats").performClick()
        advance(1_500)
        save("touch_stacked")
        compose.onAllNodesWithText("Home")[1].performClick()
        advance(3_000)
        save("touch_stacked_hidden")
        // A month reads while the finger stays down, and lets go when it lifts.
        compose.onNodeWithTag("chart").performTouchInput { down(Offset(width * 0.5f, bottom - 10f)) }
        advance(3_000)
        save("touch_stacked_picked")
        compose.onNodeWithTag("chart").performTouchInput { up() }
        advance(3_000)
        // Holding a name shows it alone.
        compose.onAllNodesWithText("Leisure")[1].performTouchInput { longClick() }
        advance(3_000)
        save("touch_stacked_solo")
        compose.onNodeWithContentDescription("Show all").performClick()
        advance(3_000)
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)

        // Spending: set to last month, then back on the dashboard.
        compose.onNodeWithTag("finance").performTouchInput { swipe(Offset(4f, top + 200f), Offset(4f, bottom - 50f), 600) }
        advance(1_500)
        compose.onNodeWithTag("widget-spent").performClick()
        advance(1_500)
        compose.onNodeWithContentDescription("Edit widget").performClick()
        advance(3_000)
        save("touch_pin_edit")
        compose.onNodeWithText("Last month").performClick()
        advance(3_000)
        save("touch_pin")
        compose.onNodeWithContentDescription("Back").performClick()
        advance(1_500)
        save("touch_pin_home")
    }
}
