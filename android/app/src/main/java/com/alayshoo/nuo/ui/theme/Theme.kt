package com.alayshoo.nuo.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable

/**
 * Nuo's theme: the brainstorm palette and type, with Material 3 Expressive's
 * motion scheme (spring-based, with a little bounce on spatial movement).
 * Follows the system's dark setting; Nuo itself looks the same in both.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NuoTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (dark) NuoDarkColors else NuoLightColors,
        typography = NuoTypography,
        shapes = Shapes(),
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
