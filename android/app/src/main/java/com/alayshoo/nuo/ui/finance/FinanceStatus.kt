package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.server.FinanceState
import com.alayshoo.nuo.ui.components.NuoButton
import com.alayshoo.nuo.ui.components.NuoTopBar
import com.alayshoo.nuo.ui.nuo.NuoBall
import com.alayshoo.nuo.ui.nuo.NuoMood

/**
 * The Finance tab before there is anything to chart: the ledger on its way,
 * the server out of reach, or a ledger with nothing in it yet.
 */
@Composable
fun FinanceStatus(state: FinanceState, onOpenMenu: () -> Unit, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        ) {
            NuoBall(if (state == FinanceState.Loading) NuoMood.Working else NuoMood.Idle, size = 52.dp, seed = 3)
            Spacer(Modifier.height(28.dp))
            val (title, body) = when (state) {
                FinanceState.Loading -> "Fetching your ledger" to "From your server, over the tailnet."
                is FinanceState.Failed -> "Couldn't get your ledger" to state.message
                is FinanceState.Loaded -> "Nothing here yet" to "Your ledger is empty. To bring in what's in Strata, export an encrypted backup from Strata's Setup and import it on the server:"
            }
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.onSurface, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = colors.onSecondaryContainer, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 340.dp))
            if (state is FinanceState.Loaded) {
                Spacer(Modifier.height(14.dp))
                Text(
                    "nuo-server import-strata backup.bin",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    color = colors.onSurface,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(colors.surfaceContainer).padding(horizontal = 14.dp, vertical = 10.dp),
                )
                Spacer(Modifier.height(10.dp))
                Text("Goals work already, from the menu.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            if (state !is FinanceState.Loading) {
                Spacer(Modifier.height(28.dp))
                NuoButton(if (state is FinanceState.Loaded) "Check again" else "Try again", onRetry, Modifier.widthIn(max = 240.dp).fillMaxWidth())
            }
        }
        NuoTopBar(title = "Finance", onOpenMenu = onOpenMenu)
    }
}
