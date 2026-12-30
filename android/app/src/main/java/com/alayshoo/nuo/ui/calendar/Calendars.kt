package com.alayshoo.nuo.ui.calendar

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.ui.chat.ActionPill
import com.alayshoo.nuo.ui.chat.ConfirmPill
import com.alayshoo.nuo.ui.chat.FieldLabel
import com.alayshoo.nuo.ui.chat.MemoryField
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.components.TopBarBottom
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Section

/** An .ics file picked to import: its name, what it holds, and how many events that is. */
class PickedIcs(val name: String, val text: String) {
    val events: Int = Regex("^BEGIN:VEVENT", RegexOption.MULTILINE).findAll(text).count()

    /** What its event is called, when it holds just one: an invitation's file is only ever "invite.ics". */
    val only: String? = if (events != 1) null else text.substringAfter("BEGIN:VEVENT").substringBefore("END:VEVENT")
        // Long lines are folded onto the next, which starts with a space.
        .replace(Regex("\\r?\\n[ \\t]"), "").lineSequence()
        .firstOrNull { it.startsWith("SUMMARY:") || it.startsWith("SUMMARY;") }
        ?.let { Regex("^SUMMARY(?:;[^:\"]*(?:\"[^\"]*\"[^:\"]*)*)?:(.*)$").find(it)?.groupValues?.get(1) }
        ?.replace(Regex("\\\\([nN,;\\\\])")) { m -> if (m.groupValues[1].lowercase() == "n") " " else m.groupValues[1] }
        ?.trim()?.ifEmpty { null }

    /** The file's name without its extension, as a new calendar's name. */
    val title: String get() = name.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim().ifEmpty { "Imported" }
}

/** An import under way: the file, where its events go, and how it's going. */
class IcsImport {
    var file by mutableStateOf<PickedIcs?>(null)
        private set
    /** Where the events go: null is a new calendar named after the file. */
    var into by mutableStateOf<Long?>(null)
    /** Whether [into] was picked by hand, and so stays. */
    var chosen by mutableStateOf(false)
    /** A new calendar's colour; null until picked. */
    var tint by mutableStateOf<EventTint?>(null)
    var busy by mutableStateOf(false)
    var done by mutableStateOf(false)
    var problem by mutableStateOf<String?>(null)

    fun pick(f: PickedIcs) { file = f; problem = if (f.events == 0) "There are no events in that file." else null }

    companion object {
        /** A file another app opened or shared with Nuo; null when it couldn't be read. */
        fun opened(f: PickedIcs?) = IcsImport().apply {
            if (f != null) pick(f) else problem = "Nuo couldn't read that file. Save it to ${com.alayshoo.nuo.server.ThisDevice}, then choose it here."
        }
    }
}

/**
 * What the calendars page does with the calendars: whoever holds them (the
 * server, or the stand-ins in the screenshots) carries it out. Each call
 * that can fail reports back with why, or null once it's done.
 */
interface CalendarActions {
    fun create(name: String, tint: EventTint, done: (String?) -> Unit)
    fun subscribe(url: String, name: String, tint: EventTint, done: (String?) -> Unit)
    /** Adds the file's events to calendar [into], or to a new one called [name] when it's null. */
    fun import(file: PickedIcs, into: Long?, name: String, tint: EventTint, done: (String?) -> Unit)
    /** The countries whose public holidays can be added, or why they can't be told. */
    fun holidayCountries(done: (List<HolidayCountry>?, String?) -> Unit)
    fun change(cal: Cal, done: (String?) -> Unit)
    fun refresh(id: Long, done: (String?) -> Unit)
    fun remove(id: Long, done: (String?) -> Unit)
    /** Moves every event of calendar [from] into [into], one of Nuo's own, and removes [from]. */
    fun merge(from: Long, into: Long, done: (String?) -> Unit)
    /** Opens the phone's file picker; [picked] gets the file, or null when nothing was chosen. */
    fun chooseFile(picked: (PickedIcs?) -> Unit)
}

