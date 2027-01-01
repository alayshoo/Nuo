package com.alayshoo.nuo.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import com.alayshoo.nuo.server.PassphraseCheck
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.ModelsState
import com.alayshoo.nuo.server.Provider
import com.alayshoo.nuo.server.ReasoningLevels
import com.alayshoo.nuo.server.effortLabel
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

/** Where Settings is: its first page, or one of the pages it opens. */
enum class SettingsRoute { Root, Server, Computers, ChatModel, TitleModel, SearchModel, ReadingModel, ChatReasoning, TitleReasoning, SearchReasoning, ReadingReasoning, DictationModel, Compaction, CompactionModel, CompactionReasoning }

private val Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Settings, from the chat menu: the models and key chat uses, and the server
 * with its lock and pairing. Each opens a page of its own; back walks out.
 */
@Composable
fun SettingsScreen(
    session: Session, onBack: () -> Unit, modifier: Modifier = Modifier, initial: SettingsRoute = SettingsRoute.Root,
    /** Reporting an issue with the app, if it's offered here. */
    reports: com.alayshoo.nuo.report.IssueReports? = null,
    /** Keeping the app up to date, if it's offered here. */
    updates: com.alayshoo.nuo.update.Updates? = null,
    /** Whether screenshots are allowed, if that's offered here. */
    screenshots: com.alayshoo.nuo.Screenshots? = null,
) {
    var route by rememberSaveable { mutableStateOf(initial) }
    LaunchedEffect(Unit) {
        session.clearError()
        session.loadSettings()
        session.loadModels()
        session.loadSpeechModels()
    }
    val back = {
        session.clearError()
        if (route == SettingsRoute.Root) onBack() else route = SettingsRoute.Root
    }
    BackHandler(onBack = back)
    AnimatedContent(
        route,
        modifier.fillMaxSize(),
        transitionSpec = {
            val forward = targetState != SettingsRoute.Root
            (fadeIn(tween(260)) + slideInHorizontally(tween(450, easing = Easing)) { (if (forward) it else -it) / 12 }) togetherWith
                fadeOut(tween(120))
        },
        label = "settings",
    ) { r ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            when (r) {
                SettingsRoute.Root -> SettingsRoot(session, reports, updates, screenshots, onOpen = { session.clearError(); route = it })
                SettingsRoute.Server -> ServerPage(session)
                SettingsRoute.Computers -> ComputersPage(session)
                SettingsRoute.ChatModel -> ModelPicker(session, ModelUse.Chat, onDone = { route = SettingsRoute.Root })
                SettingsRoute.TitleModel -> ModelPicker(session, ModelUse.Title, onDone = { route = SettingsRoute.Root })
                SettingsRoute.SearchModel -> ModelPicker(session, ModelUse.Search, onDone = { route = SettingsRoute.Root })
                SettingsRoute.ReadingModel -> ModelPicker(session, ModelUse.Reading, onDone = { route = SettingsRoute.Root })
                SettingsRoute.DictationModel -> ModelPicker(session, ModelUse.Transcription, onDone = { route = SettingsRoute.Root })
                SettingsRoute.Compaction -> CompactionPicker(session, onDone = { route = SettingsRoute.Root })
                SettingsRoute.CompactionModel -> ModelPicker(session, ModelUse.Compaction, onDone = { route = SettingsRoute.Root })
                SettingsRoute.CompactionReasoning ->
                    ReasoningPicker(session, ModelUse.Compaction, levels = session.levelsOf(session.settings?.compactionModelUsed), onDone = { route = SettingsRoute.Root })
                SettingsRoute.ChatReasoning ->
                    ReasoningPicker(session, ModelUse.Chat, levels = session.levelsOf(session.settings?.chatModel), onDone = { route = SettingsRoute.Root })
                SettingsRoute.TitleReasoning ->
                    ReasoningPicker(session, ModelUse.Title, levels = session.levelsOf(session.settings?.let { it.titleModel ?: it.chatModel }), onDone = { route = SettingsRoute.Root })
                SettingsRoute.SearchReasoning ->
                    ReasoningPicker(session, ModelUse.Search, levels = session.levelsOf(session.settings?.searchModelUsed), onDone = { route = SettingsRoute.Root })
                SettingsRoute.ReadingReasoning ->
                    ReasoningPicker(session, ModelUse.Reading, levels = session.levelsOf(session.settings?.readingModelUsed), onDone = { route = SettingsRoute.Root })
            }
            NuoTopBar(
                title = when (r) {
                    SettingsRoute.Root -> "Settings"
                    SettingsRoute.Server -> "Server"
                    SettingsRoute.Computers -> "Computers"
                    SettingsRoute.ChatModel -> "Chat model"
                    SettingsRoute.TitleModel -> "Title model"
                    SettingsRoute.SearchModel -> "Search model"
                    SettingsRoute.ReadingModel -> "Reading model"
                    SettingsRoute.DictationModel -> "Dictation model"
                    SettingsRoute.ChatReasoning -> "Chat reasoning"
                    SettingsRoute.TitleReasoning -> "Title reasoning"
                    SettingsRoute.SearchReasoning -> "Search reasoning"
                    SettingsRoute.ReadingReasoning -> "Reading reasoning"
                    SettingsRoute.Compaction -> "Long conversations"
                    SettingsRoute.CompactionModel -> "Summary model"
                    SettingsRoute.CompactionReasoning -> "Summary reasoning"
                },
                onOpenMenu = back, icon = R.drawable.ic_back, iconDescription = "Back",
            )
        }
    }
}

