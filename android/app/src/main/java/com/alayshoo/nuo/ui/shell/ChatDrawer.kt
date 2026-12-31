package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.components.NuoMenu
import com.alayshoo.nuo.ui.theme.Poppins
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.alayshoo.nuo.server.ChatFound
import com.alayshoo.nuo.server.ChatListState
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle as DateStyle
import java.util.Locale
import com.alayshoo.nuo.ui.components.NuoIconButton

// The menu's corners are drawn from its contents rather than the screen's:
// each one shares a centre with the control nearest it.
private val TopInset = 12.dp
private val ControlSize = 48.dp
private val ListInset = 12.dp
private val RowHeight = 40.dp
private val MainRowHeight = 64.dp

/** Top right: centred on the new-chat button. */
private val TopCorner = TopInset + ControlSize / 2

/** Bottom right: centred on the end cap of a chat row's pill. */
private val BottomCorner = ListInset + RowHeight / 2

/** Square on the left, where the menu meets the screen's edge. */
private val MenuShape = RoundedCornerShape(topEnd = TopCorner, bottomEnd = BottomCorner)

/** "Today", "Yesterday"…: the titles' face, Poppins, at a small size in ink teal. */
internal val GroupLabelStyle = TextStyle(
    fontFamily = Poppins,
    fontWeight = FontWeight.SemiBold,
    fontSize = 13.sp,
    lineHeight = 18.sp,
)

/**
 * The menu behind the burger: settings, search and a new chat across the
 * top, the main chat pinned under them, then side chats grouped by when they
 * last moved. Holding a side chat offers to rename or delete it; the main
 * chat goes on for good, so it offers neither.
 */
