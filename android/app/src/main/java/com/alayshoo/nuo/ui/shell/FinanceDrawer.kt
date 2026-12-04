package com.alayshoo.nuo.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Record
import com.alayshoo.nuo.finance.Analytics
import com.alayshoo.nuo.finance.DemoLedger
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Period
import com.alayshoo.nuo.finance.moneyShort
import androidx.compose.runtime.remember
import com.alayshoo.nuo.finance.shortDate
import com.alayshoo.nuo.ui.theme.Poppins

/** The Finance pages reachable from the menu. */
enum class FinancePage(val title: String, val icon: Int) {
    Holdings("Holdings", R.drawable.ic_holdings),
    Transactions("Transactions", R.drawable.ic_transactions),
    Records("Records", R.drawable.ic_records),
    Setup("Setup", R.drawable.ic_settings),
}

// Corners share a centre with the control nearest them, as in the chat menu.
private val Inset = 12.dp
private val PageRowHeight = 52.dp
private val RowHeight = 44.dp
private val TileCorner = 22.dp
private val SetupHeight = 48.dp
private val DrawerShape = RoundedCornerShape(topEnd = Inset + PageRowHeight / 2, bottomEnd = Inset + SetupHeight / 2)

private val TileTitle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp)
private val LabelStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * The menu behind the burger on the Finance tab. Overview is the dashboard;
 * the tiles open the raw data behind it (each with a figure, so the menu
 * already says something); then the model's latest changes to the ledger,
 * which open Records; and Setup at the foot.
 */
@Composable
fun FinanceDrawer(
    records: List<Record>,
    current: FinancePage?,
    onPage: (FinancePage) -> Unit,
    onHome: () -> Unit,
    modifier: Modifier = Modifier,
    ledger: Ledger = DemoLedger.ledger,
) {
    val colors = MaterialTheme.colorScheme
    val glance = remember(ledger) { Analytics(ledger, Period.All) }
    val thisMonth = remember(ledger) { ledger.transactions.count { it.date.withDayOfMonth(1) == ledger.today.withDayOfMonth(1) } }
    Column(
        modifier
            .clip(DrawerShape)
            .background(colors.surface)
            .padding(Inset),
    ) {
        // Back to the dashboard: the pill the selected chat sits on in the chat menu.
        Row(
            Modifier
                .fillMaxWidth()
                .height(PageRowHeight)
                .clip(CircleShape)
                .background(if (current == null) colors.secondaryContainer else colors.surface)
                .clickable(onClick = onHome)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_tab_finance), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text("Overview", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
        }

        Spacer(Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                FinancePage.Holdings to moneyShort(glance.netWorthNow),
                FinancePage.Transactions to "$thisMonth this month",
                FinancePage.Records to "${records.count { !it.reverted }} changes",
            ).forEach { (page, figure) ->
                val on = current == page
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(PageRowHeight)
                        .clip(CircleShape)
                        .background(if (on) colors.secondaryContainer else colors.surfaceContainer)
                        .clickable { onPage(page) }
                        .padding(start = 16.dp, end = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(page.icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(14.dp))
                    Text(page.title, style = TileTitle, color = colors.onSurface, modifier = Modifier.weight(1f), maxLines = 1)
                    Text(figure, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1)
                }
            }
        }
        Text(
            "Latest changes by Nuo", style = LabelStyle, color = colors.primary,
            modifier = Modifier.padding(start = 14.dp, top = 18.dp, bottom = 4.dp),
        )
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            records.sortedByDescending { it.at }.forEach { r ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { onPage(FinancePage.Records) }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        painterResource(if (r.removed > 0) R.drawable.ic_minus else if (r.edited > 0) R.drawable.ic_edit else R.drawable.ic_plus),
                        null, tint = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(18.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            r.summary, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = if (r.reverted) colors.onSurfaceVariant else colors.onSurface,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            shortDate(r.at.toLocalDate()) + if (r.reverted) "  ·  Reverted" else "",
                            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .height(SetupHeight)
                .clip(CircleShape)
                .background(if (current == FinancePage.Setup) colors.secondaryContainer else colors.surfaceContainer)
                .clickable { onPage(FinancePage.Setup) }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_settings), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text("Setup", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            }
            Spacer(Modifier.weight(1f))
            Text("Institutions, classes, categories", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
        }
    }
}