/**
 * The calendars, from the Calendar menu: Nuo's own, the links it fetches,
 * and the ways to add one: a new calendar, a calendar's address, or an
 * .ics file. A calendar opens to change its name and colour, refresh a
 * link, merge it into another, or remove it.
 */
@Composable
fun CalendarsScreen(calendars: List<Cal>, actions: CalendarActions, now: Long, onBack: () -> Unit, modifier: Modifier = Modifier,
    /** Whether the Home Screen widget leaves titles out; null where there's no widget to set. */
    widgetHides: Boolean? = null,
    onWidgetHides: (Boolean) -> Unit = {},
    /** A file from another app: the page opens on importing it, and leaves once that's done. */
    opened: IcsImport? = null,
) {
    // "" is the list; "new", "link" and "file" add one; "holidays" picks countries; "c<id>" is one calendar, and "m<id>" merges it into another.
    var at by rememberSaveable { mutableStateOf(if (opened != null) "file" else "") }
    LaunchedEffect(opened) { if (opened != null) at = "file" }
    val back = { if (at.isEmpty() || (at == "file" && opened != null)) onBack() else at = if (at.startsWith("m")) "c" + at.drop(1) else "" }
    BackHandler { back() }
    // Something finished: back to the list, if that isn't where the user already went.
    val done = { at = "" }
    // The calendar whose page is up is gone, merged or removed: nothing is left to show there.
    val gone = calendars.isNotEmpty() && Regex("[cm]-?\\d+").matches(at) && calendars.none { "${it.id}" == at.drop(1) }
    LaunchedEffect(gone) { if (gone) at = "" }
    AnimatedContent(
        targetState = at,
        transitionSpec = {
            fun depth(page: String) = if (page.isEmpty()) 0 else if (page.startsWith("m")) 2 else 1
            val dir = if (depth(targetState) > depth(initialState)) 1 else -1
            val slide = spring<IntOffset>(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow)
            (fadeIn() + slideInHorizontally(slide) { dir * it / 10 }) togetherWith (fadeOut() + slideOutHorizontally(slide) { -dir * it / 10 })
        },
        modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
        label = "calendars",
    ) { page ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
            when {
                page.isEmpty() -> CalendarList(calendars, now, widgetHides, onWidgetHides, onOpen = { at = it })
                page == "new" -> NewCalendar(calendars, actions, done)
                page == "link" -> NewLink(calendars, actions, done)
                page == "holidays" -> Holidays(calendars, actions)
                page == "file" -> ImportFile(calendars, actions, opened) { if (opened != null) onBack() else at = "" }
                page.startsWith("m") -> calendars.firstOrNull { "m${it.id}" == page }?.let { MergeCalendar(it, calendars, actions, done) }
                else -> calendars.firstOrNull { "c${it.id}" == page }?.let { c ->
                    CalendarPage(c, now, actions, onMerge = { at = "m${c.id}" }.takeIf { mergeTargets(c, calendars).isNotEmpty() }, onDone = done)
                }
            }
            NuoTopBar(
                title = when (page) {
                    "" -> "Calendars"
                    "new" -> "New calendar"
                    "link" -> "Add a calendar link"
                    "file" -> "Import a file"
                    "holidays" -> "Public holidays"
                    else -> if (page.startsWith("m")) "Merge calendar" else calendars.firstOrNull { "c${it.id}" == page }?.name ?: "Calendar"
                },
                onOpenMenu = back,
                icon = R.drawable.ic_back, iconDescription = "Back",
            )
        }
    }
}

@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

