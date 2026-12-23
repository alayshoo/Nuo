package com.alayshoo.nuo.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Chats
import com.alayshoo.nuo.ui.chat.ChecksSection
import com.alayshoo.nuo.ui.components.NuoIconButton
import com.alayshoo.nuo.ui.theme.Poppins

/** Square on the right, where the panel meets the screen's edge: the menu's mirror. */
private val PanelShape = RoundedCornerShape(topStart = 36.dp, bottomStart = 32.dp)

/**
 * Nuo's own side, on the right: what it keeps going between chats. Checks
 * first; its to-do list and helpers will join them here.
 */
@Composable
fun NuoPanel(chats: Chats, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.clip(PanelShape).background(colors.surface).testTag("nuo-panel")) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_tab_nuo), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Text(
                "Nuo",
                style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
                color = colors.onSurface, modifier = Modifier.weight(1f),
            )
            NuoIconButton(icon = R.drawable.ic_close, contentDescription = "Close", onClick = onClose)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            Spacer(Modifier.height(4.dp))
            ChecksSection(chats)
            Spacer(Modifier.height(16.dp))
        }
    }
}