@Composable
private fun SettingsRoot(session: Session, reports: com.alayshoo.nuo.report.IssueReports?, updates: com.alayshoo.nuo.update.Updates?, screenshots: com.alayshoo.nuo.Screenshots?, onOpen: (SettingsRoute) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val settings = session.settings
    val models = (session.models as? ModelsState.Loaded)?.models.orEmpty()
    fun nameOf(id: String) = models.firstOrNull { it.id == id }?.name ?: id
    var key by remember { mutableStateOf("") }
    // Which key the shown error is about: the OpenRouter key's card or the Firebase one's.
    var errorFor by remember { mutableStateOf(KeyCard.OpenRouter) }

    Page {
        item { Section("Chat") }
        item {
            Card {
                val chat = settings?.chatModel
                Line(
                    "Chat model",
                    when {
                        settings == null -> if (session.settingsError != null) "Couldn't check" else "Checking…"
                        chat == null -> "Not chosen yet"
                        else -> nameOf(chat)
                    },
                    leading = { ProviderBadge(chat?.let { Provider.of(it) }) },
                    onClick = { onOpen(SettingsRoute.ChatModel) },
                )
                ReasoningLine("Chat reasoning", session.levelsOf(chat), settings?.chatReasoning) { onOpen(SettingsRoute.ChatReasoning) }
                val title = settings?.titleModel
                Line(
                    "Title model",
                    when {
                        settings == null -> if (session.settingsError != null) "Couldn't check" else "Checking…"
                        title == null -> "Same as the chat model"
                        else -> nameOf(title)
                    },
                    leading = { ProviderBadge((title ?: chat)?.let { Provider.of(it) }) },
                    onClick = { onOpen(SettingsRoute.TitleModel) },
                )
                ReasoningLine("Title reasoning", session.levelsOf(title ?: chat), settings?.titleReasoning) { onOpen(SettingsRoute.TitleReasoning) }
                val search = settings?.searchModel
                // A server from before web search has nothing to set here.
                if (settings?.searchSupported != false) Line(
                    "Search model",
                    when {
                        settings == null -> if (session.settingsError != null) "Couldn't check" else "Checking…"
                        search != null -> nameOf(search)
                        // Searching needs a model that can use tools; a title model may not.
                        title != null && models.firstOrNull { it.id == title }?.tools == false -> "Same as the title model, which can't search"
                        title != null -> "Same as the title model"
                        else -> "Same as the chat model"
                    },
                    leading = { ProviderBadge(settings?.searchModelUsed?.let { Provider.of(it) }) },
                    onClick = { onOpen(SettingsRoute.SearchModel) },
                )
                if (settings?.searchSupported != false) {
                    ReasoningLine("Search reasoning", session.levelsOf(settings?.searchModelUsed), settings?.searchReasoning) { onOpen(SettingsRoute.SearchReasoning) }
                }
                // A server from before files in chat has nothing to set here.
                if (settings?.readingSupported == true) {
                    val reading = settings.readingModel
                    Line(
                        "Reading model",
                        when {
                            reading != null -> nameOf(reading)
                            // Reading photos needs a model that sees; the chat model may not.
                            chat != null && models.firstOrNull { it.id == chat }?.images == false -> "Same as the chat model, which can't see pictures"
                            else -> "Same as the chat model"
                        },
                        leading = { ProviderBadge(settings.readingModelUsed?.let { Provider.of(it) }) },
                        onClick = { onOpen(SettingsRoute.ReadingModel) },
                    )
                    ReasoningLine("Reading reasoning", session.levelsOf(settings.readingModelUsed), settings.readingReasoning) { onOpen(SettingsRoute.ReadingReasoning) }
                }
                // A server from before dictation has nothing to set here.
                if (settings?.transcriptionSupported == true) {
                    val speech = settings.transcriptionModel
                    val speechModels = (session.speechModels as? ModelsState.Loaded)?.models.orEmpty()
                    Line(
                        "Dictation model",
                        speech?.let { id -> speechModels.firstOrNull { it.id == id }?.name ?: id } ?: "Off",
                        leading = { ProviderBadge(speech?.let { Provider.of(it) }) },
                        onClick = { onOpen(SettingsRoute.DictationModel) },
                    )
                }
            }
        }
        item {
            Card {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        when {
                            settings == null -> session.settingsError ?: "Checking what the server has…"
                            settings.apiKeySet -> "An OpenRouter key is set. Paste a new one to replace it."
                            else -> "No OpenRouter key yet. Chat needs one, and a chat model."
                        },
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
                    )
                    Spacer(Modifier.height(12.dp))
                    NuoField(
                        key, { key = it }, if (settings?.apiKeySet == true) "Replace the OpenRouter key" else "OpenRouter key",
                        keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        secret = true, background = colors.surfaceContainer,
                    )
                    Spacer(Modifier.height(12.dp))
                    if (settings == null && session.settingsError != null) {
                        NuoButton("Try again", onClick = { session.loadSettings() })
                    } else {
                        NuoButton(
                            if (session.busy && key.isNotBlank()) "Saving…" else "Save key",
                            onClick = {
                                errorFor = KeyCard.OpenRouter
                                session.saveSettings(mapOf("openrouter_api_key" to key.trim())) { key = "" }
                            },
                            enabled = key.isNotBlank() && !session.busy,
                        )
                    }
                    session.error?.takeIf { errorFor == KeyCard.OpenRouter }?.let {
                        Spacer(Modifier.height(10.dp))
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error)
                    }
                }
            }
        }

        // A server from before compaction has nothing to set here.
        if (settings?.compactionSupported == true) {
            item { Section("Long conversations") }
            item {
                Card {
                    val tokens = settings.compactionTokens
                    Line(
                        "Summarize after",
                        when {
                            tokens <= 0 -> "Never: every turn sends the whole conversation"
                            tokens == com.alayshoo.nuo.server.ServerSettings.DefaultCompactionTokens -> "${tokensLabel(tokens)}, the default"
                            else -> tokensLabel(tokens)
                        },
                        leading = { IconBadge(R.drawable.ic_summary) },
                        onClick = { onOpen(SettingsRoute.Compaction) },
                    )
                    if (tokens > 0) {
                        val summary = settings.compactionModel
                        val title = settings.titleModel
                        Line(
                            "Summary model",
                            when {
                                summary != null -> nameOf(summary)
                                title != null -> "Same as the title model"
                                else -> "Same as the chat model"
                            },
                            leading = { ProviderBadge(settings.compactionModelUsed?.let { Provider.of(it) }) },
                            onClick = { onOpen(SettingsRoute.CompactionModel) },
                        )
                        ReasoningLine("Summary reasoning", session.levelsOf(settings.compactionModelUsed), settings.compactionReasoning) { onOpen(SettingsRoute.CompactionReasoning) }
                    }
                }
            }
        }

        // A server from before push has nothing to set here.
        if (settings?.pushSupported == true) {
            item { Section("Notifications") }
            item { FirebaseKeyCard(session, showsError = errorFor == KeyCard.Firebase, onSave = { errorFor = KeyCard.Firebase }) }
        }

        item { Section("Server") }
        item {
            Card {
                Line(
                    "Server", session.address.removePrefix("http://").removePrefix("https://"),
                    leading = { IconBadge(R.drawable.ic_server) }, onClick = { onOpen(SettingsRoute.Server) },
                )
                Line(
                    "Computers", "Your calendar, notes and docs on a computer",
                    leading = { IconBadge(R.drawable.ic_computer) }, onClick = { onOpen(SettingsRoute.Computers) },
                )
            }
        }

        if (screenshots != null) {
            item { Section("Privacy") }
            item {
                Card {
                    SwitchRow(
                        R.drawable.ic_image, "Allow screenshots",
                        if (com.alayshoo.nuo.Screenshots.showsInRecents) "Nuo can be in screenshots, recordings, screens you share and the recent apps list"
                        else "Nuo can be in screenshots, recordings and screens you share",
                        screenshots.allowed,
                    ) { screenshots.allowed = it }
                }
            }
        }

        if (updates != null) {
            item { Section("Updates") }
            item { UpdateCard(updates) }
        }

        if (reports != null) {
            item { Section("Help") }
            item {
                Card {
                    Line("Report an issue", "Opens GitHub, filled in", leading = { IconBadge(R.drawable.ic_warning) }, onClick = { reports.start(screen = null) })
                    if (reports.canShake) SwitchRow(R.drawable.ic_repeat, "Shake to report", "Shake the phone hard, anywhere in Nuo", reports.shakeOpens) { reports.shakeOpens = it }
                }
            }
        }
    }
}