@Composable
fun ChatDrawer(
    state: ChatListState,
    selected: Long?,
    onSelect: (Long) -> Unit,
    onNewChat: () -> Unit,
    onSettings: () -> Unit,
    onRename: (Long, String) -> Unit,
    onDelete: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /** A rename or delete that didn't work. */
    notice: String? = null,
    /** Today, for grouping; a fixed day in screenshots. */
    today: LocalDate = LocalDate.now(),
    /** Opens what Nuo remembers. */
    onMemories: () -> Unit = {},
    /** Opens the user's skills. */
    onSkills: () -> Unit = {},
    /** Searches what was said in the chats, on the server; null to search titles only. */
    onSearch: (suspend (String) -> Result<List<ChatFound>>)? = null,
    /** Opens a chat at the message a search found. */
    onOpenAt: (chat: Long, message: Long) -> Unit = { chat, _ -> onSelect(chat) },
) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val all = (state as? ChatListState.Loaded)?.chats.orEmpty()
    val main = all.firstOrNull { it.main }
    // Nuo's threads are its own, shown in its side: not the person's chats.
    val chats = remember(all) { all.filterNot { it.main || it.taskId != null } }
    val shown = remember(chats, query) {
        if (query.isBlank()) chats else chats.filter { it.title.contains(query.trim(), ignoreCase = true) }
    }
    val mainShown = main != null && (query.isBlank() || main.title.contains(query.trim(), ignoreCase = true))
    // What was said, asked of the server once the typing pauses; what the last search found stays until then.
    val q = query.trim()
    var found by remember { mutableStateOf<List<ChatFound>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    // Only the titles were searched: the server wasn't reached.
    var titlesOnly by remember { mutableStateOf(false) }
    LaunchedEffect(q, onSearch != null) {
        titlesOnly = false
        if (q.length < 2 || onSearch == null) { found = emptyList(); searching = false; return@LaunchedEffect }
        searching = true
        delay(300)
        val result = onSearch(q)
        found = result.getOrDefault(emptyList())
        titlesOnly = result.isFailure
        searching = false
    }
    var renaming by rememberSaveable { mutableStateOf<Long?>(null) }

    Column(
        modifier
            .clip(MenuShape)
            .background(colors.surface)
            .imePadding(),
    ) {
        TopRow(query, { query = it }, onSettings, onNewChat)
        if (mainShown && main != null) {
            MainRow(main, main.id == selected, { onSelect(main.id) }, Modifier.padding(start = ListInset, end = ListInset, top = 12.dp))
        }
        Row(
            Modifier.padding(start = ListInset, end = ListInset, top = 12.dp, bottom = 4.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KeptRow(R.drawable.ic_brain, "Memories", onMemories, Modifier.weight(1f))
            KeptRow(R.drawable.ic_skill, "Skills", onSkills, Modifier.weight(1f))
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = ListInset, end = ListInset, top = 4.dp, bottom = ListInset),
        ) {
            val none = if (searching) "Searching" else if (found.isEmpty()) "Nothing matches \u201c$q\u201d" else null
            val empty = when {
                state is ChatListState.Failed -> state.message
                state is ChatListState.Loading -> "Loading chats"
                state is ChatListState.Loaded && chats.isEmpty() && main != null ->
                    if (query.isBlank()) "Side chats go here: one-off conversations about a single thing. Start one with the plus." else if (mainShown) null else none
                state is ChatListState.Loaded && chats.isEmpty() -> "No chats yet. Start one with the plus."
                state is ChatListState.Loaded && shown.isEmpty() -> if (mainShown) null else none
                else -> null
            }
            if (notice != null) {
                item(key = "notice") {
                    Text(
                        notice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
            if (empty != null) {
                item {
                    Text(
                        empty,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                    )
                }
            }
            shown.groupBy { group(it.updatedAt, today) }.forEach { (group, inGroup) ->
                item(key = "group-$group") {
                    Text(
                        group,
                        style = GroupLabelStyle,
                        color = colors.primary,
                        modifier = Modifier.animateItem().padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
                    )
                }
                items(inGroup, key = { it.id }) { chat ->
                    Box(Modifier.animateItem()) {
                        if (renaming == chat.id) {
                            RenameRow(chat.title, onDone = { t -> renaming = null; if (t != null && t != chat.title) onRename(chat.id, t) })
                        } else {
                            ChatRow(
                                chat.title, chat.computer, chat.id == selected,
                                onClick = { onSelect(chat.id) },
                                onRename = { renaming = chat.id },
                                onDelete = { onDelete(chat.id) },
                            )
                        }
                    }
                }
            }
            if (found.isNotEmpty()) {
                item(key = "found-head") {
                    Text("In messages", style = GroupLabelStyle, color = colors.primary, modifier = Modifier.animateItem().padding(start = 16.dp, top = 12.dp, bottom = 2.dp))
                }
                items(found, key = { "found-${it.conversationId}" }) { f ->
                    Box(Modifier.animateItem()) { FoundRow(all.firstOrNull { it.id == f.conversationId }?.title ?: "Chat", f) { onOpenAt(f.conversationId, f.messageId) } }
                }
            }
            if (titlesOnly && q.isNotEmpty()) item(key = "titles-only") {
                Text(
                    "Only the titles were searched. What was said is on your server, which couldn't be reached.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
    }
}

/**
 * The main chat: Nuo's mark, on a taller pill than a side chat's. On the
 * open chat's colour while it is open.
 */
@Composable
private fun MainRow(chat: com.alayshoo.nuo.server.ConversationSummary, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .height(MainRowHeight)
            .clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .clickable(onClickLabel = "Open the main chat", onClick = onClick)
            .padding(end = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Nuo as on the dock, still and in one colour, centred in the pill's rounded end.
        Box(Modifier.size(MainRowHeight), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_tab_nuo), null, tint = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(28.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                chat.title,
                style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
                color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (chat.unread > 0 && !selected) "New from Nuo" else "Main chat",
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 1,
            )
        }
        if (chat.unread > 0 && !selected) com.alayshoo.nuo.ui.components.UnreadDot()
    }
}

/** What Nuo keeps between chats, above them: memories or skills, each on a pill. */
@Composable
private fun KeptRow(icon: Int, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .height(52.dp)
            .clip(CircleShape)
            .background(colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(start = 14.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            style = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
            color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1, softWrap = false,
        )
    }
}

/** A chat found by what was said in it: its title, and the words around the match, whoever said them. */
@Composable
private fun FoundRow(title: String, found: ChatFound, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(BottomCorner))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("found-${found.conversationId}"),
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            buildAnnotatedString {
                if (found.mine) append("You: ")
                found.snippet.forEach { p ->
                    if (p.match) withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.SemiBold)) { append(p.text) } else append(p.text)
                }
            },
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "Today", "Yesterday", "This week", then the month, with its year once it isn't this one. */
internal fun group(updatedAt: Long, today: LocalDate): String {
    val day = Instant.ofEpochMilli(updatedAt).atZone(ZoneId.systemDefault()).toLocalDate()
    return when {
        !day.isBefore(today) -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.isAfter(today.minusDays(7)) -> "This week"
        day.year == today.year -> day.month.getDisplayName(DateStyle.FULL, Locale.UK)
        else -> day.month.getDisplayName(DateStyle.FULL, Locale.UK) + " " + day.year
    }
}

/**
 * Settings and new chat on circles either side of the search bar. Typing in
 * search fades them out and lets the bar grow into their place.
 */
@Composable
private fun TopRow(query: String, onQuery: (String) -> Unit, onSettings: () -> Unit, onNewChat: () -> Unit) {
    var searching by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    BackHandler(enabled = searching) { focus.clearFocus() }
    val motion = MaterialTheme.motionScheme
    val enter = fadeIn(motion.defaultEffectsSpec()) + expandHorizontally(motion.defaultSpatialSpec())
    val exit = fadeOut(motion.fastEffectsSpec()) + shrinkHorizontally(motion.defaultSpatialSpec())

    Row(
        Modifier.fillMaxWidth().padding(start = TopInset, end = TopInset, top = TopInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(!searching, enter = enter, exit = exit) {
            Row {
                CircleButton(R.drawable.ic_settings, "Settings", onSettings)
                Spacer(Modifier.width(8.dp))
            }
        }
        SearchField(
            query, onQuery,
            Modifier.weight(1f).onFocusChanged { searching = it.isFocused },
        )
        AnimatedVisibility(!searching, enter = enter, exit = exit) {
            Row {
                Spacer(Modifier.width(8.dp))
                CircleButton(R.drawable.ic_plus, "New chat", onNewChat)
            }
        }
    }
}

/** An icon on a circle the colour of the search bar. */
@Composable
private fun CircleButton(icon: Int, contentDescription: String, onClick: () -> Unit) {
    NuoIconButton(
        icon, contentDescription, onClick,
        modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer),
    )
}

/** A pill-shaped search field on the container colour, like the user's message boxes. */
@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        modifier = modifier.fillMaxWidth(),
        decorationBox = { field ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(ControlSize)
                    .clip(CircleShape)
                    .background(colors.surfaceContainer)
                    .padding(start = 14.dp, end = if (query.isEmpty()) 16.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_search), contentDescription = null,
                    tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("Search chats", style = style.copy(color = colors.onSurfaceVariant))
                    field()
                }
                if (query.isNotEmpty()) NuoIconButton(R.drawable.ic_close, "Clear search", { onQuery("") }, tint = colors.onSurfaceVariant, iconSize = 18.dp)
            }
        },
    )
}