@Composable
private fun CalendarList(calendars: List<Cal>, now: Long, widgetHides: Boolean?, onWidgetHides: (Boolean) -> Unit, onOpen: (String) -> Unit) {
    Page {
        Intro("Nuo's own calendars hold what you add here and what Nuo adds for you. A link's calendar is fetched from its address every hour and only read.")
        val own = calendars.filter { !it.readOnly }
        val links = calendars.filter { it.readOnly && it.holidaysOf == null }
        if (own.isNotEmpty()) {
            Section("Nuo's calendars")
            Card { own.forEach { CalendarRow(it, now) { onOpen("c${it.id}") } } }
        }
        if (links.isNotEmpty()) {
            Section("From links")
            Card { links.forEach { CalendarRow(it, now) { onOpen("c${it.id}") } } }
        }
        Section("Public holidays")
        Card { HolidaysRow(calendars.mapNotNull { it.holidaysOf }) { onOpen("holidays") } }
        Section("Add a calendar")
        Card {
            AddRow(R.drawable.ic_plus, "New calendar", "Empty, for you and Nuo to fill") { onOpen("new") }
            AddRow(R.drawable.ic_link, "Add a calendar link", "Google, Apple, Outlook or Proton, kept up to date") { onOpen("link") }
            AddRow(R.drawable.ic_file, "Import an .ics file", "A copy of its events, yours to change") { onOpen("file") }
        }
        if (widgetHides != null) {
            Section("Home Screen widget")
            Card { HideTitlesRow(widgetHides, onWidgetHides) }
            Intro("The widget can be read without unlocking Nuo, by anyone holding your unlocked phone. It keeps today and the next two weeks, without places or notes, and leaves hidden calendars out.")
        }
    }
}

/** A calendar's colour, as a small rounded square. */
@Composable
private fun CalSwatch(tint: EventTint, size: androidx.compose.ui.unit.Dp = 22.dp) =
    Box(Modifier.size(size).clip(RoundedCornerShape(7.dp)).background(tint.color))

@Composable
private fun CalendarRow(c: Cal, now: Long, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp).testTag("calendar-row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CalSwatch(c.tint)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(c.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle(c, now), style = MaterialTheme.typography.bodySmall,
                color = if (c.error != null) colors.error else colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (c.hidden) Icon(painterResource(R.drawable.ic_eye_off), "Hidden", tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).size(18.dp))
        Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).size(18.dp))
    }
}

/** The countries whose holidays show, and the way to pick them. */
@Composable
private fun HolidaysRow(countries: List<String>, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp).testTag("holidays-row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CalSwatch(EventTint.Holiday)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                when (countries.size) { 0 -> "Choose countries"; 1 -> "1 country"; else -> "${countries.size} countries" },
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface,
            )
            Text(
                if (countries.isEmpty()) "Their holidays show in the calendar by themselves" else countries.map(::countryName).sorted().joinToString(", "),
                style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(painterResource(R.drawable.ic_chevron), null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp).size(18.dp))
    }
}

private fun events(n: Int) = if (n == 1) "1 event" else "$n events"

/** "21 events", "Refreshed 12 minutes ago", or what went wrong. */
private fun subtitle(c: Cal, now: Long): String = when {
    c.error != null -> "Couldn't refresh  ·  ${ago(c.refreshedAt, now)}"
    c.readOnly -> "${events(c.count)}  ·  refreshed ${ago(c.refreshedAt, now)}"
    else -> events(c.count)
}

/** "just now", "12 minutes ago", "3 hours ago", "2 days ago", "never". */
internal fun ago(at: Long?, now: Long): String {
    if (at == null) return "never"
    val m = ((now - at) / 60_000).coerceAtLeast(0)
    return when {
        m < 1 -> "just now"
        m < 60 -> "$m minute${if (m == 1L) "" else "s"} ago"
        m < 48 * 60 -> (m / 60).let { "$it hour${if (it == 1L) "" else "s"} ago" }
        else -> "${m / (24 * 60)} days ago"
    }
}

@Composable
private fun AddRow(icon: Int, title: String, sub: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surfaceContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
        }
    }
}

@Composable
private fun HideTitlesRow(on: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surfaceContainer), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_eye_off), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("Hide titles", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            Text("Shows only \"Busy\" and the time", style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer)
        }
        Spacer(Modifier.width(12.dp))
        androidx.compose.material3.Switch(
            checked = on, onCheckedChange = null,
            colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = colors.primary, checkedThumbColor = colors.onPrimary, uncheckedTrackColor = colors.surfaceContainer, uncheckedBorderColor = colors.onSurfaceVariant.copy(alpha = 0.5f)),
        )
    }
}

