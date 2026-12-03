package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Raw palette, sampled from design/brainstorm-01.pdf.
 * Screens should use [NuoTheme]'s colour scheme, not these directly.
 */
object NuoPalette {
    /** The content sheet. */
    val Canvas = Color(0xFFF9F9F7)

    /** The surface the dock sits on, behind the content sheet. */
    val Dock = Color(0xFFEFEEEC)

    /** The pill behind the selected dock item. */
    val Indicator = Color(0xFFDFDDD8)

    /** Dock icons at rest. */
    val IconRest = Color(0xFF8A8684)

    /** Dock icon when selected; also secondary text. */
    val IconActive = Color(0xFF434343)

    /** Display titles. A very dark teal, not black. */
    val Ink = Color(0xFF03363D)

    /** Body text. */
    val Text = Color(0xFF282828)

    /** Nuo's body. */
    val Pink = Color(0xFFFFB2DF)

    /** Nuo's eyes. */
    val Teal = Color(0xFF006574)
}

/**
 * Nuo's palette mapped onto Material 3 roles, so stock components pick up the
 * right colours. Roles the brainstorm does not define yet keep M3 defaults.
 */
internal val NuoLightColors = lightColorScheme(
    primary = NuoPalette.Ink,
    onPrimary = NuoPalette.Canvas,
    secondary = NuoPalette.Teal,
    tertiary = NuoPalette.Pink,
    background = NuoPalette.Canvas,
    onBackground = NuoPalette.Text,
    surface = NuoPalette.Canvas,
    onSurface = NuoPalette.Text,
    onSurfaceVariant = NuoPalette.IconRest,
    surfaceContainer = NuoPalette.Dock,
    secondaryContainer = NuoPalette.Indicator,
    onSecondaryContainer = NuoPalette.IconActive,
)
