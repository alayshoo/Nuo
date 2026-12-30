package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.darkColorScheme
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

    /** What the dock's surface dims to while the menu is open: a soft pink, darker than the dock. */
    val DockDimmed = Color(0xFFEAD0DF)

    /** The typing box: brighter than the sheet, lifted by a soft shadow. */
    val Field = Color(0xFFFFFFFF)

    /** A page a step off the sheet, such as a note with no colour. */
    val Low = Color(0xFFF4F3F1)

    /** Tracks and other marks that have to show on a box. */
    val Track = Color(0xFFE4E2DE)

    /** The edge of an empty tick box or a switch that's off. */
    val Outline = Color(0xFF7A7674)

    /** Hairlines, and the edge of a quiet button. */
    val Hairline = Color(0xFFCDCAC5)

    /** Dock icons at rest, and the quietest text: dark enough to read small, on a coloured note too. */
    val IconRest = Color(0xFF6F6B69)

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
 * Dark counterparts of the neutrals: warm near-blacks rather than pure black,
 * so the canvas keeps the paper-like warmth of the light theme. Nuo's own
 * colours ([NuoPalette.Pink], [NuoPalette.Teal]) are the same in both themes.
 */
object NuoNightPalette {
    /** The content sheet. */
    val Canvas = Color(0xFF161615)

    /** The dock: below the sheet, so darker than it. */
    val Dock = Color(0xFF0C0C0B)

    /** Boxes on the sheet (messages, steps, search): a step lighter, as raised surfaces are in the dark. */
    val Box = Color(0xFF232220)

    /** The typing box: lifted a little more than the other boxes. */
    val Field = Color(0xFF2B2A28)

    /** A page a step off the sheet, such as a note with no colour. */
    val Low = Color(0xFF1D1C1B)

    /** Tracks and other marks that have to show on a box. */
    val Track = Color(0xFF3B3A37)

    /** The edge of an empty tick box or a switch that's off. */
    val Outline = Color(0xFF969290)

    /** Hairlines, and the edge of a quiet button. */
    val Hairline = Color(0xFF484643)

    /** The pill behind the selected dock item. */
    val Indicator = Color(0xFF34332F)

    /** Dock icons at rest; quiet labels. */
    val IconRest = Color(0xFF8F8B88)

    /** Dock icon when selected; also secondary text. */
    val IconActive = Color(0xFFDAD7D3)

    /** Display titles: the ink's teal, lifted for a dark ground. */
    val Ink = Color(0xFFC4E2E6)

    /** Body text. */
    val Text = Color(0xFFE9E7E4)

    /** The teal role on a dark ground (UI only; Nuo's eyes keep [NuoPalette.Teal]). */
    val Teal = Color(0xFF7FC9D4)
}

/**
 * Nuo's palette mapped onto Material 3 roles, so stock components pick up the
 * right colours. Roles the brainstorm does not define yet keep M3 defaults,
 * but every neutral is set: M3's own are tinted lavender, which shows here.
 * The dock sits on surfaceDim; boxes on the sheet use surfaceContainer. In
 * light they are the same colour, in dark the dock goes darker and boxes lighter.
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
    surfaceDim = NuoPalette.Dock,
    surfaceContainerHigh = NuoPalette.Field,
    surfaceContainerLowest = NuoPalette.Field,
    surfaceContainerLow = NuoPalette.Low,
    surfaceContainerHighest = NuoPalette.Track,
    surfaceVariant = NuoPalette.Track,
    outline = NuoPalette.Outline,
    outlineVariant = NuoPalette.Hairline,
    secondaryContainer = NuoPalette.Indicator,
    onSecondaryContainer = NuoPalette.IconActive,
)

internal val NuoDarkColors = darkColorScheme(
    primary = NuoNightPalette.Ink,
    onPrimary = NuoNightPalette.Canvas,
    secondary = NuoNightPalette.Teal,
    tertiary = NuoPalette.Pink,
    background = NuoNightPalette.Canvas,
    onBackground = NuoNightPalette.Text,
    surface = NuoNightPalette.Canvas,
    onSurface = NuoNightPalette.Text,
    onSurfaceVariant = NuoNightPalette.IconRest,
    surfaceContainer = NuoNightPalette.Box,
    surfaceDim = NuoNightPalette.Dock,
    surfaceContainerHigh = NuoNightPalette.Field,
    surfaceContainerLowest = NuoNightPalette.Dock,
    surfaceContainerLow = NuoNightPalette.Low,
    surfaceContainerHighest = NuoNightPalette.Track,
    surfaceVariant = NuoNightPalette.Track,
    outline = NuoNightPalette.Outline,
    outlineVariant = NuoNightPalette.Hairline,
    secondaryContainer = NuoNightPalette.Indicator,
    onSecondaryContainer = NuoNightPalette.IconActive,
)