@Composable
internal fun SwitchRow(icon: Int, title: String, body: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBadge(icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = colors.onSurface)
            Text(body, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = on, onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary, uncheckedTrackColor = colors.surfaceContainer, uncheckedBorderColor = colors.onSurfaceVariant.copy(alpha = 0.5f)),
        )
    }
}

/**
 * The reasoning level of the model above it, shown only when that model can
 * reason (or a level is set, so it can be cleared). A detail of that model,
 * so it sits under it, smaller and without a badge of its own.
 */
@Composable
private fun ReasoningLine(title: String, levels: ReasoningLevels?, level: String?, onClick: () -> Unit) {
    if (levels == null && level == null) return
    val colors = MaterialTheme.colorScheme
    val value = when {
        level != null -> effortLabel(level)
        levels?.default != null -> "Model default (${effortLabel(levels.default).lowercase()})"
        else -> "Model default"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Change ${title.lowercase()}", onClick = onClick)
            .heightIn(min = 32.dp)
            // In line with the model's name above: past its badge, and close under it.
            .offset(y = (-4).dp)
            .padding(start = 16.dp + 36.dp + 14.dp, end = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_reasoning), null, tint = colors.onSurfaceVariant, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            "Reasoning · $value",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** The server itself: where it is, locking it, and forgetting it. */
@Composable
private fun ServerPage(session: Session) {
    var forgetting by rememberSaveable { mutableStateOf(false) }
    var version by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { version = session.serverVersion() }
    Page {
        item { Intro("Your data lives on this server, in vaults only your passphrase opens.") }
        item {
            Card {
                Line("Address", session.address.removePrefix("http://").removePrefix("https://"), leading = { IconBadge(R.drawable.ic_server) })
                Line("Encryption", com.alayshoo.nuo.server.encryption(session.address, session.serverKey), leading = { IconBadge(R.drawable.ic_lock) }, subtitleLines = 2)
                // A server from before it said doesn't show one.
                version?.let { Line("Version", it, leading = { IconBadge(R.drawable.ic_info) }) }
                Line(
                    "Lock now", "Locks every vault on the server. Your fingerprint opens them again.",
                    leading = { IconBadge(R.drawable.ic_lock) }, onClick = { session.lockServer() }, subtitleLines = 3,
                )
                PassphraseTest(session::checkPassphrase)
            }
        }
        item { Section("This phone") }
        item {
            Card {
                Line(
                    if (forgetting) "Tap again to forget" else "Forget this server",
                    when (val n = session.calendar.waiting) {
                        0 -> "Signs this phone out. Pair it again with the passphrase."
                        1 -> "Signs this phone out, and loses 1 calendar change the server doesn't have yet."
                        else -> "Signs this phone out, and loses $n calendar changes the server doesn't have yet."
                    },
                    leading = null,
                    onClick = { if (forgetting) session.forget() else forgetting = true },
                    subtitleLines = 3,
                )
            }
        }
    }
}

/**
 * A row that opens to a field for the passphrase, to see if it's still
 * remembered. Only a check: right or wrong, nothing else happens.
 */
@Composable
private fun PassphraseTest(check: suspend (String) -> PassphraseCheck) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val focus = remember { FocusRequester() }
    var open by remember { mutableStateOf(false) }
    // Plain remember: a passphrase never goes into saved instance state.
    var typed by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf<PassphraseCheck?>(null) }

    fun toggle() {
        checking?.cancel()
        checking = null
        typed = ""
        open = !open
        // Kept while closing: what was found stays on screen as it folds away, rather than the field coming back.
        if (open) result = null
    }
    fun test() {
        if (typed.isEmpty() || checking != null) return
        result = null
        checking = scope.launch {
            val r = check(typed)
            result = r
            checking = null
            if (r == PassphraseCheck.Right) {
                typed = ""
                keyboard?.hide()
                focusManager.clearFocus()
            }
        }
    }

    Line(
        "Test your passphrase", "See if you still remember it",
        leading = { IconBadge(R.drawable.ic_key) },
        onClick = ::toggle, onClickLabel = if (open) "Close the test" else "Open the test",
    )
    AnimatedVisibility(
        open,
        enter = fadeIn(motion.defaultEffectsSpec()) + expandVertically(motion.defaultSpatialSpec()),
        exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.defaultSpatialSpec()),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)) {
            if (result == PassphraseCheck.Right) {
                PassphraseResult(R.drawable.ic_check, "That's your passphrase", "You still remember it.", good = true)
                Spacer(Modifier.height(12.dp))
                NuoButton("Done", onClick = ::toggle)
            } else {
                LaunchedEffect(open) { if (open) focus.requestFocus() }
                NuoField(
                    // Held still while checking, rather than disabled: that would drop the focus and the keyboard.
                    typed, { if (checking == null) { typed = it; result = null } }, "Passphrase",
                    modifier = Modifier.focusRequester(focus),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    actions = KeyboardActions(onDone = { test() }),
                    secret = true, background = colors.surfaceContainer,
                )
                Spacer(Modifier.height(12.dp))
                when (val r = result) {
                    PassphraseCheck.Wrong -> PassphraseResult(R.drawable.ic_close, "That's not it", "Nothing has changed. Try as often as you like.", good = false)
                    is PassphraseCheck.Failed -> PassphraseResult(R.drawable.ic_warning, "Couldn't check", r.message, good = false)
                    else -> Text(
                        "Just a check: right or wrong, nothing gets locked, changed or saved.",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                NuoButton(if (checking != null) "Checking…" else "Check", onClick = ::test, enabled = typed.isNotEmpty() && checking == null)
            }
        }
    }
}

