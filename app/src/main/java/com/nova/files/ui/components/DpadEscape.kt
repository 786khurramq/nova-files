package com.nova.files.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.TextFieldValue

/**
 * Lets a TV remote leave a single-line text box: ▲/▼ always move to the neighbouring control, and
 * ◀/▶ do so once the cursor is already at the start/end of the text (otherwise they move the cursor).
 */
@Composable
fun Modifier.dpadEscape(value: () -> TextFieldValue): Modifier {
    val focus = LocalFocusManager.current
    return onPreviewKeyEvent { e ->
        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val v = value()
        val dir = when (e.key) {
            Key.DirectionDown -> FocusDirection.Down
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionLeft -> if (v.selection.collapsed && v.selection.start == 0) FocusDirection.Left else null
            Key.DirectionRight -> if (v.selection.collapsed && v.selection.end == v.text.length) FocusDirection.Right else null
            else -> null
        } ?: return@onPreviewKeyEvent false
        // If nothing is in that direction (e.g. ◀ at the dialog's edge), keep the key for the text box.
        focus.moveFocus(dir)
    }
}