/** Every colour at once, one tap. */
@Composable
private fun Colours(tint: EventTint, onTint: (EventTint) -> Unit) {
    FieldLabel("Colour")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        EventTint.choices.forEach { t -> Swatch(t, on = t == tint) { onTint(t) } }
    }
}

/** A colour the other calendars don't use yet, when there is one. */
private fun freeTint(calendars: List<Cal>): EventTint =
    EventTint.choices.firstOrNull { t -> calendars.none { it.tint == t } } ?: EventTint.Lavender

@Composable
private fun Problem(text: String?) {
    if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun NewCalendar(calendars: List<Cal>, actions: CalendarActions, onDone: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var tint by rememberSaveable { mutableStateOf(freeTint(calendars)) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    Page {
        Column {
            FieldLabel("Name")
            MemoryField(name, { name = it.take(60) }, "Family, Gym, Trips…", singleLine = true, tag = "calendar-name", capitalization = KeyboardCapitalization.Words)
            Colours(tint) { tint = it }
        }
        Spacer(Modifier.height(4.dp))
        Problem(problem)
        ActionPill(if (busy) "Adding…" else "Add calendar", primary = true, enabled = name.isNotBlank() && !busy) {
            busy = true
            actions.create(name.trim(), tint) { busy = false; problem = it; if (it == null) onDone() }
        }
    }
}

/** A name as it's searched: no accents, no case. */
private fun plain(s: String) = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()

/**
 * Every country, to tick those whose public holidays show. The ones ticked
 * when the page opened come first, then the phone's own; a tick adds the
 * country's calendar right away, and clearing it takes it out.
 */
@Composable
private fun Holidays(calendars: List<Cal>, actions: CalendarActions) {
    val colors = MaterialTheme.colorScheme
    var countries by remember { mutableStateOf<List<HolidayCountry>?>(null) }
    var search by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    // Being added or taken out: shown as it will be, and not tapped again until the calendars say the same.
    // Saving it isn't enough: they're fetched again after that, and until then would show it as it was.
    var busy by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    val chosen = calendars.filter { it.holidaysOf != null }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val first = chosen.map { it.holidaysOf }.toSet()
        val here = java.util.Locale.getDefault().country
        actions.holidayCountries { list, why ->
            // One the server's table has since lost can still be taken out.
            val gone = first.filterNotNull().filter { code -> list?.none { it.code == code } == true }.map { HolidayCountry(it, countryName(it)) }
            countries = list?.plus(gone)?.sortedBy { if (it.code in first) 0 else if (it.code == here) 1 else 2 }
            problem = why
        }
    }
    val codes = chosen.mapNotNull { it.holidaysOf }.toSet()
    androidx.compose.runtime.LaunchedEffect(codes, busy) { busy = busy.filter { (code, on) -> (code in codes) != on } }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    // Said at the top, so go there.
    androidx.compose.runtime.LaunchedEffect(problem) { if (problem != null) list.animateScrollToItem(0) }
    val found = countries.orEmpty().filter { plain(it.name).contains(plain(search.trim())) }
    androidx.compose.foundation.lazy.LazyColumn(
        Modifier.fillMaxSize().testTag("countries"),
        state = list,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = TopBarBottom, bottom = 32.dp),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Intro("Pick as many countries as you like. Their national holidays show in the calendar in a deep teal-green, a colour nothing else has. Regional holidays aren't included.")
                MemoryField(search, { search = it }, "Search countries", singleLine = true, tag = "country-search", capitalization = KeyboardCapitalization.Words)
                Problem(problem)
                Spacer(Modifier.height(4.dp))
            }
        }
        if (countries != null && found.isEmpty()) item {
            Text("No country by that name.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(found.size, key = { found[it].code }) { i ->
            val c = found[i]
            val cal = chosen.firstOrNull { it.holidaysOf == c.code }
            CountryRow(c, busy[c.code] ?: (cal != null), enabled = c.code !in busy) { on ->
                busy = busy + (c.code to on)
                problem = null
                val done = { why: String? -> if (why != null) { busy = busy - c.code; problem = why } }
                if (on) actions.subscribe(HolidayScheme + c.code, c.calendar, EventTint.Holiday, done)
                else if (cal != null) actions.remove(cal.id, done)
                else busy = busy - c.code
            }
        }
    }
}

