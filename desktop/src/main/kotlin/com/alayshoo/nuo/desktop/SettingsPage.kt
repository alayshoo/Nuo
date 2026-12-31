package com.alayshoo.nuo.desktop

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.server.encryption
import com.alayshoo.nuo.ui.chat.ConfirmPill
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.Section

@Composable
internal fun SettingsPage(session: DeskSession, waiting: Int) {
    val colors = MaterialTheme.colorScheme
    val s = session.settings
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).testTag("settings"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = PageTitle, color = colors.onSurface)
        Section("Locking")
        Card {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Words("Lock when I'm away", "After this many minutes without a key or the mouse. It also locks with Windows, and when the computer sleeps.")
                Row(Modifier.clip(CircleShape).background(colors.surfaceContainer).padding(3.dp)) {
                    listOf(5, 15, 60, 0).forEach { m ->
                        val on by animateFloatAsState(if (m == s.lockAfter) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "chosen")
                        Text(
                            if (m == 0) "Never" else "$m", style = MaterialTheme.typography.labelLarge,
                            color = lerp(colors.onSurfaceVariant, colors.onSurface, on),
                            modifier = Modifier.clip(CircleShape).background(colors.secondaryContainer.copy(alpha = on))
                                .selectable(m == s.lockAfter, role = Role.RadioButton) { session.change(s.copy(lockAfter = m)) }.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Fact("Protected by", session.protection)
        }
        Section("Screen")
        Card {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Switch) { session.change(s.copy(hideFromCapture = !s.hideFromCapture)) }.padding(horizontal = 18.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Words("Hide from screenshots", "Nuo is left out of screenshots, recordings and screens you share.")
                Switch(
                    s.hideFromCapture, null,
                    colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary, uncheckedTrackColor = colors.surfaceContainer, uncheckedBorderColor = colors.onSurfaceVariant.copy(alpha = 0.5f)),
                )
            }
        }
        if (session.shared.paths.isNotEmpty()) {
            Section("Shared docs")
            Card {
                val n = session.shared.paths.size
                Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Words(if (n == 1) "1 doc is a file here too" else "$n docs are files here too", "In ${session.shared.root}. Any app on this computer can read them, even while Nuo is locked.")
                    Pill("Open folder") { DeskFiles().show(session.shared.root) }
                }
            }
        }
        Section("This computer")
        Card {
            Fact("Name", session.name)
            Fact("Server", session.address.substringAfter("://"))
            Fact("Encryption", encryption(session.address, session.serverKey))
            WindowsInstaller.build?.let { Fact("Nuo", "build $it") }
        }
        ConfirmPill(
            "Unpair this computer",
            "This deletes what's kept here" + when (waiting) { 0 -> "."; 1 -> ", with 1 change your server doesn't have yet."; else -> ", with $waiting changes your server doesn't have yet." } + (if (session.shared.paths.isEmpty()) "" else " The files of shared docs stay."),
            enabled = !session.busy, onConfirm = session::unpair,
        )
        Text("Then remove it on your phone too, in settings, under Computers.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
        Section("Keyboard")
        Card {
            listOf(
                "Chat with Nuo" to "Ctrl 3", "Calendar, notes, docs" to "Ctrl 1, 2, 4", "New event or note" to "Ctrl N", "New list" to "Ctrl Shift N", "Search notes" to "Ctrl F",
                "Today" to "T", "Back and on" to "← →", "Day, week, month, agenda" to "D W M A", "Sync" to "Ctrl R", "Lock" to "Ctrl L", "Close what's open" to "Esc",
            ).forEach { (what, keys) -> Fact(what, keys) }
        }
        Section("Writing a doc")
        Card {
            listOf(
                "Bold, italic, code" to "Ctrl B, I, E", "Struck out, highlighted" to "Ctrl Shift X, H", "Link" to "Ctrl K", "Numbers, dots, tasks" to "Ctrl Shift 7, 8, 9", "Quote" to "Ctrl Shift .",
                "In or out in a list" to "Tab, Shift Tab", "Find in the doc" to "Ctrl F", "Search docs" to "Ctrl Shift F", "Write or read" to "Ctrl P", "Open a link" to "Ctrl click",
            ).forEach { (what, keys) -> Fact(what, keys) }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Words(title: String, body: String) {
    Column(Modifier.weight(1f).padding(end = 16.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
private fun Fact(what: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(what, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
