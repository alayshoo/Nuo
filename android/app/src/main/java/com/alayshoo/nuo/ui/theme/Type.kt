package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.alayshoo.nuo.R

/** Poppins: ExtraBold for big, confident titles; Medium and SemiBold for small labels. */
val Poppins = FontFamily(
    Font(R.font.poppins_medium, FontWeight.Medium),
    Font(R.font.poppins_semibold, FontWeight.SemiBold),
    Font(R.font.poppins_extrabold, FontWeight.ExtraBold),
)

/** Figtree (variable): the everyday UI face. */
val Figtree = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map {
        Font(
            R.font.figtree,
            weight = it,
            variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)),
        )
    },
)

/** Crimson Pro (variable): reserved for Nuo's answers, see [NuoVoice]. */
private val CrimsonPro = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium).map {
        Font(
            R.font.crimson_pro,
            weight = it,
            variationSettings = FontVariation.Settings(FontVariation.weight(it.weight)),
        )
    },
)

private val Default = Typography()

/**
 * Display and headline roles use Poppins; everything else uses Figtree.
 * Sizes keep Material 3's scale for now.
 */
internal val NuoTypography = Typography(
    displayLarge = Default.displayLarge.copy(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold),
    displayMedium = Default.displayMedium.copy(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold),
    displaySmall = Default.displaySmall.copy(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold),
    headlineLarge = Default.headlineLarge.copy(fontFamily = Poppins, fontWeight = FontWeight.ExtraBold),
    headlineMedium = Default.headlineMedium.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    headlineSmall = Default.headlineSmall.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    titleLarge = Default.titleLarge.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    titleMedium = Default.titleMedium.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    titleSmall = Default.titleSmall.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    bodyLarge = Default.bodyLarge.copy(fontFamily = Figtree),
    bodyMedium = Default.bodyMedium.copy(fontFamily = Figtree),
    bodySmall = Default.bodySmall.copy(fontFamily = Figtree),
    labelLarge = Default.labelLarge.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    labelMedium = Default.labelMedium.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
    labelSmall = Default.labelSmall.copy(fontFamily = Figtree, fontWeight = FontWeight.Medium),
)

/**
 * Nuo's voice. Crimson Pro is used for Nuo's answers and nothing else, so
 * the serif always means "Nuo is speaking".
 */
val NuoVoice = TextStyle(fontFamily = CrimsonPro, fontSize = 20.sp, lineHeight = 28.sp)