@Composable
private fun CountryRow(c: HolidayCountry, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).toggleable(on, enabled = enabled, role = Role.Checkbox, onValueChange = onChange).padding(horizontal = 12.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(flag(c.code), style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.width(14.dp))
        Text(c.name, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(
            Modifier.padding(start = 8.dp).size(24.dp).clip(RoundedCornerShape(7.dp)).background(if (on) EventTint.Holiday.color else androidx.compose.ui.graphics.Color.Transparent)
                .border(2.dp, if (on) EventTint.Holiday.color else colors.onSurfaceVariant.copy(alpha = 0.6f), RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center,
        ) { if (on) Icon(painterResource(R.drawable.ic_check), null, tint = EventTint.Holiday.onFill(), modifier = Modifier.size(16.dp)) }
    }
}

@Composable
private fun NewLink(calendars: List<Cal>, actions: CalendarActions, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var url by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    var tint by rememberSaveable { mutableStateOf(freeTint(calendars)) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val looksRight = url.trim().let { it.startsWith("https://") || it.startsWith("http://") || it.startsWith("webcal://") }
    Page {
        Intro("Paste the calendar's private address in iCal format. Nuo fetches it now and every hour after; its events show here but can only be changed where they come from.")
        Column {
            FieldLabel("Address")
            MemoryField(url, { url = it.trim() }, "https://… or webcal://…", singleLine = true, tag = "calendar-url", capitalization = KeyboardCapitalization.None, mono = true)
            FieldLabel("Name")
            MemoryField(name, { name = it.take(60) }, "The calendar's own name, if left empty", singleLine = true, tag = "calendar-name", capitalization = KeyboardCapitalization.Words)
            Colours(tint) { tint = it }
        }
        Card {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Where to find it", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                Where("Google", "Settings, your calendar, then Secret address in iCal format.")
                Where("Apple", "Share the calendar as a public calendar and copy its link.")
                Where("Outlook", "Settings, Shared calendars, then Publish a calendar and copy the ICS link.")
                Where("Proton", "Share the calendar with a link and copy it.")
            }
        }
        Problem(problem)
        ActionPill(if (busy) "Fetching…" else "Add calendar", primary = true, enabled = looksRight && !busy) {
            busy = true
            actions.subscribe(url.trim(), name.trim(), tint) { busy = false; problem = it; if (it == null) onDone() }
        }
    }
}

@Composable
private fun Where(app: String, how: String) {
    val colors = MaterialTheme.colorScheme
    Row {
        Text(app, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, modifier = Modifier.width(72.dp))
        Text(how, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer)
    }
}

@Composable
private fun ImportFile(calendars: List<Cal>, actions: CalendarActions, opened: IcsImport?, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val s = remember(opened) { opened ?: IcsImport() }
    // One event from another app, such as an invitation, belongs with the others rather than in a calendar of its own.
    // Decided again once the calendars come, when the file opened the app before them.
    LaunchedEffect(s, s.file, calendars.any { !it.readOnly }) {
        if (opened != null && !s.chosen) s.into = if (s.file?.events == 1) calendars.firstOrNull { !it.readOnly }?.id else null
    }
    LaunchedEffect(s.done) { if (s.done) onDone() }
    val tint = s.tint ?: remember { freeTint(calendars) }
    Page {
        Intro("Nuo copies the file's events in. They're yours from then on: change them here or ask Nuo to, as with any of Nuo's calendars.")
        val f = s.file
        if (f == null) {
            ActionPill("Choose a file", primary = true, enabled = true) { actions.chooseFile { if (it != null) s.pick(it) } }
        } else {
            Card {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surfaceContainer), contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.ic_file), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(19.dp))
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.only ?: f.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (f.only != null) "${events(f.events)}  ·  ${f.name}" else events(f.events), style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(
                        "Change", style = MaterialTheme.typography.labelLarge, color = colors.primary,
                        modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) { actions.chooseFile { if (it != null) s.pick(it) } }.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            Section("Add them to")
            Card {
                Choice("A new calendar, ${f.title}", null, s.into == null, tint) { s.into = null; s.chosen = true }
                calendars.filter { !it.readOnly }.forEach { c -> Choice(c.name, c.id, s.into == c.id, c.tint) { s.into = c.id; s.chosen = true } }
            }
            if (s.into == null) Column { Colours(tint) { s.tint = it } }
        }
        Problem(s.problem)
        if (f != null) ActionPill(if (s.busy) "Importing…" else "Import ${events(f.events)}", primary = true, enabled = f.events > 0 && !s.busy && !s.done) {
            s.busy = true
            actions.import(f, s.into, f.title, tint) { s.busy = false; s.problem = it; s.done = it == null }
        }
    }
}

