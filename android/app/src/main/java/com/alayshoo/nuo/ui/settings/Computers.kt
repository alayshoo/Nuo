package com.alayshoo.nuo.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.server.Computer
import com.alayshoo.nuo.server.ComputerCode
import com.alayshoo.nuo.server.Session
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.finance.Card
import com.alayshoo.nuo.ui.finance.IconBadge
import com.alayshoo.nuo.ui.finance.Intro
import com.alayshoo.nuo.ui.finance.Line
import com.alayshoo.nuo.ui.finance.Page
import com.alayshoo.nuo.ui.finance.Section
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** While a code is up, how often the server is asked whether a computer has used it. */
private const val LookEveryMs = 2_000L

private val AddedOn = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/**
 * The computers paired with the server: a code to add one, which shows until
 * a computer has used it or it runs out, and those there are, each removed
 * with two taps.
 */
@Composable
internal fun ComputersPage(session: Session) {
    val computers = session.computers
    val code = session.computerCode
    var removing by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(code) {
        session.refreshComputers()
        while (code != null) {
            delay(LookEveryMs)
            session.refreshComputers()
        }
    }

    Page {
        item { Intro("A computer you add gets your calendar, notes and docs, and nothing else. It never has your passphrase.") }
        item {
            Card {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    if (code != null) CodeToType(code, onEnd = session::endComputerCode)
                    else AddComputer(session)
                    (session.error ?: session.computersError)?.let {
                        Spacer(Modifier.height(10.dp))
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        if (!computers.isNullOrEmpty()) {
            item { Section("Your computers") }
            item {
                Card {
                    for (c in computers) ComputerLine(
                        c,
                        removing = removing == c.id,
                        onClick = {
                            if (removing == c.id) {
                                removing = null
                                session.removeComputer(c.id)
                            } else {
                                removing = c.id
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun AddComputer(session: Session) {
    val colors = MaterialTheme.colorScheme
    Text(
        session.computerAdded?.let { "$it is paired." } ?: "Open Nuo on the computer, then get a code here to type into it.",
        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
    )
    Spacer(Modifier.height(12.dp))
    NuoButton(
        if (session.computerAdded != null) "Add another" else "Add a computer",
        onClick = session::addComputer, enabled = !session.busy,
    )
}

/** The code, large, in two halves, over how long it has left. */
@Composable
private fun CodeToType(code: ComputerCode, onEnd: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var left by remember(code) { mutableLongStateOf(code.secondsLeft()) }
    LaunchedEffect(code) {
        while (left > 0) {
            delay(500)
            left = code.secondsLeft()
        }
        onEnd()
    }
    Text(
        "Type this into Nuo on the computer:",
        style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer,
    )
    Text(
        code.code.chunked(4).joinToString(" "),
        style = MaterialTheme.typography.headlineLarge.copy(letterSpacing = 3.sp),
        color = colors.primary, textAlign = TextAlign.Center, maxLines = 1,
        // Read letter by letter, not as a word.
        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp).semantics { contentDescription = code.code.toList().joinToString(" ") },
    )
    Text(
        "Works once, for another ${left / 60}:${"%02d".format(Locale.ROOT, left % 60)}",
        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ComputerLine(c: Computer, removing: Boolean, onClick: () -> Unit) {
    val added = Instant.ofEpochMilli(c.addedAt).atZone(ZoneId.systemDefault()).format(AddedOn)
    Line(
        if (removing) "Tap again to remove ${c.name}" else c.name,
        if (removing) "It loses access to your calendar, notes and docs at once." else "Added $added",
        leading = { IconBadge(R.drawable.ic_computer) },
        onClick = onClick, onClickLabel = if (removing) "Remove" else "Remove this computer",
        warn = removing,
    )
}
