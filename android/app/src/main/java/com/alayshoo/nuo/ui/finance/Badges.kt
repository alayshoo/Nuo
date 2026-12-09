package com.alayshoo.nuo.ui.finance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R
import com.alayshoo.nuo.finance.Ledger
import com.alayshoo.nuo.finance.Metric
import com.alayshoo.nuo.ui.theme.Poppins

/** A hue's own colour on a soft tint of itself: marks an asset class or a category. */
@Composable
fun HueBadge(color: Color, size: Dp = 36.dp) {
    Box(
        Modifier.size(size).clip(CircleShape).background(color.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(size * 0.32f).clip(CircleShape).background(color))
    }
}

private val MonogramStyle = TextStyle(fontFamily = Poppins, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)

/** An institution's first letter on a rounded square. */
@Composable
fun Monogram(name: String, size: Dp = 36.dp) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(size).clip(RoundedCornerShape(size * 0.32f)).background(colors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(name.take(1).uppercase(), style = MonogramStyle, color = colors.primary)
    }
}

/** Something needs a look: a warning triangle on a soft red circle. */
@Composable
fun WarningBadge(size: Dp = 36.dp) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(size).clip(CircleShape).background(colors.error.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_warning), null, tint = colors.error, modifier = Modifier.size(size * 0.56f))
    }
}

/** An icon on a neutral circle: for the metrics that are not one hue. */
@Composable
fun IconBadge(icon: Int, size: Dp = 36.dp) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(size).clip(CircleShape).background(colors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), null, tint = colors.onSecondaryContainer, modifier = Modifier.size(size * 0.5f))
    }
}

/** The right badge for a metric. */
@Composable
fun MetricBadge(ledger: Ledger, metric: Metric) {
    when (metric) {
        is Metric.AssetClassValue -> HueBadge((ledger.assetClasses.firstOrNull { it.id == metric.id }?.series ?: com.alayshoo.nuo.ui.theme.Series.Teal).color)
        is Metric.CategorySpending -> HueBadge(ledger.topCategory(metric.id)?.series?.color ?: MaterialTheme.colorScheme.onSurfaceVariant)
        is Metric.InstitutionValue -> Monogram(ledger.institutions.firstOrNull { it.id == metric.id }?.name ?: "?")
        is Metric.ProductValue -> HueBadge(
            (ledger.products.firstOrNull { it.id == metric.id }?.let { p -> ledger.assetClasses.firstOrNull { it.id == p.assetClassId } }?.series
                ?: com.alayshoo.nuo.ui.theme.Series.Teal).color,
        )
        Metric.NetWorth -> IconBadge(R.drawable.ic_holdings)
        Metric.Income -> IconBadge(R.drawable.ic_arrow_down)
        Metric.Spending -> IconBadge(R.drawable.ic_arrow_up)
        Metric.Saved -> IconBadge(R.drawable.ic_coins)
        Metric.SavingsRate -> IconBadge(R.drawable.ic_percent)
    }
}