/** What the passphrase test found, read out by TalkBack as it appears. */
@Composable
private fun PassphraseResult(icon: Int, title: String, body: String, good: Boolean) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(if (good) colors.primary else colors.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(icon), null, tint = if (good) colors.onPrimary else colors.onSecondaryContainer, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer)
        }
    }
}

private enum class KeyCard { OpenRouter, Firebase }

/** A service account key file is a few KB; anything far bigger isn't one. */
private const val MaxKeyFileBytes = 64 * 1024

/**
 * The picked key file's text; null if it can't be read or is far too big.
 * Off the main thread: a file in a cloud folder is fetched as it's read.
 */
private suspend fun readKeyFile(context: android.content.Context, uri: android.net.Uri): String? =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                // At most one byte past the cap: a huge file isn't held in memory.
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (out.size() <= MaxKeyFileBytes) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                if (out.size() > MaxKeyFileBytes) null else out.toByteArray().decodeToString()
            }
        }.getOrNull()
    }

/**
 * The Firebase key, set like the OpenRouter key: the service account file
 * Firebase downloads, picked from the phone's files and sent to the server,
 * which keeps it encrypted and only ever says which project it is for.
 */
@Composable
private fun FirebaseKeyCard(session: Session, showsError: Boolean, onSave: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val settings = session.settings ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    var unreadable by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    // Android 13 and later ask before an app shows notifications.
    var allowed by remember { mutableStateOf(com.alayshoo.nuo.push.Push.allowed(context)) }
    val ask = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { allowed = it }
    // Allowed (or taken away) in the system's settings meanwhile: checked again on the way back.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        allowed = com.alayshoo.nuo.push.Push.allowed(context)
        onPauseOrDispose {}
    }

    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        session.clearError()
        removing = false
        onSave()
        scope.launch {
            val text = readKeyFile(context, uri)
            if (text.isNullOrBlank()) {
                unreadable = "That file couldn't be read as a key file."
            } else {
                unreadable = null
                session.saveSettings(mapOf("firebase_service_account" to text.trim())) {
                    // Saved: Android 13 and later ask whether Nuo may show notifications.
                    if (!allowed && android.os.Build.VERSION.SDK_INT >= 33) ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }
    Card {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                settings.firebaseProjectId?.let {
                    if (allowed) "Nuo's notifications and your calendar's reminders reach this phone with the app closed, through the Firebase project $it. Each has its own channel in Android's settings."
                    else "The server is set up to push through the Firebase project $it, but Android isn't letting Nuo show notifications yet."
                } ?: ("Nuo can send you notifications (a check's result, a task's outcome) and your calendar's reminders through Firebase. " +
                    "Choose your Firebase service account key: Firebase console, Project settings, Service accounts, " +
                    "Generate new private key. It must be the project this app is set up with."),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
            )
            if (!allowed && android.os.Build.VERSION.SDK_INT >= 33) {
                Spacer(Modifier.height(12.dp))
                NuoButton("Allow notifications", onClick = { ask.launch(android.Manifest.permission.POST_NOTIFICATIONS) })
            }
            Spacer(Modifier.height(12.dp))
            NuoButton(
                when {
                    session.busy && showsError && !removing -> "Saving…"
                    settings.firebaseProjectId != null -> "Replace the key file"
                    else -> "Choose the key file"
                },
                onClick = { picker.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) },
                enabled = !session.busy,
            )
            if (settings.firebaseProjectId != null) {
                Spacer(Modifier.height(8.dp))
                NuoButton(
                    if (session.busy && removing) "Removing…" else "Remove the key",
                    onClick = {
                        session.clearError()
                        unreadable = null
                        onSave()
                        removing = true
                        session.saveSettings(mapOf("firebase_service_account" to null))
                    },
                    enabled = !session.busy,
                )
            }
            val error = (unreadable ?: session.error).takeIf { showsError }
            error?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error)
            }
        }
    }
}