/**
 * One chat. The open one sits on the same pill as the selected dock item.
 * Held, it offers to rename or delete; deleting asks once more.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(title: String, computer: Boolean, selected: Boolean, onClick: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier
                .fillMaxWidth()
                .height(RowHeight)
                .clip(CircleShape)
                .background(if (selected || menu) colors.secondaryContainer else colors.surface)
                .combinedClickable(
                    onClick = onClick,
                    onLongClickLabel = "Rename or delete",
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        confirming = false
                        menu = true
                    },
                )
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (selected) colors.onSurface else colors.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // It has the calendar, the notes and the docs only, whoever writes in it.
                if (computer) {
                    Spacer(Modifier.width(10.dp))
                    Icon(painterResource(R.drawable.ic_computer), "From your computer", tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
        }
        NuoMenu(menu, onDismiss = { menu = false }) {
            if (!confirming) {
                DropdownMenuItem(text = { Text("Rename", style = MaterialTheme.typography.bodyLarge) }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Delete", style = MaterialTheme.typography.bodyLarge, color = colors.error) }, onClick = { confirming = true })
            } else {
                Text(
                    "Delete this chat for good?",
                    style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                DropdownMenuItem(text = { Text("Delete", style = MaterialTheme.typography.bodyLarge, color = colors.error) }, onClick = { menu = false; onDelete() })
                DropdownMenuItem(text = { Text("Keep it", style = MaterialTheme.typography.bodyLarge) }, onClick = { menu = false })
            }
        }
    }
}

/** A chat's title, editable in place; done on the keyboard's action or when focus leaves. */
@Composable
private fun RenameRow(title: String, onDone: (String?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var text by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(title, androidx.compose.ui.text.TextRange(0, title.length))) }
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    fun finish() {
        if (done) return
        done = true
        onDone(text.text.trim().ifEmpty { null })
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BasicTextField(
        value = text,
        onValueChange = { text = it },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences),
        keyboardActions = KeyboardActions(onDone = { finish() }),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focus)
            .onFocusChanged {
                if (focused && !it.isFocused) finish()
                focused = it.isFocused
            },
        decorationBox = { field ->
            Box(
                Modifier.fillMaxWidth().height(RowHeight).clip(CircleShape).background(colors.surfaceContainer).padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) { field() }
        },
    )
}
