package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/**
 * The wider palette for charts: eight hues that open out from Nuo's teal.
 * The app's own colours stay as they are; these only ever colour data.
 *
 * The order is the colour-blind safety mechanism, not decoration: it was
 * picked from every ordering that passes the palette checks in both themes
 * (adjacent pairs stay at least 10 ΔE apart under protan, deutan and tritan
 * simulation). Hand out hues in this order and never cycle past the eighth:
 * a ninth series folds into "Other". Dark steps are their own selection for
 * the dark card, not an automatic flip.
 */
enum class Series(val label: String, val light: Color, val dark: Color) {
    Teal("Teal", Color(0xFF008FAA), Color(0xFF16A9C2)),
    Saffron("Saffron", Color(0xFFE39A00), Color(0xFFC98E10)),
    Magenta("Magenta", Color(0xFFD6407F), Color(0xFFE25A92)),
    Violet("Violet", Color(0xFF8048E0), Color(0xFF9C7BF0)),
    Jade("Jade", Color(0xFF2E9E5B), Color(0xFF3BAE6E)),
    Cobalt("Cobalt", Color(0xFF3D5BE0), Color(0xFF6F85F0)),
    // Stored as "lime" (its first colour, an olive), so the name stays; it shows as turquoise.
    Lime("Turquoise", Color(0xFF00B3A1), Color(0xFF2EC4B3)),
    Coral("Coral", Color(0xFFF0603A), Color(0xFFEE7450)),
    ;

    /** This hue for the current theme. */
    val color: Color
        @Composable @ReadOnlyComposable
        get() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) dark else light
}
