package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Attachment
import com.alayshoo.nuo.server.ChatFile
import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Live
import com.alayshoo.nuo.server.LiveRound
import com.alayshoo.nuo.server.LiveTool
import com.alayshoo.nuo.server.Pending
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadStepTest {
    private val receipt = buildJsonObject { put("name", JsonPrimitive("receipt.jpg")) }

    @Test
    fun aReadFileShowsWhichFileAndWhatWasInIt() {
        val result = """{"name":"receipt.jpg","how":"vision","text":"Total 27.15 EUR","total_chars":15}"""
        val e = Exchange(
            1, "", emptyList(), listOf(ToolUse("read_file", receipt, result, true, null, 10)), "a", Stop.Done, emptyList(), 0.0, null,
            uploads = listOf(ChatFile(3, "receipt.jpg", "image/jpeg", 4, uploaded = true)),
        )
        val shown = turns(listOf(e), null)
        val user = shown[0] as Turn.User
        assertEquals(listOf("receipt.jpg"), user.files.map { it.name })
        val step = (shown[1] as Turn.Nuo).steps.single()
        assertEquals(Step.Kind.Read, step.kind)
        assertEquals("Read receipt.jpg", step.heading)
        assertEquals("Total 27.15 EUR", step.detail)
        val failed = turns(listOf(e.copy(steps = listOf(com.alayshoo.nuo.server.ExchangeStep.Tool(ToolUse("read_file", receipt, null, false, "too large", 1))))), null)
        assertEquals("Failed: too large", (failed[1] as Turn.Nuo).steps.single().detail)
    }

    @Test
    fun aFileBeingReadIsWhatNuoIsDoingAndTheSentFilesShowAtOnce() {
        val live = Live(1, rounds = listOf(LiveRound(1, tools = listOf(LiveTool("c1", "read_file", receipt)))))
        val sent = Attachment("receipt.jpg", "image/jpeg", byteArrayOf(1, 2))
        val shown = turns(emptyList(), Pending(1, null, "", listOf(sent)), live)
        val user = shown[0] as Turn.User
        // From the bytes on the phone, before the server has numbered them.
        assertArrayEquals(byteArrayOf(1, 2), user.files.single().data)
        assertTrue(user.files.single().id < 0)
        val working = shown.last() as Turn.Nuo
        assertEquals("Reading receipt.jpg", working.activity)
        assertEquals("Reading receipt.jpg", working.steps.single().heading)
    }

    @Test
    fun aFileSaysWhatKindItIsAndHowBig() {
        assertEquals("PDF · 248 KB", fileLine("a.pdf", "application/pdf", 248_000))
        assertEquals("CSV · 12 KB", fileLine("x.csv", "text/plain", 12_000))
        assertEquals("Image · 1.2 MB", fileLine("p.jpg", "image/jpeg", 1_200_000))
        assertEquals("xlsx · 900 bytes", fileLine("b.xlsx", "application/octet-stream", 900))
    }
}
