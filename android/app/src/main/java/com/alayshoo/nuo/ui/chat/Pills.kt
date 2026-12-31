package com.alayshoo.nuo.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun FieldLabel(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 8.dp),
    )
}

/** A text box on the field colour: one line for a summary, growing with the text for the memory itself. */
@Composable
internal fun MemoryField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    singleLine: Boolean,
    enabled: Boolean = true,
    tag: String = if (singleLine) "memory-summary" else "memory-text",
    minHeight: androidx.compose.ui.unit.Dp = if (singleLine) 56.dp else 120.dp,
    capitalization: KeyboardCapitalization = KeyboardCapitalization.Sentences,
    mono: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(
        color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
        fontFamily = if (mono) androidx.compose.ui.text.font.FontFamily.Monospace else MaterialTheme.typography.bodyLarge.fontFamily,
    )
    BasicTextField(
        value = value,
        onValueChange = com.alayshoo.nuo.ui.components.lostIfClosed(value, onValue),
        singleLine = singleLine,
        enabled = enabled,
        textStyle = style,
        cursorBrush = SolidColor(colors.onSurface),
        keyboardOptions = KeyboardOptions(capitalization = capitalization, autoCorrectEnabled = !mono),
        modifier = Modifier.fillMaxWidth().testTag(tag),
        decorationBox = { field ->
            Box(
                Modifier.fillMaxWidth().heightIn(min = minHeight)
                    .clip(if (singleLine) CircleShape else RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 20.dp, vertical = if (singleLine) 16.dp else 16.dp),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
            ) {
                if (value.isEmpty()) Text(hint, style = style.copy(color = colors.onSurfaceVariant))
                field()
            }
        },
    )
}

/** A full-width pill: the main action filled, the others on the container colour, or just text when [quiet]. */
@Composable
internal fun ActionPill(label: String, primary: Boolean, enabled: Boolean, quiet: Boolean = false, danger: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = when {
            !enabled && primary -> colors.onSurfaceVariant
            primary -> colors.onPrimary
            danger -> colors.error
            quiet -> colors.onSurfaceVariant
            else -> colors.primary
        },
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(
                when {
                    quiet -> Color.Transparent
                    primary && enabled -> colors.primary
                    else -> colors.surfaceContainer
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 15.dp, horizontal = 16.dp),
    )
}

/** Asks once more: the first tap turns it into the question. */
@Composable
internal fun ConfirmPill(label: String, question: String, enabled: Boolean, onConfirm: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var armed by rememberSaveable { mutableStateOf(false) }
    Text(
        if (armed) "$question Tap again to confirm" else label,
        style = MaterialTheme.typography.labelLarge,
        color = colors.error,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .then(if (armed) Modifier.background(colors.errorContainer) else Modifier)
            .clickable(enabled = enabled, role = Role.Button) { if (armed) onConfirm() else armed = true }
            .padding(vertical = 15.dp, horizontal = 16.dp),
    )
}
