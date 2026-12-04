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
private val TileHeight = 76.dp
private val TileCorner = 22.dp
private val SetupHeight = 48.dp
private val DrawerShape = RoundedCornerShape(topEnd = Inset + TileCorner, bottomEnd = Inset + SetupHeight / 2)

private val LabelStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)

/**
 * The menu behind the burger on the Finance tab: the raw-data pages across
 * the top, the model's latest changes to the ledger, and Setup at the foot.
 */
@Composable
fun FinanceDrawer(
    records: List<Record>,
    onPage: (FinancePage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier
            .clip(DrawerShape)
            .background(colors.surface)
            .padding(Inset),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(FinancePage.Holdings, FinancePage.Transactions, FinancePage.Records).forEach { page ->
                Column(
                    Modifier
                        .weight(1f)
                        .height(TileHeight)
                        .clip(RoundedCornerShape(TileCorner))
                        .background(colors.surfaceContainer)
                        .clickable { onPage(page) }
                        .padding(top = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(painterResource(page.icon), null, tint = colors.onSecondaryContainer)
                    Spacer(Modifier.height(6.dp))
                    Text(page.title, style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1)
                }
            }
        }

        Text(
            "Latest changes", style = LabelStyle, color = colors.primary,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 6.dp),
        )
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
        ) {
            records.forEach { r ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { onPage(FinancePage.Records) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        r.summary, style = MaterialTheme.typography.bodyMedium,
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

        Row(
            Modifier
                .fillMaxWidth()
                .height(SetupHeight)
                .clip(CircleShape)
                .background(colors.surfaceContainer)
                .clickable { onPage(FinancePage.Setup) }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_settings), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text("Setup", style = MaterialTheme.typography.bodyLarge, color = colors.onSecondaryContainer)
        }
    }
}
