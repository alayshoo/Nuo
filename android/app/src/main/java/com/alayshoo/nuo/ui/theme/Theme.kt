package com.alayshoo.nuo.ui.theme

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable

/**
 * Nuo's theme: the brainstorm palette and type, with Material 3 Expressive's
 * motion scheme (spring-based, with a little bounce on spatial movement).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NuoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NuoLightColors,
        typography = NuoTypography,
        shapes = Shapes(),
        motionScheme = MotionScheme.expressive(),
        content = content,
    )
}
