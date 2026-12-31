package com.alayshoo.nuo.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.alayshoo.nuo.R

/**
 * A pill-shaped text field on the container colour, with its hint inside.
 * [secret] hides what's typed behind dots, with an eye to show it.
 */
@Composable
fun NuoField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    actions: KeyboardActions = KeyboardActions.Default,
    secret: Boolean = false,
    enabled: Boolean = true,
    background: Color = MaterialTheme.colorScheme.surfaceContainer,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    var shown by rememberSaveable { mutableStateOf(false) }
    BasicTextField(
        value = value,
        onValueChange = lostIfClosed(value, onValue),
        singleLine = true,
        enabled = enabled,
        textStyle = style,
        keyboardOptions = keyboard,
        keyboardActions = actions,
        visualTransformation = if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
        cursorBrush = SolidColor(colors.onSurface),
        modifier = modifier.fillMaxWidth(),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().height(56.dp).clip(CircleShape).background(background).padding(start = 20.dp, end = if (secret) 4.dp else 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(hint, style = style.copy(color = colors.onSurfaceVariant), maxLines = 1)
                    field()
                }
                if (secret) {
                    NuoIconButton(
                        if (shown) R.drawable.ic_eye_off else R.drawable.ic_eye,
                        if (shown) "Hide" else "Show",
                        onClick = { shown = !shown },
                        modifier = Modifier.size(48.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

/** The one main action on a screen: a full-width pill. Dimmed while it can't be pressed, but still a pill on the page and on a card. */
@Composable
fun NuoButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(CircleShape)
            .background(if (enabled) colors.primary else colors.surfaceContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (enabled) colors.onPrimary else colors.onSurfaceVariant)
    }
}