@Composable
private fun Choice(label: String, @Suppress("UNUSED_PARAMETER") id: Long?, on: Boolean, tint: EventTint, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.RadioButton, onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CalSwatch(tint, 18.dp)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(
            Modifier.size(22.dp).clip(CircleShape).border(2.dp, if (on) colors.primary else colors.onSurfaceVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) { if (on) Box(Modifier.size(12.dp).clip(CircleShape).background(colors.primary)) }
    }
}

/** The calendars [c] can be merged into: Nuo's own but itself. A country's holidays stay on their own. */
private fun mergeTargets(c: Cal, calendars: List<Cal>): List<Cal> =
    if (c.holidaysOf != null) emptyList() else calendars.filter { !it.readOnly && it.id != c.id }

/** Picks the calendar [c]'s events go to; [c] itself goes once they have. */
@Composable
private fun MergeCalendar(c: Cal, calendars: List<Cal>, actions: CalendarActions, onDone: () -> Unit) {
    val targets = mergeTargets(c, calendars)
    var picked by rememberSaveable(c.id) { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // With only one to choose, it's chosen.
    val into = targets.firstOrNull { it.id == picked } ?: targets.singleOrNull()
    Page {
        Intro(
            if (c.readOnly) "The events of ${c.name} move to the calendar you pick, yours to change from then on. Nuo stops fetching the link, so what changes where it comes from no longer shows here."
            else "The events of ${c.name} move to the calendar you pick, and ${c.name} is removed.",
        )
        Card {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                CalSwatch(c.tint)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(c.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(events(c.count), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
        }
        Section("Merge into")
        Card { targets.forEach { t -> Choice(t.name, t.id, t.id == into?.id, t.tint) { if (!busy) picked = t.id } } }
        Intro(
            "They take its colour, except those with one of their own. " +
                (if (into?.hidden == true) "${into.name} is hidden, so they will be too. " else if (c.hidden && into != null) "They show again, and remind you: ${into.name} isn't hidden. " else "") + "This can't be undone.",
        )
        Problem(problem)
        ActionPill(if (busy) "Merging…" else if (into == null) "Merge" else "Merge into ${into.name}", primary = true, enabled = into != null && !busy) {
            if (into != null) {
                busy = true
                problem = null
                actions.merge(c.id, into.id) { busy = false; problem = it; if (it == null) onDone() }
            }
        }
    }
}

/** One calendar: its name and colour, a link's address and freshness, and the ways to merge it into another ([onMerge], null when there's none) or remove it. */
@Composable
private fun CalendarPage(c: Cal, now: Long, actions: CalendarActions, onMerge: (() -> Unit)?, onDone: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var name by rememberSaveable(c.id) { mutableStateOf(c.name) }
    var tint by rememberSaveable(c.id) { mutableStateOf(c.tint) }
    var refreshing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val changed = name.trim() != c.name || tint != c.tint
    Page {
        Column {
            FieldLabel("Name")
            MemoryField(name, { name = it.take(60) }, "A name", singleLine = true, tag = "calendar-name", capitalization = KeyboardCapitalization.Words)
            Colours(tint) { tint = it }
        }
        if (c.readOnly) {
            Section("Link")
            Card {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        c.url.orEmpty(), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                        color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${events(c.count)}  ·  refreshed ${ago(c.refreshedAt, now)}, and every hour",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSecondaryContainer,
                    )
                    c.error?.let { Text("The last refresh didn't work: $it", style = MaterialTheme.typography.bodySmall, color = colors.error) }
                }
            }
            ActionPill(if (refreshing) "Refreshing…" else "Refresh now", primary = false, enabled = !refreshing) {
                refreshing = true
                actions.refresh(c.id) { refreshing = false; problem = it }
            }
        } else {
            Text(events(c.count), style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, modifier = Modifier.padding(horizontal = 4.dp))
        }
        Problem(problem)
        ActionPill("Save", primary = true, enabled = changed && name.isNotBlank()) {
            actions.change(c.copy(name = name.trim(), tint = tint)) { problem = it; if (it == null) onDone() }
        }
        Spacer(Modifier.height(8.dp))
        if (onMerge != null) ActionPill("Merge into another calendar", primary = false, enabled = true, onClick = onMerge)
        ConfirmPill(
            "Remove calendar",
            if (c.readOnly) "Its events go from Nuo, not from where they come from." else "Its ${events(c.count)} go too.",
            enabled = true,
        ) { actions.remove(c.id) { problem = it; if (it == null) onDone() } }
    }
}

/**
 * Calendars kept on the phone, in [calendars], for while there's no server
 * to keep them: a link is added as if fetched, with nothing in it yet, and
 * a file's events are counted in. [choose] opens the file picker.
 */
class PhoneCalendars(
    val calendars: androidx.compose.runtime.snapshots.SnapshotStateList<Cal>,
    private val now: () -> Long,
    private val choose: ((PickedIcs?) -> Unit) -> Unit,
) : CalendarActions {
    private fun next() = (calendars.maxOfOrNull { it.id } ?: 0L) + 1

    override fun create(name: String, tint: EventTint, done: (String?) -> Unit) {
        calendars += Cal(next(), name, tint); done(null)
    }

    override fun subscribe(url: String, name: String, tint: EventTint, done: (String?) -> Unit) {
        val shown = name.ifEmpty { url.substringAfterLast('/').substringBeforeLast('.').ifEmpty { "Calendar" } }
        calendars += Cal(next(), shown, tint, Cal.Kind.Link, url, now()); done(null)
    }

    override fun holidayCountries(done: (List<HolidayCountry>?, String?) -> Unit) = done(DemoCalendar.holidayCountries, null)

    override fun import(file: PickedIcs, into: Long?, name: String, tint: EventTint, done: (String?) -> Unit) {
        if (into == null) calendars += Cal(next(), name, tint, count = file.events)
        else calendars.indexOfFirst { it.id == into }.takeIf { it >= 0 }?.let { calendars[it] = calendars[it].copy(count = calendars[it].count + file.events) }
        done(null)
    }

    override fun change(cal: Cal, done: (String?) -> Unit) {
        calendars.indexOfFirst { it.id == cal.id }.takeIf { it >= 0 }?.let { calendars[it] = cal }; done(null)
    }

    override fun refresh(id: Long, done: (String?) -> Unit) {
        calendars.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { calendars[it] = calendars[it].copy(refreshedAt = now(), error = null) }; done(null)
    }

    override fun remove(id: Long, done: (String?) -> Unit) {
        calendars.removeAll { it.id == id }; done(null)
    }

    override fun merge(from: Long, into: Long, done: (String?) -> Unit) {
        val moved = calendars.firstOrNull { it.id == from }?.count ?: 0
        calendars.indexOfFirst { it.id == into }.takeIf { it >= 0 }?.let { calendars[it] = calendars[it].copy(count = calendars[it].count + moved) }
        calendars.removeAll { it.id == from }; done(null)
    }

    override fun chooseFile(picked: (PickedIcs?) -> Unit) = choose(picked)

    fun toggle(c: Cal) {
        calendars.indexOfFirst { it.id == c.id }.takeIf { it >= 0 }?.let { calendars[it] = calendars[it].copy(hidden = !calendars[it].hidden) }
    }
}
