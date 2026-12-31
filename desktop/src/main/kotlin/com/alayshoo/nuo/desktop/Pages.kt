package com.alayshoo.nuo.desktop

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.DeviceApi
import com.alayshoo.nuo.ui.chat.ActionPill
import com.alayshoo.nuo.ui.chat.ConfirmPill
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.theme.Poppins

internal val PageTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 30.sp, lineHeight = 36.sp)

/** The app: whichever page its session is on. */
@Composable
fun DeskApp(session: DeskSession, keys: Shortcuts, clock: java.time.Clock = java.time.Clock.systemDefaultZone(), updates: DeskUpdates? = null) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    // Beside so much of Nuo's greys, Material's own lilac ones stand out: a note with no colour is its card's grey.
    MaterialTheme(colors.copy(surfaceContainerLow = colors.surfaceContainer, surfaceContainerHighest = colors.surfaceContainer, outline = colors.onSurfaceVariant)) {
        Box(Modifier.fillMaxSize()) {
        AnimatedContent(
            session.phase,
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
            contentKey = { it::class },
            label = "phase",
        ) { p ->
            when (p) {
                is DeskPhase.Pair -> PairPage(session.address, p.note, session.busy, session.error, session::pair)
                DeskPhase.Protect -> ProtectPage(session.busy, session.error, session::protectAgain)
                DeskPhase.Locked -> LockedPage(session.busy, session.error, session::unlock, session::unpair)
                DeskPhase.Ready -> Shell(session, keys, clock)
            }
        }
        if (updates != null) UpdateCard(updates, Modifier.align(Alignment.BottomEnd))
        }
    }
}

/** What the pages before the app share: Nuo, a title, a few lines, and what to do, in the middle of the window. */
@Composable
private fun Door(title: String, body: String, error: String?, note: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(colors.surface), contentAlignment = Alignment.Center) {
        WindowBar(Modifier.align(Alignment.TopCenter))
        Column(Modifier.verticalScroll(rememberScrollState()).padding(32.dp).widthIn(max = 400.dp).fillMaxWidth()) {
            Icon(painterResource(R.drawable.nuo_mark), null, tint = Color.Unspecified, modifier = Modifier.size(64.dp))
            Spacer(Modifier.height(24.dp))
            Text(title, style = PageTitle, color = colors.onSurface)
            Spacer(Modifier.height(10.dp))
            Text(body, style = MaterialTheme.typography.bodyLarge, color = colors.onSecondaryContainer)
            if (note != null) {
                Spacer(Modifier.height(14.dp))
                Text(note, style = MaterialTheme.typography.bodyMedium, color = colors.primary)
            }
            Spacer(Modifier.height(24.dp))
            content()
            if (error != null) {
                Spacer(Modifier.height(16.dp))
                Text(error, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.testTag("error"))
            }
        }
    }
}

@Composable
internal fun PairPage(known: String, note: String?, busy: Boolean, error: String?, onPair: (address: String, code: String, name: String) -> Unit) {
    var address by remember { mutableStateOf(known) }
    var code by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(runCatching { System.getenv("COMPUTERNAME") }.getOrNull()?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "My computer") }
    val outside = address.isNotBlank() && !DeviceApi.isPrivate(address)
    val ready = address.isNotBlank() && code.count { it.isLetterOrDigit() } == 8 && name.isNotBlank() && !outside && !busy
    val pair = { if (ready) onPair(address, code, name.trim()) }
    val next = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Go)
    Door(
        "Pair this computer",
        "On your phone, open Nuo's settings, then Computers, and ask for a code. This computer gets your calendar, notes and docs, and chats with Nuo about them. Nothing else.",
        error, note,
    ) {
        NuoField(address, { address = it.trim() }, "http://nuo-home:8740", keyboard = next, actions = KeyboardActions(onGo = { pair() }), enabled = !busy)
        Spacer(Modifier.height(10.dp))
        NuoField(code, { code = it.uppercase().take(12) }, "Code from your phone", keyboard = next, actions = KeyboardActions(onGo = { pair() }), enabled = !busy)
        Spacer(Modifier.height(10.dp))
        NuoField(name, { name = it.take(60) }, "This computer's name", keyboard = next, actions = KeyboardActions(onGo = { pair() }), enabled = !busy)
        if (outside) {
            Spacer(Modifier.height(12.dp))
            Text(
                "This address isn't on your tailnet, so the first time, Nuo can't tell whether it's really your server that answers. Use the server's Tailscale name, or https.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
            )
        }
        Spacer(Modifier.height(20.dp))
        NuoButton(if (busy) "Pairing…" else "Pair", pair, Modifier.fillMaxWidth(), enabled = ready)
    }
}

@Composable
internal fun ProtectPage(busy: Boolean, error: String?, onProtect: (withoutHello: Boolean) -> Unit) = Door(
    "Protect what's kept here",
    "It's paired. Your calendar, notes and docs are kept on this computer for when the server can't be reached, sealed with a key that Windows Hello guards.",
    error,
) {
    NuoButton(if (busy) "Waiting for Windows…" else "Use Windows Hello", { onProtect(false) }, Modifier.fillMaxWidth(), enabled = !busy)
    Spacer(Modifier.height(10.dp))
    ActionPill("Use my Windows sign-in instead", primary = false, enabled = !busy, onClick = { onProtect(true) })
    Spacer(Modifier.height(12.dp))
    Text(
        "With your sign-in alone Nuo opens without asking, and another program running as you could open its files too.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun LockedPage(busy: Boolean, error: String?, onUnlock: () -> Unit, onUnpair: () -> Unit) = Door("Nuo is locked", "Your calendar, notes and docs are sealed until you're back.", error) {
    NuoButton(if (busy) "Unlocking…" else "Unlock", onUnlock, Modifier.fillMaxWidth().testTag("unlock"), enabled = !busy)
    if (error != null) {
        Spacer(Modifier.height(10.dp))
        ConfirmPill("Pair again instead", "This deletes what's kept here, with any changes not sent yet.", enabled = !busy, onConfirm = onUnpair)
    }
}
