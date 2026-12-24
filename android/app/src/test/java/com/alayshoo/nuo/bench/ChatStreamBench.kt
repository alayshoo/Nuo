package com.alayshoo.nuo.bench

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatBackend
import com.alayshoo.nuo.server.ChatReply
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.server.Conversation
import com.alayshoo.nuo.server.DemoChats
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import com.alayshoo.nuo.server.TurnEvent
import com.alayshoo.nuo.ui.chat.ChatScreen
import com.alayshoo.nuo.ui.theme.NuoTheme
import java.lang.management.ManagementFactory
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What one streamed word costs on the main thread: composing and laying out
 * the chat, not drawing it. Skipped unless NUO_BENCH is set, since it only
 * prints numbers: NUO_BENCH=1 ./gradlew :app:testDebugUnitTest --rerun --tests '*ChatStreamBench' -i
 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h914dp-420dpi")
class ChatStreamBench {
    @get:Rule
    val compose = createComposeRule()

    private val chart = Json.parseToJsonElement(
        """{"kind":"bars","title":"By month","unit":"EUR","labels":["Jan","Feb","Mar","Apr"],"series":[{"name":"Food","values":[1,2,3,4]}]}""",
    )
    private val query = Json.parseToJsonElement("""{"query":"synthetic question"}""")
    private val found = """{"answer":"${"A short answer. ".repeat(40)}","sources":[{"title":"One","url":"https://example.com/1"},{"title":"Two","url":"https://example.com/2"}]}"""

    /** A paragraph, a heading, a list and a table: about 700 characters. */
    private fun section(n: Int) = """
        |## Part $n
        |
        |Spending on **groceries** went up by *12%* in the last month, mostly in the `weekly shop`, see [the page](https://example.com/$n) for how it was counted.
        |
        |- Rent and bills: **950**, as in every other month of the year
        |- Eating out: 210, a little less than the month before
        |- Transport: 64, with one train ticket to the north
        |
        || Month | Income | Spending |
        ||---|---:|---:|
        || October | 2,100 | 1,480 |
        || November | 2,100 | 1,655 |
        |
        |So the savings rate stays about where it was, at a quarter of what comes in, and nothing here needs doing this week.
        |
        |
    """.trimMargin()

    private fun exchange(i: Int) = Exchange(
        1_000L + i, "Question $i about the last month?", emptyList(),
        listOf(ToolUse("web_search", query, found, true, null, 900), ToolUse(if (i % 5 == 0) "show_chart" else "add_task", chart, """{"chart":1}""", true, null, 5)),
        section(i), Stop.Done, emptyList(), 0.01, "maker/model",
    )

    private lateinit var tell: (TurnEvent) -> Unit
    private val never = CompletableDeferred<ChatReply>()
    private val backend = object : ChatBackend by DemoChats() {
        override suspend fun conversation(id: Long) = Conversation(id, "Synthetic", (1..Turns).map(::exchange))
        override suspend fun chatStream(conversationId: Long?, message: String, attachments: List<Attachment>, dictated: Boolean, onEvent: (TurnEvent) -> Unit): ChatReply {
            tell = onEvent
            return never.await()
        }
    }
    private lateinit var chats: Chats

    private val composed = HashMap<String, Int>()
    private var all = 0
    private val tracer = object : CompositionTracer {
        override fun isTraceInProgress() = true
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
            all++
            if (info.startsWith("com.alayshoo")) composed.merge(info.substringBefore(" ("), 1, Int::plus)
        }
        override fun traceEventEnd() {}
    }

    @Before
    fun onlyWhenAsked() = assumeTrue(System.getenv("NUO_BENCH") != null)

    @After
    fun untrace() = Composer.setTracer(object : CompositionTracer {
        override fun isTraceInProgress() = false
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {}
        override fun traceEventEnd() {}
    })

    private fun frame() {
        shadowOf(Looper.getMainLooper()).idle()
        compose.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun oneWord() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val chats = androidx.compose.runtime.remember { Chats(backend, scope).also { this.chats = it } }
            androidx.compose.runtime.LaunchedEffect(Unit) { chats.open(2) }
            NuoTheme(dark = false) { Box(Modifier.fillMaxSize()) { ChatScreen(chats, ballSeed = 7L) } }
        }
        fun settle(ms: Long) = repeat((ms / 16).toInt()) { frame() }
        settle(1_500)
        check(chats.send("And what about this month?"))
        settle(1_500)
        tell(TurnEvent.Round(1))
        // Already long, then written on word by word.
        tell(TurnEvent.Text(1, (1..12).joinToString("") { section(it) }))
        settle(1_500)
        val words = generateSequence(13) { it + 1 }.flatMap { section(it).split(Regex("(?<= )")) }.iterator()

        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val me = Thread.currentThread().id
        val withWord = ArrayList<Double>(); val without = ArrayList<Double>(); val bytes = ArrayList<Double>()
        repeat(Warmup + Batches) { b ->
            var t = 0L; var idle = 0L; var a = 0L
            repeat(Words) {
                val t0 = System.nanoTime(); val a0 = mx.getThreadAllocatedBytes(me)
                tell(TurnEvent.Text(1, words.next())); frame()
                t += System.nanoTime() - t0; a += mx.getThreadAllocatedBytes(me) - a0
                val t1 = System.nanoTime()
                frame()
                idle += System.nanoTime() - t1
            }
            if (b >= Warmup) { withWord += t / 1e6 / Words; without += idle / 1e6 / Words; bytes += a / 1024.0 / Words }
        }
        Composer.setTracer(tracer)
        repeat(Words) { tell(TurnEvent.Text(1, words.next())); frame() }
        val perWord = all; val app = composed.toMap()
        repeat(Words) { frame() }
        fun List<Double>.said() = sorted().let { "median %.2f (%.2f to %.2f)".format(it[it.size / 2], it.first(), it.last()) }
        println("BENCH chat: $Turns stored turns, answer of ${chats.live!!.rounds.last().text.length} chars, $Batches batches of $Words words")
        println("BENCH frame with a word, ms: ${withWord.said()}")
        println("BENCH frame without one, ms: ${without.said()}")
        println("BENCH allocated per word, KB: ${bytes.said()}")
        println("BENCH composables run per word: %.1f, of the app's own %.1f".format(perWord.toDouble() / Words, app.values.sum().toDouble() / Words))
        println("BENCH composables run per frame without a word: %.1f".format((all - perWord).toDouble() / Words))
        app.entries.sortedByDescending { it.value }.take(8).forEach { println("BENCH   %.2f %s".format(it.value.toDouble() / Words, it.key)) }
    }

    private companion object {
        const val Turns = 200
        const val Words = 50
        const val Warmup = 8
        const val Batches = 9
    }
}
