package com.alayshoo.nuo.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.AiModel
import com.alayshoo.nuo.server.ModelsState
import com.alayshoo.nuo.server.Provider
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.server.contextLabel
import com.alayshoo.nuo.server.priceLabel
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Monogram
import com.alayshoo.nuo.ui.finance.Page
import com.alayshoo.nuo.ui.finance.SearchField
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood

/** What a model is chosen for: each has its own model and reasoning level. */
enum class ModelUse(val modelKey: String, val reasoningKey: String) {
    Chat("chat_model", "chat_reasoning"),
    Title("title_model", "title_reasoning"),
    Search("search_model", "search_reasoning"),
    Reading("reading_model", "reading_reasoning"),
    /** Summarizes the start of long conversations. */
    Compaction("compaction_model", "compaction_reasoning"),
    /** Writes out what the person dictates. Speech-to-text models don't reason, so it has no level. */
    Transcription("transcription_model", ""),
}

/**
 * OpenRouter's models to pick from, by provider with their logos, searchable.
 * Chat and web searches need a model that can call tools, so only those are
 * offered for them; titles can come from any model. Titles and searches can
 * also use the model they fall back to. Tapping one saves it.
 */
@Composable
fun ModelPicker(session: Session, use: ModelUse, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val key = use.modelKey
    val current = when (use) {
        ModelUse.Chat -> session.settings?.chatModel
        ModelUse.Title -> session.settings?.titleModel
        ModelUse.Search -> session.settings?.searchModel
        ModelUse.Reading -> session.settings?.readingModel
        ModelUse.Compaction -> session.settings?.compactionModel
        ModelUse.Transcription -> session.settings?.transcriptionModel
    }
    val speech = use == ModelUse.Transcription
    var query by rememberSaveable { mutableStateOf("") }
    var provider by rememberSaveable { mutableStateOf<String?>(null) }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = if (picked != null && session.busy) picked else current
    androidx.compose.runtime.LaunchedEffect(Unit) { session.clearError() }
    fun choose(id: String?) {
        // Already chosen: nothing to save, and its reasoning level stays.
        if (id == current) return onDone()
        picked = id ?: ""
        session.saveSettings(mapOf(key to id), onDone = onDone)
    }

    when (val state = if (speech) session.speechModels else session.models) {
        ModelsState.Loading -> Message(NuoMood.Working, "Fetching models", "From OpenRouter.")
        is ModelsState.Failed -> Message(NuoMood.Idle, "Couldn't get the models", state.message, "Try again") {
            if (speech) session.loadSpeechModels(force = true) else session.loadModels(force = true)
        }
        is ModelsState.Loaded -> {
            val offered = remember(state, use) {
                state.models.filter {
                    when (use) {
                        ModelUse.Title, ModelUse.Compaction, ModelUse.Transcription -> true
                        ModelUse.Reading -> it.images
                        else -> it.tools
                    }
                }
            }
            val providers = remember(offered) { offered.map { it.provider }.distinctBy { it.slug }.sortedWith(providerOrder) }
            val q = query.trim()
            val shown = offered.filter { m ->
                (provider == null || m.provider.slug == provider) &&
                    (q.isEmpty() || listOf(m.name, m.id, m.provider.name).any { it.contains(q, ignoreCase = true) })
            }
            val groups = shown.groupBy { it.provider.slug }.toList().sortedWith(compareBy(providerOrder) { it.second.first().provider })

            Page {
                item {
                    Intro(
                        when (use) {
                            ModelUse.Title -> "Names each new conversation from its first message. A small, quick model is plenty."
                            ModelUse.Search -> "Searches the web when Nuo needs current facts, and sums up what it found. A small, quick model is plenty. Each search also costs a little for the search itself."
                            ModelUse.Compaction -> "Summarizes the start of a long conversation, so Nuo can carry on from the summary. It reads a lot and writes a little, so a cheap model with a large context is a good fit."
                            ModelUse.Reading -> "Reads the photos and scanned PDFs you send in chat, and writes out what they say for Nuo. Only models that take pictures are here. PDFs with text are read for free; scans cost a little per page for the reading itself."
                            ModelUse.Chat -> "Answers in chat. Only models that can use tools are here, since Nuo works through them. Prices are per million tokens."
                            ModelUse.Transcription -> "Writes out what you say when you hold a conversation by voice. Only models with an endpoint that keeps nothing are here: your recording goes to it once and is kept nowhere, not even on your server."
                        },
                    )
                }
                item { SearchField(query, { query = it }, "Search models") }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 0.dp)) {
                        item { ProviderChip(null, provider == null) { provider = null } }
                        items(providers.filter { it.logo != null }, key = { it.slug }) { p ->
                            ProviderChip(p, provider == p.slug) { provider = if (provider == p.slug) null else p.slug }
                        }
                    }
                }
                session.error?.let { item { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error, modifier = Modifier.padding(horizontal = 4.dp)) } }
                if (speech && q.isEmpty() && provider == null) {
                    item {
                        Card {
                            ModelRow(
                                badge = { ProviderBadge(null) },
                                title = "Off",
                                subtitle = "No dictation",
                                checked = selected == null || selected == "",
                            ) { choose(null) }
                        }
                    }
                }
                if (use != ModelUse.Chat && !speech && q.isEmpty() && provider == null) {
                    item {
                        Card {
                            val title = (use == ModelUse.Search || use == ModelUse.Compaction) && session.settings?.titleModel != null
                            // Searching needs a model that can use tools; titles can come from one that can't.
                            val cantSearch = title && state.models.firstOrNull { it.id == session.settings?.titleModel }?.tools == false
                            // Reading needs a model that takes pictures; the chat model may not.
                            val cantSee = use == ModelUse.Reading && state.models.firstOrNull { it.id == session.settings?.chatModel }?.images == false
                            ModelRow(
                                badge = { ProviderBadge(null) },
                                title = if (title) "Same as the title model" else "Same as the chat model",
                                subtitle = when {
                                    cantSearch -> "It can't use tools, so searches would fail"
                                    cantSee -> "It can't see pictures, so photos couldn't be read"
                                    title -> "The model that names conversations"
                                    else -> "One model for everything"
                                },
                                checked = selected == null || selected == "",
                            ) { choose(null) }
                        }
                    }
                }
                if ('/' in q && offered.none { it.id == q }) {
                    item {
                        Card {
                            ModelRow(badge = { ProviderBadge(Provider.of(q)) }, title = "Use $q", subtitle = "A model ID OpenRouter knows", checked = false) { choose(q) }
                        }
                    }
                }
                groups.forEach { (_, models) ->
                    val p = models.first().provider
                    item(key = "h:${p.slug}") { GroupHeader(p) }
                    item(key = "g:${p.slug}") {
                        Card {
                            models.forEach { m ->
                                ModelRow(
                                    badge = null, title = m.name,
                                    subtitle = listOfNotNull(m.priceLabel(), m.contextLabel().takeIf { m.context > 0 }).joinToString(" · "),
                                    checked = m.id == selected,
                                ) { choose(m.id) }
                            }
                        }
                    }
                }
                if (groups.isEmpty() && '/' !in q) {
                    item {
                        Text(
                            "No models match. Type a full model ID, like provider/model, to use it anyway.",
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Main providers first, in their order; then the rest by name. */
private val providerOrder: Comparator<Provider> = compareBy<Provider>(
    { Provider.Main.indexOfFirst { m -> m.slug == it.slug }.let { i -> if (i < 0) Int.MAX_VALUE else i } },
    { it.name.lowercase() },
)

/** A provider's logo on a neutral circle, or its initial when Nuo has no logo for it. */
@Composable
fun ProviderBadge(provider: Provider?, size: Dp = 36.dp) {
    val colors = MaterialTheme.colorScheme
    val logo = provider?.logo
    when {
        provider == null -> Box(Modifier.size(size).clip(CircleShape).background(colors.surfaceContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_tab_nuo), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(size * 0.5f))
        }
        logo != null -> Box(Modifier.size(size).clip(CircleShape).background(colors.surfaceContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(logo), provider.name, tint = colors.onSurface, modifier = Modifier.size(size * 0.52f))
        }
        else -> Monogram(provider.name, size)
    }
}

@Composable
private fun ProviderChip(provider: Provider?, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val fg = if (selected) colors.onPrimary else colors.onSecondaryContainer
    Row(
        Modifier
            .clip(CircleShape)
            .background(if (selected) colors.primary else colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(start = if (provider?.logo != null) 12.dp else 16.dp, end = 16.dp)
            .height(38.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        provider?.logo?.let {
            Icon(painterResource(it), null, tint = fg, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(provider?.name ?: "All", style = MaterialTheme.typography.labelLarge, color = fg)
    }
}

@Composable
private fun GroupHeader(provider: Provider) {
    Row(Modifier.padding(start = 4.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        ProviderBadge(provider, 28.dp)
        Spacer(Modifier.width(10.dp))
        Text(provider.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun ModelRow(badge: (@Composable () -> Unit)?, title: String, subtitle: String, checked: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (badge != null) {
            badge()
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(12.dp))
        Box(
            Modifier.size(24.dp).clip(CircleShape).background(if (checked) colors.primary else colors.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Icon(painterResource(R.drawable.ic_check), "Chosen", tint = colors.onPrimary, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun Message(mood: NuoMood, title: String, body: String, action: String? = null, onAction: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 32.dp).padding(top = 220.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NuoBall(mood, size = 52.dp, seed = 5)
        Spacer(Modifier.height(28.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 340.dp))
        if (action != null) {
            Spacer(Modifier.height(28.dp))
            NuoButton(action, onAction, Modifier.widthIn(max = 240.dp).fillMaxWidth())
        }
    }
}
