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

/** Square on the right, where the panel meets the screen's edge: the menu's mirror. */
private val PanelShape = RoundedCornerShape(topStart = 36.dp, bottomStart = 32.dp)

/**
 * Nuo's own side, on the right: what it keeps going between chats. Checks
 * first; its to-do list and helpers will join them here.
 */
@Composable
fun NuoPanel(chats: Chats, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.clip(PanelShape).background(colors.surface).testTag("nuo-panel")) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            Spacer(Modifier.height(12.dp))
            ChecksSection(chats)
            Spacer(Modifier.height(16.dp))
        }
    }
}
