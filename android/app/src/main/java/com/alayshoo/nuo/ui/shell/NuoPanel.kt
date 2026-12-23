package com.alayshoo.nuo.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.ui.chat.ChecksSection
import com.alayshoo.nuo.ui.chat.TaskDetail
import com.alayshoo.nuo.ui.chat.TasksSection
import com.alayshoo.nuo.ui.chat.ThreadsSection

/** Square on the right, where the panel meets the screen's edge: the menu's mirror. */
private val PanelShape = RoundedCornerShape(topStart = 36.dp, bottomStart = 32.dp)

/**
 * Nuo's own side, on the right: what it keeps going between chats. Its
 * tasks, the threads working on them, and the checks it set itself. A task
 * opens in place; a thread opens in the chat.
 */
@Composable
fun NuoPanel(
    chats: Chats,
    modifier: Modifier = Modifier,
    onOpenThread: (Long) -> Unit = {},
    /** The task shown, if one is open; kept by the caller so a thread's header can open it. */
    taskShown: Long? = null,
    onTaskShown: (Long?) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val shown = taskShown?.let { id -> chats.tasks?.firstOrNull { it.id == id } }
    Column(modifier.clip(PanelShape).background(colors.surface).testTag("nuo-panel")) {
        // Each view keeps its own scroll: back from a task lands where the list was.
        val list = rememberScrollState()
        if (shown != null) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                Spacer(Modifier.height(12.dp))
                TaskDetail(chats, shown, onBack = { onTaskShown(null) }, onOpenThread = onOpenThread)
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(list).padding(horizontal = 12.dp)) {
                Spacer(Modifier.height(12.dp))
                if (chats.tasksSupported != false) {
                    TasksSection(chats, onOpen = { onTaskShown(it.id) })
                    Spacer(Modifier.height(8.dp))
                    ThreadsSection(chats, onOpenThread = onOpenThread)
                    Spacer(Modifier.height(8.dp))
                }
                ChecksSection(chats)
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
