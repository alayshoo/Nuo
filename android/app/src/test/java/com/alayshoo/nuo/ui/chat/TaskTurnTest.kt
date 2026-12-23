package com.alayshoo.nuo.ui.chat

import com.alayshoo.nuo.server.Exchange
import com.alayshoo.nuo.server.Stop
import com.alayshoo.nuo.server.ToolUse
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskTurnTest {
    private fun ex(turn: Long, wake: String?, text: String?) =
        Exchange(turn, "", emptyList(), emptyList(), "Done.", Stop.Done, emptyList(), 0.0, null, startedAt = 9, wake = wake, wakeText = text)

    @Test
    fun aTurnNuoStartedSaysWhatStartedItInPlaceOfAMessage() {
        val shown = turns(listOf(ex(1, "report", "Quotes are in"), ex(2, "thread", "Get three quotes")), null)
        assertEquals(Turn.Wake("ut1", report = true, text = "Quotes are in", at = 9), shown[0])
        assertEquals(Turn.Wake("ut2", report = false, text = "Get three quotes", at = 9), shown[2])
    }

    @Test
    fun anAnswerSaysWhatItDidToTasksAndThreads() {
        fun use(tool: String, result: String = "{}", ok: Boolean = true, args: Map<String, Any> = emptyMap()) = ToolUse(
            tool,
            buildJsonObject { args.forEach { (k, v) -> put(k, if (v is Number) JsonPrimitive(v) else JsonPrimitive(v.toString())) } },
            result, ok, null, 1,
        )
        val changes = taskChanges(
            listOf(
                use("add_task", "{\"added\":{\"task_id\":3,\"title\":\"Car insurance\"}}", args = mapOf("title" to "car insurance")),
                use("update_task", "{\"updated\":{\"task_id\":3,\"title\":\"Car insurance\"}}", args = mapOf("task_id" to 3, "status" to "done")),
                use("update_task", "{\"updated\":{\"task_id\":3,\"title\":\"Car insurance\"}}", args = mapOf("task_id" to 3, "next_step" to "Call")),
                use("delegate_task", args = mapOf("task_id" to 3, "instructions" to "Get quotes")),
                use("end_thread", ok = false, args = mapOf("task_id" to 3)),
                use("list_tasks"),
            ),
        )
        assertEquals(
            listOf(
                TaskChange(TaskChange.Kind.Added, 3, "Car insurance"),
                TaskChange(TaskChange.Kind.Done, 3, "Car insurance"),
                TaskChange(TaskChange.Kind.Updated, 3, "Car insurance"),
                TaskChange(TaskChange.Kind.Handed, 3, null),
            ),
            changes,
        )
    }
}
