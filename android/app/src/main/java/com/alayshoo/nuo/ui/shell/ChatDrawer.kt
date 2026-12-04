package com.alayshoo.nuo.ui.shell

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.ui.theme.Poppins
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.chat.ChatSummary
import com.alayshoo.nuo.ui.components.NuoIconButton

// The menu's corners are drawn from its contents rather than the screen's:
// each one shares a centre with the control nearest it.
private val TopInset = 12.dp
private val ControlSize = 48.dp
private val ListInset = 12.dp
private val RowHeight = 40.dp

/** Top right: centred on the new-chat button. */
private val TopCorner = TopInset + ControlSize / 2

/** Bottom right: centred on the end cap of a chat row's pill. */
private val BottomCorner = ListInset + RowHeight / 2

/** Square on the left, where the menu meets the screen's edge. */
private val MenuShape = RoundedCornerShape(topEnd = TopCorner, bottomEnd = BottomCorner)

/** Candidate styles for the "Today", "Yesterday" labels, under review. */
enum class GroupLabel { Current, TrackedCaps, SectionTitle, Display, TealCaps }

@Composable
private fun groupLabelStyle(option: GroupLabel): Pair<TextStyle, Color> {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    val caps = type.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp, letterSpacing = 1.1.sp)
    return when (option) {
        GroupLabel.Current -> type.labelMedium to colors.onSurfaceVariant
        GroupLabel.TrackedCaps -> caps to colors.onSurfaceVariant
        GroupLabel.SectionTitle -> type.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp) to colors.onSurface
        GroupLabel.Display -> TextStyle(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold, fontSize = 13.sp) to colors.primary
        GroupLabel.TealCaps -> caps to colors.secondary
    }
}

/**
 * The menu behind the burger: settings, search and a new chat across the
 * top, then past chats grouped by when they happened.
 */
@Composable
fun ChatDrawer(
    chats: List<ChatSummary>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onNewChat: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
    groupLabel: GroupLabel = GroupLabel.Current,
) {
    val (labelStyle, labelColor) = groupLabelStyle(groupLabel)
    val upper = groupLabel == GroupLabel.TrackedCaps || groupLabel == GroupLabel.TealCaps
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(chats, query) {
        if (query.isBlank()) chats else chats.filter { it.title.contains(query.trim(), ignoreCase = true) }
    }

    Column(
        modifier
            .clip(MenuShape)
            .background(colors.surface)
            .imePadding(),
    ) {
        TopRow(query, { query = it }, onSettings, onNewChat)

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = ListInset, end = ListInset, top = 4.dp, bottom = ListInset),
        ) {
            if (shown.isEmpty()) {
                item {
                    Text(
                        "No chats match",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                    )
                }
            }
            shown.groupBy { it.group }.forEach { (group, inGroup) ->
                item(key = "group-$group") {
                    Text(
                        if (upper) group.uppercase() else group,
                        style = labelStyle,
                        color = labelColor,
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp),
                    )
                }
                items(inGroup, key = { it.id }) { chat ->
                    ChatRow(chat.title, chat.id == selected, onClick = { onSelect(chat.id) })
                }
            }
        }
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
                    .padding(start = 14.dp, end = 16.dp),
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
            }
        },
    )
}

/** One chat. The open one sits on the same pill as the selected dock item. */
@Composable
private fun ChatRow(title: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) colors.onSurface else colors.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

