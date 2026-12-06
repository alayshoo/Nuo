package com.alayshoo.nuo.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoField
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Line
import com.alayshoo.nuo.ui.finance.Page
import com.alayshoo.nuo.ui.finance.Section

/**
 * The server, from the phone: where it is, locking it, the key and models
 * chat uses, and forgetting it. The OpenRouter key is write-only: the server
 * only ever says whether one is set.
 */
@Composable
fun ServerSettingsScreen(session: Session, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { session.loadSettings() }
    val colors = MaterialTheme.colorScheme
    val settings = session.settings
    var key by rememberSaveable { mutableStateOf("") }
    // Null until the user types: the fields show what the server has.
    var chatModel by rememberSaveable { mutableStateOf<String?>(null) }
    var titleModel by rememberSaveable { mutableStateOf<String?>(null) }
    var forgetting by rememberSaveable { mutableStateOf(false) }
    val changes = buildMap<String, String?> {
        if (key.isNotBlank()) put("openrouter_api_key", key.trim())
        chatModel?.let { if (it.trim() != settings?.chatModel.orEmpty()) put("chat_model", it.trim().ifEmpty { null }) }
        titleModel?.let { if (it.trim() != settings?.titleModel.orEmpty()) put("title_model", it.trim().ifEmpty { null }) }
    }

    Box(modifier.fillMaxSize()) {
        Page {
            item { Intro("Your data lives on this server, in vaults only your passphrase opens.") }

            item { Section("Server") }
            item {
                Card {
                    Line("Address", session.address.removePrefix("http://").removePrefix("https://"), leading = { IconBadge(R.drawable.ic_server) })
                    Line(
                        "Lock now", "Locks every vault on the server. Your fingerprint opens them again.",
                        leading = { IconBadge(R.drawable.ic_lock) }, onClick = { session.lockServer() },
                    )
                }
            }

            item { Section("Chat") }
            item {
                Card {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            when {
                                settings == null -> "Checking what the server has…"
                                settings.apiKeySet -> "An OpenRouter key is set. Paste a new one to replace it."
                                else -> "No OpenRouter key yet. Chat needs one, and a chat model."
                            },
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
                        )
                        Spacer(Modifier.height(12.dp))
                        val field = colors.surfaceContainer
                        NuoField(
                            key, { key = it }, if (settings?.apiKeySet == true) "Replace the OpenRouter key" else "OpenRouter key",
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false), secret = true, background = field,
                        )
                        Spacer(Modifier.height(10.dp))
                        NuoField(
                            chatModel ?: settings?.chatModel.orEmpty(), { chatModel = it }, "Chat model, as provider/model",
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), background = field,
                        )
                        Spacer(Modifier.height(10.dp))
                        NuoField(
                            titleModel ?: settings?.titleModel.orEmpty(), { titleModel = it }, "Model for chat titles",
                            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), background = field,
                        )
                        Spacer(Modifier.height(14.dp))
                        NuoButton(
                            if (session.busy) "Saving…" else "Save",
                            onClick = { session.saveSettings(changes) { key = ""; chatModel = null; titleModel = null } },
                            enabled = changes.isNotEmpty() && !session.busy,
                        )
                        session.error?.let {
                            Spacer(Modifier.height(10.dp))
                            Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error)
                        }
                    }
                }
            }

            item { Section("This phone") }
            item {
                Card {
                    Line(
                        if (forgetting) "Tap again to forget" else "Forget this server",
                        "Signs this phone out. Pair it again with the passphrase.",
                        leading = null,
                        onClick = { if (forgetting) session.forget() else forgetting = true },
                    )
                }
            }
        }
        NuoTopBar(title = "Server", onOpenMenu = onBack, icon = R.drawable.ic_back, iconDescription = "Back")
    }
}
